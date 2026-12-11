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
    private val lents = listOf("05", "0F", "04", "42", "33", "2F", "5E")

    fun start(address: String, name: String) {
        if (running) return
        running = true
        worker = Thread {
            while (running) {
                try {
                    session(address, name)
                } catch (e: InterruptedException) {
                    break
                } catch (e: Exception) {
                    log("ERREUR : ${e.message ?: e.javaClass.simpleName}")
                    onStatus("Erreur : ${e.message ?: e.javaClass.simpleName}")
                }
                cleanup()
                if (running) {
                    onStatus("Liaison perdue, nouvelle tentative dans 4 s…")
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
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; tx = null; rx = null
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
            buf.append(String(bytes, Charsets.UTF_8))
            if (buf.indexOf(">") >= 0) replyLatch?.countDown()
        }
    }

    @Suppress("DEPRECATION")
    private fun session(address: String, name: String) {
        val mgr = ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = mgr.adapter ?: throw Exception("Bluetooth indisponible")
        if (!adapter.isEnabled) throw Exception("Bluetooth désactivé")
        val dev = adapter.getRemoteDevice(address)

        onStatus("Connexion à $name…")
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

        onStatus("Initialisation de l'ELM327…")
        for (cmd in listOf("ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0")) {
            val r = send(cmd, if (cmd == "ATZ") 8000 else 5000)
            log("$cmd → " + (r?.trim()?.replace(Regex("\\s+"), " ") ?: "(aucune réponse)"))
            Thread.sleep(80)
        }

        state.clear(); dtcs = null
        val manque = HashMap<String, Int>()
        var cycle = 0
        var vit = 0.0
        var baro = 101.3
        var map: Double? = null
        var fails = 0
        onStatus("Connecté à $name · lecture en cours")

        while (running && linked) {
            val liste = if (cycle % 5 == 0) rapides + lents else rapides
            for (pid in liste) {
                if (!running || !linked) break
                if ((manque[pid] ?: 0) >= 3) continue
                val rep = send("01$pid", 4000)
                if (cycle < 2) log("01$pid → " + (rep?.trim()?.replace(Regex("\\s+"), " ") ?: "(aucune réponse)"))
                if (rep == null) {
                    fails++
                    if (fails >= 6) throw Exception("plus de réponse du boîtier")
                    manque[pid] = (manque[pid] ?: 0) + 1
                    continue
                }
                fails = 0
                val o = octets(rep, pid)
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
            if (cycle % 25 == 0 && running && linked) {
                val r = send("03", 6000)
                if (r != null) dtcs = codes(r)
            }
            onJson(json())
            if (cycle == 0) log("Premier cycle envoyé : " + json())
            cycle++
            Thread.sleep(40)
        }
    }

    /** Envoie une commande et attend la réponse complète (terminée par « > »). Null = pas de réponse. */
    @Suppress("DEPRECATION")
    private fun send(cmd: String, timeoutMs: Long): String? {
        val g = gatt ?: return null
        val c = tx ?: return null
        if (!linked) return null
        synchronized(buf) { buf.setLength(0) }
        val latch = CountDownLatch(1)
        replyLatch = latch
        val data = (cmd + "\r").toByteArray(Charsets.UTF_8)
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
            if (!ok) return null
            if (!noResp) writeLatch.await(2, TimeUnit.SECONDS) else Thread.sleep(8)
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || !linked) return null
        return synchronized(buf) { buf.toString().replace(">", "") }
    }

    private fun octets(rep: String, pid: String): List<Int>? {
        val t = rep.uppercase().replace(Regex("SEARCHING\\.*"), "")
        if (Regex("NO DATA|UNABLE|ERROR|STOPPED|\\?").containsMatchIn(t)) return null
        val h = t.filter { it in '0'..'9' || it in 'A'..'F' }
        val i = h.indexOf("41$pid")
        if (i < 0) return null
        val r = h.substring(i + 4)
        val o = ArrayList<Int>()
        var j = 0
        while (j + 1 < r.length) { o.add(r.substring(j, j + 2).toInt(16)); j += 2 }
        return if (o.isEmpty()) null else o
    }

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
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in state) {
            if (!first) sb.append(',')
            first = false
            sb.append('"').append(k).append("\":").append(String.format(Locale.US, "%.3f", v))
        }
        dtcs?.let {
            if (!first) sb.append(',')
            sb.append("\"defauts\":[").append(it.joinToString(",") { c -> "\"$c\"" }).append(']')
        }
        return sb.append('}').toString()
    }
}
