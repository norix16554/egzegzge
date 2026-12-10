package fr.norix.obdrelais

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat

@SuppressLint("MissingPermission")
class MainActivity : Activity() {

    private lateinit var info: TextView
    private lateinit var status: TextView
    private lateinit var list: ListView
    private lateinit var adapter: ArrayAdapter<String>
    private val found = ArrayList<Pair<String, String>>() // nom, adresse
    private val handler = Handler(Looper.getMainLooper())
    private var scanCb: ScanCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        root.addView(TextView(this).apply { text = "Relais OBD"; textSize = 24f })
        info = TextView(this).apply { textSize = 15f }
        root.addView(info)
        status = TextView(this).apply { textSize = 16f; setPadding(0, pad / 2, 0, pad / 2) }
        root.addView(status)

        root.addView(button("1. Chercher le boîtier") { scan() })
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, ArrayList<String>())
        list = ListView(this).apply { this.adapter = this@MainActivity.adapter }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        list.setOnItemClickListener { _, _, i, _ ->
            val (name, addr) = found[i]
            getSharedPreferences("obd", MODE_PRIVATE).edit().putString("name", name).putString("addr", addr).apply()
            Toast.makeText(this, "Boîtier choisi : $name", Toast.LENGTH_SHORT).show()
            refreshInfo()
        }
        root.addView(button("2. Démarrer le relais") { startRelay() })
        root.addView(button("Ouvrir le tableau de bord") {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://localhost:8080/voiture.html")))
        })
        root.addView(button("Arrêter le relais") {
            startService(Intent(this, RelayService::class.java).setAction(RelayService.ACTION_STOP))
        })
        root.addView(TextView(this).apply {
            textSize = 13f
            text = "Dans AA Browser, ouvrez :\nhttp://localhost:8080/voiture.html"
            setPadding(0, pad / 2, 0, 0)
        })
        setContentView(root)
        askPermissions()
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { action() }
    }

    override fun onResume() {
        super.onResume()
        refreshInfo()
        RelayService.listener = { s -> runOnUiThread { status.text = s } }
        status.text = RelayService.status
    }

    override fun onPause() {
        RelayService.listener = null
        super.onPause()
    }

    private fun refreshInfo() {
        val p = getSharedPreferences("obd", MODE_PRIVATE)
        val name = p.getString("name", null)
        info.text = if (name == null) "Aucun boîtier choisi." else "Boîtier choisi : $name"
    }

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
        if (!hasPerms()) { askPermissions(); Toast.makeText(this, "Autorisez le Bluetooth puis réessayez", Toast.LENGTH_LONG).show(); return }
        val ad = (getSystemService(BLUETOOTH_SERVICE) as BluetoothManager).adapter
        if (ad == null || !ad.isEnabled) { Toast.makeText(this, "Activez le Bluetooth", Toast.LENGTH_LONG).show(); return }
        val sc = ad.bluetoothLeScanner ?: return
        scanCb?.let { try { sc.stopScan(it) } catch (_: Exception) {} }
        found.clear(); adapter.clear()
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, r: ScanResult) {
                val name = r.device.name ?: r.scanRecord?.deviceName ?: return
                if (found.any { it.second == r.device.address }) return
                found.add(name to r.device.address)
                adapter.add("$name  (${r.device.address})")
            }
        }
        scanCb = cb
        status.text = "Recherche pendant 8 s… (contact mis, Car Scanner fermé)"
        sc.startScan(cb)
        handler.postDelayed({
            try { sc.stopScan(cb) } catch (_: Exception) {}
            status.text = if (found.isEmpty()) "Aucun boîtier trouvé" else "Touchez votre boîtier (par ex. IOS-Vlink)"
        }, 8000)
    }

    private fun startRelay() {
        if (getSharedPreferences("obd", MODE_PRIVATE).getString("addr", null) == null) {
            Toast.makeText(this, "Choisissez d'abord un boîtier", Toast.LENGTH_LONG).show(); return
        }
        if (!hasPerms()) { askPermissions(); return }
        ContextCompat.startForegroundService(this, Intent(this, RelayService::class.java))
    }
}
