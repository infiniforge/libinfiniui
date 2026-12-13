package com.infinifolder.theme

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class IconThemeZipExtractorTest {
    private fun archive(vararg rows: Triple<String, String, Int>): ByteArray = ByteArrayOutputStream().also { bytes ->
        ZipArchiveOutputStream(bytes).use { zip ->
            for ((name, content, mode) in rows) {
                val entry = ZipArchiveEntry(name).apply { unixMode = mode }
                zip.putArchiveEntry(entry)
                zip.write(content.toByteArray())
                zip.closeArchiveEntry()
            }
        }
    }.toByteArray()

    @Test fun compactFolderAliasesResolveToSvgInsteadOfBeingWrittenAsPathText() {
        val dir = Files.createTempDirectory("theme-zip-").toFile()
        try {
            val svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><path d=\"M1 1h4v4z\"/></svg>"
            val bytes = archive(
                Triple("theme/scalable/folder-music.svg", "../artwork/music.svg", 0xA1FF),
                Triple("theme/artwork/music.svg", svg, 0x81A4),
            )
            val links = mutableMapOf<File, String>()
            IconThemeZipExtractor.extract(ByteArrayInputStream(bytes), dir, links)
            val alias = File(dir, "theme/scalable/folder-music.svg")
            assertEquals("../artwork/music.svg", links[alias])
            assertFalse("Alias must not be a regular file containing its target path", alias.exists())
            Files.createSymbolicLink(alias.toPath(), java.nio.file.Paths.get(links.getValue(alias)))
            assertEquals(svg, alias.readText())
            assertEquals(File(dir, "theme/artwork/music.svg").canonicalFile, alias.canonicalFile)
            assertFalse(dir.listFiles()!!.any { it.name.startsWith(".theme-") })
        } finally { dir.deleteRecursively() }
    }

    @Test fun ordinarySvgEntriesRemainArtworkAndTraversalIsIgnored() {
        val parent = Files.createTempDirectory("theme-safe-").toFile()
        try {
            val dir = File(parent, "out")
            val links = mutableMapOf<File, String>()
            IconThemeZipExtractor.extract(ByteArrayInputStream(archive(
                Triple("folder.svg", "<svg/>", 0x81A4),
                Triple("../escape.svg", "outside", 0x81A4),
            )), dir, links)
            assertEquals("<svg/>", File(dir, "folder.svg").readText())
            assertTrue(links.isEmpty())
            assertFalse(File(parent, "escape.svg").exists())
        } finally { parent.deleteRecursively() }
    }
}
