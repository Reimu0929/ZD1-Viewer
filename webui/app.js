'use strict';

const $ = (id) => document.getElementById(id);

const APP_VERSION = 'v29';

function isIOSDevice() {
  const ua = navigator.userAgent || '';
  if (/iPad|iPhone|iPod/.test(ua)) return true;
  if (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1) return true;
  // iOS home-screen apps always expose navigator.standalone. Fall back to a
  // Macintosh UA with touch points too, in case a browser requests desktop mode.
  if (navigator.standalone === true) return true;
  return navigator.maxTouchPoints > 1 && /Macintosh/.test(ua);
}

function isIOSStandalone() {
  if (!isIOSDevice()) return false;
  if (navigator.standalone === true) return true;
  return !!(window.matchMedia && window.matchMedia('(display-mode: standalone)').matches);
}

const state = {
  csrf: '',
  recordings: [],
  recordingRows: new Map(),
  chapters: [],
  currentRecording: null,
  status: null,
  timers: [],
  busy: false,
  services: [],
  allServices: [],
  reservations: [],
  reservationsByService: new Map(),
  reservationKey: '',
  logKey: '',
  epgPrograms: new Map(),
  epgBlocks: new Map(),
  epgTracks: [],
  epgHours: null,
  epgScanAt: 0,
  epgDay: '',
  epgService: '',
  epgExpanded: {},
  epgStatus: null,
  epgTimer: null,
  epgScrollKey: '',
  program: null,
};

/* ---------- API ---------- */

// A slow connection can take longer than a poll interval. Share a pending
// read, and never let a superseded response repaint a newer view.
const pendingViews = new Map();

function readView(path, apply) {
  const key = path.split('?')[0];
  const pending = pendingViews.get(key);
  if (pending && pending.path === path) return pending.promise;
  const request = { path };
  request.promise = api('GET', path).then((data) => {
    if (pendingViews.get(key) === request) return apply(data);
  }).finally(() => {
    if (pendingViews.get(key) === request) pendingViews.delete(key);
  });
  pendingViews.set(key, request);
  return request.promise;
}

function networkMessage() {
  return 'サーバーに接続できません。Tailscale・URL・証明書を確認してください。'
    + ' Chromeは https://s9408602.tailcbb149.ts.net/ も試してください。';
}

function makeNetworkError(message) {
  const error = new Error(message || networkMessage());
  error.network = true;
  return error;
}

function isNetworkError(error) {
  if (error && error.network) return true;
  const message = error && error.message ? error.message : String(error || '');
  return /load failed|failed to fetch|networkerror|network request failed|network connection|aborted|timeout/i.test(message);
}

function friendlyError(error) {
  return isNetworkError(error)
    ? networkMessage()
    : (error && error.message ? error.message : String(error));
}

function showNetworkBanner(message) {
  const banner = $('netBanner');
  if (!banner) return;
  $('netBannerText').textContent = message || networkMessage();
  banner.hidden = false;
}

function hideNetworkBanner() {
  const banner = $('netBanner');
  if (banner) banner.hidden = true;
}

async function fetchWithTimeout(url, options = {}, timeoutMs = 15000) {
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), timeoutMs);
  try {
    return await fetch(url, { ...options, signal: controller.signal });
  } finally {
    clearTimeout(timer);
  }
}

async function checkConnectivity() {
  try {
    const response = await fetchWithTimeout('healthz?t=' + Date.now(), { cache: 'no-store' }, 8000);
    if (!response.ok) throw new Error('HTTP ' + response.status);
    hideNetworkBanner();
    return true;
  } catch (e) {
    showNetworkBanner(networkMessage());
    return false;
  }
}

async function api(method, path, body) {
  const headers = {};
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (method !== 'GET' && method !== 'HEAD' && state.csrf) {
    headers['X-CSRF-Token'] = state.csrf;
  }
  let response;
  try {
    response = await fetchWithTimeout(path, {
      method,
      headers,
      credentials: 'same-origin',
      body: body === undefined ? undefined : JSON.stringify(body),
    });
  } catch (e) {
    if (isNetworkError(e)) {
      showNetworkBanner(networkMessage());
      throw makeNetworkError();
    }
    throw e;
  }
  let data = null;
  try { data = await response.json(); } catch (e) { data = null; }
  if (response.status === 401) {
    showLogin();
    throw new Error('ログインが必要です');
  }
  if (!response.ok) {
    let message = data && data.error && data.error.message
      ? data.error.message
      : `HTTP ${response.status}`;
    if (response.status === 503) {
      message = '接続先のプロキシ/ヘルパーが応答していません。TT01とTailscaleを確認してください。';
      showNetworkBanner(message);
    } else if (response.status === 429) {
      message = '試行回数が多すぎます。しばらく待ってから再試行してください。';
    } else if (response.status >= 500) {
      message = `サーバーエラー (${response.status})。TT01のログを確認してください。`;
    }
    throw new Error(message);
  }
  if (method !== 'GET' && method !== 'HEAD') {
    // Actions need a fresh read even if a poll began before the write.
    pendingViews.delete('/api/v1/recordings');
    pendingViews.delete('/api/v1/reservations');
    pendingViews.delete('/api/v1/status');
  }
  hideNetworkBanner();
  return data;
}

/* ---------- boot / auth ---------- */

async function boot() {
  guardEpgScroll();
  const versionEl = $('appVersion');
  if (versionEl) versionEl.textContent = APP_VERSION;
  const versionText = $('appVersionText');
  if (versionText) versionText.textContent = APP_VERSION;
  const downloadVersion = $('downloadVersion');
  if (downloadVersion) downloadVersion.textContent = APP_VERSION + ' / iOS: ' + (isIOSDevice() ? 'はい' : 'いいえ');
  if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('sw.js', { updateViaCache: 'none' })
      .then((registration) => {
        registration.update().catch(() => {});
        // A home-screen PWA can stay suspended for days. Re-check for a new
        // service worker when it comes back to the foreground.
        const check = () => registration.update().catch(() => {});
        document.addEventListener('visibilitychange', () => {
          if (document.visibilityState === 'visible') check();
        });
        setInterval(() => { if (!document.hidden) check(); }, 5 * 60 * 1000);
      })
      .catch(() => {});
    let refreshing = false;
    navigator.serviceWorker.addEventListener('controllerchange', () => {
      if (refreshing) return;
      refreshing = true;
      location.reload();
    });
  }
  try {
    const session = await api('GET', '/api/v1/auth/session');
    state.csrf = session.csrfToken;
    showApp();
  } catch (e) {
    showLogin();
    if (isNetworkError(e)) $('loginError').textContent = friendlyError(e);
  }
}

$('netRetry').addEventListener('click', async () => {
  const ok = await checkConnectivity();
  toast(ok ? '接続を確認しました' : 'まだ接続できません');
});

window.addEventListener('offline', () => {
  showNetworkBanner('オフラインです。Wi-Fi/Tailscaleを確認してください。');
});
window.addEventListener('online', () => {
  checkConnectivity();
});
window.addEventListener('unhandledrejection', (event) => {
  if (isNetworkError(event.reason)) showNetworkBanner(networkMessage());
  else console.error('unhandled rejection', event.reason);
});
window.addEventListener('error', (event) => {
  if (isNetworkError(event.error)) showNetworkBanner(networkMessage());
});

function showLogin() {
  stopPolling();
  stopEpgPolling();
  pendingViews.clear();
  state.status = null;
  $('app').hidden = true;
  $('login').hidden = false;
  $('password').focus();
  state.csrf = '';
}

function showApp() {
  $('login').hidden = true;
  $('app').hidden = false;
  if (!$('epgDate').value) $('epgDate').value = todayKey();
  $('epgDate').min = todayKey();
  loadEpgExpanded();
  startPolling();
  refreshAll(true);
}

$('loginForm').addEventListener('submit', async (event) => {
  event.preventDefault();
  $('loginError').textContent = '';
  const button = event.target.querySelector('button[type="submit"]');
  const label = button ? button.textContent : '';
  if (button) {
    button.disabled = true;
    button.textContent = '認証中…';
  }
  const password = $('password').value;
  try {
    const session = await api('POST', '/api/v1/auth/login', { password });
    state.csrf = session.csrfToken;
    $('password').value = '';
    showApp();
  } catch (e) {
    $('loginError').textContent = friendlyError(e);
  } finally {
    if (button) {
      button.disabled = false;
      button.textContent = label;
    }
  }
});

$('logout').addEventListener('click', async () => {
  try { await api('POST', '/api/v1/auth/logout'); } catch (e) { /* ignore */ }
  showLogin();
});

$('changePassword').addEventListener('click', async () => {
  const current = $('currentPassword').value;
  const next = $('newPassword').value;
  if (next.length < 12) {
    toast('新しいパスワードは12文字以上にしてください');
    return;
  }
  try {
    await api('POST', '/api/v1/auth/password', { currentPassword: current, newPassword: next });
    $('currentPassword').value = '';
    $('newPassword').value = '';
    toast('パスワードを変更しました。再ログインしてください');
    showLogin();
  } catch (e) {
    toast(e.message);
  }
});

/* ---------- polling ---------- */

function startPolling() {
  stopPolling();
  for (const [refresh, delay] of polls) {
    state.timers.push(setInterval(() => {
      if (!document.hidden) refresh().catch(() => {});
    }, delay));
  }
}

