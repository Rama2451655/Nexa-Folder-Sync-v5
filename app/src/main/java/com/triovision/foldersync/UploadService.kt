package com.triovision.foldersync

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Runs the upload as a foreground service: it keeps going with the screen off, when you switch
 * to another app, or when you swipe the app away. Progress shows in the notification.
 */
class UploadService : Service() {

    companion object {
        const val ACTION_CANCEL = "com.triovision.foldersync.CANCEL"
        private const val CH_PROGRESS = "upload_progress"
        private const val CH_DONE = "upload_done_high"
        private const val ID_PROGRESS = 42
        private const val ID_DONE = 43
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Suppress("DEPRECATION")
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            job?.cancel()
            return START_NOT_STICKY
        }
        if (job?.isActive == true) return START_NOT_STICKY

        createChannels()
        ServiceCompat.startForeground(
            this, ID_PROGRESS, buildProgress("Preparing…", 0, true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val dest = SourceSyncConfig.getDestPath(this)
        prefs.edit().putString("dest", dest).apply()
        val skip = SourceSyncConfig.isSkipExisting(this)
        job = scope.launch { runUpload(dest, skip) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.coroutineContext[Job]?.cancel()
        releaseLocks()
        super.onDestroy()
    }

    // ---------------- the upload ----------------

    private suspend fun runUpload(dest: String, skip: Boolean) {
        val hub = UploadHub
        val core = Core.get(this)
        val sels = SelectionStore.prune(SelectionStore.load(this))
        val up = Uploader(contentResolver, core.graph, skip)
        hub.uploader = up
        acquireLocks()

        val t0 = SystemClock.elapsedRealtime()
        val ticker = scope.launch {
            var lastBytes = 0L
            var lastT = t0
            var smooth = 0.0
            var tick = 0
            while (isActive) {
                delay(200)
                val now = SystemClock.elapsedRealtime()
                val done = up.doneBytes.get()
                val dt = (now - lastT) / 1000.0
                if (dt > 0) {
                    val inst = (done - lastBytes) / dt
                    smooth = if (smooth == 0.0) inst else smooth * 0.7 + inst * 0.3
                    lastBytes = done
                    lastT = now
                }
                hub.speed = smooth
                drainLogs(up)
                // Android drops/lags when a notification is updated more than a few times a second.
                if (++tick % 5 == 0) updateNotification(up, hub.plan, smooth)
            }
        }

        var message: String
        var clean = false
        try {
            val p = up.scan(sels, dest)
            hub.plan = p
            if (p.files.isEmpty()) {
                message = if (up.failed.get() > 0)
                    "Nothing uploaded: ${up.failed.get()} folder(s) could not be read. Pick the folders again."
                else "Nothing uploaded: no files found in the selected folders."
            } else {
                hub.addLog(listOf("Uploading ${p.files.size} files (${Formatter.formatFileSize(this, p.totalBytes)}) in ${p.dirs.size} folders to OneDrive/$dest"))
                up.run(p)
                val secs = (SystemClock.elapsedRealtime() - t0) / 1000.0
                val avg = if (secs > 0) up.doneBytes.get() / secs else 0.0
                hub.speed = avg
                val uploaded = up.doneFiles.get() - up.skipped.get()
                val failed = up.failed.get()
                clean = failed == 0 && up.doneFiles.get() == p.files.size && up.verifiedFiles.get() == p.files.size
                val currentFolderLabel = sels.joinToString(", ") { it.name }.ifEmpty {
                    SourceSyncConfig.resolveSourceDir(SourceSyncConfig.getSourcePath(this)).name
                }
                val isFirstInPath = SourceSyncConfig.recordFolderUploadAndCheckFirst(this, currentFolderLabel, dest)
                val prevFolder = SourceSyncConfig.getPreviousUploadedFolder(this)
                val targetLabel = if (dest.isEmpty()) "OneDrive (root)" else "OneDrive/$dest"
                val firstFolderNote = if (isFirstInPath) {
                    "First folder uploaded in $targetLabel."
                } else {
                    val prevLabel = if (prevFolder.isNotEmpty()) prevFolder else "earlier folder"
                    "Not first folder in $targetLabel (last uploaded folder: $prevLabel)."
                }
                message = if (clean) {
                    "✓ Verified in OneDrive: ${up.verifiedFiles.get()} file(s) from folder “$currentFolderLabel” in $targetLabel (${formatTime(secs)}). " +
                        "$firstFolderNote Monitored folders cleared."
                } else {
                    "Finished with problems: $uploaded uploaded, $failed failed. Tap Sync Now to retry."
                }
            }
        } catch (e: CancellationException) {
            message = "Cancelled. ${up.doneFiles.get()} done, ${up.failed.get()} failed."
        } catch (e: NotSignedInException) {
            message = "Stopped: session expired. Sign in again, then tap Sync Now."
        } catch (e: Exception) {
            message = "Upload stopped: ${e.message}"
        } finally {
            ticker.cancel()
            drainLogs(up)
            releaseLocks()
        }

        // Clear Monitored Folders immediately after successful upload so the list is empty
        if (clean) {
            SelectionStore.save(this, emptyList())
            hub.postSuccessEvent("Upload Complete", message)
        }
        hub.finishedClean = clean
        hub.message = message
        hub.running = false
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        notifyDone(message)
        stopSelf()
    }

    private fun drainLogs(up: Uploader) {
        val out = ArrayList<String>()
        while (true) out.add(up.logs.poll() ?: break)
        UploadHub.addLog(out)
    }

    // ---------------- notifications ----------------

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_PROGRESS, "Upload progress", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(
            NotificationChannel(CH_DONE, "Upload completed", NotificationManager.IMPORTANCE_HIGH).apply {
                enableVibration(true)
            }
        )
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun buildProgress(text: String, permille: Int, indeterminate: Boolean): Notification {
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, UploadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CH_PROGRESS)
            .setSmallIcon(R.drawable.ic_cloud_upload)
            .setContentTitle("Syncing to OneDrive")
            .setContentText(text)
            .setProgress(1000, permille, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppIntent())
            .addAction(0, "Cancel", cancel)
            .build()
    }

    private fun updateNotification(up: Uploader, plan: Uploader.Plan?, speed: Double) {
        val n = if (plan == null) {
            buildProgress(if (up.scanned.get() > 0) "Scanning… ${up.scanned.get()} files found" else "Scanning folders…", 0, true)
        } else {
            val total = plan.totalBytes
            val done = up.doneBytes.get()
            val processed = up.doneFiles.get() + up.failed.get()
            val permille = if (total > 0) (done * 1000 / total).toInt() else processed * 1000 / maxOf(1, plan.files.size)
            val remaining = total - done
            val eta = if (speed > 1.0 && remaining > 0) " · ETA ${formatTime(remaining / speed)}" else ""
            val text = "$processed / ${plan.files.size} files · ${Formatter.formatFileSize(this, speed.toLong())}/s$eta"
            buildProgress(text, permille.coerceIn(0, 1000), false)
        }
        try {
            NotificationManagerCompat.from(this).notify(ID_PROGRESS, n)
        } catch (_: SecurityException) {
        }
    }

    private fun notifyDone(message: String) {
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(R.drawable.ic_cloud_upload)
            .setContentTitle("Nexa Folder Sync")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent())
            .build()
        try {
            NotificationManagerCompat.from(this).notify(ID_DONE, n)
        } catch (_: SecurityException) {
        }
    }

    // ---------------- keep CPU / Wi-Fi awake while the screen is off ----------------

    private fun acquireLocks() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "foldersync:upload").apply {
                setReferenceCounted(false)
                acquire(8 * 60 * 60 * 1000L)
            }
            @Suppress("DEPRECATION")
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "foldersync:upload").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        wakeLock = null
        wifiLock = null
    }
}
