// Run with Node, then open the printed loopback URL. No DVR or npm packages needed.
'use strict';

const http = require('node:http');
const fs = require('node:fs');
const path = require('node:path');
const web = path.resolve(__dirname, '../../webui');
const types = { '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml' };

// These two functions run inside the test page, outside the packaged webui.
function fixtures() {
  const now = Date.now();
  const epg = { scanning: false, lastScanAt: now, programs: 2 };
  const programs = ['a', 'b'].map((serviceId, i) => ({
    serviceId, title: 'テスト番組' + (i + 1), startAt: now - 600000,
    endAt: now + 1200000, durationSec: 1800,
  }));
  const recordings = [
    { id: 'r1', title: '録画テスト', status: 'recording', startAt: now - 5000 },
    { id: 'r2', title: '変換テスト', status: 'pending', canRetry: true, startAt: now - 7200000 },
  ];
  const recording = { id: 'r1', title: '録画テスト', active: true, elapsedMs: 5000, sanitizedBytes: 1048576 };
  const data = {
    'auth/session': { csrfToken: 'local-test' },
    status: { recording, epg, externalTranscode: { active: false } },
    recordings: { recordings },
    reservations: { reservations: [] },
    services: { services: [
      { id: 'a', serviceId: 1, name: '局A', channelName: 'CH1' },
      { id: 'b', serviceId: 2, name: '局B', channelName: 'CH2' },
    ] },
    epg: { programs, epg },
    'epg/status': epg,
    logs: { lines: [{ at: now, level: 'INFO', message: 'ローカルテスト' }] },
  };
  const test = window.fixture = { data, requests: [], timers: new Map(), delay: null };
  // Don't register a worker or touch an actual server, even on user actions.
  Object.defineProperty(navigator, 'serviceWorker', {
    value: { register: async () => ({ update: async () => {} }), addEventListener() {} },
  });
  window.fetch = async (url, options) => {
    const key = url.split('?')[0].replace(/^\/api\/v1\//, '');
    test.requests.push(key);
    if (!Object.hasOwn(data, key) || options.method !== 'GET') {
      return new Response('{}', { status: 404 });
    }
    const body = JSON.stringify(data[key]);
    if (test.delay) await test.delay;
    return new Response(body, { status: 200 });
  };
  window.setInterval = (fn, ms) => { test.timers.set(ms, fn); return ms; };
  window.clearInterval = (id) => test.timers.delete(id);
  Object.defineProperty(document, 'hidden', { get: () => !!test.hidden });
}

async function checks() {
  const { data, requests, timers } = fixture;
  const report = document.getElementById('testReport');
  async function settle() {
    const deadline = performance.now() + 5000;
    while (!state.timers.length || pendingViews.size) {
      if (performance.now() > deadline) throw new Error('views did not settle');
      await new Promise((resolve) => setTimeout(resolve, 10));
    }
  }
  let passed = 0;
  const check = (value, label) => {
    if (!value) throw new Error(label);
    passed++;
  };
  try {
    await settle();
    const recording = $('recordingList').firstElementChild;
    const other = $('recordingList').lastElementChild;
    const log = $('log').firstElementChild;
    const block = document.querySelector('.epg-program');
    check(recording && other && recording !== other && block && log, 'initial content');
    check(requests.filter((key) => key === 'recordings').length === 1, 'single recording read on boot');
    check(!requests.includes('epg/status'), 'status included in EPG');
    const statusReads = requests.length;
    data.status.recording.elapsedMs = 73000;
    await Promise.all([refreshStatus(), refreshStatus()]);
    check(requests.length === statusReads + 1, 'coalesced status and no redundant list fetch');
    check(recording.textContent.includes('1:13'), 'live elapsed time');
    await Promise.all([refreshRecordings(), refreshReservations(), refreshLogs()]);
    check($('recordingList').firstElementChild === recording, 'unchanged recordings');
    check($('log').firstElementChild === log, 'unchanged logs');
    check(document.querySelector('.epg-program') === block, 'stable guide');
    data.status.externalTranscode = { active: true, id: 'r2', progress: 10 };
    await refreshStatus();
    const pc = $('recordingList').lastElementChild;
    check(pc !== other && pc.textContent.includes('PC変換中'), 'PC conversion row');
    check($('recordingList').firstElementChild === recording, 'unaffected row retained');
    data.recordings.recordings.reverse();
    await refreshRecordings();
    check($('recordingList').firstElementChild === pc, 'row order');
    data.recordings.recordings.shift();
    await refreshRecordings();
    check($('recordingList').children.length === 1, 'removed recording');
    const res = { ...data.epg.programs[0], status: 'scheduled', id: 'v1' };
    data.reservations.reservations.push(res);
    await refreshReservations();
    check(block.classList.contains('reserved'), 'guide reservation mark');
    check($('reservationList').textContent.includes('局A'), 'service name');
    const reservation = $('reservationList').firstElementChild;
    await refreshReservations();
    check($('reservationList').firstElementChild === reservation, 'unchanged reservations');
    res.status = 'failed';
    await refreshReservations();
    check(!block.classList.contains('reserved'), 'failed reservation mark cleared');
    check(document.querySelector('.epg-program') === block, 'button retained after reservation update');
    const oldCount = requests.length;
    startEpgPolling();
    fixture.hidden = true;
    for (const tick of timers.values()) tick();
    await settle();
    check(requests.length === oldCount, 'hidden polls paused');
    fixture.hidden = false;
    document.dispatchEvent(new Event('visibilitychange'));
    await settle();
    check(requests.length > oldCount && !timers.has(3000), 'resume and complete EPG scan');
    let release;
    fixture.delay = new Promise((resolve) => { release = resolve; });
    const previous = refreshEpg();
    fixture.delay = null;
    $('epgDate').value = todayKey(new Date(Date.now() + 86400000));
    data.epg.programs = [];
    await refreshEpg();
    release();
    await previous;
    check(!document.querySelector('.epg-program') && !$('epgEmpty').hidden, 'late guide response ignored');
    $('epgDate').value = todayKey();
    data.epg.programs = [res];
    await refreshEpg();
    check(!!document.querySelector('.epg-program'), 'back to today');
    report.textContent = 'PASS · ' + passed + ' checks';
    document.title = report.textContent;
  } catch (e) {
    report.textContent = 'FAIL after ' + passed + ' checks · ' + e.message;
    document.title = report.textContent;
    console.error(e);
  }
}

const server = http.createServer((req, res) => {
  const pathname = req.url.split('?')[0];
  res.setHeader('Cache-Control', 'no-store');
  if (pathname === '/') {
    const html = fs.readFileSync(path.join(web, 'index.html'), 'utf8');
    res.setHeader('Content-Type', 'text/html; charset=utf-8');
    res.end(html.replace('<script src="app.js"></script>', () =>
      '<p id="testReport" role="status">Running</p><script>(' + fixtures + ')()</script>' +
      '<script src="app.js"></script><script>(' + checks + ')()</script>'));
  } else if (/^\/(app\.js|app\.css|[a-z]+\.svg)$/.test(pathname) &&
      fs.existsSync(path.join(web, pathname))) {
    res.setHeader('Content-Type', types[path.extname(pathname)] + '; charset=utf-8');
    res.end(fs.readFileSync(path.join(web, pathname)));
  } else {
    res.writeHead(404).end();
  }
});
server.listen(0, '127.0.0.1', () => console.log('http://127.0.0.1:' + server.address().port + '/'));
