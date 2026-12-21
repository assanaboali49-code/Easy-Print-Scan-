package com.easyprintscan.app.ftp

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.easyprintscan.app.MainActivity
import com.easyprintscan.app.R
import com.easyprintscan.app.storage.AppPrefs
import com.easyprintscan.app.util.NetworkUtils
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

object FtpEvents {
    @Volatile
    var isRunning: Boolean = false

    val stateListeners = CopyOnWriteArrayList<(Boolean) -> Unit>()
    val logListeners = CopyOnWriteArrayList<(String) -> Unit>()
    val fileListeners = CopyOnWriteArrayList<(File) -> Unit>()

    fun notifyState(running: Boolean) {
        isRunning = running
        stateListeners.forEach { it(running) }
    }

    fun notifyLog(msg: String) {
        logListeners.forEach { it(msg) }
    }

    fun notifyFile(file: File) {
        fileListeners.forEach { it(file) }
    }
}

class FtpServerService : Service() {

    companion object {
        const val ACTION_START = "com.easyprintscan.app.action.START_FTP"
        const val ACTION_STOP = "com.easyprintscan.app.action.STOP_FTP"
        private const val CHANNEL_ID = "eps_ftp_channel"
        private const val NOTIF_ID = 1001
    }

    private var server: EmbeddedFtpServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopFtp()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                val prefs = AppPrefs(this)
                val cfg = prefs.getFtpConfig()
                val ip = NetworkUtils.getLocalIpv4Address()
                startForeground(NOTIF_ID, buildNotification("FTP يعمل: $ip:${cfg.port}"))
                startFtp(prefs)
                return START_STICKY
            }
        }
    }

    private fun startFtp(prefs: AppPrefs) {
        if (server?.isRunning() == true) return
        acquireLocks()
        val cfg = prefs.getFtpConfig()
        val ftpServer = EmbeddedFtpServer(
            rootDir = prefs.getScansDir(),
            config = cfg,
            onLog = { FtpEvents.notifyLog(it) },
            onFileReceived = { file ->
                FtpEvents.notifyFile(file)
                showFileReceivedToastNotification(file)
            }
        )
        server = ftpServer
        ftpServer.start()
        FtpEvents.notifyState(true)
    }

    private fun stopFtp() {
        server?.stop()
        server = null
        releaseLocks()
        FtpEvents.notifyState(false)
    }

    private fun acquireLocks() {
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "EasyPrintScan:FtpWakeLock").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "EasyPrintScan:FtpWifiLock").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
        wifiLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, FtpServerService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_scan)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "إيقاف", stopIntent)
            .build()
    }

    private fun showFileReceivedToastNotification(file: File) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val openIntent = PendingIntent.getActivity(
            this, 2, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_file_pdf)
            .setContentTitle("وصل ملف Scan جديد")
            .setContentText("${file.name} (${NetworkUtils.formatFileSize(file.length())})")
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        nm.notify((System.currentTimeMillis() and 0x7FFF).toInt(), notif)
    }

    override fun onDestroy() {
        stopFtp()
        super.onDestroy()
    }
}
