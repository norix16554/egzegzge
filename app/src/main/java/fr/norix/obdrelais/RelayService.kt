package fr.norix.obdrelais

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/** Service au premier plan : garde la liaison avec le boîtier et le serveur local actifs, écran éteint. */
class RelayService : Service() {

    companion object {
        const val ACTION_STOP = "fr.norix.obdrelais.STOP"
        @Volatile var etat: String = "Arrêté"
        @Volatile var running: Boolean = false
        @Volatile var listener: ((String) -> Unit)? = null

        fun setStatus(s: String) {
            if (s != etat) Journal.add("État : $s")
            etat = s
            listener?.invoke(s)
        }
    }

    private var server: LocalServer? = null
    private var ble: ObdBle? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRelay()
            stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, 1, notification("Démarrage…"),
            if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        )
        if (!running) {
            running = true
            val prefs = getSharedPreferences("obd", MODE_PRIVATE)
            val addr = prefs.getString("addr", null)
            val name = prefs.getString("name", null) ?: "le boîtier"
            val srv = LocalServer(applicationContext)
            server = srv
            srv.start()
            if (addr == null) {
                update("Aucun boîtier choisi : ouvrez l'application et cherchez-le")
            } else {
                val b = ObdBle(applicationContext, { json -> srv.broadcast(json) }, { s -> update(s) })
                ble = b
                srv.obd = b
                b.start(addr, name)
            }
        }
        return START_STICKY
    }

    private fun update(s: String) {
        setStatus(s)
        try { getSystemService(NotificationManager::class.java).notify(1, notification(s)) } catch (_: Exception) {}
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel("obd") == null) {
            nm.createNotificationChannel(NotificationChannel("obd", "Relais OBD", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RelayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, "obd")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Relais OBD")
            .setContentText(text)
            .setContentIntent(open)
            .addAction(0, "Arrêter", stop)
            .setOngoing(true)
            .build()
    }

    private fun stopRelay() {
        ble?.stop(); ble = null
        server?.stop(); server = null
        running = false
        setStatus("Arrêté")
    }

    override fun onDestroy() {
        stopRelay()
        super.onDestroy()
    }
}
