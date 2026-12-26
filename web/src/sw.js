const cacheName = 'iflow-SITE_REVISION'
const assets = [
  './',
  './index.html',
  './style.css',
  './app.js',
  './icon.png',
  './manifest.webmanifest',
  './coast.svg',
]
self.oninstall = (e) =>
  e.waitUntil(
    caches
      .open(cacheName)
      .then((cache) => cache.addAll(assets))
      .then(() => self.skipWaiting()),
  )
self.onactivate = (e) =>
  e.waitUntil(
    caches
      .keys()
      .then((keys) =>
        Promise.all(
          keys.filter((k) => k.startsWith('iflow-') && k !== cacheName).map((k) => caches.delete(k)),
        ),
      )
      .then(() => self.clients.claim()),
  )
self.onfetch = (e) => {
  const url = new URL(e.request.url)
  if (
    e.request.method !== 'GET' ||
    !assets.some((path) => new URL(path, self.registration.scope).pathname === url.pathname) ||
    url.origin !== location.origin
  )
    return
  e.respondWith(
    fetch(e.request).catch(() =>
      caches.open(cacheName).then((c) => c.match(e.request, { ignoreSearch: true })),
    ),
  )
}
