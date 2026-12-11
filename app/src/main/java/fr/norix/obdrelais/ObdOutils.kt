package fr.norix.obdrelais

import java.util.Locale

/**
 * Fonctions pures (aucune dépendance Android) : garde-fou lecture seule, analyse des réponses ELM327,
 * décodage des DIDs Mercedes et fabrication du JSON. Testables hors appareil.
 */
object ObdOutils {

    // ------------------------------------------------------------------ Garde-fou lecture seule

    /** Seuls services autorisés vers la voiture : 01 (mesures), 03 (lire défauts), 09 (infos), 22 (lire DID), 3E (présence). */
    private val servicesAutorises = setOf("01", "03", "09", "22", "3E")

    /**
     * Vrai si la commande peut être envoyée au boîtier : commande AT (réglage du boîtier lui-même)
     * ou requête hexadécimale dont le service est dans la liste blanche. Tout le reste est refusé
     * (0x10 sessions, 0x11 reset, 0x14 effacement, 0x27, 0x2E, 0x2F, 0x31, 0x34+…).
     */
    fun commandeAutorisee(cmd: String): Boolean {
        if (cmd.any { it.code < 0x20 || it.code > 0x7E }) return false // pas de retour chariot caché ni d'octet bizarre
        val c = cmd.replace(" ", "").uppercase(Locale.US)
        if (c.isEmpty()) return false
        if (c.startsWith("AT")) return c.length > 2
        if (c.length < 2 || c.length % 2 != 0 || !c.all { estHex(it) }) return false
        return c.substring(0, 2) in servicesAutorises
    }

    // ------------------------------------------------------------------ Analyse des réponses

    fun estHex(c: Char): Boolean = c in '0'..'9' || c in 'A'..'F' || c in 'a'..'f'

    /**
     * Découpe une réponse ELM en lignes hexadécimales propres : majuscules, sans espaces,
     * sans « SEARCHING... », sans préfixe « 0: » / « 1: » des réponses multi-trames,
     * en ignorant les lignes de texte (NO DATA, CAN ERROR, STOPPED, OK, ?…).
     */
    fun lignes(rep: String?): List<String> {
        if (rep == null) return emptyList()
        val out = ArrayList<String>()
        val t = rep.uppercase(Locale.US).replace(">", "\n").replace(Regex("SEARCHING\\.*"), "\n")
        for (raw in t.split('\r', '\n')) {
            var l = raw.replace(" ", "").replace("\t", "")
            if (l.isEmpty()) continue
            val i = l.indexOf(':')
            if (i in 1..2 && l.substring(0, i).all { estHex(it) }) l = l.substring(i + 1)
            if (l.isEmpty() || !l.all { estHex(it) }) continue
            out.add(l)
        }
        return out
    }

    /** Octets d'une réponse sans en-têtes (ATH0). Les lignes de longueur impaire (ex. « 014 », taille ISO-TP) sont ignorées. */
    fun octets(rep: String?): List<Int> {
        val o = ArrayList<Int>()
        for (l in lignes(rep)) {
            if (l.length % 2 != 0) continue
            var j = 0
            while (j + 1 < l.length) { o.add(l.substring(j, j + 2).toInt(16)); j += 2 }
        }
        return o
    }

    fun hexVersOctets(h: String): List<Int> {
        val o = ArrayList<Int>()
        var j = 0
        while (j + 1 < h.length) { o.add(h.substring(j, j + 2).toInt(16)); j += 2 }
        return o
    }

    private fun indexDe(o: List<Int>, motif: List<Int>): Int {
        if (motif.isEmpty() || motif.size > o.size) return -1
        for (i in 0..(o.size - motif.size)) {
            var ok = true
            for (k in motif.indices) if (o[i + k] != motif[k]) { ok = false; break }
            if (ok) return i
        }
        return -1
    }

    /**
     * Données utiles après le préfixe de réponse positive (ex. « 410C » ou « 62242C »), alignées sur les octets.
     * Null si absent (pas de réponse, NO DATA, réponse négative 7F…).
     */
    fun donnees(rep: String?, prefixe: String): List<Int>? {
        if (rep == null) return null
        val o = octets(rep)
        val p = hexVersOctets(prefixe.uppercase(Locale.US))
        val i = indexDe(o, p)
        if (i < 0) return null
        val r = o.subList(i + p.size, o.size).toList()
        return if (r.isEmpty()) null else r
    }

