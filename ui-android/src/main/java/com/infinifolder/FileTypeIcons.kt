package com.infinifolder

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Picture
import android.graphics.Typeface
import android.util.LruCache
import com.infinifolder.mime.MimeRegistry
import com.infinifolder.model.ResourceMetadata
import io.github.gretchycat.infiniscribe.DocumentFormats
import com.infinifolder.preview.AudioIconFormats
import com.infinifolder.archive.ArchiveFormats
import java.util.Locale
import com.caverock.androidsvg.SVG
import com.infinifolder.theme.BundledDefaultThemeInfo
import com.infinifolder.theme.BundledIconStyle
import com.infinifolder.storage.DiagnosticLog

/** Type-specific fallback artwork; never reads a document to draw its icon. */
object FileTypeIcons {
    private val cache = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    private val pictures = mutableMapOf<String, Picture?>()
    private val overlayPictures = mutableMapOf<String, Picture?>()

    /** Records the canonical SVG once per base, then draws from memory at any size. */
    private fun drawBase(canvas: Canvas, base: String) {
        if (!pictures.containsKey(base)) pictures[base] = runCatching {
            val svg = SVG.getFromString(checkNotNull(BundledIconStyle.BASE_SVGS[base]))
            svg.setDocumentWidth(128f); svg.setDocumentHeight(128f)
            val picture = Picture()
            val recording = picture.beginRecording(128, 128)
            try { svg.renderToCanvas(recording) } finally { picture.endRecording() }
            picture
        }.onFailure { DiagnosticLog.record("icon.default.base.failed", "base=$base", it) }.getOrNull()
        pictures[base]?.let(canvas::drawPicture)
    }

    @Synchronized
    fun folder(requestedSize: Int, archive: Boolean = false): Bitmap {
        val size=requestedSize.coerceIn(1,1024)
        val key="folder:$archive:$size"
        cache.get(key)?.let { return it }
        val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(bitmap);canvas.scale(size/128f,size/128f)
        drawBase(canvas,if(archive)"archive" else "folder")
        cache.put(key,bitmap);return bitmap
    }

    fun hasStampedFileOverride(meta: ResourceMetadata, mime: String): Boolean {
        val extension = explicitOverrideExtension(meta.name)
        val normalizedMime = MimeRegistry.normalize(mime)
        return (extension != null && extension in BundledIconStyle.FILE_ICON_EXTENSION_OVERLAYS) ||
            normalizedMime in BundledIconStyle.FILE_ICON_MIME_OVERLAYS
    }

    private fun explicitOverrideExtension(name: String): String? {
        val lower = name.lowercase(Locale.ROOT)
        var dot = lower.indexOf('.')
        while (dot >= 0) {
            val extension = lower.substring(dot + 1)
            if (extension in BundledDefaultThemeInfo.FILE_ICON_EXTENSION_OVERRIDES) return extension
            dot = lower.indexOf('.', dot + 1)
        }
        return null
    }

    private fun associatedExtension(name: String, mime: String): String? =
        explicitOverrideExtension(name) ?: run {
            val lower = name.lowercase(Locale.ROOT)
            var dot = lower.indexOf('.')
            while (dot >= 0) {
                val extension = lower.substring(dot + 1)
                if (BundledDefaultThemeInfo.EXTENSION_MIME_TYPES[extension] == mime) return@run extension
                dot = lower.indexOf('.', dot + 1)
            }
            null
        }

