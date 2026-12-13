package com.infinifolder.theme

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.util.LruCache
import com.infinifolder.archive.ArchiveFormats
import com.infinifolder.archive.ArchiveMimeTypes
import com.infinifolder.model.ResourceEntry
import com.infinifolder.model.ResourceMetadata
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

class IconThemeManager(private val context: Context) {

    private val shared: SharedPreferences = context.getSharedPreferences("browser", Context.MODE_PRIVATE)
    private val importedThemesDir = File(context.filesDir, "icon_themes").apply { mkdirs() }
    private val diskCacheDir=File(context.cacheDir,"icon_theme_renders")
    private val themeCache = ConcurrentHashMap<String, FreeDesktopIconTheme>()
    @Volatile private var activeTheme: FreeDesktopIconTheme? = null
    @Volatile private var defaultPrepared = false
    @Volatile private var defaultPreparationFailed = false
    private val defaultThemeRoot = File(context.filesDir,
        "bundled_icon_themes/${BundledDefaultThemeInfo.CONTENT_REVISION}-$DEFAULT_INSTALL_VERSION/${BundledDefaultThemeInfo.ID}")

    private fun defaultThemeInfo() = IconThemeInfo(BundledDefaultThemeInfo.PREFERENCE_ID,
        BundledDefaultThemeInfo.NAME, "Bundled InfiniFolder artwork", defaultThemeRoot,
        inherits = listOf("hicolor"), directories = listOf(ThemeDirectory("scalable", 128,
            type = DirectoryType.Scalable, minSize = 16, maxSize = 1024)))

