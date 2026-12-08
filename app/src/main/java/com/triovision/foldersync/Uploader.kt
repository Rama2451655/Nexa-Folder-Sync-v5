package com.triovision.foldersync

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One upload run. Scans the selected folders in parallel, creates every remote folder up front
 * (batched), then pushes many files at once: small files on many parallel connections, big files
 * in chunked sessions on a few more. Create a new instance for each run.
 */
class Uploader(
    private val resolver: ContentResolver,
    private val graph: GraphClient,
    private val skipExisting: Boolean
) {
    class FileItem(val uri: Uri, val size: Long, val remote: String, val modified: Long)
    class Plan(val files: List<FileItem>, val dirs: Set<String>, val totalBytes: Long)

    companion object {
        private const val TINY_WORKERS = 16     // < 4 MB
        private const val MEDIUM_WORKERS = 6    // 4 - 60 MB, single streaming PUT
        private const val LARGE_WORKERS = 3     // > 60 MB, chunked session
    }

    // Live numbers read by the UI.
    @Volatile var stage: String = ""
    val scanned = AtomicInteger()
    val doneBytes = AtomicLong()
    val doneFiles = AtomicInteger()
    val failed = AtomicInteger()
    val verifiedFiles = AtomicInteger()
    val skipped = AtomicInteger()
    val logs = ConcurrentLinkedQueue<String>()

    private val files = ConcurrentLinkedQueue<FileItem>()
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val remoteInfo = ConcurrentHashMap<String, RemoteFile>()
    private val uploaded = ConcurrentLinkedQueue<FileItem>()
    private val scanGate = Semaphore(16)

    // ---------------- 1. scan ----------------

    suspend fun scan(sels: List<Sel>, dest: String): Plan = withContext(Dispatchers.IO) {
        stage = "Scanning folders…"
        var prefix = ""
        for (part in dest.split('/').filter { it.isNotEmpty() }) {
            prefix = joinPath(prefix, part)
            dirs.add(prefix)
        }
        val destLastSegment = dest.substringAfterLast('/', "")
        coroutineScope {
            for (s in sels) {
                val cleanName = sanitizeName(s.name)
                val remote = if (dest.isNotEmpty() && destLastSegment.equals(cleanName, ignoreCase = true)) {
                    dest
                } else {
                    joinPath(dest, cleanName)
                }
                if (s.tree == "file") {
                    launch { walkFile(File(s.docId), remote) }
                } else {
                    val tree = Uri.parse(s.tree)
                    launch { walk(tree, s.docId, remote) }
                }
            }
        }
        val list = files.toList()
        Plan(list, HashSet(dirs), list.sumOf { it.size })
    }

    private suspend fun walk(tree: Uri, docId: String, remoteDir: String) {
        dirs.add(remoteDir)
        val children = try {
            scanGate.withPermit { LocalFs.list(resolver, tree, docId) }
        } catch (e: java.io.IOException) {
            failed.incrementAndGet()
            logs.add("FAILED to read folder $remoteDir: ${e.message}")
            return
        }
        coroutineScope {
            for (c in children) {
                val path = joinPath(remoteDir, sanitizeName(c.name))
                if (c.isDir) {
                    launch { walk(tree, c.docId, path) }
                } else if (seen.add(path)) {
                    files.add(FileItem(LocalFs.docUri(tree, c.docId), c.size, path, c.modified))
                    scanned.incrementAndGet()
                }
            }
        }
    }

    /** Internal-storage folder (picked with tick boxes): plain File access. */
    private suspend fun walkFile(dir: File, remoteDir: String) {
        dirs.add(remoteDir)
        val children = dir.listFiles()
        if (children == null) {
            failed.incrementAndGet()
            logs.add("FAILED to read folder $remoteDir: no access")
            return
        }
        coroutineScope {
            for (c in children) {
                val path = joinPath(remoteDir, sanitizeName(c.name))
                if (c.isDirectory) {
                    launch { walkFile(c, path) }
                } else if (c.isFile && seen.add(path)) {
                    files.add(FileItem(Uri.fromFile(c), c.length(), path, c.lastModified()))
                    scanned.incrementAndGet()
                }
            }
        }
    }

    // ---------------- 2. upload ----------------

    suspend fun run(plan: Plan) {
        if (skipExisting) {
            stage = "Comparing with OneDrive…"
            loadRemoteInfo(plan)
        }
        stage = "Creating folders…"
        createFolders(plan.dirs)

        stage = "Uploading…"
        val tiny = plan.files.filter { it.size < GraphClient.TINY_LIMIT }
        val medium = plan.files.filter { it.size >= GraphClient.TINY_LIMIT && it.size <= GraphClient.SIMPLE_LIMIT }
            .sortedByDescending { it.size }
        val large = plan.files.filter { it.size > GraphClient.SIMPLE_LIMIT }.sortedByDescending { it.size }
        coroutineScope {
            workers(tiny, TINY_WORKERS)
            workers(medium, MEDIUM_WORKERS)
            workers(large, LARGE_WORKERS)
        }
        verifyUploaded()
    }

    private suspend fun loadRemoteInfo(plan: Plan) {
        val folders = plan.files.map { it.remote.substringBeforeLast('/', "") }.toSet()
        val gate = Semaphore(16)
        coroutineScope {
            for (d in folders) {
                launch {
                    val m = gate.withPermit { graph.listRemote(d) }
                    if (m != null) for ((name, info) in m) remoteInfo[joinPath(d, name)] = info
                }
            }
        }
    }

    /** Parents first (level by level), 20 folders per batch request, several batches at once. */
    private suspend fun createFolders(all: Set<String>) {
        val levels = all.groupBy { d -> d.count { it == '/' } }.toSortedMap()
        val gate = Semaphore(10)
        for ((_, level) in levels) {
            coroutineScope {
                for (chunk in level.chunked(20)) {
                    launch { gate.withPermit { graph.ensureFolders(chunk) } }
                }
            }
        }
    }

    private fun CoroutineScope.workers(list: List<FileItem>, count: Int) {
        if (list.isEmpty()) return
        val next = AtomicInteger(0)
        repeat(minOf(count, list.size)) {
            launch {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= list.size) break
                    uploadOne(list[i])
                }
            }
        }
    }

    /**
     * Same size AND OneDrive's copy is at least as new as the phone's copy -> nothing changed.
     * If the phone file was edited after the last upload, it is sent again (never silently skipped).
     */
    private fun canSkip(f: FileItem): Boolean {
        val r = remoteInfo[f.remote] ?: return false
        return r.size == f.size && f.modified > 0L && r.modified >= f.modified
    }

    private suspend fun uploadOne(f: FileItem) {
        if (skipExisting && canSkip(f)) {
            skipped.incrementAndGet()
            verifiedFiles.incrementAndGet()   // size + date matched the live OneDrive listing
            doneBytes.addAndGet(f.size)
            doneFiles.incrementAndGet()
            return
        }
        try {
            // uploadFile already checks OneDrive's reply (item id + exact size) for this file.
            graph.uploadFile(resolver, f.uri, f.size, f.remote) { doneBytes.addAndGet(it) }
            uploaded.add(f)
            doneFiles.incrementAndGet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            throw e
        } catch (e: Exception) {
            failed.incrementAndGet()
            logs.add("FAILED ${f.remote}: ${e.message}")
        }
    }

    /**
     * Independent check after the upload: ONE folder listing per OneDrive folder (not one request per
     * file) must show every uploaded file with the right size. Anything missing is re-checked directly.
     */
    private suspend fun verifyUploaded() {
        val items = uploaded.toList()
        if (items.isEmpty()) return
        stage = "Verifying in OneDrive…"
        val gate = Semaphore(8)
        coroutineScope {
            for ((dir, list) in items.groupBy { it.remote.substringBeforeLast('/', "") }) {
                launch {
                    val listing = gate.withPermit { graph.listRemote(dir) }?.mapKeys { it.key.lowercase() }
                    for (f in list) {
                        var ok = listing?.get(f.remote.substringAfterLast('/').lowercase())?.size == f.size
                        if (!ok) ok = gate.withPermit { graph.verifyItemExists(f.remote, f.size) }
                        if (ok) {
                            verifiedFiles.incrementAndGet()
                        } else {
                            doneFiles.decrementAndGet()
                            failed.incrementAndGet()
                            logs.add("FAILED to verify ${f.remote}: not found in OneDrive with the right size")
                        }
                    }
                }
            }
        }
    }
}
