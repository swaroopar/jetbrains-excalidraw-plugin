package com.swaroop.excalidraw.plugin.persistence

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Reads/writes the Excalidraw scene embedded in a PNG, in Kotlin, without the browser.
 *
 * Used when the editor closes with a pending `.excalidraw.png` save: the browser that
 * normally re-renders the PNG may already be gone, so the new scene is written into
 * the existing image instead (specs/tla/CloseFlush.tla). The image itself keeps the
 * old pixels until the next normal save; the scene (what re-opens) is up to date.
 *
 * Format — identical to Excalidraw's `encodePngMetadata` / `decodePngMetadata`
 * (@excalidraw/excalidraw data/image.ts + data/encode.ts):
 * - one `tEXt` chunk, keyword `application/vnd.excalidraw+json`, text =
 *   `{"version":"1","encoding":"bstring","compressed":true,"encoded":<bytes>}` where
 *   `encoded` is the zlib-deflated UTF-8 scene JSON as a byte string (one char per
 *   byte), and the chunk text is that JSON with one byte per char (Latin-1);
 * - Excalidraw reads only the *first* `tEXt` chunk, so it is written right after IHDR.
 * excalidraw-bundle/src/png-metadata.test.js decodes this output with Excalidraw's own
 * PNG libraries.
 */
object PngSceneEmbedder {

    const val KEYWORD: String = "application/vnd.excalidraw+json"

    private val SIGNATURE = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    private class Chunk(val type: String, val data: ByteArray)

    /** Returns [png] with [sceneJson] embedded, replacing any previous scene chunk. */
    fun embed(png: ByteArray, sceneJson: String): ByteArray {
        val chunks = parse(png).filterNot { it.type == "tEXt" && keywordOf(it.data) == KEYWORD }
        require(chunks.firstOrNull()?.type == "IHDR") { "PNG does not start with IHDR" }
        val meta = Chunk("tEXt", (KEYWORD + "\u0000" + metadataText(sceneJson)).toByteArray(Charsets.ISO_8859_1))
        val out = ByteArrayOutputStream(png.size + sceneJson.length)
        out.write(SIGNATURE)
        (listOf(chunks.first(), meta) + chunks.drop(1)).forEach { write(out, it) }
        return out.toByteArray()
    }

    /** The embedded scene JSON, or null if [png] carries none (mirrors decodePngMetadata). */
    fun extract(png: ByteArray): String? {
        val first = runCatching { parse(png) }.getOrNull()?.firstOrNull { it.type == "tEXt" } ?: return null
        if (keywordOf(first.data) != KEYWORD) return null
        val text = String(first.data, Charsets.ISO_8859_1).substringAfter('\u0000')
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return null
        if (!obj.has("encoded")) return text.takeIf { obj.get("type")?.asString == "excalidraw" }
        if (obj.get("encoding")?.asString != "bstring") return null
        val bytes = obj.get("encoded").asString.toByteArray(Charsets.ISO_8859_1)
        val raw = if (obj.get("compressed")?.asBoolean == true) inflate(bytes) else bytes
        return String(raw, Charsets.UTF_8)
    }

    private fun metadataText(sceneJson: String): String {
        val obj = JsonObject().apply {
            addProperty("version", "1")
            addProperty("encoding", "bstring")
            addProperty("compressed", true)
            addProperty("encoded", String(deflate(sceneJson.toByteArray(Charsets.UTF_8)), Charsets.ISO_8859_1))
        }
        return obj.toString()
    }

    private fun keywordOf(data: ByteArray): String {
        val end = data.indexOf(0).takeIf { it >= 0 } ?: data.size
        return String(data, 0, end, Charsets.ISO_8859_1)
    }

    private fun parse(png: ByteArray): List<Chunk> {
        require(png.size >= 8 && png.copyOfRange(0, 8).contentEquals(SIGNATURE)) { "not a PNG" }
        val chunks = mutableListOf<Chunk>()
        var i = 8
        while (i + 12 <= png.size) {
            val len = readInt(png, i)
            require(len >= 0 && i + 12 + len <= png.size) { "truncated PNG chunk" }
            val type = String(png, i + 4, 4, Charsets.ISO_8859_1)
            chunks.add(Chunk(type, png.copyOfRange(i + 8, i + 8 + len)))
            i += 12 + len
            if (type == "IEND") break
        }
        require(chunks.lastOrNull()?.type == "IEND") { "PNG has no IEND" }
        return chunks
    }

    private fun write(out: ByteArrayOutputStream, chunk: Chunk) {
        val typeBytes = chunk.type.toByteArray(Charsets.ISO_8859_1)
        writeInt(out, chunk.data.size)
        out.write(typeBytes)
        out.write(chunk.data)
        val crc = CRC32().apply { update(typeBytes); update(chunk.data) }.value
        writeInt(out, crc.toInt())
    }

    private fun readInt(b: ByteArray, i: Int): Int =
        ((b[i].toInt() and 0xff) shl 24) or ((b[i + 1].toInt() and 0xff) shl 16) or
            ((b[i + 2].toInt() and 0xff) shl 8) or (b[i + 3].toInt() and 0xff)

    private fun writeInt(out: ByteArrayOutputStream, v: Int) {
        out.write(v ushr 24 and 0xff)
        out.write(v ushr 16 and 0xff)
        out.write(v ushr 8 and 0xff)
        out.write(v and 0xff)
    }

    /** zlib stream (header + deflate + adler32), like pako's `deflate`. */
    private fun deflate(input: ByteArray): ByteArray {
        val deflater = Deflater()
        try {
            deflater.setInput(input)
            deflater.finish()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            return out.toByteArray()
        } finally {
            deflater.end()
        }
    }

    private fun inflate(input: ByteArray): ByteArray {
        val inflater = Inflater()
        try {
            inflater.setInput(input)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        } finally {
            inflater.end()
        }
    }
}
