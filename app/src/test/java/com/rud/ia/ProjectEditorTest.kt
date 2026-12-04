package com.rud.ia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class ProjectEditorTest {
    @Test
    fun zipRoundTripKeepsAllFilesAndAppliesChange() {
        val files = listOf(ProjectFile("app/Main.kt", "val moedas = 10\n".toByteArray()), ProjectFile("img.png", byteArrayOf(1, 2, 3)))
        val changed = ProjectEditor.replace(files, "app/Main.kt", "val moedas = 999\n")
        val out = ByteArrayOutputStream()
        ProjectEditor.writeZip(changed, out)
        val back = ProjectEditor.readZip(ByteArrayInputStream(out.toByteArray()))
        assertEquals(listOf("app/Main.kt", "img.png"), back.map { it.path })
        assertEquals("val moedas = 999\n", String(back[0].bytes))
        assertEquals(listOf<Byte>(1, 2, 3), back[1].bytes.toList())
        assertEquals("val moedas = 10\n", String(files[0].bytes)) // original intacto
    }

    @Test
    fun onlySourceTextFilesAreEditable() {
        assertTrue(ProjectEditor.isEditable("src/Main.kt", 100))
        assertFalse(ProjectEditor.isEditable("res/logo.png", 100))
        assertFalse(ProjectEditor.isEditable("src/Huge.kt", 50_000))
    }

    @Test
    fun extractsCodeFromFencedAnswer() {
        assertEquals("val a = 1\n", ProjectEditor.extractCode("Aqui:\n```kotlin\nval a = 1\n```\nPronto"))
    }
}
