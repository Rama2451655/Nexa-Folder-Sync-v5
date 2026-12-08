package com.triovision.foldersync

/** Replace characters OneDrive does not allow in file/folder names. */
fun sanitizeName(name: String): String {
    val s = name.replace(Regex("[\"*:<>?/\\\\|]"), "_").trim().trimEnd('.')
    return if (s.isEmpty()) "_" else s
}

/**
 * Normalizes a OneDrive destination path for Microsoft Graph (`/me/drive/root:/{path}:/...`).
 * Strips leading drive letters (e.g. `D:/`, `D:`) and leading local OneDrive folder prefixes
 * (`OneDrive`, `OneDrive - ...`) so pasting a Windows OneDrive path like
 * `D:\OneDrive - TrioVisoin Compoiste Technologies Pvt LTd\Desktop\images`
 * resolves cleanly to `Desktop/images` inside your OneDrive root.
 */
fun normalizeRemotePath(raw: String): String {
    var parts = raw.trim()
        .replace('\\', '/')
        .split('/')
        .map { it.trim() }
        .filter { it.isNotEmpty() && it != "." }

    while (parts.isNotEmpty() && parts.first().matches(Regex("^[A-Za-z][:_]?$"))) {
        parts = parts.drop(1)
    }
    while (parts.isNotEmpty() && parts.first().startsWith("OneDrive", ignoreCase = true)) {
        parts = parts.drop(1)
    }

    return parts.joinToString("/") { sanitizeName(it) }
}

/** Join two remote path parts ("" + "a" -> "a", "a" + "b" -> "a/b"). */
fun joinPath(a: String, b: String): String = if (a.isEmpty()) b else "$a/$b"

/** 75.0 -> "1:15", 3700.0 -> "1:01:40". */
fun formatTime(seconds: Double): String {
    val s = seconds.toLong().coerceAtLeast(0)
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
    else "%d:%02d".format(s / 60, s % 60)
}