    /** Code d'erreur (NRC, ex. « 31 ») si la réponse est négative « 7F <service> <NRC> », sinon null. */
    fun negatif(rep: String?, service: String): String? {
        val o = octets(rep)
        val s = service.toInt(16)
        for (i in 0 until o.size - 2) if (o[i] == 0x7F && o[i + 1] == s) return String.format(Locale.US, "%02X", o[i + 2])
        return null
    }

    /** Réponse brute sur une ligne (pour le journal). */
    fun brut(rep: String?): String =
        rep?.replace(">", "")?.trim()?.replace(Regex("\\s+"), " ")?.ifEmpty { "(vide)" } ?: "(aucune réponse)"

    fun hex(o: List<Int>): String = o.joinToString("") { String.format(Locale.US, "%02X", it and 0xFF) }

    fun hex3(v: Int): String = String.format(Locale.US, "%03X", v and 0x7FF)

    /** Texte ASCII imprimable (VIN, numéro de série). */
    fun ascii(o: List<Int>): String = o.filter { it in 0x20..0x7E }.map { it.toChar() }.joinToString("").trim()

    /** PID mode 01 pris en charge, d'après le masque de 4 octets renvoyé par 01<base> (bit de poids fort = base+1). */
    fun pidsSupportes(base: Int, masque: List<Int>): List<Int> {
        val out = ArrayList<Int>()
        for (i in 0 until 32) {
            val octet = masque.getOrNull(i / 8) ?: break
            if ((octet shr (7 - i % 8)) and 1 == 1) out.add(base + i + 1)
        }
        return out
    }

    // ------------------------------------------------------------------ Trames avec en-têtes (ATH1)

    class Trame(val id: String, val octets: List<Int>)

    /**
     * Trames d'une réponse avec en-têtes (ATH1, ATS0) : longueur impaire = identifiant 11 bits (3 chiffres),
     * longueur paire = identifiant 29 bits (8 chiffres).
     */
    fun tramesH1(rep: String?): List<Trame> {
        val out = ArrayList<Trame>()
        for (l in lignes(rep)) {
            val n = if (l.length % 2 == 1) 3 else 8
            if (l.length < n + 2) continue
            out.add(Trame(l.substring(0, n), hexVersOctets(l.substring(n))))
        }
        return out
    }

    /** Nombre de trames vues par identifiant CAN (écoute ATMA avec ATH1). */
    fun compterIds(rep: String?): LinkedHashMap<String, Int> {
        val m = LinkedHashMap<String, Int>()
        for (t in tramesH1(rep)) m[t.id] = (m[t.id] ?: 0) + 1
        return m
    }

    /** Réassemble les messages ISO-TP (octet PCI affiché avec ATH1 + ATCAF1) par identifiant de réponse. */
    fun assembler(trames: List<Trame>): LinkedHashMap<String, List<Int>> {
        val donnees = LinkedHashMap<String, ArrayList<Int>>()
        val tailles = HashMap<String, Int>()
        for (t in trames) {
            val o = t.octets
            if (o.isEmpty()) continue
            val pci = o[0]
            when (pci shr 4) {
                0 -> {
                    val n = pci and 0x0F
                    donnees[t.id] = ArrayList(o.drop(1).take(n))
                    tailles[t.id] = n
                }
                1 -> {
                    if (o.size < 2) continue
                    tailles[t.id] = ((pci and 0x0F) shl 8) or o[1]
                    donnees[t.id] = ArrayList(o.drop(2))
                }
                2 -> donnees[t.id]?.addAll(o.drop(1))
                else -> {}
            }
        }
        val out = LinkedHashMap<String, List<Int>>()
        for ((id, d) in donnees) {
            val n = tailles[id] ?: d.size
            out[id] = if (d.size > n) d.subList(0, n).toList() else d.toList()
        }
        return out
    }

    // ------------------------------------------------------------------ DIDs Mercedes (calculateur moteur 7E0)

    /** Une DID : A = o[0], B = o[1], C = o[2]… (octets après « 62 DIDh DIDl »). */
    class Did(val did: String, val cle: String, val octetsMin: Int, val formule: (List<Int>) -> Double)

    private fun ab(o: List<Int>): Int = o[0] * 256 + o[1]