    /** Repository-supplied overlay fallback; does not depend on theme extraction. */
    private fun fileOverrideOverlay(extension: String?, mime: String): Pair<String, String>? {
        val extensionOverrideExists = extension != null &&
            extension in BundledDefaultThemeInfo.FILE_ICON_EXTENSION_OVERRIDES
        val extensionOverlay = extension?.let(BundledIconStyle.FILE_ICON_EXTENSION_OVERLAYS::get)
        val mimeOverrideExists = mime in BundledDefaultThemeInfo.FILE_ICON_MIME_OVERRIDES
        val mimeOverlay = BundledIconStyle.FILE_ICON_MIME_OVERLAYS[mime]
        if (mimeOverrideExists && mimeOverlay != null && extensionOverlay == null)
            return "mime:$mime" to mimeOverlay
        if (extensionOverrideExists) return extensionOverlay?.let { "extension:$extension" to it }
        return mimeOverlay?.let { "mime:$mime" to it }
    }

    private fun drawOverlay(canvas: Canvas, overlay: Pair<String, String>?) {
        overlay ?: return
        val (key, source) = overlay
        if (!overlayPictures.containsKey(key)) overlayPictures[key] = runCatching {
            val svg = SVG.getFromString(source)
            svg.setDocumentWidth(128f); svg.setDocumentHeight(128f)
            val picture = Picture()
            val recording = picture.beginRecording(128, 128)
            try { svg.renderToCanvas(recording) } finally { picture.endRecording() }
            picture
        }.onFailure { DiagnosticLog.record("icon.default.overlay.failed", "key=$key", it) }.getOrNull()
        overlayPictures[key]?.let(canvas::drawPicture)
    }

    /** Runtime parser registrations may add an extension without a theme-specific icon. */
    private fun runtimeAssociatedExtension(name: String, mime: String): String? {
        val lower = name.lowercase(Locale.ROOT)
        var dot = lower.indexOf('.')
        while (dot >= 0) {
            val extension = lower.substring(dot + 1)
            if (MimeRegistry.runtimeAssociations()[extension].orEmpty().any {
                    MimeRegistry.normalize(it) == mime
                }) return extension
            dot = lower.indexOf('.', dot + 1)
        }
        return null
    }