const polls = [
  [refreshStatus, 5000],
  [refreshRecordings, 15000],
  [refreshLogs, 10000],
  [refreshReservations, 20000],
];

document.addEventListener('visibilitychange', () => {
  if (document.hidden || !state.timers.length) return;
  for (const [refresh] of polls) refresh().catch(() => {});
  if (state.epgTimer) pollEpgScan().catch(() => {});
});

function stopPolling() {
  state.timers.forEach(clearInterval);
  state.timers = [];
}

async function refreshAll(initial) {
  const requests = polls.map(([refresh]) => refresh().catch(() => {}));
  // The EPG only depends on the channel list, not the tuner status or logs.
  requests.push(loadServices().then(() => {
    if (state.timers.length) return refreshEpg();
  }).catch(() => {}));
  await Promise.all(requests);
  if (initial && state.timers.length) toast('サーバーに接続しました');
}

$('reload').addEventListener('click', () => {
  refreshAll(false).then(() => toast('更新しました')).catch((e) => toast(e.message));
});

// Keep a horizontal swipe inside the EPG at its left/right edge instead of
// letting iOS scroll the whole page (overscroll-behavior is not supported by
// older Safari versions).
function guardEpgScroll() {
  const el = $('epgScroll');
  if (!el || el.dataset.overscrollGuard) return;
  el.dataset.overscrollGuard = '1';
  let startX = 0;
  let startY = 0;
  el.addEventListener('touchstart', (event) => {
    if (event.touches.length !== 1) return;
    startX = event.touches[0].clientX;
    startY = event.touches[0].clientY;
  }, { passive: true });
  el.addEventListener('touchmove', (event) => {
    if (event.touches.length !== 1) return;
    const dx = event.touches[0].clientX - startX;
    const dy = event.touches[0].clientY - startY;
    if (Math.abs(dx) < 8 || Math.abs(dx) <= Math.abs(dy)) return;
    const atLeft = el.scrollLeft <= 0;
    const atRight = el.scrollLeft + el.clientWidth >= el.scrollWidth - 1;
    if ((atLeft && dx > 0) || (atRight && dx < 0)) event.preventDefault();
  }, { passive: false });
}

/* ---------- status ---------- */

function refreshStatus() {
  return readView('/api/v1/status', renderStatus);
}

function renderStatus(status) {
  const previous = state.status;
  state.status = status;
  const recording = status.recording || {};
  const transcode = status.transcode || {};
  const external = status.externalTranscode || {};
  const externalActive = !!external.active;
  const pcMode = status.pcMode || {};
  const chip = $('statusChip');
  chip.classList.remove('standby', 'recording', 'encoding');
  if (recording.active) {
    chip.classList.add('recording');
    $('statusText').textContent = '録画中';
  } else if (externalActive || pcMode.active) {
    chip.classList.add('encoding');
    $('statusText').textContent = 'PC変換中';
  } else if (transcode.active) {
    chip.classList.add('encoding');
    $('statusText').textContent = '変換中';
  } else {
    chip.classList.add('standby');
    $('statusText').textContent = '待機中';
  }

  $('stService').textContent = status.serverUrl || '-';
  $('stTuner').textContent = `coaxd ${status.tuner && status.tuner.coaxd ? 'OK' : '停止'}`
    + ` / USB ${status.tuner && status.tuner.usb ? 'OK' : '未接続'}`
    + ` / PC/SC ${status.tuner && status.tuner.pcsc ? 'OK' : '停止'}`;
  $('stCard').textContent = status.tuner && status.tuner.cardPresent
    ? `あり ${status.tuner.cardName || ''}` : '未検出';
  $('stRecording').textContent = recording.active
    ? `${recording.title || recording.id} (${fmtDuration(recording.elapsedMs || 0)}) / ${recording.chunks || 0} chunks`
    : '待機中';
  const externalEncoder = externalEncoderLabel(external.encoder);
  $('stTranscode').textContent = externalActive
    ? `${external.title || external.id} / Windows PC ${externalPhaseLabel(external.phase)} ${external.progress || 0}%`
      + (externalEncoder ? ` / ${externalEncoder}` : '')
    : pcMode.active ? 'Windows PC: 連続処理中（新規録画を待機）'
    : transcode.active
      ? `${transcode.title || transcode.id} ${transcode.progress || 0}% ${transcode.message || ''}`
      : (transcode.message || '待機中');
  $('stTemp').textContent = status.temperatureC > 0
    ? `${status.temperatureC.toFixed(1)} ℃` : '取得できません';
  $('stDefaultService').textContent = status.defaultService
    ? `${status.defaultService.name || status.defaultService.id} (${status.defaultService.id})`
    : '未設定（管理メニューでスキャンしてください）';
  $('stPassword').textContent = status.passwordSet ? '設定済み' : '未設定（TT01で発行）';

  if (status.epg) {
    state.epgStatus = status.epg;
    renderEpgStatus(status.epg);
    $('stEpg').textContent = status.epg.scanning
      ? `取得中 (${status.epg.done || 0}/${status.epg.total || 0}ch)`
      : (status.epg.lastScanAt ? fmtDateTime(status.epg.lastScanAt) : '未取得');
    if (status.epg.scanning) startEpgPolling();
    else if (!state.epgTimer && state.epgDay && status.epg.lastScanAt > state.epgScanAt) {
      refreshEpg().catch(() => {});
    }
  }

  const storage = status.storage || {};
  const total = storage.totalBytes || 0;
  const free = storage.freeBytes || 0;
  const used = Math.max(0, total - free);
  const pct = total > 0 ? Math.min(100, used / total * 100) : 0;
  $('storageBar').style.width = pct.toFixed(1) + '%';
  $('storageBar').className = pct >= 90 ? 'crit' : pct >= 75 ? 'warn' : '';
  $('storageText').textContent = `使用 ${fmtBytes(used)} / ${fmtBytes(total)}`
    + `（MP4 ${fmtBytes(storage.mp4Bytes || 0)} ／ TS ${fmtBytes(storage.tsBytes || 0)}`
    + ` ／ その他 ${fmtBytes(storage.otherBytes || 0)}）`;
  $('storagePct').textContent = pct.toFixed(1) + '%';

  const transcodeDetail = $('transcodeDetail');
  if (transcodeDetail) {
    if (transcode.active) {
      transcodeDetail.hidden = false;
      const pct = Math.max(0, Math.min(100, transcode.progress || 0));
      $('transcodeBar').style.width = pct + '%';
      $('transcodeText').textContent = transcode.title || transcode.id || '';
      $('transcodePct').textContent = pct + '%';
      const elapsed = fmtDuration(transcode.elapsedMs || 0);
      const eta = transcode.etaMs ? ` / 残り ${fmtDuration(transcode.etaMs)}` : '';
      const speed = transcode.speed ? ` / ${transcode.speed.toFixed(2)}x` : '';
      const io = `入力 ${fmtBytes(transcode.inputBytes || 0)} → 出力 ${fmtBytes(transcode.outputBytes || 0)}`;
      const chunks = transcode.chunks
        ? ` / チャンク ${transcode.doneChunks || 0}/${transcode.chunks}` : '';
      const frames = transcode.frames ? ` / ${transcode.frames}フレーム` : '';
      $('transcodeStats').textContent = `${elapsed}${eta}${speed} ／ ${io}${chunks}${frames}`;
    } else {
      transcodeDetail.hidden = true;
    }
  }

  const externalDetail = $('externalTranscodeDetail');
  if (externalDetail) {
    if (externalActive) {
      externalDetail.hidden = false;
      const ePct = Math.max(0, Math.min(100, external.progress || 0));
      $('externalTranscodeBar').style.width = ePct + '%';
      $('externalTranscodeText').textContent = `Windows PC: ${external.title || external.id || ''}`;
      $('externalTranscodePct').textContent = ePct + '%';
      const phase = externalPhaseLabel(external.phase);
      const enc = externalEncoderLabel(external.encoder);
      const elapsed = external.startedAt
        ? ` / 経過 ${fmtDuration(Math.max(0, Date.now() - external.startedAt))}` : '';
      const msg = external.message ? ` / ${external.message}` : '';
      $('externalTranscodeStats').textContent = `${phase}${enc ? ' / ' + enc : ''}${elapsed}${msg}`;
    } else {
      externalDetail.hidden = true;
    }
  }

  // The status response already carries live counters. Fetch the full list
  // only on start/stop or on its usual 15-second interval.
  const oldRecording = (previous && previous.recording) || {};
  const oldExternal = (previous && previous.externalTranscode) || {};
  if (previous && oldRecording.id !== recording.id) {
    refreshRecordings().catch(() => {});
  }
  if (oldExternal.active !== external.active || oldExternal.id !== external.id) {
    renderRecordings();
  }
  if (recording.active) {
    const row = state.recordingRows.get(recording.id);
    if (row) row.node.querySelector('.meta').textContent = recordingMeta(row.recording);
  }
}

/* ---------- recordings ---------- */

function refreshRecordings() {
  return readView('/api/v1/recordings', (data) => {
    state.recordings = data.recordings || [];
    renderRecordings();
  });
}

function recordingMeta(rec) {
  const live = state.status && state.status.recording;
  const active = live && live.active && live.id === rec.id;
  const duration = active ? live.elapsedMs : rec.durationMs;
  const size = active ? live.sanitizedBytes : rec.sizeBytes;
  return `${fmtDate(rec.scheduledStartAt || rec.startAt)} ／ ${fmtDuration(duration || 0)} ／ ${fmtBytes(size || 0)}`
    + (rec.serviceName ? ` ／ ${rec.serviceName}` : '');
}