    /** Liste du contrat v2 + v2.1 (B180 CDI W246 à moteur OM607, à confirmer sur B160). */
    val didsMb: List<Did> = listOf(
        Did("242C", "suieG", 2) { o -> ab(o) / 100.0 },
        Did("2542", "fapDeltaP", 2) { o -> ab(o) - 32768.0 },
        Did("2442", "fapTemp", 2) { o -> (ab(o) - 2730) / 10.0 },
        Did("2488", "heuresRegen", 2) { o -> ab(o) / 3600.0 },
        Did("2489", "dilutionHuile", 2) { o -> ab(o) / 655.0 },
        Did("2801", "railBar", 2) { o -> ab(o).toDouble() },
        Did("2806", "injectionMg", 2) { o -> ab(o) / 100.0 },
        Did("2067", "coupleNm", 2) { o -> ab(o) / 32.0 },
        Did("2401", "turboReel", 2) { o -> ab(o).toDouble() },
        Did("2402", "turboConsigne", 2) { o -> ab(o).toDouble() },
        Did("24F2", "debitAirKgh", 2) { o -> ab(o) / 10.0 },
        Did("2C04", "rapport", 1) { o -> ((o[0] and 7) - 1).toDouble() },
        Did("2006", "kilometrage", 3) { o -> (o[0] * 65536 + o[1] * 256 + o[2]).toDouble() }
    )

    /** Valeur décodée d'une réponse « 62 <DID> A B … », ou null (négative, absente, trop courte). */
    fun decoderDid(d: Did, rep: String?): Double? {
        val o = donnees(rep, "62" + d.did) ?: return null
        if (o.size < d.octetsMin) return null
        val v = d.formule(o)
        return if (v.isNaN() || v.isInfinite()) null else v
    }

    /**
     * Régénération FAP probable (contrat v2.1) : papillon < 80 % moteur tournant (normal ≈ 89,6 %),
     * ou température entrée FAP > 450 °C. Null si aucune des deux mesures n'est connue.
     */
    fun regenProbable(papillon: Double?, regime: Double?, fapTemp: Double?): Boolean? {
        if (papillon == null && fapTemp == null) return null
        if (fapTemp != null && fapTemp > 450.0) return true
        if (papillon != null && regime != null && regime > 400.0 && papillon < 80.0) return true
        return false
    }

    // ------------------------------------------------------------------ JSON

    /** Échappe une chaîne pour JSON (guillemets, antislash, caractères de contrôle). */
    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (ch in s) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch == '\b' -> sb.append("\\b")
                ch == '\u000C' -> sb.append("\\f")
                ch.code < 0x20 || ch == ' ' || ch == ' ' ->
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun chaine(s: String): String = "\"" + esc(s) + "\""

    fun nombre(v: Double): String = if (v.isNaN() || v.isInfinite()) "null" else String.format(Locale.US, "%.3f", v)

    /** Objet JSON de nombres (les valeurs non finies sont omises). */
    fun objetNombres(m: Map<String, Double>): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in m) {
            if (v.isNaN() || v.isInfinite()) continue
            if (!first) sb.append(',')
            first = false
            sb.append(chaine(k)).append(':').append(nombre(v))
        }
        return sb.append('}').toString()
    }

    /** Message WebSocket complet (contrat v2). */
    fun message(
        state: Map<String, Double>,
        defauts: List<String>?,
        mb: Map<String, Double>,
        regen: Boolean?,
        etat: String,
        boitier: String,
        cycle: Int
    ): String {
        val sb = StringBuilder("{")
        for ((k, v) in state) {
            if (v.isNaN() || v.isInfinite()) continue
            sb.append(chaine(k)).append(':').append(nombre(v)).append(',')
        }
        if (defauts != null) {
            sb.append("\"defauts\":[").append(defauts.joinToString(",") { chaine(it) }).append("],")
        }
        if (mb.isNotEmpty() || regen != null) {
            var o = objetNombres(mb)
            if (regen != null) o = o.substring(0, o.length - 1) + (if (o.length > 2) "," else "") + "\"regenProbable\":" + regen + "}"
            sb.append("\"mb\":").append(o).append(',')
        }
        sb.append("\"dispo\":{\"portes\":false,\"feux\":false},")
        sb.append("\"relais\":{\"etat\":").append(chaine(etat))
            .append(",\"boitier\":").append(chaine(boitier))
            .append(",\"cycle\":").append(cycle).append('}')
        return sb.append('}').toString()
    }
}
