package com.rud.ia

import com.android.apksig.ApkVerifier
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectEditorTest {
    @Test
    fun acceptsOneGigabyteAndRejectsAnythingLarger() {
        ProjectEditor.checkApkSize(ProjectEditor.MAX_APK_BYTES)
        assertThrows(ModelException::class.java) {
            ProjectEditor.checkApkSize(ProjectEditor.MAX_APK_BYTES + 1)
        }
    }

    @Test
    fun onlySmallReadableTextFilesAreEditable() {
        assertTrue(ProjectEditor.isEditable("assets/config.json", 100))
        assertFalse(ProjectEditor.isEditable("res/logo.png", 100))
        assertFalse(ProjectEditor.isEditable("assets/Huge.json", 50_000))
        val apk = createApk(binaryManifest = true)
        val entries = ProjectEditor.inspectApk(apk)
        assertTrue(entries.first { it.path == "assets/config.json" }.editable)
        assertFalse(entries.first { it.path == "AndroidManifest.xml" }.editable)
    }

    @Test
    fun editsApkDirectlyPreservesStoredResourcesAndRemovesOldSignatures() {
        val source = createApk(binaryManifest = true, oldSignature = true)
        val output = File.createTempFile("edited", ".apk")
        ProjectEditor.writeApk(source, mapOf("assets/config.json" to "{\"moedas\":999}\n"), output)
        ZipFile(output).use { zip ->
            assertEquals("{\"moedas\":999}\n", zip.getInputStream(zip.getEntry("assets/config.json")).reader().readText())
            assertEquals(ZipEntry.STORED, zip.getEntry("resources.arsc").method)
            assertEquals(ZipEntry.STORED, zip.getEntry("lib/arm64-v8a/libgame.so").method)
            assertNull(zip.getEntry("META-INF/OLD.SF"))
            assertTrue(byteArrayOf(3, 0, 8, 0).contentEquals(zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()))
        }
        assertEquals("{\"moedas\":10}\n", ProjectEditor.readText(source, "assets/config.json"))
    }

    @Test
    fun editedApkIsSignedAndPassesAndroidSignatureVerification() {
        val source = createApk(binaryManifest = true)
        val unsigned = File.createTempFile("unsigned", ".apk")
        val signed = File.createTempFile("signed", ".apk")
        val keyStore = File.createTempFile("editor-key", ".p12").apply { delete() }
        ProjectEditor.writeApk(source, mapOf("assets/config.json" to "{\"moedas\":999}\n"), unsigned)
        ProjectEditor.signApk(unsigned, signed, keyStore)
        val result = ApkVerifier.Builder(signed)
            .setMinCheckedPlatformVersion(24)
            .setMaxCheckedPlatformVersion(34)
            .build()
            .verify()
        assertTrue(result.isVerified)
        assertTrue(result.isVerifiedUsingV2Scheme)
    }

    @Test
    fun findsFileFromPortugueseRequest() {
        val texts = mapOf(
            "assets/strings.json" to "{\"title\":\"Jogo\"}",
            "assets/config.json" to "{\"start_coins\":10,\"coins_max\":100}"
        )
        assertEquals("assets/config.json", ProjectEditor.findBestFile(texts, "quero 99999 moedas"))
        assertNull(ProjectEditor.findBestFile(texts, "ok"))
    }

    @Test
    fun extractsCodeFromFencedAnswer() {
        assertEquals("val a = 1\n", ProjectEditor.extractCode("Aqui:\n```kotlin\nval a = 1\n```\nPronto"))
    }

    private fun createApk(binaryManifest: Boolean, oldSignature: Boolean = false): File {
        val file = File.createTempFile("source", ".apk")
        ZipOutputStream(file.outputStream()).use { zip ->
            add(zip, "AndroidManifest.xml", if (binaryManifest) byteArrayOf(3, 0, 8, 0) else "<manifest/>".toByteArray(), stored = true)
            add(zip, "resources.arsc", byteArrayOf(2, 0, 12, 0, 3, 4, 5), stored = true)
            add(zip, "lib/arm64-v8a/libgame.so", byteArrayOf(7, 6, 5), stored = true)
            add(zip, "assets/config.json", "{\"moedas\":10}\n".toByteArray())
            add(zip, "classes.dex", byteArrayOf(100, 101, 120, 10), stored = true)
            if (oldSignature) add(zip, "META-INF/OLD.SF", "old".toByteArray())
        }
        return file
    }

    private fun add(zip: ZipOutputStream, path: String, bytes: ByteArray, stored: Boolean = false) {
        val entry = ZipEntry(path)
        if (stored) {
            entry.method = ZipEntry.STORED
            entry.size = bytes.size.toLong()
            entry.compressedSize = bytes.size.toLong()
            entry.crc = CRC32().apply { update(bytes) }.value
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }
}
