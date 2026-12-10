/* Base commune du Lanceur Voiture — langage « Cap ».
   - applique l'ambiance (couleur du rétroéclairage) et le thème clair/sombre sur toutes les pages
   - injecte le dock de navigation (rail à gauche en paysage, barre en bas en portrait)
   - expose window.Lanceur : sauve / lis (localStorage sûr), toast, tap (retour tactile) */
(function () {
  "use strict";
  var PAGES = [
    { f: "index.html",    nom: "Accueil",  sym: "i-home", ico: '<path d="M3 11l9-8 9 8v9a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z"/>' },
    { f: "conduite.html", nom: "Conduite", sym: "i-wheel", ico: '<circle cx="12" cy="12" r="9"/><path d="M12 12l4-4M5.5 15.5h13"/>' },
    { f: "voiture.html",  nom: "Voiture",  sym: "i-car", ico: '<path d="M4 15l1.6-5a2 2 0 0 1 1.9-1.4h9a2 2 0 0 1 1.9 1.4L20 15v4h-3v-2H7v2H4zM7.5 12.5h.01M16.5 12.5h.01"/>' },
    { f: "outils.html",   nom: "Outils",   sym: "i-tools", ico: '<path d="M14.7 6.3a4 4 0 0 0-5.4 5.4L3 18l3 3 6.3-6.3a4 4 0 0 0 5.4-5.4l-2.6 2.6-2.4-.6-.6-2.4z"/>' },
    { f: "media.html",    nom: "Média",    sym: "i-media", ico: '<path d="M9 18V6l11-2v12M9 18a3 3 0 1 1-3-3 3 3 0 0 1 3 3zm11-2a3 3 0 1 1-3-3 3 3 0 0 1 3 3z"/>' },
    { f: "jeux.html",     nom: "Jeux",     sym: "i-games", ico: '<rect x="3" y="8" width="18" height="10" rx="5"/><path d="M8 11v4M6 13h4M16 12h.01M18 14h.01"/>' }
  ];

  /* stockage sûr : retombe en mémoire si localStorage est bloqué */
  var mem = {};
  function lis(cle, defaut) {
    try {
      var v = localStorage.getItem(cle);
      if (v !== null) return JSON.parse(v);
    } catch (e) {}
    return Object.prototype.hasOwnProperty.call(mem, cle) ? mem[cle] : defaut;
  }
  function sauve(cle, valeur) {
    mem[cle] = valeur;
    try { localStorage.setItem(cle, JSON.stringify(valeur)); } catch (e) {}
  }

  /* ambiance : couleur du rétroéclairage (aurore=Glace, ocean=Cobalt, feu=Braise, foret=Vert, minuit=Violet) */
  function ambiance() {
    var a = "aurore";
    try { var v = localStorage.getItem("lanceur-ambiance"); if (v) a = v.replace(/^"|"$/g, ""); } catch (e) {}
    document.documentElement.setAttribute("data-ambiance", a);
  }

  /* thème clair / sombre : réglage "lanceur-reglages".theme = auto | sombre | clair */
  function soleilJour(lat, lon, d) {
    var rad = Math.PI / 180;
    var n = Math.floor((Date.UTC(d.getFullYear(), d.getMonth(), d.getDate()) - Date.UTC(d.getFullYear(), 0, 0)) / 864e5);
    var decl = -23.44 * rad * Math.cos(2 * Math.PI / 365 * (n + 10));
    var B = 2 * Math.PI * (n - 81) / 364;
    var eot = 9.87 * Math.sin(2 * B) - 7.53 * Math.cos(B) - 1.5 * Math.sin(B);
    var cosH = (Math.sin(-0.833 * rad) - Math.sin(lat * rad) * Math.sin(decl)) / (Math.cos(lat * rad) * Math.cos(decl));
    if (cosH >= 1) return false;
    if (cosH <= -1) return true;
    var H = Math.acos(cosH) / rad / 15;
    var midi = 12 - lon / 15 - eot / 60;
    var maintenant = d.getUTCHours() + d.getUTCMinutes() / 60;
    var t = (((maintenant - (midi - H)) % 24) + 24) % 24;
    return t <= 2 * H;
  }
  function theme() {
    var r = lis("lanceur-reglages", null) || {};
    var choix = r.theme === "clair" || r.theme === "sombre" ? r.theme : "auto";
    var t = choix;
    if (choix === "auto") {
      var n = new Date(), p = lis("lanceur-pos", null), jour;
      if (p && typeof p.lat === "number" && typeof p.lon === "number") { try { jour = soleilJour(p.lat, p.lon, n); } catch (e) {} }
      if (typeof jour !== "boolean") { var h = n.getHours() + n.getMinutes() / 60; jour = h >= 7 && h < 19; }
      t = jour ? "clair" : "sombre";
    }
    document.documentElement.setAttribute("data-theme", t);
    try { var m = document.querySelector('meta[name="theme-color"]'); if (m) m.setAttribute("content", t === "clair" ? "#edf0f6" : "#0a0e15"); } catch (e) {}
  }

  /* retour tactile et sonore (réglage "lanceur-retour" : { son: bool, vibration: bool }) */
  var ctx = null;
  function tap() {
    var r = lis("lanceur-retour", { son: false, vibration: true });
    try { if (r.vibration && navigator.vibrate) navigator.vibrate(12); } catch (e) {}
    if (r.son) {
      try {
        ctx = ctx || new (window.AudioContext || window.webkitAudioContext)();
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.frequency.value = 660; g.gain.value = 0.04;
        o.connect(g); g.connect(ctx.destination);
        o.start(); o.stop(ctx.currentTime + 0.05);
      } catch (e) {}
    }
  }

  /* petit message, en bas d'écran, au-dessus du dock */
  var tt;
  function toast(texte) {
    var t = document.getElementById("l-toast");
    if (!t) {
      t = document.createElement("div"); t.id = "l-toast"; t.setAttribute("role", "status"); t.setAttribute("aria-live", "polite");
      t.style.cssText = "position:fixed;left:50%;top:calc(18px + env(safe-area-inset-top));transform:translate(-50%,-16px);z-index:80;padding:14px 22px;border-radius:18px;background:var(--surface-3);color:var(--text);border:1px solid var(--line);border-left:5px solid var(--accent);font:600 18px var(--font-display);opacity:0;pointer-events:none;transition:opacity .2s,transform .2s;max-width:88vw;text-align:center;box-shadow:var(--shadow)";
      document.body.appendChild(t);
    }
    t.textContent = texte; t.style.opacity = "1"; t.style.transform = "translate(-50%,0)";
    clearTimeout(tt);
    tt = setTimeout(function () { t.style.opacity = "0"; t.style.transform = "translate(-50%,-16px)"; }, 1800);
  }

  var SYMBOLES = {
    "i-home": '<path d="M3.5 11.2 12 4l8.5 7.2M6 9.8V19a1 1 0 0 0 1 1h3.5v-5.5h3V20H17a1 1 0 0 0 1-1V9.8"/>',
    "i-wheel": '<circle cx="12" cy="12" r="9"/><circle cx="12" cy="12" r="2.2"/><path d="M3.4 10.2c5.6 1 11.6 1 17.2 0M12 14.2V21"/>',
    "i-car": '<path d="M4 16v-3.5l1.7-4.3A2 2 0 0 1 7.5 7h9a2 2 0 0 1 1.8 1.2l1.7 4.3V16M3.5 16h17v2.5a1 1 0 0 1-1 1H17a1 1 0 0 1-1-1V17.5H8v1a1 1 0 0 1-1 1H4.5a1 1 0 0 1-1-1zM7.5 12.5h.01M16.5 12.5h.01"/>',
    "i-tools": '<path d="M14.5 6.2a4 4 0 0 0 4.9 4.9l-9.6 9.6a2.2 2.2 0 0 1-3.1-3.1l9.6-9.6a4 4 0 0 0-1.8-1.8z"/><path d="m15.4 4.6 1.6 1.6M7 17.5h.01"/>',
    "i-media": '<circle cx="12" cy="12" r="9"/><path d="m10.2 8.7 5 3.3-5 3.3z"/>',
    "i-games": '<path d="M7.5 7.5h9a4.5 4.5 0 0 1 4.4 3.6l.9 4.4a2.3 2.3 0 0 1-4 2l-2-2.5H8.2l-2 2.5a2.3 2.3 0 0 1-4-2l.9-4.4a4.5 4.5 0 0 1 4.4-3.6z"/><path d="M8 10.8v3M6.5 12.3h3M15.5 11.6h.01M17.5 13.4h.01"/>'
  };
  /* navigation : <nav class="nav"> injectée au début de .app (ou du body) */
  function dock() {
    if (document.querySelector(".nav")) return;
    var courant = (location.pathname.split("/").pop() || "index.html").toLowerCase();
    var nav = document.createElement("nav"); nav.className = "nav"; nav.setAttribute("aria-label", "Pages");
    PAGES.forEach(function (p) {
      var a = document.createElement("a"); a.className = "nav__item"; a.href = p.f;
      if (p.f === courant) a.setAttribute("aria-current", "page");
      a.innerHTML = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true">' + SYMBOLES[p.sym] + "</svg><span>" + p.nom + "</span>";
      a.addEventListener("click", tap);
      nav.appendChild(a);
    });
    var app = document.querySelector(".app");
    if (app) app.insertBefore(nav, app.firstChild); else document.body.appendChild(nav);
  }


  /* installation (PWA), plein écran, écran allumé */
  function appli() {
    try {
      var h = document.head;
      function m(n, c) { if (!document.querySelector('meta[name="' + n + '"]')) { var e = document.createElement("meta"); e.name = n; e.content = c; h.appendChild(e); } }
      if (!document.querySelector('link[rel="manifest"]')) { var l = document.createElement("link"); l.rel = "manifest"; l.href = "manifest.json"; h.appendChild(l); }
      if (!document.querySelector('link[rel="apple-touch-icon"]')) { var a = document.createElement("link"); a.rel = "apple-touch-icon"; a.href = "icon-192.png"; h.appendChild(a); }
      m("theme-color", "#0a0e15"); m("mobile-web-app-capable", "yes"); m("apple-mobile-web-app-capable", "yes"); m("apple-mobile-web-app-title", "Lanceur");
      if ("serviceWorker" in navigator && /^https?:$/.test(location.protocol)) navigator.serviceWorker.register("sw.js").catch(function () {});
    } catch (e) {}
  }
  var verrouEcran = null;
  function ecranAllume() {
    try {
      var r = lis("lanceur-reglages", {});
      if (r && r.ecranAllume === false) return;
      if (!("wakeLock" in navigator) || document.visibilityState !== "visible" || verrouEcran) return;
      navigator.wakeLock.request("screen").then(function (w) { verrouEcran = w; w.addEventListener("release", function () { verrouEcran = null; }); }).catch(function () {});
    } catch (e) {}
  }
  document.addEventListener("visibilitychange", ecranAllume);

  /* ── Luminosité / contraste : réglage "lanceur-reglages".luminosite = auto | normale | basse | soleil ── */
  function lumi() {
    var r = lis("lanceur-reglages", null) || {};
    var c = r.luminosite === "normale" || r.luminosite === "basse" || r.luminosite === "soleil" ? r.luminosite : "auto";
    var v = c;
    if (c === "auto") { var h = new Date().getHours(); v = (h >= 21 || h < 6) ? "basse" : "normale"; }
    document.documentElement.setAttribute("data-lumi", v);
    var voile = document.getElementById("lumi-voile");
    if (v === "basse") {
      if (!voile) { voile = document.createElement("div"); voile.id = "lumi-voile"; voile.setAttribute("aria-hidden", "true"); document.body.appendChild(voile); }
    } else if (voile) voile.remove();
  }

  /* ── Sauvegarde complète : toutes les clés « lanceur-* » du navigateur (hors images du diaporama) ── */
  function toutesCles() {
    var o = {};
    try { for (var i = 0; i < localStorage.length; i++) { var k = localStorage.key(i); if (k && k.indexOf("lanceur-") === 0 && k !== "lanceur-media-now" && k !== "lanceur-pos") o[k] = localStorage.getItem(k); } } catch (e) {}
    return o;
  }
  function exporterTexte() { return JSON.stringify({ lanceur: 1, date: new Date().toISOString(), donnees: toutesCles() }); }
  function exporterTout() {
    var t = exporterTexte(), nom = "lanceur-sauvegarde-" + new Date().toISOString().slice(0, 10) + ".json";
    try {
      var a = document.createElement("a"); a.href = URL.createObjectURL(new Blob([t], { type: "application/json" })); a.download = nom;
      document.body.appendChild(a); a.click(); setTimeout(function () { URL.revokeObjectURL(a.href); a.remove(); }, 500);
    } catch (e) {}
    return t;
  }
  /* importe une sauvegarde (texte JSON) ; remplace les clés présentes ; renvoie le nombre de clés restaurées (0 = invalide) */
  function importerTexte(texte) {
    var n = 0;
    try {
      var o = JSON.parse(texte);
      if (!o || o.lanceur !== 1 || typeof o.donnees !== "object") return 0;
      Object.keys(o.donnees).forEach(function (k) {
        if (k.indexOf("lanceur-") === 0 && typeof o.donnees[k] === "string" && o.donnees[k].length < 3e6) { try { localStorage.setItem(k, o.donnees[k]); n++; } catch (e) {} }
      });
    } catch (e) { return 0; }
    try { ambiance(); theme(); lumi(); } catch (e) {}
    return n;
  }

  /* ── Bips d'alerte (WebAudio, aucune ressource externe) : type = info | pause | limite | alerte ── */
  function bip(type) {
    try {
      var r = lis("lanceur-reglages", null) || {};
      if (r.alertesSon === false) return;
      ctx = ctx || new (window.AudioContext || window.webkitAudioContext)();
      var notes = { info: [660], pause: [523, 659, 784], limite: [880, 880], alerte: [988, 740, 988, 740] }[type] || [660];
      var t0 = ctx.currentTime;
      notes.forEach(function (f, i) {
        var o = ctx.createOscillator(), g = ctx.createGain();
        o.type = "sine"; o.frequency.value = f; o.connect(g); g.connect(ctx.destination);
        var d = type === "alerte" ? 0.16 : 0.2, st = t0 + i * (d + 0.06);
        g.gain.setValueAtTime(0.0001, st); g.gain.exponentialRampToValueAtTime(0.28, st + 0.02); g.gain.exponentialRampToValueAtTime(0.0001, st + d);
        o.start(st); o.stop(st + d + 0.02);
      });
    } catch (e) {}
  }

  /* ── Commandes vocales (Web Speech API, réglage "lanceur-reglages".voix = true) ── */
  var COMMANDES = [];
  var APPLIS_VOIX = { "youtube music": "https://music.youtube.com/", "youtube": "https://www.youtube.com/", "netflix": "https://www.netflix.com/", "disney": "https://www.disneyplus.com/", "crunchyroll": "https://www.crunchyroll.com/", "twitter": "https://twitter.com/", "x": "https://twitter.com/", "twitch": "https://www.twitch.tv/", "pokebonk": "https://pokebonk.com/" };
  function norm(t) { return String(t || "").toLowerCase().normalize("NFD").replace(/[̀-ͯ]/g, "").replace(/[^a-z0-9+ ]/g, " ").replace(/\s+/g, " ").trim(); }
  function naviguer(adresse) {
    var c = lis("lanceur-voiture", {}) || {}; var q = encodeURIComponent(adresse);
    location.href = c.appli === "gmaps" ? "https://www.google.com/maps/dir/?api=1&travelmode=driving&destination=" + q : "https://waze.com/ul?navigate=yes&q=" + q;
  }
  function commande(re, fn, aide) { COMMANDES.push({ re: re, fn: fn, aide: aide || "" }); }
  PAGES.forEach(function (p) {
    commande(new RegExp("^(va |aller |ouvre |ouvrir )?(a |au |l |la |les |le )?(page )?" + norm(p.nom) + "$"), function () { location.href = p.f; }, "« " + p.nom + " »");
  });
  Object.keys(APPLIS_VOIX).forEach(function (n) {
    commande(new RegExp("^(ouvre|ouvrir|lance|lancer|mets|mettre) (l |le |la )?(appli |application )?" + n + "$"), function () { location.href = APPLIS_VOIX[n]; }, "« Ouvre " + n + " »");
  });
  commande(/^(va|aller|emmene moi|ramene moi|rentre|rentrer)( a la| a| chez moi| a la maison|)? ?(maison|chez moi)$/, function () { var c = lis("lanceur-voiture", {}) || {}; if (c.maison) naviguer(c.maison); else toast("Adresse Maison non définie"); }, "« Va à la maison »");
  commande(/^(va|aller|emmene moi) (au )?(travail|boulot)$/, function () { var c = lis("lanceur-voiture", {}) || {}; if (c.travail) naviguer(c.travail); else toast("Adresse Travail non définie"); }, "« Va au travail »");
  commande(/^(theme |mode )?(clair|jour)$/, function () { var r = lis("lanceur-reglages", {}) || {}; r.theme = "clair"; sauve("lanceur-reglages", r); theme(); }, "« Thème clair »");
  commande(/^(theme |mode )?(sombre|nuit)$/, function () { var r = lis("lanceur-reglages", {}) || {}; r.theme = "sombre"; sauve("lanceur-reglages", r); theme(); }, "« Thème sombre »");
  commande(/^luminosite (basse|normale|soleil|auto)$/, function (m) { var r = lis("lanceur-reglages", {}) || {}; r.luminosite = m[1]; sauve("lanceur-reglages", r); lumi(); toast("Luminosité : " + m[1]); }, "« Luminosité basse »");
  function dire(t) { try { var u = new SpeechSynthesisUtterance(t); u.lang = "fr-FR"; speechSynthesis.cancel(); speechSynthesis.speak(u); } catch (e) {} }
  function traiter(brut) {
    var t = norm(brut);
    for (var i = 0; i < COMMANDES.length; i++) { var m = COMMANDES[i].re.exec(t); if (m) { toast("🎤 " + brut); COMMANDES[i].fn(m, t); return true; } }
    toast("Je n'ai pas compris : « " + brut + " »"); return false;
  }
  var reco = null, vocalBtn = null;
  function voix() {
    var r = lis("lanceur-reglages", null) || {};
    var SR = window.SpeechRecognition || window.webkitSpeechRecognition;
    if (!SR || r.voix !== true) { if (vocalBtn) { vocalBtn.remove(); vocalBtn = null; } return; }
    if (vocalBtn) return;
    vocalBtn = document.createElement("button");
    vocalBtn.type = "button"; vocalBtn.className = "vocal"; vocalBtn.setAttribute("aria-label", "Commande vocale");
    vocalBtn.innerHTML = '<svg class="ico" viewBox="0 0 24 24" aria-hidden="true"><rect x="9" y="3" width="6" height="11" rx="3"/><path d="M5 11a7 7 0 0 0 14 0M12 18v3"/></svg>';
    vocalBtn.addEventListener("click", function () {
      if (reco) { try { reco.stop(); } catch (e) {} return; }
      try {
        reco = new SR(); reco.lang = "fr-FR"; reco.interimResults = false; reco.maxAlternatives = 3;
        vocalBtn.classList.add("ecoute"); tap();
        reco.onresult = function (e) { var ok = false; for (var i = 0; i < e.results[0].length && !ok; i++) ok = traiter(e.results[0][i].transcript); };
        reco.onerror = function (e) { toast(e.error === "not-allowed" ? "Micro refusé" : "Voix indisponible"); };
        reco.onend = function () { reco = null; if (vocalBtn) vocalBtn.classList.remove("ecoute"); };
        reco.start();
      } catch (e) { reco = null; vocalBtn.classList.remove("ecoute"); }
    });
    document.body.appendChild(vocalBtn);
  }
  window.Lanceur = { lis: lis, sauve: sauve, toast: toast, tap: tap, PAGES: PAGES, majTheme: theme, majAmbiance: ambiance, majLumi: lumi, majVoix: voix, exporterTout: exporterTout, exporterTexte: exporterTexte, importerTexte: importerTexte, bip: bip, commande: commande, naviguer: naviguer, dire: dire, traiter: traiter, APPLIS_VOIX: APPLIS_VOIX };
  ambiance(); theme();
  setInterval(theme, 300000); setInterval(lumi, 300000);
  function init() {
    dock(); appli(); ecranAllume(); lumi(); voix();
    document.addEventListener("pointerdown", ecranAllume, { once: true });
    document.addEventListener("pointerdown", function (e) {
      var t = e.target.closest && e.target.closest(".tile,.btn,.row,.chip,.nav__item,.seg button");
      if (!t) return;
      t.classList.add("is-pressed");
      var off = function () { t.classList.remove("is-pressed"); };
      t.addEventListener("pointerup", off, { once: true }); t.addEventListener("pointerleave", off, { once: true }); t.addEventListener("pointercancel", off, { once: true });
    });
  }
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", init); else init();
})();
