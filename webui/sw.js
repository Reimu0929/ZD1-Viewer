const CACHE = 'zd1-shell-v29';
const SHELL = ['./', './index.html', './app.css', './app.js', './manifest.webmanifest', './icon.svg',
  './recording.svg', './converting.svg', './unconverted.svg'];

self.addEventListener('install', (event) => {
  event.waitUntil(caches.open(CACHE).then((cache) => cache.addAll(SHELL)));
  self.skipWaiting();
});

self.addEventListener('activate', (event) => {
  event.waitUntil((async () => {
    const keys = await caches.keys();
    const old = keys.filter((key) => key !== CACHE);
    await Promise.all(old.map((key) => caches.delete(key)));
    await self.clients.claim();
    // An installed iOS PWA can stay suspended on an old app.js for days.
    // When a new shell replaces an old cache, navigate open clients so they
    // immediately load the new app.js instead of keeping the old UI.
    if (old.length > 0) {
      const clients = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
      for (const client of clients) {
        try { await client.navigate(client.url); } catch (e) { /* ignore */ }
      }
    }
  })());
});

function isAppShell(url) {
  return url.pathname === '/' || /\.(html|js|css|webmanifest)$/.test(url.pathname);
}

self.addEventListener('fetch', (event) => {
  const request = event.request;
  if (request.method !== 'GET') return;
  const url = new URL(request.url);
  if (url.origin !== location.origin || url.pathname.startsWith('/api/') || url.pathname.endsWith('/healthz')) {
    return;
  }

  // Network-first for the shell so a Chrome/Safari cache cannot keep serving
  // an old app.js after an update. Offline still falls back to the cache.
  if (request.mode === 'navigate' || isAppShell(url)) {
    event.respondWith(
      fetch(request, { cache: 'no-store' })
        .then((response) => {
          if (response.ok) {
            const copy = response.clone();
            caches.open(CACHE).then((cache) => cache.put(request, copy)).catch(() => {});
          }
          return response;
        })
        .catch(async () => {
          const hit = await caches.match(request);
          if (hit) return hit;
          if (request.mode === 'navigate') {
            const shell = await caches.match('./index.html');
            if (shell) return shell;
          }
          return Response.error();
        })
    );
    return;
  }

  event.respondWith(caches.match(request).then((hit) => hit || fetch(request)));
});
