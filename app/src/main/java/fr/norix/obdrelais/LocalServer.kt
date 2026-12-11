package fr.norix.obdrelais

import android.content.Context
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Petit serveur web local (127.0.0.1 uniquement, donc invisible depuis le réseau) :
 *  - sert le site embarqué dans l'application (dossier assets/site) ;
 *  - ouvre un WebSocket sur /ws et y diffuse les données de la voiture en JSON.
 */
class LocalServer(private val ctx: Context, private val port: Int = 8080) {

    private class Client(val socket: Socket, val out: OutputStream)

    @Volatile private var running = false
    private var server: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<Client>()
    @Volatile private var lastJson: String = "{}"
    /** Lecteur OBD courant (pour l'explorateur) ; null si aucun boîtier n'est choisi. */
    @Volatile var obd: ObdBle? = null

    fun start() {
        if (running) return
        running = true
        Thread {
            try {
                val s = ServerSocket()
                s.reuseAddress = true
                s.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
                server = s
                while (running) {
                    val c = try { s.accept() } catch (e: IOException) { break }
                    Thread { handle(c) }.apply { isDaemon = true }.start()
                }
            } catch (e: Exception) {
                RelayService.setStatus("Serveur local impossible : ${e.message}")
            }
        }.apply { isDaemon = true }.start()
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        clients.forEach { try { it.socket.close() } catch (_: Exception) {} }
        clients.clear()
    }

    fun broadcast(json: String) {
        lastJson = json
        if (clients.isEmpty()) return
        val frame = textFrame(json)
        for (c in clients) {
            try {
                synchronized(c.out) { c.out.write(frame); c.out.flush() }
            } catch (e: Exception) {
                clients.remove(c)
                try { c.socket.close() } catch (_: Exception) {}
            }
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 0
            val input = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val headers = HashMap<String, String>()
            while (true) {
                val l = readLine(input) ?: return
                if (l.isEmpty()) break
                val i = l.indexOf(':')
                if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
            }
            val path = parts[1].substringBefore('?')
            val query = parts[1].substringAfter('?', "")
            if (path == "/ws" && headers["upgrade"]?.lowercase() == "websocket") {
                websocket(sock, input, out, headers)
            } else {
                serveFile(out, path, query, headers)
                sock.close()
            }
        } catch (e: Exception) {
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun originOk(origin: String?): Boolean {
        if (origin == null) return true
        val host = origin.substringAfter("://").substringBefore('/').substringBefore(':')
        return host == "localhost" || host == "127.0.0.1" || host == "illustrious-valkyrie-25a397.netlify.app"
    }

    private fun websocket(sock: Socket, input: InputStream, out: OutputStream, h: Map<String, String>) {
        val key = h["sec-websocket-key"]
        if (key == null || !originOk(h["origin"])) {
            out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
            sock.close(); return
        }
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
        )
        out.write(
            ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray()
        )
        out.flush()
        val client = Client(sock, out)
        clients.add(client)
        try {
            synchronized(out) { out.write(textFrame(lastJson)); out.flush() }
            // On lit les trames du navigateur uniquement pour gérer fermeture et ping.
            while (running) {
                val b0 = input.read(); if (b0 < 0) break
                val b1 = input.read(); if (b1 < 0) break
                val opcode = b0 and 0x0F
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = ((input.read() shl 8) or input.read()).toLong()
                else if (len == 127L) { len = 0; repeat(8) { len = (len shl 8) or input.read().toLong() } }
                val masked = (b1 and 0x80) != 0
                val mask = ByteArray(4)
                if (masked) readFully(input, mask)
                val payload = ByteArray(len.toInt().coerceIn(0, 65536))
                readFully(input, payload)
                if (masked) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                if (opcode == 8) break
                if (opcode == 9) synchronized(out) { out.write(byteArrayOf(0x8A.toByte(), payload.size.toByte())); out.write(payload); out.flush() }
            }
        } catch (_: Exception) {
        } finally {
            clients.remove(client)
            try { sock.close() } catch (_: Exception) {}
        }
    }

    private fun serveFile(out: OutputStream, rawPath: String, query: String, headers: Map<String, String>) {
        var path = rawPath
        if (path == "/api/explorer") {
            val lancer = query.split('&').any { it == "lancer=1" }
            // Lancement refusé depuis une page d'un autre site (seules les pages locales peuvent le demander).
            // Une simple balise <img src=".../api/explorer?lancer=1"> d'un autre site n'envoie pas d'Origin :
            // Chrome / WebView envoient alors Sec-Fetch-Site « cross-site » (ou « same-site » pour un autre port local).
            val site = headers["sec-fetch-site"]
            if (lancer && (!originOk(headers["origin"]) || (site != null && site != "same-origin" && site != "none"))) {
                respond(out, 403, "text/plain; charset=utf-8", "Origine refusée".toByteArray()); return
            }
            val o = obd
            val body = o?.explorateur(lancer)
                ?: "{\"etat\":\"inactif\",\"progression\":0,\"resultats\":{},\"message\":\"Relais non connecté au boîtier\"}"
            respond(out, 200, "application/json; charset=utf-8", body.toByteArray(Charsets.UTF_8)); return
        }
        if (path == "/api/etat") {
            respond(out, 200, "application/json; charset=utf-8", lastJson.toByteArray()); return
        }
        if (path == "/journal") {
            respond(out, 200, "text/plain; charset=utf-8", ("Relais OBD — état : " + RelayService.etat + "\n\n" + Journal.texte()).toByteArray()); return
        }
        if (path == "/") path = "/index.html"
        if (path.contains("..")) { respond(out, 400, "text/plain", "Requête invalide".toByteArray()); return }
        val bytes = try {
            ctx.assets.open("site" + path).use { it.readBytes() }
        } catch (e: Exception) {
            respond(out, 404, "text/plain; charset=utf-8", "Introuvable".toByteArray()); return
        }
        respond(out, 200, mime(path), bytes)
    }

    private fun mime(p: String): String = when (p.substringAfterLast('.').lowercase()) {
        "html" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js" -> "text/javascript; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "png" -> "image/png"
        "svg" -> "image/svg+xml"
        else -> "application/octet-stream"
    }

    private fun respond(out: OutputStream, code: Int, type: String, body: ByteArray) {
        val msg = when (code) { 200 -> "OK"; 400 -> "Bad Request"; 403 -> "Forbidden"; 404 -> "Not Found"; else -> "Error" }
        out.write(
            ("HTTP/1.1 $code $msg\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n" +
                "Cache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray()
        )
        out.write(body)
        out.flush()
    }

    private fun textFrame(text: String): ByteArray {
        val data = text.toByteArray(Charsets.UTF_8)
        val bos = ByteArrayOutputStream()
        bos.write(0x81)
        when {
            data.size < 126 -> bos.write(data.size)
            data.size < 65536 -> { bos.write(126); bos.write(data.size shr 8); bos.write(data.size and 0xFF) }
            else -> { bos.write(127); for (i in 7 downTo 0) bos.write(((data.size.toLong() shr (8 * i)) and 0xFF).toInt()) }
        }
        bos.write(data)
        return bos.toByteArray()
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) throw IOException("fin de flux")
            n += r
        }
    }
}
