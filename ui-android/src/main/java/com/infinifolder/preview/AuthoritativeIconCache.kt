package com.infinifolder.preview

import android.graphics.Bitmap
import android.net.Uri
import java.util.LinkedHashMap

/** Stable authority values shared by every InfiniSuite icon consumer. */
object IconAuthority {
    const val UNASSIGNED = 0
    const val BUILTIN_FALLBACK = 10
    const val GENERATED_TYPE = 20
    const val THEME_DEFAULT = 30
    const val MIME_DEFAULT = THEME_DEFAULT
    const val MIME_OVERRIDE = 40
    const val TARGET_METADATA = 45
    const val WEB_FAVICON = 50
    const val PROVIDER_ICON = 60
    const val CONTENT_THUMBNAIL = 70
    const val DIRECTORY_COVER = 80
    const val AUDIO_EMBEDDED_ART = 85
    const val URI_OVERRIDE = 90
    const val EXPLICIT_OVERRIDE = 100

    /** Every resolver discovery kind has an explicit position in the upgrade order. */
    fun forSource(source: String): Int = when (source) {
        "file-override", "link-override", "directory-icon" -> EXPLICIT_OVERRIDE
        "uri-rule" -> URI_OVERRIDE
        "directory-cover", "audio-directory-cover" -> DIRECTORY_COVER
        "audio-embedded-art" -> AUDIO_EMBEDDED_ART
        "thumbnail", "raw-image-thumbnail", "content-provider-thumbnail" -> CONTENT_THUMBNAIL
        "provider-app", "provider-app-storage", "provider-category", "content-provider" -> PROVIDER_ICON
        "favicon" -> WEB_FAVICON
        "target-metadata" -> TARGET_METADATA
        "mime_override" -> MIME_OVERRIDE
        "theme_mime", "archive_folder", "theme_category", "directory-theme", "container-theme",
        "place-theme", "browser-location", "installed-applications", "application-public", "scheme" -> THEME_DEFAULT
        "raw-audio-metadata", "raw-image-fallback" -> THEME_DEFAULT
        "generated_type" -> GENERATED_TYPE
        "fallback", "generic", "broken-link", "missing-app-fallback", "provider-document-fallback" -> BUILTIN_FALLBACK
        else -> error("Icon discovery source has no authority rank: $source")
    }
}

/**
 * Process-memory authority metadata and shared rendered resources.
 *
 * Metadata is kept separately from bitmaps: pixel eviction never forgets which source
 * won; a higher rank can replace the selected method, and that same method can
 * refresh pixels from its already-selected source.
 */
object AuthoritativeIconCache {
    data class Entry(
        val targetUri: Uri,
        val authority: Int = IconAuthority.UNASSIGNED,
        val sourceUri: Uri? = null,
        val sourceRevision: String = "",
        val targetRevision: String,
        val policyRevision: String,
        val renderedKey: String? = null,
        val sourceKind: String = "",
        val mimeType: String = "",
        val fallback: String = "",
        val label: String = "",
        val directory: Boolean = false,
        val program: Boolean = false,
        val pending: Boolean = false,
        val accessCount: Long = 0,
        val lastAccessedAtMillis: Long = 0,
        val discoveryRevision: String = ""
    )

