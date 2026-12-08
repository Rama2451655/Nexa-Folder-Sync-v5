package com.triovision.foldersync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.format.Formatter
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AutoSyncWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        if (!SourceSyncConfig.isAutoSyncEnabled(ctx)) return Result.success()
        if (UploadHub.running) return Result.retry()   // a manual sync is already using the connection

        val core = Core.get(ctx)
        if (!core.auth.isSignedIn()) return Result.success()

        val sourceRaw = SourceSyncConfig.getSourcePath(ctx)
        val sourceRoot = SourceSyncConfig.resolveSourceDir(sourceRaw)
        if (!sourceRoot.exists() || !sourceRoot.isDirectory) {
            UploadHub.message = "Auto-Sync: Source folder not found (${sourceRoot.absolutePath})"
            return Result.success()
        }

        val destRoot = SourceSyncConfig.getDestPath(ctx)

        return try {
            val summary = runIncrementalSourceSync(ctx, core.graph, sourceRoot, destRoot)
            if (summary != null) {
                UploadHub.finishedClean = true
                UploadHub.message = summary
                UploadHub.addLog(listOf(summary))
                UploadHub.postSuccessEvent("Auto-Sync Complete", summary)
                notifyAutoSync(ctx, summary)
            }
            Result.success()
        } catch (e: NotSignedInException) {
            UploadHub.message = "Auto-Sync paused: please sign in to OneDrive."
            Result.failure()
        } catch (e: Exception) {
            UploadHub.addLog(listOf("Auto-Sync retry scheduled: ${e.message}"))
            Result.retry()
        }
    }

    companion object {
        private const val PERIODIC_WORK = "nexa_auto_source_sync_periodic"
        private const val IMMEDIATE_WORK = "nexa_auto_source_sync_now"
        private const val CH_AUTO = "nexa_auto_sync_high"

        fun schedule(context: Context) {
            val appCtx = context.applicationContext
            if (!SourceSyncConfig.isAutoSyncEnabled(appCtx)) {
                cancel(appCtx)
                return
            }
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()

            val periodic = PeriodicWorkRequestBuilder<AutoSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()

            WorkManager.getInstance(appCtx).enqueueUniquePeriodicWork(
                PERIODIC_WORK,
                ExistingPeriodicWorkPolicy.UPDATE,
                periodic
            )
            triggerNow(appCtx)
            SourceWatcher.start(appCtx)
        }

        fun triggerNow(context: Context) {
            val appCtx = context.applicationContext
            if (!SourceSyncConfig.isAutoSyncEnabled(appCtx)) return
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val immediate = OneTimeWorkRequestBuilder<AutoSyncWorker>()
                .setConstraints(constraints)
                .build()
            WorkManager.getInstance(appCtx).enqueueUniqueWork(
                IMMEDIATE_WORK,
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                immediate
            )
        }

        fun cancel(context: Context) {
            val appCtx = context.applicationContext
            WorkManager.getInstance(appCtx).cancelUniqueWork(PERIODIC_WORK)
            WorkManager.getInstance(appCtx).cancelUniqueWork(IMMEDIATE_WORK)
            SourceWatcher.stop(appCtx)
        }

        /**
         * Scans [sourceRoot] recursively:
         * 1. Creates any newly created local folders in OneDrive under [destRoot].
         * 2. Detects any new images/files OR updated/modified images/files inside already existing
         *    folders (via `remotePath|size|lastModified` fingerprint) and uploads/replaces them in OneDrive.
         */
        suspend fun runIncrementalSourceSync(
            ctx: Context,
            graph: GraphClient,
            sourceRoot: File,
            destRoot: String
        ): String? = coroutineScope {
            val remoteDirs = ConcurrentHashMap.newKeySet<String>()
            val allLocalFiles = ConcurrentLinkedQueue<Triple<File, String, String>>() // file, remotePath, fingerprint

            var prefix = ""
            for (part in destRoot.split('/').filter { it.isNotEmpty() }) {
                prefix = joinPath(prefix, part)
                remoteDirs.add(prefix)
            }

            fun walk(dir: File, currentRemote: String) {
                remoteDirs.add(currentRemote)
                val children = dir.listFiles() ?: return
                for (child in children) {
                    if (child.name.startsWith(".")) continue
                    val target = joinPath(currentRemote, sanitizeName(child.name))
                    if (child.isDirectory) {
                        walk(child, target)
                    } else if (child.isFile && child.length() > 0L) {
                        val fp = "$target|${child.length()}|${child.lastModified()}"
                        allLocalFiles.add(Triple(child, target, fp))
                    }
                }
            }

            // Blocking disk work belongs on the IO pool, not the small CPU pool.
            withContext(Dispatchers.IO) { walk(sourceRoot, destRoot) }

            // One lookup table for the whole run (was: one SharedPreferences read per file).
            val synced = SourceSyncConfig.loadSyncedFingerprints(ctx)

            // 1. Create only folders that were not created on an earlier run (level-by-level batch).
            val newDirs = remoteDirs.filter { it.isNotEmpty() && "D|$it" !in synced }
            if (newDirs.isNotEmpty()) {
                val levels = newDirs.groupBy { d -> d.count { it == '/' } }.toSortedMap()
                val dirGate = Semaphore(10)
                for ((_, level) in levels) {
                    coroutineScope {
                        for (chunk in level.chunked(20)) {
                            launch { dirGate.withPermit { graph.ensureFolders(chunk) } }
                        }
                    }
                }
                SourceSyncConfig.markFilesSynced(ctx, newDirs.map { "D|$it" })
            }

            // 2. Upload any new file OR any updated file whose size/lastModified changed
            val toUpload = allLocalFiles.toList().filterNot { it.third in synced }
            if (toUpload.isEmpty()) return@coroutineScope null

            // 3. Stream new & updated files directly to OneDrive in parallel (16 lanes, conflictBehavior=replace)
            val uploadedCount = AtomicInteger(0)
            val uploadedBytes = AtomicLong(0L)
            val newlySyncedFps = ConcurrentLinkedQueue<String>()
            val nextIdx = AtomicInteger(0)

            coroutineScope {
                repeat(minOf(16, toUpload.size)) {
                    launch(Dispatchers.IO) {
                        while (true) {
                            val i = nextIdx.getAndIncrement()
                            if (i >= toUpload.size) break
                            val (file, remotePath, fp) = toUpload[i]
                            try {
                                graph.uploadFile(ctx.contentResolver, Uri.fromFile(file), file.length(), remotePath) {
                                    uploadedBytes.addAndGet(it)
                                }
                                uploadedCount.incrementAndGet()
                                newlySyncedFps.add(fp)
                            } catch (e: Exception) {
                                UploadHub.addLog(listOf("Auto-Sync failed for $remotePath: ${e.message}"))
                            }
                        }
                    }
                }
            }

            SourceSyncConfig.markFilesSynced(ctx, newlySyncedFps.toList())
            val count = uploadedCount.get()
            if (count == 0) return@coroutineScope null
            val bytesStr = Formatter.formatFileSize(ctx, uploadedBytes.get())
            "✓ Auto-Synced $count new/updated file(s) ($bytesStr) from ${sourceRoot.name} → OneDrive/$destRoot"
        }

        private fun notifyAutoSync(ctx: Context, text: String) {
            val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
            nm.createNotificationChannel(
                android.app.NotificationChannel(
                    CH_AUTO,
                    "Auto-Sync updates",
                    android.app.NotificationManager.IMPORTANCE_HIGH
                )
            )
            val n = NotificationCompat.Builder(ctx, CH_AUTO)
                .setSmallIcon(R.drawable.ic_cloud_upload)
                .setContentTitle("Nexa Folder Sync")
                .setContentText(text)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .build()
            try {
                NotificationManagerCompat.from(ctx).notify(99, n)
            } catch (_: SecurityException) {
            }
        }
    }
}

/** Watches MediaStore for newly added or updated photos/videos/folders and triggers sync after 2s debounce. */
object SourceWatcher {
    private var observer: ContentObserver? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var debounceJob: Job? = null

    @Synchronized
    fun start(context: Context) {
        if (observer != null) return
        val appCtx = context.applicationContext
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                debounceJob?.cancel()
                debounceJob = scope.launch {
                    delay(4000)
                    AutoSyncWorker.triggerNow(appCtx)
                }
            }
        }
        try {
            appCtx.contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, obs)
            appCtx.contentResolver.registerContentObserver(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, obs)
            appCtx.contentResolver.registerContentObserver(MediaStore.Files.getContentUri("external"), true, obs)
            observer = obs
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun stop(context: Context) {
        observer?.let {
            try {
                context.applicationContext.contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        observer = null
        debounceJob?.cancel()
    }
}

class BootSyncReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED && SourceSyncConfig.isAutoSyncEnabled(context)) {
            AutoSyncWorker.schedule(context)
        }
    }
}