    /** App-drawer artwork for Android's virtual installed-applications root. */
    @Synchronized
    fun installedApplications(requestedSize:Int):Bitmap {
        val size=requestedSize.coerceIn(1,1024)
        val key="installed-applications:$size"
        cache.get(key)?.let {return it}
        val bitmap=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888)
        val canvas=Canvas(bitmap);canvas.scale(size/64f,size/64f)
        val paint=Paint(Paint.ANTI_ALIAS_FLAG)
        val colours=intArrayOf(0xff56b6f2.toInt(),0xff8acb57.toInt(),0xffffb74d.toInt(),
            0xffb18be8.toInt(),0xff68c9c0.toInt(),0xffee8194.toInt(),
            0xff8acb57.toInt(),0xffffb74d.toInt(),0xff56b6f2.toInt())
        for(row in 0..2)for(col in 0..2) {
            val x=5f+col*19f;val y=5f+row*19f
            paint.color=colours[row*3+col]
            canvas.drawRoundRect(x,y,x+16f,y+16f,4f,4f,paint)
        }
        cache.put(key,bitmap);return bitmap
    }

    @Synchronized
    fun bitmap(meta: ResourceMetadata, requestedSize: Int, resolvedMime: String? = null): Bitmap {
        val mime = resolvedMime?.let(MimeRegistry::normalize) ?: MimeRegistry.effective(meta.name, meta.mimeType)
        val extension = meta.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        // Viewer routing may offer a text fallback for an otherwise unknown
        // binary MIME. That capability must not turn the icon into a TXT label.
        val text = !MimeRegistry.isUnspecified(mime) && MimeRegistry.isTextBased(mime)
        val known=!MimeRegistry.isUnspecified(mime)
        val audio=AudioIconFormats.isAudio(mime)
        val audioLabel=if(audio)AudioIconFormats.label(meta.name,mime) else null
        val themeExtension = associatedExtension(meta.name, mime)
        val fileOverlay = fileOverrideOverlay(themeExtension, mime)
        val labelExtension = themeExtension ?: runtimeAssociatedExtension(meta.name, mime)
        val explicitExtension = explicitOverrideExtension(meta.name)
        val mimeOverrideHasOverlay = mime in BundledDefaultThemeInfo.FILE_ICON_MIME_OVERRIDES &&
            mime in BundledIconStyle.FILE_ICON_MIME_OVERLAYS
        val extensionOverrideHasOverlay = explicitExtension?.let {
            it in BundledIconStyle.FILE_ICON_EXTENSION_OVERLAYS
        } == true
        val preferMimeOverride = mimeOverrideHasOverlay && !extensionOverrideHasOverlay
        val overrideBase = when {
            preferMimeOverride -> BundledIconStyle.MIME_BASES[mime]
            explicitExtension != null -> BundledIconStyle.EXTENSION_BASES[explicitExtension]
            mime in BundledDefaultThemeInfo.FILE_ICON_MIME_OVERRIDES -> BundledIconStyle.MIME_BASES[mime]
            else -> null
        }
        val base = overrideBase ?: themeExtension?.let(BundledIconStyle.EXTENSION_BASES::get)
            ?: BundledIconStyle.MIME_BASES[mime] ?: when {
                mime.startsWith("font/") || mime == "application/font-sfnt" -> "document"
                audio -> "audio"
                mime.startsWith("image/") -> "image"
                mime.startsWith("video/") -> "video"
                ArchiveFormats.isDefaultBrowsableArchive("", mime) -> "archive"
                text || DocumentFormats.forMime(mime)!=null -> "document"
                else -> "binary"
            }
        val mimeLabel=when {
            audioLabel!=null -> audioLabel
            mime=="application/msword" -> "DOC"
            mime.contains("wordprocessingml") -> "DOCX"
            mime.contains("spreadsheetml") -> "XLSX"
            mime.contains("presentationml") -> "PPTX"
            mime=="application/vnd.android.package-archive" -> "APK"
            else -> mime.substringAfter('/').removePrefix("x-").removePrefix("vnd.")
        }
        val documentLabel=DocumentFormats.forMime(mime)?.let {DocumentFormats.canonicalExtension(meta.name,mime)}
        val label = (audioLabel ?: labelExtension ?: documentLabel ?: if(text)"TXT" else if(known)mimeLabel else extension.ifBlank {"FILE"}).uppercase(Locale.ROOT).filter { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }.take(8).ifBlank { "FILE" }
        val size = requestedSize.coerceIn(1, 1024)
        val key = "$base:$label:${fileOverlay?.first.orEmpty()}:$size"
        cache.get(key)?.let { return it }
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.scale(size / 128f, size / 128f)
        drawBase(canvas, base)
        drawOverlay(canvas, fileOverlay)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = BundledIconStyle.labelColor(label) }
        canvas.drawRoundRect(BundledIconStyle.LABEL_LEFT, BundledIconStyle.LABEL_TOP,
            BundledIconStyle.LABEL_RIGHT, BundledIconStyle.LABEL_BOTTOM, 8f, 8f, paint)
        paint.color = Color.WHITE; paint.style = Paint.Style.STROKE; paint.strokeWidth = 1.5f
        paint.alpha = BundledIconStyle.LABEL_STROKE_ALPHA
        canvas.drawRoundRect(BundledIconStyle.LABEL_LEFT, BundledIconStyle.LABEL_TOP,
            BundledIconStyle.LABEL_RIGHT, BundledIconStyle.LABEL_BOTTOM, 8f, 8f, paint)
        paint.alpha = 255
        paint.style = Paint.Style.FILL; paint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        paint.textSize = 16f
        paint.textSize *= minOf(1f, 108f / paint.measureText(label).coerceAtLeast(1f))
        paint.textAlign = Paint.Align.CENTER
        canvas.drawText(label, 64f, BundledIconStyle.LABEL_BASELINE, paint)
        cache.put(key, bitmap)
        return bitmap
    }
}