    private val lock = Any()
    private const val MAX_ENTRIES = 16_384
    private val entries = object : LinkedHashMap<String, Entry>(1024, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean {
            val remove = size > MAX_ENTRIES
            if (remove && eldest != null) {
                unlink(eldest.value)
                rescanTargets.remove(eldest.value.targetUri.toString())
            }
            return remove
        }
    }
    private val dependents = HashMap<String, MutableSet<String>>()
    private val rescanTargets = HashSet<String>()
    private val rendered = object : android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(1)
    }

    /** Creates the required level-0 record when a target first enters a listing. */
    fun ensureUnassigned(targetUri: Uri): Entry = synchronized(lock) {
        entries[targetUri.toString()] ?: Entry(targetUri = targetUri, targetRevision = "", policyRevision = "")
            .also { entries[targetUri.toString()] = it }
    }

    fun ensure(
        targetUri: Uri,
        targetRevision: String,
        policyRevision: String = "",
        discoveryRevision: String? = null,
    ): Entry = synchronized(lock) {
        val key = targetUri.toString()
        val old = entries[key]
        if (old != null && old.targetRevision == targetRevision && old.policyRevision == policyRevision) {
            if (discoveryRevision != null && old.discoveryRevision != discoveryRevision) {
                // Keep the currently selected pixels/source visible while this one target
                // reruns discovery for newly available higher-authority sources.
                rescanTargets.add(key)
            }
            return old
        }
        if (old != null) {
            // Metadata/config changes schedule a fresh pass for this target without
            // throwing away the selected authority. A transient lower-level result
            // must not make an already-known icon disappear or downgrade it.
            val updated = old.copy(
                targetRevision = targetRevision,
                policyRevision = policyRevision,
            )
            unlink(old)
            entries[key] = updated
            link(updated)
            rescanTargets.add(key)
            return updated
        }
        Entry(
            targetUri = targetUri,
            targetRevision = targetRevision,
            policyRevision = policyRevision,
            discoveryRevision = discoveryRevision.orEmpty(),
        ).also { entries[key] = it }
    }

    fun get(targetUri: Uri, targetRevision: String, policyRevision: String): Entry? = synchronized(lock) {
        entries[targetUri.toString()]?.takeIf {
            it.targetRevision == targetRevision && it.policyRevision == policyRevision
        }
    }

    /** A delayed lower-level result cannot replace an already selected higher-level source. */
    fun offer(candidate: Entry, bitmap: Bitmap? = null): Entry = synchronized(lock) {
        require(candidate.authority in IconAuthority.UNASSIGNED..IconAuthority.EXPLICIT_OVERRIDE)
        val key = candidate.targetUri.toString()
        val old = entries[key]?.takeIf {
            it.targetRevision == candidate.targetRevision && it.policyRevision == candidate.policyRevision
        }
        val candidateWins = when {
            old == null -> true
            candidate.authority > old.authority -> true
            candidate.authority < old.authority -> false
            // An equal-rank result can refresh only the exact selected discovery method
            // from the same source. A competing equal-rank method cannot replace it.
            candidate.sourceKind == old.sourceKind && candidate.sourceUri == old.sourceUri -> true
            else -> false
        }
        val selected: Entry = if (candidateWins) candidate.copy(
            accessCount = maxOf(candidate.accessCount, old?.accessCount ?: 0L),
            lastAccessedAtMillis = maxOf(candidate.lastAccessedAtMillis, old?.lastAccessedAtMillis ?: 0L)
        ) else checkNotNull(old)
        if (selected !== old) {
            old?.let(::unlink)
            entries[key] = selected
            link(selected)
        }
        if (candidateWins && bitmap != null && selected.renderedKey != null)
            rendered.put(selected.renderedKey, bitmap)
        selected
    }

    /** Marks only cached targets that can be upgraded by this newly available authority. */
    fun markForRescan(targetUris: Collection<Uri>, candidateAuthority: Int): Set<Uri> = synchronized(lock) {
        targetUris.filter { target ->
            val key = target.toString()
            val current = entries[key] ?: return@filter true // Level 0 will resolve without a dirty marker.
            if (current.authority <= candidateAuthority) rescanTargets.add(key)
            current.authority <= candidateAuthority
        }.toSet()
    }

    /** Records one visible card presentation and refreshes its LRU position. */
    fun recordView(targetUri: Uri): Entry? = synchronized(lock) {
        val key = targetUri.toString()
        val current = entries[key] ?: return null
        val updated = current.copy(
            accessCount = if (current.accessCount == Long.MAX_VALUE) Long.MAX_VALUE else current.accessCount + 1,
            lastAccessedAtMillis = System.currentTimeMillis()
        )
        entries[key] = updated
        updated
    }

    fun needsRescan(targetUri: Uri): Boolean = synchronized(lock) {
        targetUri.toString() in rescanTargets
    }

    fun markResolved(
        targetUri: Uri,
        targetRevision: String,
        policyRevision: String,
        discoveryRevision: String? = null,
    ) = synchronized(lock) {
        val key = targetUri.toString()
        val current = entries[key]
        if (current?.targetRevision == targetRevision && current.policyRevision == policyRevision) {
            if (discoveryRevision != null) entries[key] = current.copy(discoveryRevision = discoveryRevision)
            rescanTargets.remove(key)
        }
    }

    fun bitmap(entry: Entry): Bitmap? = entry.renderedKey?.let(rendered::get)

    fun putBitmap(entry: Entry, bitmap: Bitmap) {
        entry.renderedKey?.let { rendered.put(it, bitmap) }
    }

    fun invalidateTarget(targetUri: Uri): Entry? = synchronized(lock) {
        val key = targetUri.toString()
        rescanTargets.remove(key)
        entries.remove(key)?.also(::unlink)
    }

    /** Invalidates targets using a changed source, optionally limited to one authority. */
    fun invalidateSource(sourceUri: Uri, authority: Int? = null): Set<Uri> = synchronized(lock) {
        val source = sourceUri.toString()
        val keys = dependents[source].orEmpty().filter { key ->
            authority == null || entries[key]?.authority == authority
        }
        val removed = keys.mapNotNull { key ->
            rescanTargets.remove(key)
            entries.remove(key)?.also(::unlink)?.targetUri
        }
        if (dependents[source].isNullOrEmpty()) dependents.remove(source)
        rendered.snapshot().keys.filter { it.startsWith("$source|") }.forEach(rendered::remove)
        removed.toSet()
    }

    /** Remove only targets whose selected source has exactly this authority level. */
    fun invalidateTargetsAtAuthority(targetUris: Collection<Uri>, authority: Int): Set<Uri> = synchronized(lock) {
        targetUris.mapNotNull { target ->
            val key = target.toString()
            val current = entries[key] ?: return@mapNotNull null
            if (current.authority != authority) return@mapNotNull null
            rescanTargets.remove(key)
            entries.remove(key)?.also(::unlink)?.targetUri
        }.toSet()
    }

    fun invalidateTargets(targetUris: Collection<Uri>) = synchronized(lock) {
        targetUris.forEach { target ->
            val key = target.toString()
            rescanTargets.remove(key)
            entries.remove(key)?.let(::unlink)
        }
    }

    private fun link(entry: Entry) {
        entry.sourceUri?.let { dependents.getOrPut(it.toString(), ::linkedSetOf).add(entry.targetUri.toString()) }
    }

    private fun unlink(entry: Entry) {
        entry.sourceUri?.let { source ->
            val targets = dependents[source.toString()] ?: return@let
            targets.remove(entry.targetUri.toString())
            if (targets.isEmpty()) dependents.remove(source.toString())
        }
    }
}
