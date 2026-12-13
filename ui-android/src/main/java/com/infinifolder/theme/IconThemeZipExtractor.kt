package com.infinifolder.theme

import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.io.InputStream

/** ZIP Unix modes live in the central directory, unavailable to a streaming ZIP reader. */
internal object IconThemeZipExtractor {
    fun extract(input: InputStream, destination: File, symlinks: MutableMap<File, String>) {
        check(destination.isDirectory || destination.mkdirs()) { "Cannot create theme destination" }
        val archive = File.createTempFile(".theme-", ".zip", destination)
        try {
            input.use { source -> archive.outputStream().use { source.copyTo(it) } }
            ZipFile.builder().setFile(archive).get().use { zip ->
                val entries = zip.entries
                val root = destination.canonicalPath + File.separator
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name.trimStart('/', '\\')
                    if (name.isEmpty()) continue
                    val file = File(destination, name)
                    if (!file.canonicalPath.startsWith(root) || file == archive) continue
                    if (entry.isDirectory) {
                        file.mkdirs()
                    } else if (entry.isUnixSymlink) {
                        file.parentFile?.mkdirs()
                        val target = zip.getInputStream(entry).use { source ->
                            io.github.gretchycat.infinistream.readBytes(source, 4096).toString(Charsets.UTF_8)
                        }
                        symlinks[file] = target
                    } else {
                        file.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { source -> file.outputStream().use { source.copyTo(it) } }
                    }
                }
            }
        } finally { archive.delete() }
    }
}
