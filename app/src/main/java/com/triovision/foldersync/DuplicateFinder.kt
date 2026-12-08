package com.triovision.foldersync

data class DuplicateGroup(
    val title: String,
    val reason: String,
    val items: List<RemoteImageItem>
)

object DuplicateFinder {

    /**
     * Normalizes copy suffixes so copy filenames match their original:
     * - "IMG_001 - Copy.jpg" -> "img_001.jpg"
     * - "IMG_001 - Copy (2).jpg" -> "img_001.jpg"
     * - "IMG_001 (1).jpg" -> "img_001.jpg"
     * - "IMG_001_copy.jpg" / "IMG_001 copy.jpg" -> "img_001.jpg"
     * - "Copy of IMG_001.jpg" -> "img_001.jpg"
     */
    fun canonicalBaseName(fileName: String): String {
        val dot = fileName.lastIndexOf('.')
        val ext = if (dot > 0) fileName.substring(dot).lowercase() else ""
        var base = if (dot > 0) fileName.substring(0, dot).trim() else fileName.trim()

        while (base.startsWith("copy of ", ignoreCase = true)) {
            base = base.substring(8).trim()
        }

        val suffixRegex = Regex("""(?i)(\s*-\s*copy(\s*\(\d+\))?|\s*\(\d+\)|[_\s-]+copy(\s*\d+)?)$""")
        var prev: String
        do {
            prev = base
            base = base.replace(suffixRegex, "").trim()
        } while (base != prev && base.isNotEmpty())

        return (base.lowercase() + ext)
    }

    fun isCopyNamed(fileName: String): Boolean =
        canonicalBaseName(fileName) != fileName.trim().lowercase()

    fun findDuplicates(images: List<RemoteImageItem>): List<DuplicateGroup> {
        if (images.size < 2) return emptyList()

        val groups = ArrayList<DuplicateGroup>()
        val assignedIds = HashSet<String>()

        // Pass 1: Exact content hash match across any folder/subfolder
        val byHash = images.filter { it.hash.isNotEmpty() }.groupBy { it.hash }
        for ((_, list) in byHash) {
            if (list.size >= 2) {
                val hasCopyName = list.any { isCopyNamed(it.name) }
                val reason = if (hasCopyName) "Exact Image + Copy Name" else "Exact Image Match"
                groups.add(
                    DuplicateGroup(
                        title = list.minByOrNull { it.name.length }?.name ?: list.first().name,
                        reason = reason,
                        items = list.sortedBy { it.fullPath }
                    )
                )
                list.forEach { assignedIds.add(it.id) }
            }
        }

        // Pass 2: Copy-name match across any folder/subfolder
        val remaining = images.filter { it.id !in assignedIds }
        val byCanonical = remaining.groupBy { canonicalBaseName(it.name) }
        for ((canonical, list) in byCanonical) {
            if (list.size >= 2 && list.any { isCopyNamed(it.name) }) {
                groups.add(
                    DuplicateGroup(
                        title = canonical,
                        reason = "Copy Name Match",
                        items = list.sortedBy { it.fullPath }
                    )
                )
                list.forEach { assignedIds.add(it.id) }
            }
        }

        // Pass 3: Same exact filename + exact byte size across different subfolders when hash was absent
        val leftover = images.filter { it.id !in assignedIds }
        val byNameAndSize = leftover.groupBy { "${it.name.lowercase()}|${it.size}" }
        for ((_, list) in byNameAndSize) {
            if (list.size >= 2) {
                groups.add(
                    DuplicateGroup(
                        title = list.first().name,
                        reason = "Same Name & Size",
                        items = list.sortedBy { it.fullPath }
                    )
                )
            }
        }

        return groups.sortedByDescending { it.items.size }
    }
}
