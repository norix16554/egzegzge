package fr.norix.obdrelais

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Journal de diagnostic (200 dernières lignes), lisible sur http://localhost:8080/journal */
object Journal {
    private val lignes = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.FRANCE)

    @Synchronized fun add(m: String) {
        lignes.addLast(fmt.format(Date()) + "  " + m)
        while (lignes.size > 200) lignes.removeFirst()
    }

    @Synchronized fun texte(): String = if (lignes.isEmpty()) "Journal vide : démarrez le relais." else lignes.joinToString("\n")
}