    /** Existing bounded theme extraction, published into a versioned private directory. */
    private fun prepareDefaultArtwork(): Boolean {
        if (defaultPrepared) return true
        if (defaultPreparationFailed) return false
        // Setup owns its worker: cancelling a scrolled-away icon must not abort
        // the shared first-install task or poison the default for this process.
        val pending = defaultInstalls.computeIfAbsent(defaultThemeRoot.absolutePath) {
            java.util.concurrent.CompletableFuture.supplyAsync({ installDefaultArtwork() }, defaultInstaller)
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return false
        while (true) {
            com.infinifolder.archive.RecoveryCancellation.check()
            try {
                val ready = pending.get(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                defaultPrepared = ready
                defaultPreparationFailed = !ready
                return ready
            } catch (_: java.util.concurrent.TimeoutException) { /* Keep caller cancellation responsive. */ }
            catch (error: InterruptedException) {
                Thread.currentThread().interrupt()
                throw java.io.InterruptedIOException("Bundled theme wait cancelled").apply { initCause(error) }
            } catch (error: java.util.concurrent.ExecutionException) {
                defaultPreparationFailed = true
                com.infinifolder.storage.DiagnosticLog.record("icon-theme.default.prepare.failed", error = error.cause ?: error)
                return false
            }
        }
    }

    private fun installDefaultArtwork(): Boolean {
        return synchronized(defaultInstallLock) {
            if (defaultPrepared) return@synchronized true
            val marker = File(defaultThemeRoot, ".ready")
            if (marker.isFile && File(defaultThemeRoot, "index.theme").isFile) {
                defaultPrepared = true
                return@synchronized true
            }
            val parent = defaultThemeRoot.parentFile!!
            val staging = File(parent, ".install-${java.util.UUID.randomUUID()}")
            try {
                check(staging.mkdirs()) { "Cannot prepare bundled icon theme directory" }
                extractArchive({ context.assets.open("icon-themes/${BundledDefaultThemeInfo.ID}.zip") }, "default.zip", staging)
                val unpacked = File(staging, BundledDefaultThemeInfo.ID)
                check(FreeDesktopThemeParser.parse(File(unpacked, "index.theme"), unpacked) != null) {
                    "Invalid bundled icon theme index"
                }
                File(unpacked, ".ready").writeText(BundledDefaultThemeInfo.CONTENT_REVISION)
                if (defaultThemeRoot.exists()) check(defaultThemeRoot.deleteRecursively()) { "Cannot replace incomplete bundled icon theme" }
                check(unpacked.renameTo(defaultThemeRoot)) { "Cannot publish bundled icon theme" }
                defaultPrepared = true
                true
            } catch (error: Exception) {
                defaultPreparationFailed = true
                com.infinifolder.storage.DiagnosticLog.record("icon-theme.default.prepare.failed", error = error)
                false
            } finally { staging.deleteRecursively() }
        }
    }

    private fun bundledDefaultTheme(): FreeDesktopIconTheme = themeCache.getOrPut(BundledDefaultThemeInfo.PREFERENCE_ID) {
        val inheritedThemes by lazy { listAvailableThemes() }
        FreeDesktopIconTheme(defaultThemeInfo()) { inheritName ->
            resolveInheritedTheme(inheritName, inheritedThemes)
        }.apply { prepareArtwork = ::prepareDefaultArtwork }
    }

    @Volatile private var loadedThemeId: String? = null
    @Volatile private var loadedRevision: Int = shared.getInt("icon_theme_revision", 0)

    init {
        val savedThemeId = getActiveThemeId()
        if (!savedThemeId.isNullOrBlank()) {
            loadTheme(savedThemeId)
            loadedThemeId = savedThemeId
        }
    }

    private fun refreshActiveTheme() {
        val saved = getActiveThemeId()
        val revision = shared.getInt("icon_theme_revision", 0)
        if (saved != loadedThemeId || revision != loadedRevision) synchronized(this) {
            if (saved != loadedThemeId || revision != loadedRevision) {
                if (revision != loadedRevision) saved?.let(themeCache::remove)
                if (saved.isNullOrBlank()) activeTheme = null else loadTheme(saved)
                loadedThemeId = saved
                loadedRevision = revision
            }
        }
    }

    fun hasActiveTheme(): Boolean { refreshActiveTheme(); return activeTheme != null }

    fun getActiveThemeInfo(): IconThemeInfo? { refreshActiveTheme(); return activeTheme?.info }

    fun getActiveThemeId(): String? = shared.getString("active_icon_theme", BundledDefaultThemeInfo.PREFERENCE_ID)?.takeIf { it.isNotBlank() }

    @Synchronized
    fun setActiveTheme(themeId: String?) {
        if (themeId.isNullOrBlank()) {
            // Absence means the bundled default; an explicit empty value keeps
            // the user's legacy generated-icon selection across restarts.
            shared.edit().putString("active_icon_theme", "").apply()
            activeTheme = null
            loadedThemeId = null
        } else {
            loadTheme(themeId)
            if (activeTheme != null) {
                shared.edit().putString("active_icon_theme", themeId).apply()
                loadedThemeId = themeId
            }
        }
    }

    @Synchronized
    private fun loadTheme(themeId: String) {
        if (themeId == BundledDefaultThemeInfo.PREFERENCE_ID) {
            activeTheme = bundledDefaultTheme()
            return
        }
        val allThemes = listAvailableThemes()
        val targetInfo = allThemes.firstOrNull { it.id == themeId || it.name.equals(themeId, ignoreCase = true) }
        if (targetInfo == null) {
            activeTheme = null
            return
        }

        activeTheme = themeCache.getOrPut(targetInfo.id) {
            FreeDesktopIconTheme(targetInfo) { inheritName ->
                resolveInheritedTheme(inheritName, allThemes)
            }
        }
    }

    /** Preview another theme without changing the user's active theme. Call on a worker. */
    fun previewThemeIcon(themeId: String, iconName: String, size: Int): Bitmap? {
        if (themeId == BundledDefaultThemeInfo.PREFERENCE_ID) return cachedThemeIcon(bundledDefaultTheme(), iconName, size)
        val themes = listAvailableThemes()
        val info = themes.firstOrNull { it.id == themeId } ?: return null
        val theme = themeCache.getOrPut(info.id) {
            FreeDesktopIconTheme(info) { resolveInheritedTheme(it, themes) }
        }
        return cachedThemeIcon(theme,iconName,size)
    }

    private fun resolveInheritedTheme(inheritName: String, allThemes: List<IconThemeInfo>): FreeDesktopIconTheme? {
        val found = allThemes.firstOrNull { it.id.equals(inheritName, ignoreCase = true) || it.name.equals(inheritName, ignoreCase = true) }
            ?: return if (inheritName == BundledDefaultThemeInfo.ID) bundledDefaultTheme() else null
        if (found.id == BundledDefaultThemeInfo.PREFERENCE_ID) return bundledDefaultTheme()
        return themeCache.getOrPut(found.id) {
            FreeDesktopIconTheme(found) { nextInherit ->
                resolveInheritedTheme(nextInherit, allThemes)
            }
        }
    }

    /**
     * Lists all available icon themes, including imported themes in app storage,
     * Termux user themes, and system icon themes.
     */
    fun listAvailableThemes(): List<IconThemeInfo> {
        val themes = mutableListOf(defaultThemeInfo())
        val seenIds = mutableSetOf(BundledDefaultThemeInfo.PREFERENCE_ID)

        // 1. Scan imported themes in app storage
        scanDirectoryForThemes(importedThemesDir, isSystem = false, themes, seenIds)

        // 2. Scan Termux and standard Linux locations
        val systemPaths = listOf(
            "/data/data/com.termux/files/usr/share/icons",
            "/data/data/com.termux/files/home/.local/share/icons",
            "/data/data/com.termux/files/home/.icons",
            "/usr/share/icons",
            "/usr/local/share/icons"
        )
        for (path in systemPaths) {
            val dir = File(path)
            if (dir.isDirectory) {
                scanDirectoryForThemes(dir, isSystem = true, themes, seenIds)
            }
        }

        return themes.sortedWith(compareBy({ it.isSystem }, { it.name.lowercase(Locale.ROOT) }))
    }

    private fun scanDirectoryForThemes(
        baseDir: File,
        isSystem: Boolean,
        outList: MutableList<IconThemeInfo>,
        seenIds: MutableSet<String>
    ) {
        val entries = baseDir.listFiles() ?: return
        for (sub in entries) {
            if (!sub.isDirectory || sub.name.startsWith('.')) continue
            val indexTheme = File(sub, "index.theme")
            if (indexTheme.isFile) {
                val parsed = FreeDesktopThemeParser.parse(indexTheme, sub, isSystem)
                if (parsed != null && seenIds.add(parsed.id.lowercase(Locale.ROOT))) {
                    outList.add(parsed)
                }
            }
        }
    }

    /**
     * Imports an icon theme from a directory (e.g. extracted folder).
     */
    fun importThemeFromDirectory(sourceDir: File): IconThemeInfo {
        val indexTheme = findIndexThemeFile(sourceDir)
            ?: throw IllegalArgumentException("No index.theme file found in '${sourceDir.name}'")

        val themeRoot = indexTheme.parentFile ?: sourceDir
        val parsed = FreeDesktopThemeParser.parse(indexTheme, themeRoot, isSystem = false)
            ?: throw IllegalArgumentException("Invalid index.theme format")

        val targetDir = File(importedThemesDir, themeRoot.name.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").ifEmpty { "imported_theme" })
        if (targetDir.canonicalPath != themeRoot.canonicalPath) {
            targetDir.deleteRecursively()
            themeRoot.copyRecursively(targetDir, overwrite = true)
        }

        val finalIndex = File(targetDir, "index.theme")
        val result = FreeDesktopThemeParser.parse(finalIndex, targetDir, isSystem = false)
            ?: throw IllegalStateException("Failed to parse imported theme")
        themeCache.remove(result.id)
        shared.edit().putInt("icon_theme_revision", shared.getInt("icon_theme_revision", 0) + 1).apply()
        return result
    }

    /**
     * Imports an icon theme from an archive (.tar.gz, .tar.xz, .tar.bz2, .zip, etc.).
     */
    fun importThemeFromArchive(
        openStream: () -> InputStream,
        archiveFileName: String,
        progressCallback: ((String) -> Unit)? = null
    ): IconThemeInfo {
        progressCallback?.invoke("Extracting $archiveFileName...")
        val tempExtractDir = File(context.cacheDir, "theme_extract_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            extractArchive(openStream, archiveFileName, tempExtractDir)
            progressCallback?.invoke("Analyzing theme structure...")
            val indexTheme = findIndexThemeFile(tempExtractDir)
                ?: throw IllegalArgumentException("No index.theme file found in archive")

            val indexRoot = indexTheme.parentFile ?: tempExtractDir
            val parsed = FreeDesktopThemeParser.parse(indexTheme, indexRoot, isSystem = false)
                ?: throw IllegalArgumentException("Could not parse index.theme in archive")
            // GNOME source releases keep index.theme beside the named artwork directory.
            val namedArtwork = File(indexRoot, parsed.name)
            val themeRoot = if (namedArtwork.isDirectory && !File(namedArtwork, "index.theme").exists()) namedArtwork else indexRoot

            val targetDirName = themeRoot.name.replace(Regex("""[^a-zA-Z0-9._-]"""), "_").ifEmpty { "imported_theme" }
            val targetDir = File(importedThemesDir, targetDirName)
            targetDir.deleteRecursively()
            targetDir.mkdirs()

            progressCallback?.invoke("Installing ${parsed.name}...")
            themeRoot.copyRecursively(targetDir, overwrite = true)
            if (themeRoot != indexRoot) indexTheme.copyTo(File(targetDir, "index.theme"), overwrite = true)

            val finalIndex = File(targetDir, "index.theme")
            val result = FreeDesktopThemeParser.parse(finalIndex, targetDir, isSystem = false)
                ?: throw IllegalStateException("Theme verification failed after install")

            themeCache.remove(result.id)
            shared.edit().putInt("icon_theme_revision", shared.getInt("icon_theme_revision", 0) + 1).apply()
            progressCallback?.invoke("Theme '${result.name}' installed successfully!")
            return result
        } finally {
            tempExtractDir.deleteRecursively()
        }
    }

    fun deleteImportedTheme(themeId: String): Boolean {
        if (themeId == BundledDefaultThemeInfo.PREFERENCE_ID) return false
        val target = File(importedThemesDir, themeId)
        if (target.isDirectory && target.parentFile == importedThemesDir) {
            themeCache.remove(themeId)
            if (activeTheme?.info?.id == themeId) {
                setActiveTheme(null)
            }
            val deleted = target.deleteRecursively()
            if (deleted) shared.edit().putInt("icon_theme_revision", shared.getInt("icon_theme_revision", 0) + 1).apply()
            return deleted
        }
        return false
    }

    private fun findIndexThemeFile(dir: File, depth: Int = 0): File? {
        if (depth > 3 || !dir.isDirectory) return null
        val direct = File(dir, "index.theme")
        if (direct.isFile) return direct
        val subdirs = dir.listFiles() ?: return null
        for (sub in subdirs) {
            if (sub.isDirectory && !sub.name.startsWith('.')) {
                val found = findIndexThemeFile(sub, depth + 1)
                if (found != null) return found
            }
        }
        return null
    }

    private val themeCandidateCache = LruCache<String, Boolean>(200)

    /**
     * Checks if an archive or directory actually contains a FreeDesktop index.theme file.
     * Prevents arbitrary zip files from displaying "Install as icon theme".
     */
    fun isIconTheme(entry: ResourceEntry, openStream: (() -> InputStream)? = null): Boolean {
        val cacheKey = "${entry.uri}:${entry.metadata.sizeBytes}:${entry.metadata.modifiedAtMillis}"
        themeCandidateCache.get(cacheKey)?.let { return it }

        val name = entry.metadata.name.lowercase(Locale.ROOT)

        if (entry.metadata.isDirectory) {
            val isTheme = if (entry.uri.scheme == "file") {
                val f = File(entry.uri.path ?: "")
                findIndexThemeFile(f) != null
            } else {
                name.contains("icon") || name.contains("theme")
            }
            themeCandidateCache.put(cacheKey, isTheme)
            return isTheme
        }

        val isArchive = name.endsWith(".zip") || name.endsWith(".tar.gz") || name.endsWith(".tgz") ||
            name.endsWith(".tar.xz") || name.endsWith(".txz") || name.endsWith(".tar.bz2") || name.endsWith(".tbz2") || name.endsWith(".tar")
        if (!isArchive) {
            themeCandidateCache.put(cacheKey, false)
            return false
        }

        // Fast inspection for local files
        if (entry.uri.scheme == "file") {
            val file = File(entry.uri.path ?: "")
            if (!file.isFile) return false

            if (name.endsWith(".zip")) {
                try {
                    ZipFile(file).use { zf ->
                        val hasIndex = zf.entries().asSequence().any {
                            val n = it.name.trimStart('/')
                            n.equals("index.theme", ignoreCase = true) || n.endsWith("/index.theme", ignoreCase = true)
                        }
                        themeCandidateCache.put(cacheKey, hasIndex)
                        return hasIndex
                    }
                } catch (_: Exception) {
                    themeCandidateCache.put(cacheKey, false)
                    return false
                }
            }

            // Tar archives (uncompressed or compressed)
            try {
                val bis = BufferedInputStream(file.inputStream())
                val tarIn: TarArchiveInputStream = when {
                    name.endsWith(".tar.gz") || name.endsWith(".tgz") -> TarArchiveInputStream(GzipCompressorInputStream(bis))
                    name.endsWith(".tar.xz") || name.endsWith(".txz") -> TarArchiveInputStream(XZCompressorInputStream(bis))
                    name.endsWith(".tar.bz2") || name.endsWith(".tbz2") -> TarArchiveInputStream(BZip2CompressorInputStream(bis))
                    else -> TarArchiveInputStream(bis)
                }
                tarIn.use { input ->
                    var count = 0
                    var tarEntry: TarArchiveEntry? = input.nextEntry
                    while (tarEntry != null && count < 100) {
                        val n = tarEntry.name.trimStart('/')
                        if (n.equals("index.theme", ignoreCase = true) || n.endsWith("/index.theme", ignoreCase = true)) {
                            themeCandidateCache.put(cacheKey, true)
                            return true
                        }
                        count++
                        tarEntry = input.nextEntry
                    }
                }
            } catch (_: Exception) {}
            themeCandidateCache.put(cacheKey, false)
            return false
        }

        // Non-local streams (SAF / SFTP / SMB / FTP)
        if (openStream != null) {
            try {
                if (name.endsWith(".zip")) {
                    ZipInputStream(BufferedInputStream(openStream())).use { zis ->
                        var count = 0
                        var ze = zis.nextEntry
                        while (ze != null && count < 100) {
                            val n = ze.name.trimStart('/')
                            if (n.equals("index.theme", ignoreCase = true) || n.endsWith("/index.theme", ignoreCase = true)) {
                                themeCandidateCache.put(cacheKey, true)
                                return true
                            }
                            count++
                            ze = zis.nextEntry
                        }
                    }
                } else {
                    val bis = BufferedInputStream(openStream())
                    val tarIn: TarArchiveInputStream = when {
                        name.endsWith(".tar.gz") || name.endsWith(".tgz") -> TarArchiveInputStream(GzipCompressorInputStream(bis))
                        name.endsWith(".tar.xz") || name.endsWith(".txz") -> TarArchiveInputStream(XZCompressorInputStream(bis))
                        name.endsWith(".tar.bz2") || name.endsWith(".tbz2") -> TarArchiveInputStream(BZip2CompressorInputStream(bis))
                        else -> TarArchiveInputStream(bis)
                    }
                    tarIn.use { input ->
                        var count = 0
                        var tarEntry: TarArchiveEntry? = input.nextEntry
                        while (tarEntry != null && count < 100) {
                            val n = tarEntry.name.trimStart('/')
                            if (n.equals("index.theme", ignoreCase = true) || n.endsWith("/index.theme", ignoreCase = true)) {
                                themeCandidateCache.put(cacheKey, true)
                                return true
                            }
                            count++
                            tarEntry = input.nextEntry
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        themeCandidateCache.put(cacheKey, false)
        return false
    }

    private fun extractArchive(openStream: () -> InputStream, archiveName: String, destination: File) {
        val lowerName = archiveName.lowercase(Locale.ROOT)
        val bis = BufferedInputStream(openStream())
        val deferredSymlinks = mutableMapOf<File, String>()

        when {
            lowerName.endsWith(".tar.gz") || lowerName.endsWith(".tgz") -> {
                extractTar(TarArchiveInputStream(GzipCompressorInputStream(bis)), destination, deferredSymlinks)
            }
            lowerName.endsWith(".tar.xz") || lowerName.endsWith(".txz") -> {
                extractTar(TarArchiveInputStream(XZCompressorInputStream(bis)), destination, deferredSymlinks)
            }
            lowerName.endsWith(".tar.bz2") || lowerName.endsWith(".tbz2") -> {
                extractTar(TarArchiveInputStream(BZip2CompressorInputStream(bis)), destination, deferredSymlinks)
            }
            lowerName.endsWith(".tar") -> {
                extractTar(TarArchiveInputStream(bis), destination, deferredSymlinks)
            }
            lowerName.endsWith(".zip") -> {
                IconThemeZipExtractor.extract(bis, destination, deferredSymlinks)
            }
            else -> {
                // Try zip first, then tar
                try {
                    IconThemeZipExtractor.extract(bis, destination, deferredSymlinks)
                } catch (_: Exception) {
                    val retryBis = BufferedInputStream(openStream())
                    extractTar(TarArchiveInputStream(retryBis), destination, deferredSymlinks)
                }
            }
        }

        // Resolve deferred symbolic links
        for ((linkFile, targetPath) in deferredSymlinks) {
            try {
                val target = File(linkFile.parentFile, targetPath)
                if (File(targetPath).isAbsolute || !target.canonicalPath.startsWith(destination.canonicalPath + File.separator)) continue
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    Files.createSymbolicLink(linkFile.toPath(), Paths.get(targetPath))
                } else {
                    // Fallback copy target if symlinks unsupported
                    val target = File(linkFile.parentFile, targetPath)
                    if (target.isFile) target.copyTo(linkFile, overwrite = true)
                }
            } catch (_: Exception) {
                // If symlink creation fails on filesystem, copy target file directly
                val target = File(linkFile.parentFile, targetPath)
                if (!File(targetPath).isAbsolute && target.canonicalPath.startsWith(destination.canonicalPath + File.separator) && target.isFile) {
                    try { target.copyTo(linkFile, overwrite = true) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun extractTar(tarIn: TarArchiveInputStream, destination: File, symlinks: MutableMap<File, String>) {
        tarIn.use { input ->
            var entry: TarArchiveEntry? = input.nextEntry
            while (entry != null) {
                val cleanName = entry.name.trimStart('/', '\\')
                if (cleanName.isNotEmpty()) {
                    val destFile = File(destination, cleanName)
                    // Security guard against path traversal
                    if (destFile.canonicalPath.startsWith(destination.canonicalPath + File.separator)) {
                        if (entry.isDirectory) {
                            destFile.mkdirs()
                        } else if (entry.isSymbolicLink && entry.linkName != null) {
                            destFile.parentFile?.mkdirs()
                            symlinks[destFile] = entry.linkName
                        } else {
                            destFile.parentFile?.mkdirs()
                            FileOutputStream(destFile).use { out ->
                                io.github.gretchycat.infinistream.copy(input, out)
                            }
                        }
                    }
                }
                entry = input.nextEntry
            }
        }
    }


    /**
     * Resolves an icon for a file by examining its MIME type, extension, and generic fallbacks.
     */
    private fun cachedThemeIcon(theme:FreeDesktopIconTheme,name:String,size:Int):Bitmap? {
        val folder = name.startsWith("folder") || name == "inode-directory" || name == "user-home"
        val file=theme.findIconFile(name,size) ?: run {
            if (folder) traceFolder("lookup:$name:$size", "icon=$name size=$size theme=${theme.info.id} root=${theme.info.rootDir} result=missing prepared=$defaultPrepared failed=$defaultPreparationFailed")
            return null
        }
        val sibling=File(file.parentFile,"$name.png")
        val index=File(theme.info.rootDir,"index.theme")
        val key="theme-render-v1:${revision()}:${theme.info.rootDir.absolutePath}:$name:$size:"+
            "${index.lastModified()}:${index.length()}:${file.absolutePath}:${file.lastModified()}:${file.length()}:"+
            "${sibling.lastModified()}:${sibling.length()}"
        fun trace(result: String) {
            if (folder) traceFolder("lookup:$name:$size", "icon=$name size=$size theme=${theme.info.id} file=$file canonical=${runCatching { file.canonicalPath }.getOrNull()} bytes=${file.length()} result=$result")
        }
        diskRenderMemory.get(key)?.let {trace("memory-hit bitmap=${it.generationId}");return it}
        val cached=ThemeIconDiskCache.read(diskCacheDir,key)
        val bitmap=cached ?: theme.getIconBitmap(name,size) ?: run { trace("render-failed");return null }
        trace("${if(cached!=null) "disk-hit" else "decoded"} bitmap=${bitmap.generationId}")
        diskRenderMemory.put(key,bitmap)
        if(cached==null)ThemeIconDiskCache.enqueueWrite(diskCacheDir,key,bitmap)
        return bitmap
    }

    fun revision(): String = "${getActiveThemeId()}:${shared.getInt("icon_theme_revision", 0)}:" +
        if (getActiveThemeId() == BundledDefaultThemeInfo.PREFERENCE_ID) "${BundledDefaultThemeInfo.CONTENT_REVISION}:$DEFAULT_INSTALL_VERSION" else ""
    fun resolveLogicalIcon(name: String, size: Int): Bitmap? {
        refreshActiveTheme(); if(name.isBlank() || name.contains('/') || name.contains('\\')) return null
        val key=revision()
        firstFrameIcons.get("$key:$name:$size")?.takeIf {System.nanoTime()/1_000_000-it.checkedAt in 0..5000}?.let {return it.bitmap}
        val bitmap=activeTheme?.let {cachedThemeIcon(it,name,size)}
        if(bitmap!=null && key==revision())firstFrameIcons.put("$key:$name:$size",HotIcon(bitmap,System.nanoTime()/1_000_000))
        return bitmap
    }
    /** Memory-only first-frame artwork; callers must not decode theme files on the UI thread. */
    fun peekFileIcon(meta:ResourceMetadata,size:Int):Bitmap? {
        val id=getActiveThemeId()
        if(id.isNullOrBlank())return null
        val candidates=if(meta.isDirectory)buildFolderIconCandidates(meta.name)
            else bundledExtensionIcons(meta.name, com.infinifolder.mime.MimeRegistry.effective(meta.name,meta.mimeType)) +
                bundledMimeOverrideIcons(com.infinifolder.mime.MimeRegistry.effective(meta.name,meta.mimeType)) +
                buildMimeIconCandidates(meta)
        val key=revision()
        return candidates.filterNot { !meta.isDirectory && it in setOf("application-octet-stream","unknown",
            "text-x-generic","image-x-generic","video-x-generic","audio-x-generic","font-x-generic","package-x-generic") }
            .firstNotNullOfOrNull {firstFrameIcons.get("$key:$it:$size")?.bitmap}
    }

    /** Broad theme placeholders must not hide the generated MIME/extension label. */
    fun resolveMimeSpecific(mime:String,size:Int,iconName:String?=null):Bitmap? =
        resolveMimeSpecific(mime,size,iconName,null)

    fun resolveMimeSpecific(mime:String,size:Int,iconName:String?,fileName:String?):Bitmap? {
        val defaults = com.infinifolder.mime.MimeRegistry.iconCandidates(mime)
        val custom = iconName?.takeIf { it != defaults.firstOrNull() }
        return (bundledExtensionIcons(fileName,mime) + bundledMimeOverrideIcons(mime) +
            listOfNotNull(custom, iconName) + defaults).distinct()
        .filterNot {it in setOf("application-octet-stream","unknown","text-x-generic","image-x-generic",
            "video-x-generic","audio-x-generic","font-x-generic","package-x-generic")}
        .firstNotNullOfOrNull {resolveLogicalIcon(it,size)}
    }

    private fun bundledExtensionIcons(fileName:String?,mime:String):List<String> {
        if (getActiveThemeId() != BundledDefaultThemeInfo.PREFERENCE_ID || fileName == null) return emptyList()
        val name = fileName.lowercase(Locale.ROOT)
        // Prefer explicit CSV icon assignments first. They describe artwork,
        // not MIME/type detection, so a known extension always gets its overlay
        // even when the backend reports only a broad MIME such as octet-stream.
        // For legacy theme aliases, keep the existing resolved-MIME guard.
        val normalizedMime = com.infinifolder.mime.MimeRegistry.normalize(mime)
        var dot = name.indexOf('.')
        while (dot >= 0) {
            val ext = name.substring(dot + 1)
            val extensionOverride = BundledDefaultThemeInfo.FILE_ICON_EXTENSION_OVERRIDES[ext]
            val mimeOverride = BundledDefaultThemeInfo.FILE_ICON_MIME_OVERRIDES[normalizedMime]
            val extensionHasOverlay = ext in BundledIconStyle.FILE_ICON_EXTENSION_OVERLAYS
            val mimeHasOverlay = normalizedMime in BundledIconStyle.FILE_ICON_MIME_OVERLAYS
            // When the filename has only a generic base assignment but the
            // resolved MIME has a stamped variant, the stamped variant wins.
            if (mimeHasOverlay && !extensionHasOverlay && mimeOverride != null)
                return listOf(mimeOverride)
            if (extensionOverride != null) return listOf(extensionOverride)
            if (BundledDefaultThemeInfo.EXTENSION_MIME_TYPES[ext] == normalizedMime)
                return listOf("application-x-extension-$ext")
            dot = name.indexOf('.', dot + 1)
        }
        return emptyList()
    }

    private fun bundledMimeOverrideIcons(mime:String):List<String> {
        if (getActiveThemeId() != BundledDefaultThemeInfo.PREFERENCE_ID) return emptyList()
        val normalized = com.infinifolder.mime.MimeRegistry.normalize(mime)
        return BundledDefaultThemeInfo.FILE_ICON_MIME_OVERRIDES[normalized]?.let(::listOf).orEmpty()
    }

    /** MP1/MP2/MP3 and other shared-MIME families can have extension-specific theme artwork. */
    fun resolveAudioIcon(meta:ResourceMetadata,size:Int,iconName:String):Bitmap? {
        val mime=com.infinifolder.mime.MimeRegistry.effective(meta.name,meta.mimeType)
        val defaults=com.infinifolder.mime.MimeRegistry.iconCandidates(mime)
        val custom=iconName.takeIf {it.isNotBlank() && it!=defaults.first()}
        val extension=com.infinifolder.preview.AudioIconFormats.extension(meta.name,mime)
        val extensionIcons=extension?.let { ext -> listOf(
            "audio-$ext", "audio-x-$ext", "application-x-extension-$ext",
            "application-x-$ext", "file-$ext"
        ) }.orEmpty()
        return (bundledExtensionIcons(meta.name,mime) + bundledMimeOverrideIcons(mime) +
            extensionIcons + listOfNotNull(custom) + defaults)
            .distinct()
            .filterNot {it in setOf("audio-x-generic","application-octet-stream","unknown")}
            .firstNotNullOfOrNull {resolveLogicalIcon(it,size)}
    }
    fun resolveMimeDefaults(mime:String,size:Int):Bitmap? = com.infinifolder.mime.MimeRegistry.iconCandidates(mime)
        .firstNotNullOfOrNull {resolveLogicalIcon(it,size)}
    fun resolveMimeCategory(mime: String, size: Int): Bitmap? {
        val category = mime.substringBefore('/')
        return resolveLogicalIcon("$category-x-generic", size)
            ?: resolveLogicalIcon("application-octet-stream", size) ?: resolveLogicalIcon("unknown", size)
    }

    /** Raw CSV artwork for installed-app categories, with the provider emoji as its caller fallback. */
    fun resolveAppCategoryIcon(category: String, size: Int): Bitmap? {
        refreshActiveTheme()
        val key = category.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }
        if (key.isEmpty()) return null
        val candidate = BundledDefaultThemeInfo.CATEGORY_ICONS[key] ?: "category-$key"
        return resolveLogicalIcon(candidate, size)
    }
    fun resolveSchemeIcon(scheme: String, size: Int): Bitmap? {
        val keys = when(scheme.lowercase(Locale.ROOT)) {
            "http", "https" -> listOf("web-browser", "applications-internet")
            "ftp", "ftps" -> listOf("folder-remote", "network-server")
            "ssh", "sftp", "sshfs" -> listOf("utilities-terminal", "network-server")
            "smb", "cifs", "nfs", "webdav", "dav", "davs" -> listOf("folder-network", "folder-remote", "network-server")
            "mailto" -> listOf("internet-mail", "mail-message-new")
            "tel", "sms" -> listOf("phone", "call-start")
            "irc", "ircs" -> listOf("internet-group-chat", "im-message-new")
            "magnet", "torrent" -> listOf("magnet", "application-x-bittorrent")
            "content" -> listOf("folder-documents", "text-x-generic")
            else -> listOf("x-scheme-handler-$scheme", "emblem-symbolic-link")
        }
        return (listOf("x-scheme-handler-${scheme.lowercase(Locale.ROOT)}") + keys).distinct()
            .firstNotNullOfOrNull { resolveLogicalIcon(it, size) }
    }

    fun resolveFileIcon(meta: ResourceMetadata, targetSizePx: Int, includeGenericFallback: Boolean = true): Bitmap? {
        refreshActiveTheme()
        val theme = activeTheme ?: return null
        val mime = com.infinifolder.mime.MimeRegistry.effective(meta.name,meta.mimeType)
        val candidates = bundledExtensionIcons(meta.name,mime) + bundledMimeOverrideIcons(mime) + buildMimeIconCandidates(meta)
        for (candidate in candidates) {
            if (!includeGenericFallback && candidate in setOf("application-octet-stream", "unknown")) continue
            val bmp = resolveLogicalIcon(candidate, targetSizePx)
            if (bmp != null) return bmp
        }
        return null
    }

    /**
     * Resolves an icon for a directory by checking standard folder names (Downloads, Documents, etc.)
     * and generic folder fallbacks.
     */
    fun resolveFolderIcon(folderName: String, targetSizePx: Int): Bitmap? {
        refreshActiveTheme()
        val candidates = buildFolderIconCandidates(folderName)
        val details = "folder=$folderName size=$targetSizePx selected=${getActiveThemeId()} active=${activeTheme?.info?.id} candidates=$candidates"
        if (activeTheme == null) {
            traceFolder("folder:$folderName:$targetSizePx", "$details result=no-active-theme")
            return null
        }
        for (candidate in candidates) {
            val bmp = resolveLogicalIcon(candidate, targetSizePx)
            if (bmp != null) {
                traceFolder("folder:$folderName:$targetSizePx", "$details chosen=$candidate")
                return bmp
            }
        }
        traceFolder("folder:$folderName:$targetSizePx", "$details result=no-renderable-candidate")
        return null
    }

    private fun traceFolder(key: String, details: String) {
        val value = "revision=${revision()} $details"
        val changed = synchronized(folderDiagnostics) { folderDiagnostics.put(key, value) != value }
        if (changed) com.infinifolder.storage.DiagnosticLog.record("icon-theme.folder", value)
    }

    /** Memory-only details retained for a debug dump even after the event log rolls over. */
    fun debugFolderState(): String = buildString {
        append("iconTheme selected=${getActiveThemeId()} active=${activeTheme?.info?.id} revision=${revision()}")
        append(" prepared=$defaultPrepared failed=$defaultPreparationFailed root=$defaultThemeRoot")
        synchronized(folderDiagnostics) { folderDiagnostics.forEach { (key, value) -> append("\n$key $value") } }
    }

    /**
     * Resolves a place icon (e.g. internal storage, application public, home, trash).
     */
    fun resolvePlaceIcon(placeId: String, targetSizePx: Int): Bitmap? {
        refreshActiveTheme()
        if(activeTheme==null)return null
        for (candidate in placeIconCandidates(placeId)) {
            val bmp = resolveLogicalIcon(candidate, targetSizePx)
            if (bmp != null) return bmp
        }
        return null
    }

    /** First-frame place artwork comes from memory; theme decoding stays on workers. */
    fun peekPlaceIcon(placeId:String,size:Int):Bitmap? {
        if(getActiveThemeId().isNullOrBlank())return null
        val key=revision()
        return placeIconCandidates(placeId).firstNotNullOfOrNull {firstFrameIcons.get("$key:$it:$size")?.bitmap}
    }

    private fun placeIconCandidates(placeId:String):List<String> {
        val lower = placeId.lowercase(Locale.ROOT)
        return when {
            lower == "installed_apps" -> listOf("start-here-android", "view-app-grid", "applications-all", "applications-other")
            lower.startsWith("internal_shared") -> listOf("drive-harddisk", "drive-removable-media", "folder")
            lower.startsWith("usb_storage") -> listOf("drive-removable-media-usb", "drive-removable-media-usb-pendrive", "drive-removable-media", "folder")
            lower.startsWith("sd_card") -> listOf("media-flash-sd-mmc", "media-flash-sd", "drive-removable-media-sd", "drive-removable-media", "folder")
            lower.startsWith("removable_storage") -> listOf("drive-removable-media", "drive-harddisk", "folder")
            lower.startsWith("cloud_storage") -> listOf("folder-cloud", "cloud-storage", "folder-remote", "network-server", "folder")
            lower.startsWith("application_public") -> listOf("folder-application-public", "applications-other", "system-run", "folder")
            lower.startsWith("sftp") || lower.startsWith("ftp") || lower.startsWith("smb") || lower.startsWith("webdav") || lower.startsWith("network") ->
                listOf("network-server", "folder-remote", "network-workgroup", "folder")
            lower.startsWith("user_home") || lower.startsWith("home") -> listOf("user-home", "folder-home", "folder")
            lower.startsWith("trash") -> listOf("user-trash", "user-trash-full", "folder")
            else -> {
                val key = lower.filter { it in 'a'..'z' || it in '0'..'9' }
                listOfNotNull(BundledDefaultThemeInfo.CUSTOM_PLACE_ICONS[key], "folder")
            }
        }
    }

    companion object {
        const val DEFAULT_THEME_ID = BundledDefaultThemeInfo.PREFERENCE_ID
        // Reinstall bundles extracted before ZIP central-directory mode handling.
        private const val DEFAULT_INSTALL_VERSION = "zip-v2"
        private val folderDiagnostics = object : LinkedHashMap<String, String>(128, .75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 128
        }
        private val defaultInstallLock = Any()
        private val defaultInstalls = ConcurrentHashMap<String, java.util.concurrent.CompletableFuture<Boolean>>()
        private val defaultInstaller = java.util.concurrent.Executors.newSingleThreadExecutor { work ->
            Thread(work, "BundledIconTheme").apply { isDaemon = true }
        }
        private val diskRenderMemory=object:LruCache<String,Bitmap>(6*1024*1024) {
            override fun sizeOf(key:String,value:Bitmap)=value.allocationByteCount
        }
        private data class HotIcon(val bitmap:Bitmap,val checkedAt:Long)
        private val firstFrameIcons=object:LruCache<String,HotIcon>(6*1024*1024) {
            override fun sizeOf(key:String,value:HotIcon)=value.bitmap.allocationByteCount
        }
        fun buildMimeIconCandidates(meta: ResourceMetadata): List<String> {
            val mime = com.infinifolder.mime.MimeRegistry.effective(meta.name, meta.mimeType)
            val candidates = com.infinifolder.mime.MimeRegistry.iconCandidates(mime)
            val extension = meta.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
            if (extension.isEmpty() || !extension.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return candidates
            val generic = setOf("application-octet-stream", "unknown", "text-x-generic", "image-x-generic",
                "audio-x-generic", "video-x-generic", "font-x-generic")
            val audio=com.infinifolder.preview.AudioIconFormats.extension(meta.name,mime)
                ?.takeIf {com.infinifolder.preview.AudioIconFormats.isAudio(mime)}
                ?.let {listOf("audio-$it","audio-x-$it")}.orEmpty()
            return (audio + candidates.filterNot { it in generic } +
                listOf("application-x-extension-$extension", "application-x-$extension", "text-x-$extension") +
                candidates.filter { it in generic }).distinct()
        }

        fun buildFolderIconCandidates(folderName: String): List<String> {
            val list = mutableListOf<String>()
            val lower = folderName.lowercase(Locale.ROOT)

            lower.filter { it in 'a'..'z' || it in '0'..'9' }
                .let(BundledDefaultThemeInfo.CUSTOM_PLACE_ICONS::get)?.let(list::add)

            when (lower) {
                "download", "downloads" -> {
                    list.add("folder-download")
                    list.add("folder-downloads")
                }
                "document", "documents", "docs" -> {
                    list.add("folder-documents")
                }
                "music" -> {
                    list.add("folder-music")
                    list.add("folder-audio")
                }
                "audio" -> {
                    list.add("folder-audio")
                    list.add("folder-music")
                }
                "podcasts" -> {
                    list.add("folder-podcasts")
                    list.add("folder-music")
                    list.add("folder-audio")
                }
                "picture", "pictures", "photo", "photos" -> {
                    list.add("folder-pictures")
                    list.add("folder-images")
                }
                "images" -> {
                    list.add("folder-images")
                    list.add("folder-pictures")
                }
                "dcim" -> {
                    list.add("folder-dcim")
                    list.add("folder-camera")
                    list.add("folder-pictures")
                    list.add("folder-images")
                }
                "video", "videos" -> {
                    list.add("folder-videos")
                    list.add("folder-movies")
                }
                "movie", "movies" -> {
                    list.add("folder-movies")
                    list.add("folder-videos")
                }
                "desktop" -> {
                    list.add("user-desktop")
                    list.add("folder-desktop")
                }
                "android", ".android" -> list.add("folder-android")
                "public" -> {
                    list.add("folder-public")
                    list.add("folder-publicshare")
                    list.add("folder-remote")
                }
                "home", "root" -> {
                    list.add("user-home")
                    list.add("folder-home")
                }
                // Shared with the custom theme packager: Ringtones,
                // Notifications, Alarms, Fonts and every other declared role.
                else -> BundledDefaultThemeInfo.DIRECTORY_ICONS[lower]?.let(list::add)
            }

            // Standard folder fallbacks
            list.add("folder")
            list.add("inode-directory")
            return list.distinct()
        }
    }
}