function renderRecordings() {
  const list = $('recordingList');
  const rows = new Map();
  const external = (state.status && state.status.externalTranscode) || {};
  $('recordingEmpty').hidden = state.recordings.length > 0;
  for (const rec of state.recordings) {
    const previous = state.recordingRows.get(rec.id);
    const pcActive = !!(external.active && external.id === rec.id);
    const key = JSON.stringify([rec, pcActive]);
    if (previous && previous.key === key) {
      rows.set(rec.id, previous);
      continue;
    }
    const node = recordingElement(rec, pcActive);
    if (previous) previous.node.replaceWith(node);
    rows.set(rec.id, { key, node, recording: rec });
  }
  for (const [id, row] of state.recordingRows) {
    if (!rows.has(id)) row.node.remove();
  }
  let index = 0;
  for (const { node } of rows.values()) {
    const current = list.children[index++];
    if (current !== node) list.insertBefore(node, current || null);
  }
  state.recordingRows = rows;
}

function recordingElement(rec, pcActive) {
  const li = document.createElement('li');
  li.className = 'recording';

  const img = document.createElement('img');
  img.alt = '';
  img.loading = 'lazy';
  const recordingFallback = rec.status === 'recording' ? 'recording.svg'
    : (pcActive || rec.status === 'transcoding') ? 'converting.svg'
      : (rec.status === 'pending' || rec.status === 'failed' || rec.status === 'partial')
        ? 'unconverted.svg'
        : 'icon.svg';
  img.src = rec.thumbnailUrl ? rec.thumbnailUrl + '?v=' + (rec.completedAt || rec.createdAt || 0) : recordingFallback;
  img.addEventListener('error', () => {
    img.src = recordingFallback;
  }, { once: true });

  const body = document.createElement('div');
  const title = document.createElement('div');
  title.className = 'title';
  title.textContent = rec.title || rec.id;
  const meta = document.createElement('div');
  meta.className = 'meta';
  meta.textContent = recordingMeta(rec);
  const pills = document.createElement('div');
  pills.className = 'meta';
  pills.appendChild(pill(statusLabel(rec.status), statusClass(rec.status)));
  if (pcActive) {
    pills.appendChild(pill('PC変換中', 'busy'));
  }
  if (rec.moveState === 'moved') pills.appendChild(pill('ムーブ済み', 'rec'));
  if (rec.moveState === 'ticket_issued' || rec.moveState === 'downloading') pills.appendChild(pill('保存待ち', 'busy'));
  if (rec.tsOnly && rec.tsAvailable) pills.appendChild(pill('TSあり', 'busy'));
  if (rec.copyControl === 1) pills.appendChild(pill('copy_never', 'rec'));
  if (rec.width && rec.height) pills.appendChild(pill(`${rec.width}x${rec.height}`, ''));
  body.appendChild(title);
  body.appendChild(meta);
  body.appendChild(pills);

  const actions = document.createElement('div');
  actions.className = 'actions';

  const play = document.createElement('button');
  play.type = 'button';
  play.className = 'small primary';
  play.textContent = '再生';
  play.disabled = !rec.playable;
  if (!rec.playable && rec.tsOnly && rec.tsAvailable) {
    play.title = 'TSのみの録画です。「TSを保存」からVLC等の外部プレーヤーで再生できます';
  }
  play.addEventListener('click', () => openPlayer(rec));
  actions.appendChild(play);

  const download = document.createElement('button');
  download.type = 'button';
  download.className = 'small';
  download.textContent = 'ダウンロード';
  download.disabled = !rec.downloadable;
  download.addEventListener('click', () => downloadRecording(rec));
  actions.appendChild(download);

  if (rec.tsOnly && rec.tsAvailable) {
    const ts = document.createElement('button');
    ts.type = 'button';
    ts.className = 'small';
    ts.textContent = 'TSを保存';
    ts.title = 'VLC等の外部プレーヤーで再生するためのTSファイルを保存します';
    ts.addEventListener('click', () => downloadTs(rec));
    actions.appendChild(ts);
  }

  if (rec.canRetry && !pcActive) {
    const retry = document.createElement('button');
    retry.type = 'button';
    retry.className = 'small';
    retry.textContent = '変換を再試行';
    retry.addEventListener('click', () => retryRecording(rec));
    actions.appendChild(retry);
  }

  if (rec.moveState === 'ticket_issued' || rec.moveState === 'downloading') {
    const confirm = document.createElement('button');
    confirm.type = 'button';
    confirm.className = 'small';
    confirm.textContent = '保存済みにする';
    confirm.addEventListener('click', () => confirmMove(rec));
    actions.appendChild(confirm);
    const cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'small ghost';
    cancel.textContent = 'ダウンロード取消';
    cancel.addEventListener('click', () => cancelDownload(rec));
    actions.appendChild(cancel);
  }
  if (rec.moveState === 'moved') {
    const cancel = document.createElement('button');
    cancel.type = 'button';
    cancel.className = 'small ghost';
    cancel.textContent = 'ムーブ取消';
    cancel.addEventListener('click', () => cancelMove(rec));
    actions.appendChild(cancel);
  }

  const del = document.createElement('button');
  del.type = 'button';
  del.className = 'small danger';
  del.textContent = '削除';
  del.disabled = rec.status === 'recording' || rec.status === 'transcoding' || pcActive;
  del.addEventListener('click', () => deleteRecording(rec));
  actions.appendChild(del);

  body.appendChild(actions);
  li.appendChild(img);
  li.appendChild(body);
  return li;
}

function downloadTs(rec) {
  const link = document.createElement('a');
  link.href = `/api/v1/recordings/${encodeURIComponent(rec.id)}/ts`;
  link.download = '';
  link.style.display = 'none';
  document.body.appendChild(link);
  link.click();
  link.remove();
  toast('TSファイルを保存しています。VLC等の外部プレーヤーで再生してください');
}

async function retryRecording(rec) {
  try {
    await api('POST', `/api/v1/recordings/${encodeURIComponent(rec.id)}/retry`, {});
    toast('変換を再開しました');
    refreshRecordings().catch(() => {});
  } catch (e) {
    toast(e.message);
  }
}

function pill(text, cls) {
  const span = document.createElement('span');
  span.className = 'pill ' + (cls || '');
  span.textContent = text;
  return span;
}

function externalEncoderLabel(value) {
  const v = String(value || '').toLowerCase();
  if (!v) return '';
  if (v.includes('qsv-full')) return 'Intel QSV フルGPU';
  if (v.includes('qsv')) return 'Intel QSV エンコード（CPUデコード）';
  if (v.includes('nvenc')) return 'NVIDIA NVENC (GPU)';
  if (v.includes('amf')) return 'AMD AMF (GPU)';
  if (v.includes('libx264')) return 'libx264 (CPU)';
  return value;
}

function externalPhaseLabel(phase) {
  return ({
    preparing: '準備中', login: 'ログイン', ts_pull: 'TS取得', ffmpeg: 'エンコード',
    push: 'TT01へコピー', finalize: '完了処理', done: '完了', failed: '失敗',
  })[phase] || (phase || '準備中');
}

function statusLabel(status) {
  return ({
    scheduled: '予約済み', recording: '録画中', pending: '変換待ち', transcoding: '変換中',
    completed: '完了', partial: '一部', corrupt: '破損', failed: '失敗', deleted: '削除済み',
    canceled: '取消', missed: '未実行',
  })[status] || status || '-';
}

function statusClass(status) {
  if (status === 'recording') return 'rec';
  if (status === 'transcoding' || status === 'pending') return 'busy';
  if (status === 'completed') return 'ok';
  if (status === 'failed' || status === 'corrupt') return 'rec';
  return '';
}

async function deleteRecording(rec) {
  if (!await confirmDialog('録画の削除', `「${rec.title || rec.id}」をサーバーから削除します。`, '削除する', true)) return;
  try {
    await api('DELETE', `/api/v1/recordings/${encodeURIComponent(rec.id)}`);
    toast('削除しました');
    refreshRecordings().catch(() => {});
    refreshStatus().catch(() => {});
    refreshReservations().catch(() => {});
  } catch (e) {
    toast(e.message);
  }
}

let downloadXhr = null;
let downloadShareFile = null;

