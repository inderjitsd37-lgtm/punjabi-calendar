const CACHE_NAME = "punjabi-calendar-v25-release-1.7.1";
const ASSETS = [
  "./",
  "./index.html",
  "./manifest.webmanifest",
  "./icons/icon.svg",
  "./icons/icon-192.png",
  "./icons/icon-512.png"
];

self.addEventListener("install", (event) => {
  event.waitUntil(
    caches.open(CACHE_NAME).then((cache) =>
      // "reload" skips the browser's HTTP cache so a fresh deploy is cached, not a 10-minute-old copy.
      cache.addAll(ASSETS.map((url) => new Request(url, { cache: "reload" })))
    )
  );
  self.skipWaiting();
});

self.addEventListener("activate", (event) => {
  event.waitUntil(
    caches.keys()
      // Only this app's own old caches: other apps on the same github.io site keep their offline data
      .then((keys) => Promise.all(keys.filter((k) => k.startsWith("punjabi-calendar-") && k !== CACHE_NAME).map((k) => caches.delete(k))))
      .then(() => self.clients.claim())
  );
});

self.addEventListener("fetch", (event) => {
  const req = event.request;
  if (req.method !== "GET") return;
  const url = new URL(req.url);

  // Only our own files are cached. Cross-origin calls (e.g. the GitHub releases API used as an
  // update-check fallback) used to be cached too and then served stale forever.
  if (url.origin !== self.location.origin) return;

  // The update checker requests version.json?t=<timestamp>. Caching it stored a new copy on every
  // app launch (the cache grew forever) — always go to the network for it instead.
  if (url.pathname.endsWith("/version.json")) return;

  // Calendar feeds (.ics) are downloads for other apps: always fresh from the network, never cached.
  if (url.pathname.endsWith(".ics")) return;

  // Page navigations are served from the single cached index.html (works offline even with ?query).
  // Only the app page itself: other files opened directly must not be answered with the app page.
  const isPage = req.mode === "navigate" && (url.pathname.endsWith("/") || url.pathname.endsWith(".html"));
  const cacheKey = isPage ? new URL("./index.html", self.registration.scope).href : req.url;

  // Stale-while-revalidate: answer from cache instantly, refresh the cache in the background.
  // "no-cache" makes the background refresh check with the server instead of the HTTP cache,
  // so "Update now" / the next launch really gets the newly deployed files.
  const network = fetch(isPage ? cacheKey : req.url, { cache: "no-cache", credentials: "same-origin" })
    .then((res) => {
      if (res && res.ok && res.type === "basic") {
        const copy = res.clone();
        event.waitUntil(caches.open(CACHE_NAME).then((cache) => cache.put(cacheKey, copy)));
      }
      return res;
    });
  event.waitUntil(network.then(() => {}, () => {}));

  event.respondWith(
    caches.match(cacheKey).then((cached) => cached || network)
  );
});
