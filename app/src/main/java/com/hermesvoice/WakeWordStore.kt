package com.hermesvoice

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

/**
 * The enrolled wake word samples, as features only (never audio), in an app-private file.
 *
 * Format: a header line `hermes-wake-word 1 <number of templates>`, then one line per template with
 * the base64 of its little-endian 32-bit floats, [WakeWordFeatures.COEFFICIENTS] per frame. A file
 * that is not exactly that (missing, cut off, damaged) counts as not enrolled.
 */
internal class WakeWordStore(private val file: File) {
    constructor(context: Context) : this(File(context.applicationContext.filesDir, FILE_NAME))

    fun hasTemplates(): Boolean = load().isNotEmpty()

    fun load(): List<WakeTemplate> = try {
        if (file.length() in 1..MAX_FILE_BYTES) decode(file.readLines()) else emptyList()
    } catch (_: IOException) {
        emptyList()
    } catch (_: IllegalArgumentException) { // not base64
        emptyList()
    }

    /** Replaces the templates in one step: a failure or crash on the way leaves the old ones. */
    @Throws(IOException::class)
    fun save(templates: List<WakeTemplate>) {
        val temp = File(file.path + ".tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(encode(templates).toByteArray())
                out.fd.sync()
            }
            if (!temp.renameTo(file)) throw IOException("rename failed")
        } finally {
            temp.delete() // only still there after a failure
        }
    }

    fun clear() {
        file.delete()
    }

    private fun encode(templates: List<WakeTemplate>): String = buildString {
        append(HEADER).append(templates.size).append('\n')
        for (template in templates) {
            val bytes = ByteBuffer.allocate(template.size * FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            for (frame in template) for (value in frame) bytes.putFloat(value.toFloat())
            append(Base64.getEncoder().encodeToString(bytes.array())).append('\n')
        }
    }

    private fun decode(lines: List<String>): List<WakeTemplate> {
        val header = lines.firstOrNull() ?: return emptyList()
        val templates = lines.drop(1).map { decodeTemplate(it) ?: return emptyList() }
        return if (header == HEADER + templates.size) templates else emptyList()
    }

    private fun decodeTemplate(line: String): WakeTemplate? {
        val bytes = Base64.getDecoder().decode(line)
        if (bytes.size % FRAME_BYTES != 0 || bytes.size / FRAME_BYTES < WakeWordFeatures.MIN_FRAMES) return null
        val floats = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val frames = List(bytes.size / FRAME_BYTES) {
            DoubleArray(WakeWordFeatures.COEFFICIENTS) { floats.getFloat().toDouble() }
        }
        return frames.takeIf { all -> all.all { frame -> frame.all(Double::isFinite) } }
    }

    private companion object {
        const val FILE_NAME = "wakeword_templates"
        const val HEADER = "hermes-wake-word 1 "
        const val FRAME_BYTES = WakeWordFeatures.COEFFICIENTS * Float.SIZE_BYTES

        /** Three samples of the longest allowed duration are about 42 KB. */
        const val MAX_FILE_BYTES = 256L * 1024
    }
}
