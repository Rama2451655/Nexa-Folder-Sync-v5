package com.triovision.foldersync

import android.content.Context
import android.os.Environment
import java.io.File

object SourceSyncConfig {
    private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun defaultSourcePath(): String =
        File(Environment.getExternalStorageDirectory(), "DCIM").absolutePath

    fun getSourcePath(c: Context): String =
        prefs(c).getString("source_path", defaultSourcePath()).orEmpty().trim()

    fun setSourcePath(c: Context, path: String) {
        prefs(c).edit().putString("source_path", path.trim()).apply()
    }

    fun isAutoSyncEnabled(c: Context): Boolean =
        prefs(c).getBoolean("auto_sync_enabled", false)

    fun setAutoSyncEnabled(c: Context, enabled: Boolean) {
        prefs(c).edit().putBoolean("auto_sync_enabled", enabled).apply()
    }

    fun getDestPath(c: Context): String =
        normalizeRemotePath(prefs(c).getString("dest", "").orEmpty())

    fun setDestPath(c: Context, path: String) {
        prefs(c).edit().putString("dest", normalizeRemotePath(path)).apply()
    }

    fun isSkipExisting(c: Context): Boolean =
        prefs(c).getBoolean("skip", true)

    fun setSkipExisting(c: Context, skip: Boolean) {
        prefs(c).edit().putBoolean("skip", skip).apply()
    }

    /** Tracks "remotePath|size|lastModified" so newly added/updated photos upload immediately without duplicates. */
    fun isFileAlreadySynced(c: Context, fingerprint: String): Boolean {
        val set = prefs(c).getStringSet("synced_fingerprints", emptySet()) ?: emptySet()
        return fingerprint in set
    }

    /** One copy of the whole set, so a sync run does a single lookup table instead of one prefs read per file. */
    fun loadSyncedFingerprints(c: Context): Set<String> =
        HashSet(prefs(c).getStringSet("synced_fingerprints", emptySet()) ?: emptySet())

    fun markFilesSynced(c: Context, fingerprints: Collection<String>) {
        if (fingerprints.isEmpty()) return
        val existing = prefs(c).getStringSet("synced_fingerprints", emptySet())?.toMutableSet() ?: mutableSetOf()
        existing.addAll(fingerprints)
        prefs(c).edit().putStringSet("synced_fingerprints", existing).apply()
    }

    /** Resolves user-entered path like "DCIM", "/storage/emulated/0/Pictures", or "Download/Work" to a local File directory. */
    fun resolveSourceDir(raw: String): File {
        val trimmed = raw.trim()
        val extRoot = Environment.getExternalStorageDirectory()
        if (trimmed.isEmpty()) return File(extRoot, "DCIM")
        val direct = File(trimmed)
        if (direct.isAbsolute) return direct
        val cleaned = trimmed.removePrefix("/").removePrefix("Internal storage/").removePrefix("Internal storage")
        return if (cleaned.isEmpty()) extRoot else File(extRoot, cleaned)
    }

    fun getLastUploadedFolder(c: Context): String =
        prefs(c).getString("last_uploaded_folder", "").orEmpty()

    fun getLastUploadedPath(c: Context): String =
        prefs(c).getString("last_uploaded_path", "").orEmpty()

    /**
     * Records the upload for [destPath] and returns `true` if this is the FIRST folder
     * uploaded into that OneDrive destination path.
     */
    fun recordFolderUploadAndCheckFirst(c: Context, folderName: String, destPath: String): Boolean {
        val cleanDest = normalizeRemotePath(destPath)
        val pathKey = if (cleanDest.isEmpty()) "__root__" else cleanDest.lowercase()
        val seenPaths = prefs(c).getStringSet("uploaded_dest_paths", emptySet())?.toMutableSet() ?: mutableSetOf()
        val isFirst = pathKey !in seenPaths
        seenPaths.add(pathKey)
        val prevFolder = prefs(c).getString("current_uploaded_folder", "").orEmpty()
        prefs(c).edit()
            .putStringSet("uploaded_dest_paths", seenPaths)
            .putString("previous_uploaded_folder", prevFolder)
            .putString("current_uploaded_folder", folderName)
            .putString("last_uploaded_folder", folderName)
            .putString("last_uploaded_path", cleanDest)
            .apply()
        return isFirst
    }

    fun getPreviousUploadedFolder(c: Context): String =
        prefs(c).getString("previous_uploaded_folder", "").orEmpty()
}
