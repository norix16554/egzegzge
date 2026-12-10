/* Service worker : le site fonctionne hors ligne une fois visité (cache d'abord, réseau en secours). */
var V = "lanceur-v6";
var FICHIERS = ["./", "index.html", "conduite.html", "voiture.html", "outils.html", "media.html", "jeux.html", "shared.css", "shared.js", "manifest.json", "icon-192.png", "icon-512.png"];
self.addEventListener("install", function (e) {
  e.waitUntil(caches.open(V).then(function (c) { return c.addAll(FICHIERS); }).then(function () { return self.skipWaiting(); }));
});
self.addEventListener("activate", function (e) {
  e.waitUntil(caches.keys().then(function (ks) { return Promise.all(ks.filter(function (k) { return k !== V; }).map(function (k) { return caches.delete(k); })); }).then(function () { return self.clients.claim(); }));
});
self.addEventListener("fetch", function (e) {
  var r = e.request;
  if (r.method !== "GET" || new URL(r.url).origin !== location.origin) return;
  e.respondWith(
    fetch(r).then(function (rep) { var cp = rep.clone(); caches.open(V).then(function (c) { c.put(r, cp); }); return rep; })
      .catch(function () { return caches.match(r, { ignoreSearch: true }).then(function (m) { return m || caches.match("index.html"); }); })
  );
});
