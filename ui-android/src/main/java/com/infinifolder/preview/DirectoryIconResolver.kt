package com.infinifolder.preview

import com.infinifolder.model.ResourceEntry

/** Deterministic directory artwork candidates. Actual decoding must validate each candidate. */
object DirectoryIconResolver {
    fun isDirectoryIconFileName(name: String): Boolean {
        val lower = name.lowercase()
        return isIconName(lower) || isCoverName(lower)
    }

    /** Returns true if [name] is an explicit `.icon` or `.icon.<ext>` file. */
    fun isExplicitIconFileName(name: String): Boolean =
        isIconName(name.lowercase())

    /** A file's sibling override keeps the complete target name and the artwork extension. */
    fun isAssociatedOverrideFileName(iconName: String, targetName: String): Boolean {
        if (targetName.isEmpty()) return false
        val prefixes = listOf(".icon.$targetName.", ".icon-$targetName.")
        return prefixes.any { iconName.startsWith(it, ignoreCase = false) && iconName.length > it.length }
    }

    /** Rename only the target segment; preserve legacy/canonical prefix and image extension. */
    fun associatedOverrideName(iconName: String, oldTargetName: String, newTargetName: String): String? {
        if (oldTargetName.isEmpty() || newTargetName.isEmpty()) return null
        val prefix = listOf(".icon.$oldTargetName.", ".icon-$oldTargetName.")
            .firstOrNull { iconName.startsWith(it, ignoreCase = false) && iconName.length > it.length } ?: return null
        return prefix.substringBefore(oldTargetName) + newTargetName + iconName.substring(prefix.length)
    }

    /**
     * Determines the `.icon.<ext>` file name and MIME type to write inside a folder
     * when the user selects an image from the system image selector.
     */
    fun targetIconFileName(displayName: String?, mimeType: String?): Pair<String, String> {
        val extFromName = displayName
            ?.substringAfterLast('.', "")
            ?.lowercase()
            ?.takeIf { it in ImageFormats.decodableExtensions }
        val cleanMime = mimeType?.lowercase()?.substringBefore(';')?.trim()
        val extFromMime = when (cleanMime) {
            "image/png" -> "png"
            "image/jpeg", "image/jpg" -> "jpg"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/svg+xml" -> "svg"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            "image/x-icon", "image/vnd.microsoft.icon" -> "ico"
            "image/heic" -> "heic"
            "image/heif" -> "heif"
            "image/avif" -> "avif"
            "image/jxl" -> "jxl"
            "image/x-tga", "image/targa" -> "tga"
            else -> cleanMime?.removePrefix("image/")?.takeIf { it in ImageFormats.decodableExtensions }
        }
        val ext = extFromName ?: extFromMime ?: "png"
        val resolvedMime = when {
            !cleanMime.isNullOrBlank() && cleanMime.startsWith("image/") && cleanMime != "image/*" -> cleanMime
            ext == "jpg" || ext == "jpeg" -> "image/jpeg"
            ext == "svg" || ext == "svgz" -> "image/svg+xml"
            else -> "image/$ext"
        }
        return ".icon.$ext" to resolvedMime
    }

    private fun isIconName(lower: String): Boolean =
        lower.startsWith(".icon.") || lower == ".icon"

    private fun isCoverName(lower: String): Boolean =
        lower.startsWith("cover.") || lower == "cover"

    fun priority(name: String): Int {
        val lower = name.lowercase()
        return if (isIconName(lower)) 0 else 1
    }

    /**
     * Generic finder that selects the best directory icon candidate from any list of items.
     */
    fun <T> findBest(items: List<T>, nameOf: (T) -> String, isImage: (T) -> Boolean): T? {
        return items
            .filter { item ->
                val name = nameOf(item)
                isDirectoryIconFileName(name) && isImage(item)
            }
            .minWithOrNull(
                compareBy(
                    { priority(nameOf(it)) },
                    { nameOf(it).lowercase() }
                )
            )
    }

    /**
     * Given a list of entries inside a directory, finds the best matching image entry to use as the directory icon.
     */
    private val formatOrder = listOf("png", "webp", "svg", "svgz", "jpg", "jpeg", "avif", "gif", "bmp", "ico")
    fun candidates(entries: List<ResourceEntry>, caseSensitive: Boolean = false): List<ResourceEntry> = entries
        .filter { entry ->
            val name = entry.metadata.name
            val matched = if (caseSensitive) name == "cover" || name.startsWith("cover.") || name == ".icon" || name.startsWith(".icon.")
                else isDirectoryIconFileName(name)
            val belongsToFile = isExplicitIconFileName(name) && entries.any { owner ->
                owner.ref != entry.ref && !owner.metadata.isDirectory &&
                    isAssociatedOverrideFileName(name, owner.metadata.name)
            }
            matched && !belongsToFile && entry.metadata.canRead && !entry.metadata.isSymbolicLink && isCandidateIconEntry(entry)
        }.sortedWith(compareBy<ResourceEntry> { priority(it.metadata.name) }
            .thenBy { formatOrder.indexOf(ImageFormats.extension(it.metadata.name)).let { index -> if(index<0) Int.MAX_VALUE else index } }
            .thenBy { it.metadata.name.lowercase(java.util.Locale.ROOT) }.thenBy { it.metadata.name })

    fun findBestIcon(entries: List<ResourceEntry>): ResourceEntry? = candidates(entries).firstOrNull()

    private fun isCandidateIconEntry(entry: ResourceEntry): Boolean {
        val meta = entry.metadata
        if (meta.isDirectory) return false
        if (ImageFormats.isImage(meta)) return true
        // Remote and archive listings do not run magic byte detection during list(), so extensionless
        // `.icon` and `cover` files have generic/empty MIME types until decoded.
        val lower = meta.name.lowercase()
        val isExtensionlessCandidate = lower == ".icon" || lower == "cover"
        val hasGenericMime = meta.mimeType.isBlank() || meta.mimeType.equals("application/octet-stream", ignoreCase = true)
        return isExtensionlessCandidate && hasGenericMime
    }
}