function downloadFileName(rec) {
  const title = (rec.title || rec.id || 'zd1').replace(/[\\/:*?"<>|]/g, '_');
  return title + '.mp4';
}

function openDownloadDialog(rec) {
  const dialog = $('downloadDialog');
  const url = `/api/v1/recordings/${encodeURIComponent(rec.id)}/download`;
  $('downloadNote').textContent = `${rec.title || rec.id}\n`
    + '「読み込む」→「共有して保存」の順に押し、共有シートで「ファイルに保存」を選んでください。'
    + '保存が完了すると自動で保存確認（ムーブ確定）になります。'
    + '大きなファイルは時間がかかります。「閉じる」で中止できます。';
  $('downloadBar').style.width = '0%';
  $('downloadText').textContent = '待機中';
  $('downloadPct').textContent = '0%';
  $('downloadSafari').href = url;
  downloadShareFile = null;
  $('downloadStart').disabled = false;
  $('downloadStart').textContent = '読み込む';
  $('downloadStart').onclick = () => startIOSDownload(rec, url);
  state.downloadRec = rec;
  if (!dialog.open) dialog.showModal();
}

function closeDownloadDialog() {
  if (downloadXhr) {
    try { downloadXhr.abort(); } catch (e) { /* ignore */ }
    downloadXhr = null;
  }
  downloadShareFile = null;
  const dialog = $('downloadDialog');
  if (dialog.open) dialog.close();
}

async function startIOSDownload(rec, url) {
  if (downloadXhr) return;
  if (!navigator.canShare) {
    $('downloadText').textContent = 'このiOSでは共有保存に対応していません。Safariで開いてください。';
    return;
  }
  $('downloadStart').disabled = true;
  $('downloadText').textContent = '読み込み中…';
  const xhr = new XMLHttpRequest();
  downloadXhr = xhr;
  xhr.open('GET', url, true);
  xhr.responseType = 'blob';
  xhr.onprogress = (event) => {
    if (!event.lengthComputable) return;
    const pct = Math.min(99, Math.floor(event.loaded * 100 / event.total));
    $('downloadBar').style.width = pct + '%';
    $('downloadPct').textContent = pct + '%';
    $('downloadText').textContent = `読み込み中 ${fmtBytes(event.loaded)} / ${fmtBytes(event.total)}`;
  };
  xhr.onerror = () => {
    downloadXhr = null;
    $('downloadStart').disabled = false;
    $('downloadStart').textContent = '再試行';
    $('downloadText').textContent = 'ダウンロードに失敗しました。Safariで開いてください。';
  };
  xhr.onabort = () => {
    downloadXhr = null;
    $('downloadStart').disabled = false;
    $('downloadText').textContent = '中止しました';
  };
  xhr.onload = () => {
    downloadXhr = null;
    $('downloadStart').disabled = false;
    if (xhr.status !== 200 && xhr.status !== 206) {
      $('downloadStart').textContent = '再試行';
      $('downloadText').textContent = `ダウンロード失敗 (HTTP ${xhr.status})`;
      return;
    }
    const blob = xhr.response;
    const file = new File([blob], downloadFileName(rec), { type: blob.type || 'video/mp4' });
    if (!navigator.canShare || !navigator.canShare({ files: [file] })) {
      $('downloadStart').textContent = '再試行';
      $('downloadText').textContent = '共有保存に対応していません。Safariで開いてください。';
      return;
    }
    downloadShareFile = file;
    $('downloadBar').style.width = '100%';
    $('downloadPct').textContent = '100%';
    $('downloadText').textContent = '読み込み完了。ボタンを押して共有シートを開いてください。';
    $('downloadStart').textContent = '共有して保存';
    $('downloadStart').onclick = () => shareLoadedFile(rec);
  };
  xhr.send();
}

async function shareLoadedFile(rec) {
  if (!downloadShareFile) return;
  $('downloadStart').disabled = true;
  try {
    // Call share directly from the tap. Web Share needs transient user
    // activation, which a long XHR download would have consumed.
    await navigator.share({ files: [downloadShareFile], title: rec.title || rec.id });
    $('downloadText').textContent = '共有シートを閉じました。保存先を確認してください。';
    closeDownloadDialog();
    // The share sheet completed, so the file has been handed to Files/another
    // app. Confirm the move automatically; otherwise the row stays in
    // "保存確認待ち" after every reload and needs a second confirmation tap.
    try {
      await api('POST', `/api/v1/recordings/${encodeURIComponent(rec.id)}/move/confirm`);
      rec.moveState = 'moved';
      toast('共有保存が完了しました（ムーブ確定）');
    } catch (e) {
      toast('保存先を確認してください（保存確認に失敗: ' + friendlyError(e) + '）');
    }
    refreshRecordings().catch(() => {});
    refreshStatus().catch(() => {});
  } catch (e) {
    $('downloadStart').disabled = false;
    if (e && e.name === 'AbortError') {
      $('downloadText').textContent = '共有をキャンセルしました';
    } else {
      $('downloadText').textContent = '共有保存に失敗しました: ' + (e.message || e);
    }
  }
}

async function downloadRecording(rec) {
  if (state.busy) return;
  // The share-sheet workaround is only needed by an installed iOS PWA.
  // Safari (and Chrome iOS) can use the native download manager, which keeps
  // the back/close button and saves directly to Files.
  if (isIOSDevice() && isIOSStandalone()) {
    openDownloadDialog(rec);
    return;
  }
  if (isIOSDevice()) {
    const link = document.createElement('a');
    link.href = `/api/v1/recordings/${encodeURIComponent(rec.id)}/download`;
    link.download = '';
    link.rel = 'noopener';
    link.style.display = 'none';
    document.body.appendChild(link);
    link.click();
    link.remove();
    toast('Safariのダウンロードを確認してください');
    refreshRecordings().catch(() => {});
    // Native Safari downloads cannot notify the page when they finish.
    // Mark the move after the request has started; it can be canceled for
    // 24 hours from the recording row if the file did not actually save.
    setTimeout(() => confirmMove(rec, true).catch(() => {}), 5000);
    return;
  }
  state.busy = true;
  try {
    const ticket = await api('POST', `/api/v1/recordings/${encodeURIComponent(rec.id)}/download-ticket`);
    const link = document.createElement('a');
    link.href = ticket.url;
    link.download = '';
    link.style.display = 'none';
    document.body.appendChild(link);
    link.click();
    link.remove();
    toast('ダウンロードを開始しました。保存先で再生を確認してください。');
    refreshRecordings().catch(() => {});
    // Mark the download as handled without popping another confirmation modal.
    setTimeout(() => confirmMove(rec, true).catch(() => {}), 1200);
  } catch (e) {
    toast(e.message);
  } finally {
    state.busy = false;
  }
}

async function forceAppUpdate() {
  toast('最新版を取得しています…');
  try {
    if ('serviceWorker' in navigator) {
      const registrations = await navigator.serviceWorker.getRegistrations();
      await Promise.all(registrations.map((registration) => registration.unregister()));
    }
    if (window.caches) {
      const keys = await caches.keys();
      await Promise.all(keys.map((key) => caches.delete(key)));
    }
  } catch (e) { /* ignore */ }
  location.replace(location.pathname + '?v=' + Date.now());
}

async function cancelDownload(rec) {
  if (!await confirmDialog('ダウンロード取消',
    `「${rec.title || rec.id}」の保存待ちを取り消しますか？\n録画は削除されず、もう一度ダウンロードできます。`,
    '取り消す', false)) return;
  try {
    await api('POST', `/api/v1/recordings/${encodeURIComponent(rec.id)}/move/cancel`);
    toast('ダウンロードを取り消しました');
    refreshRecordings().catch(() => {});
    refreshStatus().catch(() => {});
  } catch (e) {
    toast(e.message);
  }
}

async function confirmMove(rec, quiet) {
  try {
    await api('POST', `/api/v1/recordings/${encodeURIComponent(rec.id)}/move/confirm`);
    rec.moveState = 'moved';
    if (!quiet) toast('保存済みにしました（MP4は24時間後にサーバーから削除）');
    refreshRecordings().catch(() => {});
    refreshStatus().catch(() => {});
  } catch (e) {
    if (!quiet) toast(friendlyError(e));
  }
}

async function cancelMove(rec) {
  if (!await confirmDialog('ムーブ取消', `「${rec.title || rec.id}」のムーブを取り消しますか？\n猶予内なら再ダウンロードできます。`, '取り消す', false)) return;
  try {
    await api('POST', `/api/v1/recordings/${encodeURIComponent(rec.id)}/move/cancel`);
    toast('ムーブを取り消しました');
    refreshRecordings().catch(() => {});
  } catch (e) {
    toast(e.message);
  }
}

/* ---------- player / chapters ---------- */

function setPlayerTheater(on) {
  const card = $('playerCard');
  card.classList.toggle('theater', on);
  document.body.classList.toggle('theater-open', on);
  $('playerTheater').textContent = on ? '元に戻す' : '全画面';
}

$('playerTheater').addEventListener('click', () => {
  setPlayerTheater(!$('playerCard').classList.contains('theater'));
});

document.addEventListener('keydown', (event) => {
  if (event.key === 'Escape' && $('playerCard').classList.contains('theater')) {
    setPlayerTheater(false);
  }
});

async function openPlayer(rec) {
  state.currentRecording = rec;
  $('playerTitle').textContent = rec.title || rec.id;
  $('playerCard').hidden = false;
  if (window.matchMedia('(orientation: landscape)').matches) setPlayerTheater(true);
  const player = $('player');
  player.onerror = () => {
    if (!state.currentRecording) return;
    const code = player.error ? player.error.code : 0;
    const reason = code === 2 ? '通信エラー。Wi-Fi/Tailscaleを確認してください。'
      : code === 3 ? '動画のデコードに失敗しました。'
        : code === 4 ? 'この形式は再生できません。ダウンロードしてVLC等で再生してください。'
          : '動画を再生できません。一覧を更新して再試行してください。';
    toast(reason);
  };
  player.src = '/api/v1/recordings/' + encodeURIComponent(rec.id) + '/stream';
  player.load();
  try { await player.play(); } catch (e) { /* user can press play */ }
  $('playerCard').scrollIntoView({ behavior: 'smooth', block: 'start' });
  try {
    await loadChapters(rec.id);
  } catch (e) {
    toast(e.message);
  }
}

$('closePlayer').addEventListener('click', () => {
  const player = $('player');
  state.currentRecording = null;
  player.onerror = null;
  player.pause();
  player.removeAttribute('src');
  player.load();
  setPlayerTheater(false);
  $('playerCard').hidden = true;
  state.chapters = [];
});

async function loadChapters(recordingId) {
  const data = await api('GET', `/api/v1/recordings/${encodeURIComponent(recordingId)}/chapters`);
  state.chapters = data.chapters || [];
  const list = $('chapterList');
  list.textContent = '';
  if (state.chapters.length === 0) {
    const li = document.createElement('li');
    li.className = 'muted';
    li.textContent = 'チャプターはありません。';
    list.appendChild(li);
    return;
  }
  for (const chapter of state.chapters) {
    const li = document.createElement('li');
    const jump = document.createElement('button');
    jump.type = 'button';
    jump.className = 'small ghost';
    jump.textContent = fmtTimestamp(chapter.startMs);
    jump.addEventListener('click', () => {
      $('player').currentTime = Math.max(0, chapter.startMs / 1000);
      $('player').play().catch(() => {});
    });
    const title = document.createElement('span');
    title.textContent = chapter.title || '';
    const del = document.createElement('button');
    del.type = 'button';
    del.className = 'small danger';
    del.textContent = '削除';
    del.addEventListener('click', async () => {
      try {
        await api('DELETE', `/api/v1/recordings/${encodeURIComponent(recordingId)}/chapters/${chapter.id}`);
        await loadChapters(recordingId);
      } catch (e) { toast(e.message); }
    });
    li.appendChild(jump);
    li.appendChild(title);
    li.appendChild(del);
    list.appendChild(li);
  }
}

$('addChapter').addEventListener('click', async () => {
  if (!state.currentRecording) return;
  const player = $('player');
  const startMs = Math.max(0, Math.round((player.currentTime || 0) * 1000));
  const title = window.prompt('チャプター名', `チャプター ${state.chapters.length + 1}`);
  if (title === null) return;
  try {
    await api('POST', `/api/v1/recordings/${encodeURIComponent(state.currentRecording.id)}/chapters`, {
      startMs,
      endMs: startMs + 1,
      title: title || `チャプター ${state.chapters.length + 1}`,
      type: 'manual',
    });
    await loadChapters(state.currentRecording.id);
    toast('チャプターを追加しました');
  } catch (e) {
    toast(e.message);
  }
});

/* ---------- EPG ---------- */

const EPG_PX_PER_HOUR = 150;
const EPG_LABEL_WIDTH = 136;
const EPG_IOS_LABEL_WIDTH = 68;
const EPG_HIDE_BEFORE_MS = 2 * 3600 * 1000;
const IS_IOS = isIOSDevice() || /[?&]compact=1/.test(location.search);

function epgLabelWidth() {
  return IS_IOS ? EPG_IOS_LABEL_WIDTH : EPG_LABEL_WIDTH;
}

function broadcasterBadge(group) {
  const first = group.services[0] || {};
  const name = first.name || group.key;
  if (name.includes('ＮＨＫ') || name.includes('NHK')) return 'NHK';
  if (name.includes('ＣＢＣ') || name.includes('CBC')) return 'CBC';
  if (name.includes('東海')) return '東海';
  if (name.includes('中京')) return '中京';
  if (name.includes('メ～') || name.includes('メ〜')) return 'メ～';
  if (name.includes('ぎふ')) return 'ぎふ';
  return group.key.replace(/^CH/, '');
}

function groupDisplayName(group) {
  const name = (group.services[0] && group.services[0].name) || '';
  if (name.includes('ＮＨＫＥテレ') || name.includes('NHK E')) return 'NHK Eテレ';
  if (name.includes('ＮＨＫ総合') || name.includes('NHK総合')) return 'NHK総合';
  if (name.includes('ＣＢＣ') || name.includes('CBC')) return 'CBC';
  if (name.includes('東海')) return '東海テレビ';
  if (name.includes('中京')) return '中京テレビ';
  if (name.includes('メ～') || name.includes('メ〜')) return 'メ～テレ';
  if (name.includes('ぎふ')) return 'ぎふチャン';
  return group.key;
}

function badgeColor(text) {
  let hash = 0;
  for (let i = 0; i < text.length; i++) hash = (hash * 31 + text.charCodeAt(i)) & 0xffffffff;
  return `hsl(${Math.abs(hash) % 360} 42% 38%)`;
}

function remoteNumber(group) {
  const name = (group.services[0] && group.services[0].name) || '';
  if (name.includes('東海')) return '1';
  if (name.includes('ＮＨＫＥテレ') || name.includes('NHK E')) return '2';
  if (name.includes('ＮＨＫ総合') || name.includes('NHK総合')) return '3';
  if (name.includes('中京')) return '4';
  if (name.includes('ＣＢＣ') || name.includes('CBC')) return '5';
  if (name.includes('メ～') || name.includes('メ〜')) return '6';
  if (name.includes('ぎふ')) return '8';
  return (group.key.match(/\d+/) || [group.key])[0];
}

function todayKey(date) {
  const d = date || new Date();
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`;
}

function dayStartOf(key) {
  const parts = (key || todayKey()).split('-').map(Number);
  return new Date(parts[0], parts[1] - 1, parts[2], 0, 0, 0, 0).getTime();
}

function isOneSeg(service) {
  return !!service && (service.partial === true || Number(service.type) === 192);
}

function epgGroups() {
  const map = new Map();
  for (const service of state.services) {
    const key = (service.channelName || 'その他').trim() || 'その他';
    if (!map.has(key)) map.set(key, []);
    map.get(key).push(service);
  }
  const groups = [];
  for (const [key, services] of map) {
    services.sort((a, b) => (a.serviceId || 0) - (b.serviceId || 0));
    groups.push({ key, services });
  }
  groups.sort((a, b) => {
    const na = parseInt((a.key.match(/\d+/) || ['0'])[0], 10);
    const nb = parseInt((b.key.match(/\d+/) || ['0'])[0], 10);
    return na - nb || a.key.localeCompare(b.key, 'ja');
  });
  return groups;
}

function loadEpgExpanded() {
  try {
    const raw = localStorage.getItem('zd1-epg-expanded');
    state.epgExpanded = raw ? JSON.parse(raw) : {};
  } catch (_) {
    state.epgExpanded = {};
  }
  if (!state.epgExpanded || typeof state.epgExpanded !== 'object') state.epgExpanded = {};
}

function saveEpgExpanded() {
  try {
    localStorage.setItem('zd1-epg-expanded', JSON.stringify(state.epgExpanded));
  } catch (_) {
    /* ignore */
  }
}

function loadServices() {
  return readView('/api/v1/services', renderServices);
}

function renderServices(data) {
  const all = data.services || [];
  state.allServices = all;
  // One-Seg (partial reception, type 192) is not useful for the guide.
  state.services = all.filter((service) => !isOneSeg(service));
  const select = $('epgService');
  const previous = select.value || state.epgService;
  select.textContent = '';
  const allOption = document.createElement('option');
  allOption.value = '';
  allOption.textContent = 'すべて';
  select.appendChild(allOption);
  for (const group of epgGroups()) {
    const option = document.createElement('option');
    option.value = group.key;
    option.textContent = group.services.length > 1
      ? `${groupDisplayName(group)}（${group.services.length}ch）`
      : groupDisplayName(group);
    select.appendChild(option);
  }
  if (previous && Array.from(select.options).some((option) => option.value === previous)) {
    select.value = previous;
  }
  state.epgService = select.value;
  // Services and reservations load concurrently.
  if (state.reservations.length) renderReservations();
}

function byService(rows) {
  const result = new Map();
  for (const row of rows) {
    if (!result.has(row.serviceId)) result.set(row.serviceId, []);
    result.get(row.serviceId).push(row);
  }
  return result;
}

function refreshEpg() {
  const day = $('epgDate').value || todayKey();
  const dayStart = dayStartOf(day);
  // The API includes programmes which started earlier and overlap this window.
  const cutoff = Math.floor((Date.now() - EPG_HIDE_BEFORE_MS) / 60000) * 60000;
  const from = day === todayKey() ? Math.max(dayStart, cutoff) : dayStart;
  const to = dayStart + 24 * 3600 * 1000;
  return readView(`/api/v1/epg?from=${from}&to=${to}`, (data) => {
    state.epgDay = day;
    state.epgPrograms = byService(data.programs || []);
    for (const programs of state.epgPrograms.values()) {
      programs.sort((a, b) => a.startAt - b.startAt);
    }
    if (data.epg) {
      state.epgScanAt = data.epg.lastScanAt || 0;
      state.epgStatus = data.epg;
      renderEpgStatus(data.epg);
      if (data.epg.scanning) startEpgPolling();
    }
    renderEpg();
  });
}

function renderEpgStatus(status) {
  if (!status) return;
  const el = $('epgStatus');
  if (status.scanning) {
    const total = status.total || 0;
    const done = status.done || 0;
    el.textContent = `EPG取得中: ${status.channel || '準備中'}`
      + (total > 0 ? ` (${done}/${total}ch)` : '')
      + `。1chあたり約${status.captureSeconds || 25}秒、録画中は中断します。`;
  } else if (status.lastScanAt) {
    let text = `EPG最終取得: ${fmtDateTime(status.lastScanAt)} ／ 保存 ${status.programs || 0}件`;
    if (status.lastError) text += ` ／ 一部失敗: ${status.lastError}`;
    el.textContent = text;
  } else if (status.lastError) {
    el.textContent = `EPG: ${status.lastError}`;
  } else {
    el.textContent = 'EPG未取得です。「EPG更新」を押してください。';
  }
}

function startEpgPolling() {
  if (state.epgTimer || !state.timers.length) return;
  state.epgTimer = setInterval(() => {
    if (!document.hidden) pollEpgScan().catch(() => {});
  }, 3000);
}

function pollEpgScan() {
  return readView('/api/v1/epg/status', async (status) => {
    state.epgStatus = status;
    renderEpgStatus(status);
    if (!status.scanning) {
      stopEpgPolling();
      await Promise.all([refreshEpg(), refreshReservations()]);
      toast('番組表を更新しました');
    }
  });
}

function stopEpgPolling() {
  if (state.epgTimer) {
    clearInterval(state.epgTimer);
    state.epgTimer = null;
  }
}

function renderEpg() {
  const grid = $('epgGrid');
  const scroll = $('epgScroll');
  state.epgBlocks.clear();
  state.epgTracks = [];
  state.epgHours = null;
  grid.textContent = '';
  if (!state.epgDay) return;
  const day = state.epgDay;
  const labelWidth = epgLabelWidth();
  const groups = epgGroups();
  if (!groups.length) {
    scroll.hidden = true;
    $('epgEmpty').hidden = false;
    $('epgEmpty').textContent = 'サービスが未設定です。TT01でチャンネルスキャンを行ってください。';
    return;
  }

  const selected = state.epgService
    ? groups.filter((group) => group.key === state.epgService)
    : groups;
  const rowsGroups = selected.length ? selected : groups;

  const hourRow = document.createElement('div');
  hourRow.className = 'epg-hour-row';
  const corner = document.createElement('div');
  corner.className = 'epg-corner';
  corner.style.width = labelWidth + 'px';
  corner.textContent = '時刻';
  hourRow.appendChild(corner);
  const hours = document.createElement('div');
  hours.className = 'epg-hours';
  state.epgHours = hours;
  hourRow.appendChild(hours);
  grid.appendChild(hourRow);

  for (const group of rowsGroups) {
    const expanded = !!state.epgExpanded[group.key];
    const services = expanded ? group.services : [group.services[0]];
    services.forEach((service, index) => {
      const row = document.createElement('div');
      row.className = 'epg-row' + (index > 0 ? ' sub' : '');

      const label = document.createElement('div');
      label.className = 'epg-label' + (index > 0 ? ' sub' : '');
      label.style.width = labelWidth + 'px';
      const isGroup = index === 0 && group.services.length > 1;
      const toggleGroup = () => {
        if (expanded) delete state.epgExpanded[group.key];
        else state.epgExpanded[group.key] = true;
        saveEpgExpanded();
        renderEpg();
      };

      if (IS_IOS) {
        // iPhone: only the remote number and a compact broadcaster badge.
        const line = document.createElement('div');
        line.className = 'epg-ios';
        const num = document.createElement('span');
        num.className = 'epg-ios-num';
        num.textContent = remoteNumber(group);
        line.appendChild(num);
        const badgeText = broadcasterBadge(group);
        if (service.logoUrl) {
          const logo = document.createElement('img');
          logo.className = 'epg-ios-icon epg-ios-logo';
          logo.alt = '';
          logo.loading = 'lazy';
          logo.src = service.logoUrl;
          logo.addEventListener('error', () => {
            const fallback = document.createElement('span');
            fallback.className = 'epg-ios-icon';
            fallback.textContent = badgeText;
            fallback.style.background = badgeColor(badgeText);
            logo.replaceWith(fallback);
          });
          line.appendChild(logo);
        } else {
          const badge = document.createElement('span');
          badge.className = 'epg-ios-icon';
          badge.textContent = badgeText;
          badge.style.background = badgeColor(badgeText);
          line.appendChild(badge);
        }
        label.appendChild(line);
        const count = document.createElement('div');
        count.className = 'epg-ios-count';
        count.textContent = isGroup ? (expanded ? '▾' : '▸') : '';
        label.appendChild(count);
        if (isGroup) {
          label.style.cursor = 'pointer';
          label.addEventListener('click', toggleGroup);
        }
      } else {
        const head = document.createElement('div');
        head.className = 'epg-group-line';
        if (isGroup) {
          const toggle = document.createElement('button');
          toggle.type = 'button';
          toggle.className = 'epg-group-toggle';
          toggle.textContent = expanded ? '▾' : '▸';
          toggle.setAttribute('aria-expanded', expanded ? 'true' : 'false');
          toggle.setAttribute('aria-label', `${group.key} を${expanded ? '折りたたむ' : '展開する'}`);
          toggle.addEventListener('click', (event) => {
            event.stopPropagation();
            toggleGroup();
          });
          head.appendChild(toggle);
        }
        const logoUrl = service.logoUrl || '';
        if (logoUrl) {
          const logo = document.createElement('img');
          logo.className = 'epg-logo';
          logo.alt = '';
          logo.loading = 'lazy';
          logo.src = logoUrl;
          logo.addEventListener('error', () => logo.remove());
          head.appendChild(logo);
        }
        const name = document.createElement('span');
        name.className = 'epg-name';
        name.textContent = index === 0 ? groupDisplayName(group) : (service.name || service.id);
        head.appendChild(name);
        label.appendChild(head);

        const channel = document.createElement('div');
        channel.className = 'epg-channel';
        channel.textContent = group.key + (isGroup ? ` · ${group.services.length}ch` : '');
        label.appendChild(channel);
      }

      const track = document.createElement('div');
      track.className = 'epg-track';
      for (const program of state.epgPrograms.get(service.id) || []) {
        const block = document.createElement('button');
        block.type = 'button';
        block.className = 'epg-program';
        if (reservationForProgram(program)) block.classList.add('reserved');
        if (program.freeCa) block.classList.add('pay');
        state.epgBlocks.set(program, block);
        const time = document.createElement('span');
        time.className = 'epg-time';
        time.textContent = fmtClock(program.startAt);
        const title = document.createElement('span');
        title.className = 'epg-title';
        title.textContent = program.title || '(無題)';
        block.appendChild(time);
        block.appendChild(title);
        block.addEventListener('click', () => openProgram(program));
        track.appendChild(block);
      }

      const line = document.createElement('i');
      line.className = 'epg-now';
      track.appendChild(line);
      state.epgTracks.push({ track, line });

      row.appendChild(label);
      row.appendChild(track);
      grid.appendChild(row);
    });
  }

  const allGroupsExpanded = groups.every((group) => !!state.epgExpanded[group.key]);
  const toggleAll = $('epgToggleAll');
  if (toggleAll) {
    toggleAll.textContent = allGroupsExpanded ? '全折りたたみ' : '全展開';
    toggleAll.hidden = groups.length < 2 || !!state.epgService;
  }

  scroll.hidden = false;
  const nowLeft = positionEpg();

  const key = day + '|' + (state.epgService || '');
  if (state.epgScrollKey !== key) {
    state.epgScrollKey = key;
    // On narrow screens two hours of history can hide the current programme.
    // Only adjust on a day/channel change, never during a background refresh.
    const visibleWidth = scroll.clientWidth - labelWidth;
    scroll.scrollLeft = nowLeft + 60 > visibleWidth
      ? Math.max(0, nowLeft - visibleWidth / 2) : 0;
  }
}

// Move today's two-hour cutoff without replacing buttons, images or listeners.
function positionEpg() {
  const hours = state.epgHours;
  if (!hours) return 0;
  const dayStart = dayStartOf(state.epgDay);
  const now = Date.now();
  const isToday = state.epgDay === todayKey();
  const start = isToday ? Math.max(dayStart, now - EPG_HIDE_BEFORE_MS) : dayStart;
  const x = (time) => (time - start) / 3600000 * EPG_PX_PER_HOUR;
  const width = x(dayStart + 24 * 3600000);
  const nowLeft = isToday ? x(now) : 0;
  $('epgGrid').style.width = (epgLabelWidth() + width) + 'px';
  hours.style.width = width + 'px';
  hours.textContent = '';
  const addLabel = (text, at) => {
    const label = document.createElement('span');
    label.textContent = text;
    label.style.left = x(at) + 'px';
    hours.appendChild(label);
  };
  const firstHour = Math.ceil((start - dayStart) / 3600000);
  for (let hour = firstHour; hour < 24; hour++) {
    addLabel(`${hour}:00`, dayStart + hour * 3600000);
  }
  if (isToday && dayStart + firstHour * 3600000 - start > 120000) {
    addLabel(fmtClock(start), start);
  }
  for (const { track, line } of state.epgTracks) {
    track.style.width = width + 'px';
    line.hidden = !isToday || nowLeft < 0 || nowLeft > width;
    if (!line.hidden) line.style.left = nowLeft + 'px';
  }
  for (const [program, block] of state.epgBlocks) {
    const left = Math.max(0, x(program.startAt));
    const right = Math.min(width, x(program.endAt));
    if (right <= left) {
      block.remove();
      state.epgBlocks.delete(program);
      continue;
    }
    block.style.left = left + 'px';
    block.style.width = Math.max(16, right - left - 2) + 'px';
  }
  $('epgEmpty').hidden = state.epgBlocks.size > 0;
  if (!state.epgBlocks.size) {
    $('epgEmpty').textContent = 'この日の番組表はありません。「EPG更新」で取得してください。';
  }
  return nowLeft;
}

function reservationForProgram(program) {
  const reservations = state.reservationsByService.get(program.serviceId);
  return reservations && reservations.find((r) => Math.abs(r.startAt - program.startAt) < 60000);
}

function openProgram(program) {
  state.program = program;
  $('programTitle').textContent = program.title || '(無題)';
  $('programWhen').textContent = `${fmtDate(program.startAt)} 〜 ${fmtClock(program.endAt)}`
    + `（${Math.round(program.durationSec / 60)}分）`;
  $('programGenre').textContent = program.genre || '';
  $('programGenre').hidden = !program.genre;
  $('programDescription').textContent = program.description || '説明はありません。';
  const now = Date.now();
  const airing = program.startAt <= now && program.endAt > now;
  const ended = program.endAt <= now;
  const note = $('programNote');
  if (ended) {
    note.hidden = false;
    note.textContent = '放送が終了しているため予約できません。';
  } else if (airing) {
    note.hidden = false;
    const remainMin = Math.max(1, Math.round((program.endAt - now) / 60000));
    note.textContent = `放送中です。現在から番組終了まで（約${remainMin}分）を録画します。`;
  } else {
    note.hidden = program.durationSec <= 900;
    note.textContent = '15分を超える番組は15分ごとのパートに自動分割されます（最大180分）。';
  }

  const reserved = reservationForProgram(program);
  const button = $('programReserve');
  if (reserved && reserved.status === 'recording') {
    button.textContent = '録画中';
    button.className = 'primary';
    button.disabled = true;
    button.onclick = null;
  } else if (reserved) {
    button.disabled = false;
    button.textContent = '予約を取り消す';
    button.className = 'danger';
    button.onclick = () => cancelProgram(program);
  } else {
    button.disabled = ended;
    button.textContent = ended ? '放送終了' : '予約する';
    button.className = 'primary';
    button.onclick = ended ? null : () => reserveProgram(program);
  }
  $('programDialog').showModal();
}

async function reserveProgram(program) {
  const button = $('programReserve');
  button.disabled = true;
  try {
    const now = Date.now();
    const startAt = Math.max(program.startAt, now + 1000);
    const durationSec = Math.max(60, Math.min(
      Math.floor((program.endAt - startAt) / 1000), 180 * 60));
    await api('POST', '/api/v1/reservations', {
      serviceId: program.serviceId,
      startAt,
      durationSec,
      title: program.title,
    });
    toast(program.startAt < now ? '放送中のため、現在から予約しました' : '予約しました');
    $('programDialog').close();
    await refreshReservations();
  } catch (e) {
    toast(e.message);
  } finally {
    button.disabled = false;
  }
}

async function cancelProgram(program) {
  const parts = (state.reservations || []).filter((r) =>
    r.serviceId === program.serviceId
    && r.startAt >= program.startAt
    && r.startAt < program.endAt
    && r.status !== 'canceled' && r.status !== 'failed' && r.status !== 'missed');
  if (!parts.length) return;
  const suffix = parts.length > 1 ? `（${parts.length}パート）` : '';
  if (!await confirmDialog('予約の取消',
    `「${program.title || '(無題)'}」の予約${suffix}を取り消しますか？`, '取り消す', true)) return;
  try {
    for (const r of parts) {
      await api('DELETE', `/api/v1/reservations/${encodeURIComponent(r.id)}`);
    }
    toast('予約を取り消しました');
    $('programDialog').close();
    await refreshReservations();
  } catch (e) {
    toast(e.message);
  }
}

async function cancelReservationGroup(group) {
  const parts = group.parts.filter((r) => r.status !== 'recording' && r.status !== 'completed');
  if (!parts.length) return;
  const suffix = parts.length > 1 ? `（${parts.length}パート）` : '';
  if (!await confirmDialog('予約の取消',
    `「${group.title || '(無題)'}」の予約${suffix}を取り消しますか？`, '取り消す', true)) return;
  try {
    for (const r of parts) {
      await api('DELETE', `/api/v1/reservations/${encodeURIComponent(r.id)}`);
    }
    toast('予約を取り消しました');
    $('programDialog').close();
    await refreshReservations();
  } catch (e) {
    toast(e.message);
  }
}

$('epgRefresh').addEventListener('click', async () => {
  const button = $('epgRefresh');
  button.disabled = true;
  try {
    const result = await api('POST', '/api/v1/epg/refresh');
    if (result.status) renderEpgStatus(result.status);
    toast(result.started ? 'EPG取得を開始しました' : 'EPGを取得できませんでした');
    if (result.started) startEpgPolling();
  } catch (e) {
    toast(e.message);
  } finally {
    button.disabled = false;
  }
});

$('epgDate').addEventListener('change', () => {
  const min = todayKey();
  if ($('epgDate').value < min) $('epgDate').value = min;
  refreshEpg().catch((e) => toast(e.message));
});

$('epgService').addEventListener('change', () => {
  state.epgService = $('epgService').value;
  if (state.epgService) {
    state.epgExpanded[state.epgService] = true;
    saveEpgExpanded();
  }
  renderEpg();
});

$('epgToggleAll').addEventListener('click', () => {
  const groups = epgGroups();
  const allExpanded = groups.length > 0
    && groups.every((group) => !!state.epgExpanded[group.key]);
  state.epgExpanded = {};
  if (!allExpanded) {
    for (const group of groups) state.epgExpanded[group.key] = true;
  }
  saveEpgExpanded();
  renderEpg();
});

$('programClose').addEventListener('click', () => $('programDialog').close());
$('forceUpdate').addEventListener('click', forceAppUpdate);
$('downloadClose').addEventListener('click', closeDownloadDialog);
$('downloadDialog').addEventListener('cancel', (event) => {
  event.preventDefault();
  closeDownloadDialog();
});

/* ---------- reservations / logs ---------- */

function reservationTitleParts(title) {
  const text = title || '';
  const match = /^(.*?)\s*\((\d+)\/(\d+)\)\s*$/.exec(text);
  if (!match) return { base: text, index: 1, total: 1 };
  return { base: match[1].trim(), index: Number(match[2]), total: Number(match[3]) };
}

function reservationState(r) {
  const recordingStatus = r.recordingStatus || '';
  const recordingError = r.recordingError || '';
  if (r.status === 'scheduled') return { label: '予約済み', cls: '', detail: '' };
  if (r.status === 'recording') return { label: '録画中', cls: 'recording', detail: '' };
  if (r.status === 'canceled') return { label: '取消済み', cls: '', detail: '' };
  if (r.status === 'missed') return { label: '未実行', cls: 'rec', detail: r.lastError || '' };
  if (r.status === 'failed') {
    if (r.recordingSizeBytes > 0) {
      const bits = [fmtBytes(r.recordingSizeBytes)];
      if (r.lastError) bits.push(r.lastError);
      return { label: '録画失敗（TSあり）', cls: 'rec', detail: bits.join(' ／ ') };
    }
    return { label: '録画失敗', cls: 'rec', detail: r.lastError || '' };
  }
  if (r.status === 'completed') {
    if (!recordingStatus) return { label: '録画完了', cls: 'ok', detail: '' };
    if (recordingStatus === 'pending') {
      return { label: '録画完了・変換待ち', cls: 'busy', detail: '' };
    }
    if (recordingStatus === 'transcoding') {
      return { label: `録画完了・変換中 ${r.recordingTranscodeProgress || 0}%`, cls: 'busy', detail: '' };
    }
    if (recordingStatus === 'failed') {
      return { label: '録画完了・変換失敗', cls: 'busy', detail: recordingError };
    }
    if (recordingStatus === 'partial') {
      return { label: '録画完了（一部）', cls: 'busy', detail: recordingError };
    }
    if (recordingStatus === 'deleted') {
      return { label: '録画削除済み', cls: '', detail: '' };
    }
    const bits = [];
    if (r.recordingSizeBytes) bits.push(`MP4 ${fmtBytes(r.recordingSizeBytes)}`);
    if (r.recordingMoveState === 'moved') bits.push('ムーブ済み');
    else if (r.recordingMoveState === 'downloading' || r.recordingMoveState === 'ticket_issued') bits.push('保存待ち');
    return { label: '録画完了・変換完了', cls: 'ok', detail: bits.join(' ／ ') };
  }
  return { label: statusLabel(r.status), cls: statusClass(r.status), detail: r.lastError || '' };
}

function groupReservations(list) {
  const groups = new Map();
  for (const r of list) {
    const parts = reservationTitleParts(r.title);
    const key = parts.total > 1
      ? ['split', r.serviceId, parts.base, r.createdAt, parts.total].join('|')
      : 'one|' + r.id;
    if (!groups.has(key)) {
      groups.set(key, {
        key,
        title: parts.base || '(無題)',
        total: parts.total,
        split: parts.total > 1,
        parts: [],
      });
    }
    groups.get(key).parts.push(r);
  }
  const result = [];
  for (const group of groups.values()) {
    group.parts.sort((a, b) => a.startAt - b.startAt);
    const first = group.parts[0];
    const last = group.parts[group.parts.length - 1];
    group.startAt = first.startAt;
    group.endAt = last.startAt + last.durationSec * 1000;
    group.durationSec = Math.round((group.endAt - group.startAt) / 1000);
    group.serviceId = first.serviceId;
    group.partsDetail = group.parts.map((r) => ({ r, state: reservationState(r) }));
    result.push(group);
  }
  result.sort((a, b) => a.startAt - b.startAt);
  return result;
}

function reservationGroupState(group) {
  if (group.parts.length === 1) return group.partsDetail[0].state;
  const counts = { scheduled: 0, recording: 0, completed: 0, failed: 0, canceled: 0, missed: 0 };
  for (const r of group.parts) {
    if (Object.prototype.hasOwnProperty.call(counts, r.status)) counts[r.status]++;
  }
  const total = group.parts.length;
  const expected = group.split ? group.total : total;
  const pending = group.parts.filter((r) => r.recordingStatus === 'pending').length;
  const transcoding = group.parts.filter((r) => r.recordingStatus === 'transcoding').length;
  const conversionFailed = group.parts.filter((r) =>
    r.status === 'completed' && (r.recordingStatus === 'failed' || r.recordingStatus === 'partial')).length;
  if (counts.recording > 0) {
    return { label: `録画中（${counts.completed}/${expected}完了）`, cls: 'recording', detail: '' };
  }
  if (counts.completed === total) {
    if (transcoding > 0) return { label: `録画完了・変換中（${transcoding}/${expected}）`, cls: 'busy', detail: '' };
    if (pending > 0) return { label: `録画完了・変換待ち（${pending}/${expected}）`, cls: 'busy', detail: '' };
    if (conversionFailed > 0) return { label: `録画完了・変換失敗（${conversionFailed}/${expected}）`, cls: 'busy', detail: '' };
    const converted = group.parts.filter((r) => r.recordingStatus === 'completed').length;
    if (converted === total) return { label: `録画完了（${total}/${expected}・変換完了）`, cls: 'ok', detail: '' };
    return { label: `録画完了（${total}/${expected}）`, cls: 'ok', detail: '' };
  }
  if (counts.failed + counts.missed > 0) {
    if (counts.completed > 0) {
      return { label: `一部完了（${counts.completed}/${expected}）`, cls: 'busy', detail: '' };
    }
    return { label: `録画失敗（${counts.failed + counts.missed}/${expected}）`, cls: 'rec', detail: '' };
  }
  if (counts.canceled === total) return { label: '取消済み', cls: '', detail: '' };
  if (counts.scheduled === total) return { label: `予約済み（${total}/${expected}）`, cls: '', detail: '' };
  return { label: `進行中（${counts.completed}/${expected}完了）`, cls: 'busy', detail: '' };
}

function reservationGroupDetail(group) {
  if (group.parts.length === 1) return group.partsDetail[0].state.detail;
  const bits = [];
  if (group.split) bits.push(`${group.total}パート`);
  const counts = { scheduled: 0, recording: 0, completed: 0, failed: 0, canceled: 0, missed: 0 };
  for (const r of group.parts) {
    if (Object.prototype.hasOwnProperty.call(counts, r.status)) counts[r.status]++;
  }
  if (counts.scheduled) bits.push(`予約済み ${counts.scheduled}`);
  if (counts.recording) bits.push(`録画中 ${counts.recording}`);
  if (counts.completed) bits.push(`録画完了 ${counts.completed}`);
  if (counts.failed + counts.missed) bits.push(`失敗 ${counts.failed + counts.missed}`);
  if (counts.canceled) bits.push(`取消 ${counts.canceled}`);
  const pending = group.parts.filter((r) => r.recordingStatus === 'pending').length;
  const transcoding = group.parts.filter((r) => r.recordingStatus === 'transcoding').length;
  const conversionFailed = group.parts.filter((r) =>
    r.status === 'completed' && (r.recordingStatus === 'failed' || r.recordingStatus === 'partial')).length;
  const converted = group.parts.filter((r) => r.recordingStatus === 'completed').length;
  if (converted) bits.push(`変換完了 ${converted}`);
  if (pending) bits.push(`変換待ち ${pending}`);
  if (transcoding) bits.push(`変換中 ${transcoding}`);
  if (conversionFailed) bits.push(`変換失敗 ${conversionFailed}`);
  const error = group.partsDetail.find((entry) => entry.state.detail)?.state.detail;
  if (error) bits.push(error);
  return bits.join(' ／ ');
}

function refreshReservations() {
  return readView('/api/v1/reservations', (data) => {
    const reservations = data.reservations || [];
    const key = JSON.stringify(reservations);
    if (state.reservationKey !== key) {
      state.reservations = reservations;
      state.reservationsByService = byService(reservations.filter((r) =>
        r.status !== 'canceled' && r.status !== 'failed' && r.status !== 'missed'));
      renderReservations();
      for (const [program, block] of state.epgBlocks) {
        block.classList.toggle('reserved', !!reservationForProgram(program));
      }
      state.reservationKey = key;
    }
    const today = todayKey();
    const date = $('epgDate');
    date.min = today;
    if (date.value && date.value < today) {
      date.value = today;
      return refreshEpg();
    }
    if (state.epgDay === today) positionEpg();
  });
}

function renderReservations() {
  const list = $('reservationList');
  list.textContent = '';
  $('reservationEmpty').hidden = state.reservations.length > 0;
  const names = new Map(state.allServices.map((service) => [service.id, service.name || service.id]));
  for (const group of groupReservations(state.reservations)) {
    const groupState = reservationGroupState(group);
    const li = document.createElement('li');
    const top = document.createElement('div');
    top.className = 'res-top';
    const title = document.createElement('span');
    title.textContent = group.title || '(無題)';
    top.appendChild(title);
    top.appendChild(pill(groupState.label, groupState.cls));
    const when = document.createElement('div');
    when.className = 'when';
    when.textContent = `${fmtDate(group.startAt)} ／ ${Math.round(group.durationSec / 60)}分`
      + (group.serviceId && names.get(group.serviceId) ? ` ／ ${names.get(group.serviceId)}` : '');
    li.appendChild(top);
    li.appendChild(when);
    const detail = reservationGroupDetail(group);
    if (detail) {
      const detailLine = document.createElement('div');
      detailLine.className = 'when';
      detailLine.textContent = detail;
      li.appendChild(detailLine);
    }
    const cancellable = group.parts.filter((r) => r.status !== 'recording' && r.status !== 'completed');
    if (cancellable.length > 0) {
      const cancel = document.createElement('button');
      cancel.type = 'button';
      cancel.className = 'small danger';
      cancel.textContent = cancellable.length > 1 ? `取消（${cancellable.length}）` : '取消';
      cancel.addEventListener('click', () => cancelReservationGroup(group));
      li.appendChild(cancel);
    }
    list.appendChild(li);
  }
}

function refreshLogs() {
  return readView('/api/v1/logs?tail=200', renderLogs);
}

function renderLogs(data) {
  const key = JSON.stringify(data.lines || []);
  if (state.logKey === key) return;
  const box = $('log');
  const atBottom = box.scrollTop + box.clientHeight >= box.scrollHeight - 20;
  box.textContent = '';
  for (const line of data.lines || []) {
    const div = document.createElement('div');
    div.className = line.level;
    div.textContent = `${fmtDateTime(line.at)} [${line.level}] ${line.message}`;
    box.appendChild(div);
  }
  if (atBottom) box.scrollTop = box.scrollHeight;
  state.logKey = key;
}

/* ---------- UI helpers ---------- */

function toast(message) {
  const el = $('toast');
  el.textContent = message;
  el.classList.add('show');
  clearTimeout(toast.timer);
  toast.timer = setTimeout(() => el.classList.remove('show'), 3000);
}

function confirmDialog(title, message, yesLabel, danger) {
  return new Promise((resolve) => {
    const dialog = $('confirmDialog');
    $('confirmTitle').textContent = title;
    $('confirmMessage').textContent = message;
    const yes = $('confirmYes');
    const no = $('confirmNo');
    yes.textContent = yesLabel || 'OK';
    yes.className = danger ? 'danger' : 'primary';
    const finish = (value) => {
      yes.onclick = no.onclick = dialog.onclose = null;
      if (dialog.open) dialog.close();
      resolve(value);
    };
    yes.onclick = () => finish(true);
    no.onclick = () => finish(false);
    dialog.onclose = () => finish(false);
    dialog.showModal();
  });
}

function fmtBytes(bytes) {
  const n = Number(bytes) || 0;
  if (n < 1024) return n + ' B';
  if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
  if (n < 1024 * 1024 * 1024) return (n / 1024 / 1024).toFixed(1) + ' MB';
  return (n / 1024 / 1024 / 1024).toFixed(2) + ' GB';
}

function fmtDuration(ms) {
  const total = Math.max(0, Math.round((Number(ms) || 0) / 1000));
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  return h > 0 ? `${h}:${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
    : `${m}:${String(s).padStart(2, '0')}`;
}

function fmtTimestamp(ms) {
  const total = Math.max(0, Math.floor((Number(ms) || 0) / 1000));
  const m = Math.floor(total / 60);
  const s = total % 60;
  return `${m}:${String(s).padStart(2, '0')}`;
}

function fmtClock(epoch) {
  if (!epoch) return '--:--';
  const d = new Date(epoch);
  const p = (n) => String(n).padStart(2, '0');
  return `${p(d.getHours())}:${p(d.getMinutes())}`;
}

function fmtDate(epoch) {
  if (!epoch) return '-';
  const d = new Date(epoch);
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} ${p(d.getHours())}:${p(d.getMinutes())}`;
}

function fmtDateTime(epoch) {
  if (!epoch) return '-';
  const d = new Date(epoch);
  const p = (n) => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())} `
    + `${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`;
}

boot();
