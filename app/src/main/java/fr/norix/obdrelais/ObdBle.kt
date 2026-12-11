package fr.norix.obdrelais

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lit un boîtier OBD2 ELM327 en Bluetooth Low Energy (Vgate iCar Pro, vLinker, etc.)
 * et transforme les mesures en JSON, au format attendu par la page « Voiture ».
 *
 * LECTURE SEULE : toute commande passe par ObdOutils.commandeAutorisee (AT…, ou services 01, 03, 09, 22, 3E).
 */
@SuppressLint("MissingPermission")
class ObdBle(
    private val ctx: Context,
    private val onJson: (String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    @Volatile private var running = false
    private var worker: Thread? = null
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var rx: BluetoothGattCharacteristic? = null
    private val buf = StringBuilder()

    @Volatile private var replyLatch: CountDownLatch? = null
    @Volatile private var connLatch = CountDownLatch(1)
    @Volatile private var svcLatch = CountDownLatch(1)
    @Volatile private var descLatch = CountDownLatch(1)
    @Volatile private var writeLatch = CountDownLatch(1)
    @Volatile private var linked = false

    private val state = LinkedHashMap<String, Double>()
    private var dtcs: List<String>? = null

    private val rapides = listOf("0C", "0D", "0B", "10", "49")
    private val lents = listOf("05", "0F", "04", "42", "33", "11", "2F", "5E")

    // --- Données constructeur (DIDs Mercedes, calculateur moteur 7E0) ---
    private val mb = LinkedHashMap<String, Double>()
    private val didEchecs = IntArray(ObdOutils.didsMb.size)
    private val didVu = BooleanArray(ObdOutils.didsMb.size)
    private var didIndex = 0
    /** En-tête normal : 7E0 (calculateur moteur) ; 7DF si le moteur ne répond pas en 7E0. */
    private var enTete = "7E0"
    private var mbActif = true

    // --- État exposé (relais / explorateur) ---
    @Volatile private var etatTexte = "Arrêté"
    @Volatile private var boitier = ""
    @Volatile private var cycleCourant = 0
    /** Vrai quand la boucle de lecture tourne (relais connecté au boîtier). */
    @Volatile private var enLecture = false

    @Volatile private var explDemande = false
    @Volatile private var explEtat = "inactif"
    @Volatile private var explProgression = 0
    @Volatile private var explResultats = "{}"
    @Volatile private var explMessage = ""
    private val verrouExpl = Any()

    fun start(address: String, name: String) {
        if (running) return
        running = true
        boitier = name
        worker = Thread {
            while (running) {
                try {
                    session(address, name)
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    log("ERREUR : ${e.message ?: e.javaClass.simpleName}")
                    status("Erreur : ${e.message ?: e.javaClass.simpleName}")
                } finally {
                    finSession()
                }
                cleanup()
                if (running) {
                    status("Liaison perdue, nouvelle tentative dans 4 s…")
                    try { Thread.sleep(4000) } catch (_: InterruptedException) { break }
                }
            }
            cleanup()
        }.also { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        replyLatch?.countDown()
        worker?.interrupt()
        cleanup()
    }

    private fun cleanup() {
        linked = false
        enLecture = false
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; tx = null; rx = null
    }

    private fun finSession() {
        enLecture = false
        synchronized(verrouExpl) {
            if (explDemande || explEtat == "en cours") {
                explDemande = false
                explEtat = "fini"
                explProgression = 100
                explMessage = "Liaison avec le boîtier perdue : exploration interrompue"
            }
        }
    }

    private fun status(s: String) {
        etatTexte = s
        onStatus(s)
    }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                linked = true
                connLatch.countDown()
            } else {
                linked = false
                connLatch.countDown(); svcLatch.countDown(); descLatch.countDown(); writeLatch.countDown()
                replyLatch?.countDown()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { svcLatch.countDown() }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { descLatch.countDown() }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { writeLatch.countDown() }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            val v = c.value
            if (v != null) receive(v)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            receive(value)
        }
    }

    private fun log(m: String) = Journal.add(m)

    private fun receive(bytes: ByteArray) {
        synchronized(buf) {
            // Limite de taille : l'écoute ATMA peut déverser beaucoup de trames.
            if (buf.length < 300_000) buf.append(String(bytes, Charsets.UTF_8))
            if (buf.indexOf(">") >= 0) replyLatch?.countDown()
        }
    }

    @Suppress("DEPRECATION")
    private fun session(address: String, name: String) {
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = mgr.adapter ?: throw Exception("Bluetooth indisponible")
        if (!adapter.isEnabled) throw Exception("Bluetooth désactivé")
        val dev = adapter.getRemoteDevice(address)

        status("Connexion à $name…")
        log("Connexion à $name ($address)")
        connLatch = CountDownLatch(1); svcLatch = CountDownLatch(1); linked = false
        gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        if (!connLatch.await(20, TimeUnit.SECONDS) || !linked) throw Exception("boîtier introuvable (contact mis ? appli Car Scanner fermée ?)")
        Thread.sleep(600)
        val g = gatt ?: throw Exception("liaison fermée")
        g.discoverServices()
        if (!svcLatch.await(15, TimeUnit.SECONDS) || !linked) throw Exception("services Bluetooth introuvables")

        var n: BluetoothGattCharacteristic? = null
        var w: BluetoothGattCharacteristic? = null
        for (s in g.services) {
            log("Service ${s.uuid} : " + s.characteristics.joinToString { c -> "${c.uuid.toString().substring(0, 8)}(p=${c.properties})" })
        }
        val connus = listOf("e7810a71-73ae-499d-8c15-faa9aef0c3f2", "0000fff0", "0000ffe0", "000018f0")
        val ordre = g.services.sortedBy { sv ->
            val u = sv.uuid.toString().lowercase()
            val i = connus.indexOfFirst { u.startsWith(it) }
            if (i < 0) 99 else i
        }.filter { sv -> !sv.uuid.toString().lowercase().let { it.startsWith("00001800") || it.startsWith("00001801") || it.startsWith("0000180a") } }
        for (s in ordre) {
            var sn: BluetoothGattCharacteristic? = null
            var sw: BluetoothGattCharacteristic? = null
            var both: BluetoothGattCharacteristic? = null
            for (c in s.characteristics) {
                val p = c.properties
                val notif = (p and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0
                val wr = (p and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0
                if (notif && wr && both == null) both = c
                if (notif && sn == null) sn = c
                if (wr && sw == null) sw = c
            }
            if (both != null) { n = both; w = both; break }
            if (sn != null && sw != null) { n = sn; w = sw; break }
        }
        log("Canal choisi : lecture ${n?.uuid} / écriture ${w?.uuid}")
        if (n == null || w == null) throw Exception("ce boîtier n'a pas de liaison série BLE (ce n'est pas un ELM327 BLE)")
        rx = n; tx = w

        g.setCharacteristicNotification(n, true)
        val d = n.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
        if (d != null) {
            descLatch = CountDownLatch(1)
            d.value = if ((n.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0)
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            g.writeDescriptor(d)
            val ok = descLatch.await(5, TimeUnit.SECONDS)
            log("Notifications activées : " + (if (ok) "oui" else "pas de confirmation"))
        } else log("Pas de descripteur 2902 sur la caractéristique de lecture")

        status("Initialisation de l'ELM327…")
        initElm("ATZ", journal = true)

        state.clear(); dtcs = null; mb.clear()
        didEchecs.fill(0); didVu.fill(false); didIndex = 0
        val manque = HashMap<String, Int>()
        var cycle = 0
        var vit = 0.0
        var baro = 101.3
        var map: Double? = null
        var fails = 0
        status("Connecté à $name · lecture en cours")
        enLecture = true

        while (running && linked) {
            if (explDemande) {
                explDemande = false
                explorer()
                if (!running || !linked) break
                status("Connecté à $name · lecture en cours")
                continue
            }
            val liste = if (cycle % 5 == 0) rapides + lents else rapides
            for (pid in liste) {
                if (!running || !linked) break
                if ((manque[pid] ?: 0) >= 3) continue
                val rep = send("01$pid", 4000)
                if (cycle < 2) log("01$pid → " + ObdOutils.brut(rep))
                if (rep == null) {
                    fails++
                    if (fails >= 6) throw Exception("plus de réponse du boîtier")
                    manque[pid] = (manque[pid] ?: 0) + 1
                    continue
                }
                fails = 0
                val o = ObdOutils.donnees(rep, "41$pid")
                if (o == null) { manque[pid] = (manque[pid] ?: 0) + 1; continue }
                manque[pid] = 0
                val a = o[0].toDouble()
                val b = if (o.size > 1) o[1].toDouble() else 0.0
                when (pid) {
                    "0C" -> state["regime"] = (a * 256 + b) / 4
                    "0D" -> { state["vitesse"] = a; vit = a }
                    "05" -> state["temperatureMoteur"] = a - 40
                    "0F" -> state["temperatureAdmission"] = a - 40
                    "04" -> state["chargeMoteur"] = a * 100 / 255
                    "42" -> state["tensionBatterie"] = (a * 256 + b) / 1000
                    "2F" -> state["carburantPct"] = a * 100 / 255
                    "5E" -> state["consoInstantanee"] = if (vit > 3) ((a * 256 + b) / 20) / vit * 100 else 0.0
                    "0B" -> map = a
                    "33" -> baro = a
                    "10" -> state["debitAir"] = (a * 256 + b) / 100
                    "49" -> state["pedale"] = a * 100 / 255
                    "11" -> state["papillon"] = a * 100 / 255
                }
            }
            map?.let { state["suralimentation"] = ((it - baro) / 100).coerceIn(-1.0, 3.0) }
            if (!state.containsKey("tensionBatterie") && (manque["42"] ?: 0) >= 3 && cycle % 4 == 0 && running && linked) {
                val r = send("ATRV", 3000)
                if (r != null) {
                    val m = Regex("""(\d{1,2}(?:[.,]\d)?)\s*V""", RegexOption.IGNORE_CASE).find(r)
                    val v = m?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
                    if (v != null && v in 5.0..20.0) state["tensionBatterie"] = v
                }
            }
            if (mbActif && running && linked) lireDids(2)
            if (cycle % 25 == 0 && running && linked) {
                val r = send("03", 6000)
                if (r != null) dtcs = codes(r)
            }
            cycleCourant = cycle
            onJson(json())
            if (cycle == 0) log("Premier cycle envoyé : " + json())
            cycle++
            Thread.sleep(40)
        }
    }

    /**
     * Réglages ELM : remise à zéro (ATZ au démarrage, ATWS après l'exploration pour effacer les filtres CAN),
     * puis recherche du protocole avec l'en-tête par défaut, puis ATSH7E0 (calculateur moteur).
     */
    private fun initElm(reset: String, journal: Boolean) {
        for (cmd in listOf(reset, "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) {
            val r = send(cmd, if (cmd == "ATZ" || cmd == "ATWS") 8000 else 5000)
            if (journal) log("$cmd → " + ObdOutils.brut(r))
            Thread.sleep(80)
        }
        // Le premier 0100 déclenche la recherche du protocole (en-tête fonctionnel par défaut).
        val r0 = send("0100", 12000)
        if (journal) log("0100 → " + ObdOutils.brut(r0))
        val rsh = send("ATSH7E0", 3000)
        if (journal) log("ATSH7E0 → " + ObdOutils.brut(rsh))
        val r1 = send("0100", 4000)
        if (journal) log("0100 (7E0) → " + ObdOutils.brut(r1))
        if (ObdOutils.donnees(r1, "4100") == null && ObdOutils.donnees(r0, "4100") != null) {
            log("Le calculateur moteur ne répond pas en 7E0 : retour à l'en-tête 7DF, DIDs Mercedes désactivées")
            send("ATSH7DF", 3000)
            enTete = "7DF"
            mbActif = false
        } else {
            enTete = "7E0"
            mbActif = true
        }
    }

    /** Lit [n] DIDs Mercedes en tourniquet ; une DID en échec 3 fois de suite n'est plus demandée. */
    private fun lireDids(n: Int) {
        val dids = ObdOutils.didsMb
        var faits = 0
        var essais = 0
        while (faits < n && essais < dids.size && running && linked) {
            val k = didIndex % dids.size
            didIndex = (didIndex + 1) % dids.size
            essais++
            if (didEchecs[k] >= 3) continue
            val d = dids[k]
            val rep = send("22" + d.did, 2500)
            faits++
            if (!didVu[k]) {
                didVu[k] = true
                log("22${d.did} (${d.cle}) → " + ObdOutils.brut(rep))
            }
            val v = ObdOutils.decoderDid(d, rep)
            if (v == null) {
                didEchecs[k]++
                if (didEchecs[k] >= 3) {
                    mb.remove(d.cle)
                    val nrc = ObdOutils.negatif(rep, "22")
                    log("DID ${d.did} (${d.cle}) abandonnée après 3 échecs" + (if (nrc != null) " (refus 7F 22 $nrc)" else ""))
                }
            } else {
                didEchecs[k] = 0
                mb[d.cle] = v
            }
        }
    }

    // ------------------------------------------------------------------ Liaison série

    /** Écrit du texte brut sur la caractéristique (par morceaux de 20 octets). Sans contrôle : réservé à send() et à l'arrêt d'ATMA. */
    @Suppress("DEPRECATION")
    private fun ecrire(texte: String): Boolean {
        val g = gatt ?: return false
        val c = tx ?: return false
        if (!linked) return false
        val data = texte.toByteArray(Charsets.UTF_8)
        val noResp = (c.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        var i = 0
        while (i < data.size) {
            val chunk = data.copyOfRange(i, minOf(i + 20, data.size))
            i += 20
            c.writeType = if (noResp) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            c.value = chunk
            if (!noResp) writeLatch = CountDownLatch(1)
            var ok = g.writeCharacteristic(c)
            var tries = 0
            while (!ok && tries < 10 && linked) { Thread.sleep(30); ok = g.writeCharacteristic(c); tries++ }
            if (!ok) return false
            if (!noResp) writeLatch.await(2, TimeUnit.SECONDS) else Thread.sleep(8)
        }
        return true
    }

    /** Envoie une commande et attend la réponse complète (terminée par « > »). Null = pas de réponse ou commande refusée. */
    private fun send(cmd: String, timeoutMs: Long): String? {
        if (!ObdOutils.commandeAutorisee(cmd)) {
            log("REFUSÉ par le garde-fou lecture seule : « $cmd »")
            return null
        }
        if (gatt == null || tx == null || !linked) return null
        val latch = CountDownLatch(1)
        synchronized(buf) { buf.setLength(0); replyLatch = latch }
        if (!ecrire(cmd + "\r")) return null
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || !linked) return null
        return synchronized(buf) { buf.toString().replace(">", "") }
    }

    /**
     * Écoute passive ATMA pendant [dureeMs], puis arrêt par un caractère quelconque et attente du « > ».
     * (Pas de retour chariot seul : sur un ELM au repos, il répéterait la dernière commande.)
     */
    private fun ecouteAtma(dureeMs: Long): String {
        if (!ObdOutils.commandeAutorisee("ATMA") || !linked) return ""
        synchronized(buf) { buf.setLength(0); replyLatch = null }
        if (!ecrire("ATMA\r")) return ""
        val fin = System.currentTimeMillis() + dureeMs
        while (System.currentTimeMillis() < fin && running && linked) Thread.sleep(100)
        val latch = CountDownLatch(1)
        val capture: String
        val dejaFini: Boolean
        synchronized(buf) {
            capture = buf.toString()
            dejaFini = buf.indexOf(">") >= 0 // ATMA déjà arrêté tout seul (BUFFER FULL, erreur…)
            buf.setLength(0)
            replyLatch = latch
        }
        var suite = ""
        if (!dejaFini && running && linked) {
            ecrire("X")
            latch.await(3000, TimeUnit.MILLISECONDS)
            Thread.sleep(150)
            suite = synchronized(buf) { buf.toString() }
        }
        replyLatch = null
        return (capture + "\n" + suite).replace(">", "")
    }

    // ------------------------------------------------------------------ Explorateur (lecture seule)

    /**
     * Demande d'exploration (appelée par le serveur local). [lancer] = vrai pour démarrer.
     * Renvoie le JSON { etat, progression, resultats, message }.
     */
    fun explorateur(lancer: Boolean): String {
        if (lancer) {
            synchronized(verrouExpl) {
                when {
                    !enLecture -> explMessage = "Relais non connecté au boîtier : exploration impossible"
                    explDemande || explEtat == "en cours" -> explMessage = "Exploration déjà en cours"
                    else -> {
                        explEtat = "en cours"
                        explProgression = 0
                        explResultats = "{}"
                        explMessage = "Exploration demandée (véhicule à l'arrêt conseillé)"
                        explDemande = true
                    }
                }
            }
        }
        return "{\"etat\":" + ObdOutils.chaine(explEtat) +
            ",\"progression\":" + explProgression +
            ",\"resultats\":" + explResultats +
            ",\"message\":" + ObdOutils.chaine(explMessage) + "}"
    }

    private fun progression(p: Int) {
        val v = p.coerceIn(0, 100)
        if (v == explProgression) return
        val palier = v / 10 != explProgression / 10
        explProgression = v
        if (palier) {
            etatTexte = "Exploration en cours ($v %)"
            onJson(ObdOutils.message(emptyMap(), null, emptyMap(), null, etatTexte, boitier, cycleCourant))
        }
    }

    private fun explorer() {
        val t0 = System.currentTimeMillis()
        val limite = t0 + 105_000 // garde une marge pour rester sous 2 min au total
        explEtat = "en cours"
        explProgression = 0
        status("Exploration en cours…")
        log("Exploration : début (lecture seule)")
        val parties = ArrayList<String>()
        val resume = ArrayList<String>()
        var interrompu = false
        try {
            // 1. Écoute passive ATMA ~5 s (en-têtes visibles, filtre automatique).
            send("ATAR", 2000)
            send("ATH1", 2000)
            send("ATCAF1", 2000)
            val brutMa = ecouteAtma(5000)
            send("ATI", 2000) // vide un éventuel caractère resté dans le tampon de l'ELM
            val ids = ObdOutils.compterIds(brutMa)
            val nbTrames = ids.values.sum()
            parties.add("\"atma\":{\"trames\":$nbTrames,\"ids\":{" +
                ids.entries.joinToString(",") { ObdOutils.chaine(it.key) + ":" + it.value } +
                "},\"extrait\":" + ObdOutils.chaine(brutMa.trim().take(600)) + "}")
            resume.add("ATMA $nbTrames trames / ${ids.size} identifiants")
            progression(10)

            // 2. PID mode 01 pris en charge (calculateur moteur 7E0, sans en-têtes).
            send("ATH0", 2000)
            send("ATSH7E0", 2000)
            val supportes = ArrayList<Int>()
            val masques = ArrayList<String>()
            for (base in listOf(0x00, 0x20, 0x40, 0x60)) {
                if (!running || !linked) break
                val p = String.format(Locale.US, "%02X", base)
                val rep = send("01$p", 4000)
                val o = ObdOutils.donnees(rep, "41$p")
                if (o != null && o.size >= 4) {
                    supportes.addAll(ObdOutils.pidsSupportes(base, o.take(4)))
                    masques.add(ObdOutils.chaine(p) + ":" + ObdOutils.chaine(ObdOutils.hex(o.take(4))))
                } else {
                    masques.add(ObdOutils.chaine(p) + ":" + ObdOutils.chaine(ObdOutils.brut(rep)))
                }
            }
            parties.add("\"pid01\":{\"masques\":{" + masques.joinToString(",") + "},\"supportes\":[" +
                supportes.joinToString(",") { ObdOutils.chaine(String.format(Locale.US, "%02X", it)) } + "]}")
            resume.add("PID 01 : ${supportes.size} pris en charge")
            progression(15)

            // 3. DIDs constructeur sur 7E0 : valeur brute de chacune.
            val didsJson = ArrayList<String>()
            var didsOk = 0
            val dids = ObdOutils.didsMb
            for ((k, d) in dids.withIndex()) {
                if (!running || !linked) break
                val rep = send("22" + d.did, 2500)
                val v = ObdOutils.decoderDid(d, rep)
                if (v != null) didsOk++
                val nrc = ObdOutils.negatif(rep, "22")
                didsJson.add(ObdOutils.chaine(d.did) + ":{\"cle\":" + ObdOutils.chaine(d.cle) +
                    ",\"brut\":" + ObdOutils.chaine(ObdOutils.brut(rep)) +
                    ",\"valeur\":" + (if (v != null) ObdOutils.nombre(v) else "null") +
                    (if (nrc != null) ",\"refus\":" + ObdOutils.chaine(nrc) else "") + "}")
                progression(15 + 10 * (k + 1) / dids.size)
            }
            parties.add("\"didsMoteur\":{" + didsJson.joinToString(",") + "}")
            resume.add("DIDs moteur : $didsOk/${dids.size} lues")
            progression(25)

            // 4. Sondage des calculateurs 0x700..0x7F7 (sauf 7DF) : TesterPresent 3E00, puis VIN / n° de série.
            send("ATH1", 2000)
            send("ATCAF1", 2000)
            send("ATST14", 2000) // 0x14 × 4,096 ms ≈ 82 ms
            // Filtre de réception ouvert : Mercedes répond souvent hors 7E8-7EF.
            val filtre: String
            val okCm = send("ATCM000", 2000)?.contains("OK") == true
            val okCf = okCm && send("ATCF000", 2000)?.contains("OK") == true
            filtre = if (okCf) "ouvert (ATCM000/ATCF000)"
            else if (send("ATCRA7XX", 2000)?.contains("OK") == true) "7XX (ATCRA7XX)"
            else "par identifiant (ATCRA<id+8>)"
            val parId = filtre.startsWith("par")
            log("Exploration : filtre de réception $filtre")
            val cibles = (0x700..0x7F7).filter { it != 0x7DF }
            val calculateurs = ArrayList<String>()
            val repondants = ArrayList<String>()
            var sondes = 0
            for ((n, id) in cibles.withIndex()) {
                if (!running || !linked || System.currentTimeMillis() > limite) { interrompu = true; break }
                val h = ObdOutils.hex3(id)
                send("ATSH$h", 1500)
                if (parId) send("ATCRA" + ObdOutils.hex3(id + 8), 1500)
                val rep = send("3E00", 1500)
                sondes++
                val messages = ObdOutils.assembler(ObdOutils.tramesH1(rep))
                // On ne garde que les vraies réponses à 3E : positive 7E… ou négative 7F 3E…
                val reponses = messages.filter { (_, o) ->
                    o.isNotEmpty() && (o[0] == 0x7E || (o.size >= 2 && o[0] == 0x7F && o[1] == 0x3E))
                }
                if (reponses.isNotEmpty()) {
                    send("ATST64", 1500) // ≈ 410 ms pour les lectures plus longues
                    val vin = lireTexte("22F190", "F190")
                    val serie = lireTexte("22F18C", "F18C")
                    send("ATST14", 1500)
                    val rj = reponses.entries.joinToString(",") { (rid, o) ->
                        "{\"id\":" + ObdOutils.chaine(rid) + ",\"brut\":" + ObdOutils.chaine(ObdOutils.hex(o)) +
                            ",\"positive\":" + (o[0] == 0x7E) + "}"
                    }
                    calculateurs.add("{\"requete\":" + ObdOutils.chaine(h) + ",\"reponses\":[" + rj + "]" +
                        ",\"vin\":" + vin + ",\"serie\":" + serie + "}")
                    repondants.add(h + "→" + reponses.keys.joinToString("/"))
                }
                progression(25 + 73 * (n + 1) / cibles.size)
            }
            parties.add("\"sondage\":{\"filtre\":" + ObdOutils.chaine(filtre) + ",\"sondes\":$sondes,\"total\":${cibles.size}" +
                ",\"interrompu\":$interrompu,\"calculateurs\":[" + calculateurs.joinToString(",") + "]}")
            resume.add("calculateurs : " + (if (repondants.isEmpty()) "aucun" else repondants.joinToString(", ")) +
                (if (interrompu) " (sondage interrompu à $sondes/${cibles.size})" else ""))
            explMessage = "Exploration terminée"
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            explMessage = "Erreur pendant l'exploration : " + (e.message ?: e.javaClass.simpleName)
            log(explMessage)
        } finally {
            // 5. Retour à l'état normal : ATWS efface ATCM/ATCF/ATCRA/ATST/ATH1, puis réglages d'origine et ATSH7E0.
            try {
                if (running && linked) {
                    send("ATAR", 2000)
                    initElm("ATWS", journal = false)
                }
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {}
            val duree = (System.currentTimeMillis() - t0) / 1000
            parties.add(0, "\"dureeS\":$duree")
            if (!running || !linked) explMessage = "Liaison perdue : exploration interrompue"
            explResultats = "{" + parties.joinToString(",") + "}"
            explProgression = 100
            explEtat = "fini"
            log("Exploration finie en $duree s : " + resume.joinToString(" ; ") + " — en-tête $enTete rétabli")
        }
    }

    /** Lit une DID texte (VIN, n° de série) sur l'en-tête courant ; renvoie un objet JSON { brut, texte }. */
    private fun lireTexte(cmd: String, did: String): String {
        val rep = send(cmd, 3000)
        val msgs = ObdOutils.assembler(ObdOutils.tramesH1(rep))
        var texte: String? = null
        val prefixe = ObdOutils.hexVersOctets("62$did")
        for ((_, o) in msgs) {
            if (o.size > 3 && o.subList(0, 3) == prefixe) { texte = ObdOutils.ascii(o.drop(3)); break }
        }
        return "{\"brut\":" + ObdOutils.chaine(ObdOutils.brut(rep).take(300)) +
            ",\"texte\":" + (if (texte != null) ObdOutils.chaine(texte) else "null") + "}"
    }

    // ------------------------------------------------------------------ Décodage

    private fun codes(rep: String): List<String> {
        val out = ArrayList<String>()
        for (raw in rep.uppercase().split(Regex("[\\r\\n]+"))) {
            var l = raw.trim()
            if (l.isEmpty() || l.contains("NO DATA") || l.contains("SEARCHING")) continue
            if (l.contains(':')) l = l.substringAfter(':')
            var h = l.filter { it in '0'..'9' || it in 'A'..'F' }
            if (!h.startsWith("43")) continue
            h = h.substring(2)
            if (h.length % 4 == 2) h = h.substring(2)
            var j = 0
            while (j + 3 < h.length) {
                val v = h.substring(j, j + 4).toInt(16)
                j += 4
                if (v == 0) continue
                val c = "PCBU"[(v shr 14) and 3].toString() + ((v shr 12) and 3) + String.format(Locale.US, "%03X", v and 0xFFF)
                if (!out.contains(c)) out.add(c)
            }
        }
        return out
    }

    private fun json(): String {
        val regen = ObdOutils.regenProbable(state["papillon"], state["regime"], mb["fapTemp"])
        return ObdOutils.message(state, dtcs, mb, regen, etatTexte, boitier, cycleCourant)
    }
}
