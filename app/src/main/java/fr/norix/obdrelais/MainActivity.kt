package fr.norix.obdrelais

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    // --- Palette « Cockpit nuit » ---
    private val cFond = Color.parseColor("#06080C")
    private val cFond2 = Color.parseColor("#0B0F16")
    private val cSurface = Color.parseColor("#121822")
    private val cSurface2 = Color.parseColor("#1A2230")
    private val cTexte = Color.parseColor("#E8EEF6")
    private val cTexte2 = Color.parseColor("#9AA6B6")
    private val cTexte3 = Color.parseColor("#667285")
    private val cAccent = Color.parseColor("#3AD6FF")
    private val cAccentInk = Color.parseColor("#03141C")
    private val cOk = Color.parseColor("#3EE08A")
    private val cWarn = Color.parseColor("#FFB547")
    private val cDanger = Color.parseColor("#FF5D55")
    private val cGris = Color.parseColor("#7C8797")

    private val urlTableau = "http://localhost:8080/voiture.html"
    private val urlJournal = "http://localhost:8080/journal"

    private val fontMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val fontNormal: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    private val fontLight: Typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)

    // --- Vues mises à jour dynamiquement ---
    private lateinit var etatDot: GradientDrawable
    private lateinit var etatTexte: TextView
    private lateinit var etatPill: TextView
    private lateinit var boitierNom: TextView
    private lateinit var boitierAdresse: TextView
    private lateinit var badge1: TextView
    private lateinit var badge2: TextView
    private lateinit var scanBouton: TextView
    private lateinit var scanInfo: TextView
    private lateinit var listeAppareils: LinearLayout
    private lateinit var relaisBouton: TextView
    private lateinit var relaisAide: TextView

    private val found = ArrayList<Pair<String, String>>() // nom, adresse
    private val handler = Handler(Looper.getMainLooper())
    private var scanCb: ScanCallback? = null
    private var scanEnCours = false

    // ------------------------------------------------------------------ Cycle de vie

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = cFond
        window.navigationBarColor = cFond2

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(24), dp(20), dp(32))
        }

        // En-tête
        root.addView(microLabel("PASSERELLE BLUETOOTH").apply { setTextColor(cAccent) })
        root.addView(TextView(this).apply {
            text = "Relais OBD"
            textSize = 32f
            typeface = fontMedium
            setTextColor(cTexte)
            letterSpacing = -0.01f
        }, lp().apply { topMargin = dp(4) })
        root.addView(TextView(this).apply {
            text = "Le boîtier OBD envoie les données de la voiture au tableau de bord."
            textSize = 15f
            typeface = fontNormal
            setTextColor(cTexte2)
            setLineSpacing(0f, 1.15f)
        }, lp().apply { topMargin = dp(6) })

        root.addView(carteEtat(), lp().apply { topMargin = dp(20) })
        root.addView(etape1(), lp().apply { topMargin = dp(16) })
        root.addView(etape2(), lp().apply { topMargin = dp(16) })
        root.addView(etape3(), lp().apply { topMargin = dp(16) })

        root.addView(TextView(this).apply {
            text = "Le relais continue en arrière-plan (notification). Arrêtez-le en fin de trajet."
            textSize = 13f
            setTextColor(cTexte3)
            gravity = Gravity.CENTER
            setLineSpacing(0f, 1.15f)
        }, lp().apply { topMargin = dp(20) })

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            background = fondEcran()
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
        renderAppareils()
        askPermissions()
    }

    override fun onResume() {
        super.onResume()
        refreshInfo()
        RelayService.listener = { s -> runOnUiThread { majEtat(s) } }
        majEtat(RelayService.etat)
    }

    override fun onPause() {
        RelayService.listener = null
        super.onPause()
    }

    // ------------------------------------------------------------------ Construction de l'écran

    private fun carteEtat(): View {
        val carte = carte()

        val ligneHaut = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ligneHaut.addView(microLabel("ÉTAT DU RELAIS"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        etatPill = TextView(this).apply {
            textSize = 11f
            typeface = fontMedium
            letterSpacing = 0.08f
            setPadding(dp(10), dp(4), dp(10), dp(4))
        }
        ligneHaut.addView(etatPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        carte.addView(ligneHaut, lp())

        val ligneEtat = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        etatDot = GradientDrawable().apply { shape = GradientDrawable.OVAL }
        val dot = View(this).apply { background = etatDot }
        ligneEtat.addView(dot, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(14) })
        etatTexte = TextView(this).apply {
            textSize = 19f
            typeface = fontMedium
            setTextColor(cTexte)
            setLineSpacing(0f, 1.1f)
        }
        ligneEtat.addView(etatTexte, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        carte.addView(ligneEtat, lp().apply { topMargin = dp(14) })

        carte.addView(separateur(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(18); bottomMargin = dp(16)
        })

        carte.addView(microLabel("BOÎTIER CHOISI"))
        boitierNom = TextView(this).apply {
            textSize = 17f
            typeface = fontMedium
            setTextColor(cTexte)
        }
        carte.addView(boitierNom, lp().apply { topMargin = dp(6) })
        boitierAdresse = TextView(this).apply {
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(cTexte3)
        }
        carte.addView(boitierAdresse, lp().apply { topMargin = dp(2) })
        return carte
    }

    private fun etape1(): View {
        val carte = carte()
        badge1 = badge("1")
        carte.addView(enteteEtape(badge1, "Chercher le boîtier", "Contact mis, appli Car Scanner fermée."))

        scanBouton = bouton("Chercher le boîtier", primaire = false) { scan() }
        carte.addView(scanBouton, boutonLp(56).apply { topMargin = dp(18) })

        scanInfo = TextView(this).apply {
            textSize = 14f
            setTextColor(cTexte2)
            visibility = View.GONE
            setLineSpacing(0f, 1.1f)
        }
        carte.addView(scanInfo, lp().apply { topMargin = dp(12) })

        listeAppareils = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        carte.addView(listeAppareils, lp().apply { topMargin = dp(4) })
        return carte
    }

    private fun etape2(): View {
        val carte = carte()
        badge2 = badge("2")
        carte.addView(enteteEtape(badge2, "Démarrer le relais", "Relie le boîtier au tableau de bord local."))
        relaisBouton = bouton("Démarrer le relais", primaire = true) {
            if (RelayService.running) stopRelay() else startRelay()
        }
        carte.addView(relaisBouton, boutonLp(64).apply { topMargin = dp(18) })
        relaisAide = TextView(this).apply {
            textSize = 13f
            setTextColor(cTexte3)
            gravity = Gravity.CENTER
        }
        carte.addView(relaisAide, lp().apply { topMargin = dp(10) })
        return carte
    }

    private fun etape3(): View {
        val carte = carte()
        carte.addView(enteteEtape(badge("3"), "Ouvrir le tableau de bord", "Dans AA Browser (Android Auto), ouvrez cette adresse :"))

        val champ = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = pressable(panneau(cFond, Color.argb(36, 58, 214, 255), 14f), cAccent)
            isClickable = true
            isFocusable = true
            isLongClickable = true
            setOnClickListener { copierAdresse() }
            setOnLongClickListener { copierAdresse(); true }
        }
        champ.addView(TextView(this).apply {
            text = urlTableau
            textSize = 16f
            typeface = Typeface.MONOSPACE
            setTextColor(cAccent)
        })
        champ.addView(TextView(this).apply {
            text = "Appui long pour copier l'adresse"
            textSize = 12f
            setTextColor(cTexte3)
        }, lp().apply { topMargin = dp(4) })
        carte.addView(champ, lp().apply { topMargin = dp(16) })

        carte.addView(bouton("Ouvrir le tableau de bord", primaire = false) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlTableau)))
            } catch (_: Exception) {
                Toast.makeText(this, "Aucun navigateur disponible", Toast.LENGTH_LONG).show()
            }
        }, boutonLp(56).apply { topMargin = dp(12) })

        // Lien discret vers le journal de diagnostic (texte brut servi par le relais).
        carte.addView(TextView(this).apply {
            text = "Voir le journal"
            textSize = 14f
            typeface = fontMedium
            gravity = Gravity.CENTER
            setTextColor(cTexte2)
            paintFlags = paintFlags or android.graphics.Paint.UNDERLINE_TEXT_FLAG
            isClickable = true
            isFocusable = true
            background = pressable(panneau(Color.TRANSPARENT, Color.TRANSPARENT, 14f, 0), cAccent)
            setOnClickListener {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(urlJournal)))
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Aucun navigateur disponible", Toast.LENGTH_LONG).show()
                }
            }
        }, boutonLp(44).apply { topMargin = dp(8) })
        return carte
    }

    private fun renderAppareils() {
        listeAppareils.removeAllViews()
        val choisi = getSharedPreferences("obd", MODE_PRIVATE).getString("addr", null)
        for ((name, addr) in found) {
            val estChoisi = addr == choisi
            val ligne = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                val fond = if (estChoisi) panneau(Color.argb(30, 58, 214, 255), cAccent, 14f, dp(2))
                else panneau(cSurface2, Color.argb(18, 255, 255, 255), 14f)
                background = pressable(fond, cAccent)
                isClickable = true
                isFocusable = true
                setOnClickListener { choisir(name, addr) }
            }
            val textes = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            textes.addView(TextView(this).apply {
                text = name
                textSize = 16f
                typeface = fontMedium
                setTextColor(cTexte)
            })
            textes.addView(TextView(this).apply {
                text = addr
                textSize = 12f
                typeface = Typeface.MONOSPACE
                setTextColor(cTexte3)
            }, lp().apply { topMargin = dp(2) })
            ligne.addView(textes, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            ligne.addView(TextView(this).apply {
                text = if (estChoisi) "✓  Choisi" else "Choisir"
                textSize = 13f
                typeface = fontMedium
                setTextColor(if (estChoisi) cAccent else cTexte2)
            })
            listeAppareils.addView(ligne, lp().apply { topMargin = dp(8) })
        }
    }

    // ------------------------------------------------------------------ Mises à jour

    private fun refreshInfo() {
        val p = getSharedPreferences("obd", MODE_PRIVATE)
        val name = p.getString("name", null)
        val addr = p.getString("addr", null)
        if (name == null) {
            boitierNom.text = "Aucun boîtier choisi"
            boitierNom.setTextColor(cTexte2)
            boitierAdresse.text = "Étape 1 : lancez une recherche"
        } else {
            boitierNom.text = name
            boitierNom.setTextColor(cTexte)
            boitierAdresse.text = addr ?: ""
        }
        styleBadge(badge1, "1", fait = addr != null)
    }

    private fun majEtat(s: String) {
        val c = couleurEtat(s)
        etatTexte.text = s
        etatDot.setColor(c)
        etatDot.setStroke(dp(5), Color.argb(55, Color.red(c), Color.green(c), Color.blue(c)))
        etatPill.text = libelleEtat(s)
        etatPill.setTextColor(c)
        etatPill.background = panneau(Color.argb(28, Color.red(c), Color.green(c), Color.blue(c)), Color.TRANSPARENT, 999f, 0)

        val enMarche = RelayService.running
        if (enMarche) {
            relaisBouton.text = "Arrêter le relais"
            relaisBouton.setTextColor(cDanger)
            relaisBouton.background = pressable(panneau(Color.argb(30, 255, 93, 85), cDanger, 18f, dp(2)), cDanger)
            relaisAide.text = "Le relais tourne en arrière-plan"
        } else {
            relaisBouton.text = "Démarrer le relais"
            relaisBouton.setTextColor(cAccentInk)
            relaisBouton.background = pressable(panneau(cAccent, Color.TRANSPARENT, 18f, 0), Color.WHITE)
            relaisAide.text = "Le tableau de bord se remplit dès la connexion"
        }
        styleBadge(badge2, "2", fait = enMarche && c == cOk)
    }

    private fun couleurEtat(s: String): Int {
        val t = s.lowercase()
        return when {
            t.startsWith("connecté") -> cOk
            t.contains("erreur") || t.contains("impossible") || t.startsWith("aucun") -> cDanger
            t.startsWith("arrêté") -> cGris
            else -> cWarn // démarrage, connexion, initialisation, liaison perdue…
        }
    }

    private fun libelleEtat(s: String): String = when (couleurEtat(s)) {
        cOk -> "EN LIGNE"
        cDanger -> "ERREUR"
        cGris -> "ARRÊTÉ"
        else -> "EN COURS"
    }

    private fun choisir(name: String, addr: String) {
        getSharedPreferences("obd", MODE_PRIVATE).edit().putString("name", name).putString("addr", addr).apply()
        Toast.makeText(this, "Boîtier choisi : $name", Toast.LENGTH_SHORT).show()
        refreshInfo()
        renderAppareils()
    }

    private fun copierAdresse() {
        val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Adresse du tableau de bord", urlTableau))
        // Android 13+ affiche déjà sa propre confirmation.
        if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Adresse copiée", Toast.LENGTH_SHORT).show()
    }

    private fun setScanEnCours(actif: Boolean) {
        scanEnCours = actif
        scanBouton.text = if (actif) "Recherche en cours…" else "Chercher à nouveau"
        scanBouton.isEnabled = !actif
        scanBouton.alpha = if (actif) 0.6f else 1f
    }

    private fun montrerScanInfo(texte: String) {
        scanInfo.text = texte
        scanInfo.visibility = View.VISIBLE
    }

    // ------------------------------------------------------------------ Permissions / BLE / service

    private fun needed(): List<String> {
        val l = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            l.add(Manifest.permission.BLUETOOTH_SCAN); l.add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            l.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33) l.add(Manifest.permission.POST_NOTIFICATIONS)
        return l
    }

    private fun askPermissions() {
        val missing = needed().filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun hasPerms(): Boolean {
        val bt = needed().filter { !it.contains("NOTIFICATIONS") }
        return bt.all { ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED }
    }

    private fun scan() {
        if (scanEnCours) return
        if (!hasPerms()) { askPermissions(); Toast.makeText(this, "Autorisez le Bluetooth puis réessayez", Toast.LENGTH_LONG).show(); return }
        val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (ad == null || !ad.isEnabled) { Toast.makeText(this, "Activez le Bluetooth", Toast.LENGTH_LONG).show(); return }
        val sc = ad.bluetoothLeScanner ?: return
        scanCb?.let { try { sc.stopScan(it) } catch (_: Exception) {} }
        found.clear()
        renderAppareils()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.device.name ?: r.scanRecord?.deviceName ?: return
                val addr = r.device.address
                runOnUiThread {
                    if (found.none { it.second == addr }) {
                        found.add(name to addr)
                        renderAppareils()
                    }
                }
            }
        }
        scanCb = cb
        setScanEnCours(true)
        montrerScanInfo("Recherche pendant 8 s… (contact mis, Car Scanner fermé)")
        sc.startScan(cb)
        handler.postDelayed({
            try { sc.stopScan(cb) } catch (_: Exception) {}
            setScanEnCours(false)
            montrerScanInfo(if (found.isEmpty()) "Aucun boîtier trouvé. Vérifiez le contact et réessayez." else "Touchez votre boîtier (par ex. IOS-Vlink)")
        }, 8000)
    }

    private fun startRelay() {
        if (getSharedPreferences("obd", MODE_PRIVATE).getString("addr", null) == null) {
            Toast.makeText(this, "Choisissez d'abord un boîtier", Toast.LENGTH_LONG).show(); return
        }
        if (!hasPerms()) { askPermissions(); return }
        ContextCompat.startForegroundService(this, Intent(this, RelayService::class.java))
        // Le service met RelayService.running à jour ; on rafraîchit le bouton juste après.
        handler.postDelayed({ majEtat(RelayService.etat) }, 400)
    }

    private fun stopRelay() {
        startService(Intent(this, RelayService::class.java).setAction(RelayService.ACTION_STOP))
        handler.postDelayed({ majEtat(RelayService.etat) }, 400)
    }

    // ------------------------------------------------------------------ Petits outils de style

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun lp() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    private fun boutonLp(hauteurDp: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(hauteurDp))

    private fun panneau(fill: Int, stroke: Int, rayonDp: Float, strokePx: Int = dp(1)): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = rayonDp * resources.displayMetrics.density
            setColor(fill)
            if (strokePx > 0) setStroke(strokePx, stroke)
        }

    private fun pressable(contenu: Drawable, couleur: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(Color.argb(60, Color.red(couleur), Color.green(couleur), Color.blue(couleur))), contenu, null)

    /** Fond d'écran : dégradé graphite + lueur d'ambiance cyan très douce en haut. */
    private fun fondEcran(): Drawable {
        val base = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(cFond, cFond2))
        val lueur = GradientDrawable().apply {
            gradientType = GradientDrawable.RADIAL_GRADIENT
            colors = intArrayOf(Color.argb(34, 58, 214, 255), Color.argb(0, 58, 214, 255))
            gradientRadius = resources.displayMetrics.widthPixels * 0.9f
            setGradientCenter(0.85f, 0f)
        }
        return LayerDrawable(arrayOf<Drawable>(base, lueur))
    }

    private fun carte(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(20))
        background = panneau(cSurface, Color.argb(18, 255, 255, 255), 22f)
        elevation = dp(6).toFloat()
    }

    private fun separateur() = View(this).apply { setBackgroundColor(Color.argb(16, 255, 255, 255)) }

    private fun microLabel(texte: String) = TextView(this).apply {
        text = texte
        textSize = 11f
        typeface = fontMedium
        letterSpacing = 0.08f
        setTextColor(cTexte3)
    }

    private fun badge(n: String): TextView = TextView(this).apply {
        gravity = Gravity.CENTER
        textSize = 15f
        typeface = fontMedium
        fontFeatureSettings = "tnum"
        styleBadge(this, n, fait = false)
    }

    private fun styleBadge(b: TextView, n: String, fait: Boolean) {
        val c = if (fait) cOk else cAccent
        b.text = if (fait) "✓" else n
        b.setTextColor(c)
        b.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.argb(26, Color.red(c), Color.green(c), Color.blue(c)))
            setStroke(dp(1), Color.argb(110, Color.red(c), Color.green(c), Color.blue(c)))
        }
    }

    private fun enteteEtape(badge: TextView, titre: String, sousTitre: String): View {
        val ligne = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        ligne.addView(badge, LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(14) })
        val textes = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        textes.addView(TextView(this).apply {
            text = titre
            textSize = 18f
            typeface = fontMedium
            setTextColor(cTexte)
        })
        textes.addView(TextView(this).apply {
            text = sousTitre
            textSize = 14f
            typeface = fontLight
            setTextColor(cTexte2)
        }, lp().apply { topMargin = dp(2) })
        ligne.addView(textes, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return ligne
    }

    /** Gros bouton tactile (TextView cliquable : pas de style Button de la plateforme). */
    @SuppressLint("ClickableViewAccessibility")
    private fun bouton(label: String, primaire: Boolean, action: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 17f
        typeface = fontMedium
        isClickable = true
        isFocusable = true
        if (primaire) {
            setTextColor(cAccentInk)
            background = pressable(panneau(cAccent, Color.TRANSPARENT, 18f, 0), Color.WHITE)
        } else {
            setTextColor(cAccent)
            background = pressable(panneau(Color.argb(20, 58, 214, 255), Color.argb(120, 58, 214, 255), 18f), cAccent)
        }
        setOnClickListener { action() }
        // Retour d'appui discret (scale .96)
        setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(120).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
            }
            false
        }
    }
}
