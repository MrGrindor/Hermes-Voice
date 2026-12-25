package com.hermesvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class WakeWordStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val file by lazy { File(folder.root, "templates") }
    private val store by lazy { WakeWordStore(file) }
    private val word = WakeWordSignals.speech()
    private val templates = listOf(500, 800, 1_000).map { WakeWordFeatures.extract(WakeWordSignals.speech(ms = it)) }

    @Test
    fun templatesSurviveTheRoundTrip() {
        assertFalse(store.hasTemplates())
        store.save(templates)
        assertTrue(store.hasTemplates())
        val loaded = store.load()
        assertEquals(templates.map { it.size }, loaded.map { it.size })
        templates.flatten().zip(loaded.flatten()) { saved, read -> assertArrayEquals(saved, read, 1e-4) }
        assertTrue(WakeWordMatcher.matches(word, loaded))
        assertEquals(listOf("templates"), folder.root.list()!!.toList()) // no temporary file left
    }

    @Test
    fun savingReplacesAndClearingRemoves() {
        store.save(templates)
        store.save(templates.take(1))
        assertEquals(1, store.load().size)
        store.clear()
        assertFalse(store.hasTemplates())
        store.clear()
    }

    @Test
    fun aDamagedFileCountsAsNotEnrolled() {
        store.save(templates)
        val good = file.readText()
        val lines = good.lines()
        val damaged = mapOf(
            "empty" to "",
            "cut off within a template" to good.dropLast(100),
            "cut off between templates" to lines.take(3).joinToString("\n"),
            "no header" to lines.drop(1).joinToString("\n"),
            "not base64" to lines[0] + "\n!!\n??\n--\n",
            "too few frames" to "hermes-wake-word 1 1\n" + "A".repeat(64) + "\n",
            // 5 frames of NaN floats
            "not finite" to "hermes-wake-word 1 1\n" + java.util.Base64.getEncoder().encodeToString(ByteArray(240) { -1 }) + "\n",
            "far too big" to good + "A".repeat(300_000),
        )
        for ((what, text) in damaged) {
            file.writeText(text)
            assertEquals(what, 0, store.load().size)
        }
        file.writeBytes(ByteArray(1_000) { (it * 7).toByte() })
        assertFalse(store.hasTemplates())
    }

    @Test
    fun aFailedSaveKeepsTheOldTemplates() {
        store.save(templates)
        File(folder.root, "templates.tmp").apply { mkdir() }.resolve("in the way").createNewFile()
        assertThrows(IOException::class.java) { store.save(templates.take(1)) }
        assertEquals(3, store.load().size)
    }
}
