package com.swaroop.excalidraw.plugin.persistence

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import java.io.File
import java.util.Base64
import java.util.zip.CRC32

/**
 * Writes the scene into an existing .excalidraw.png without the browser (used when the
 * editor closes with a pending save, specs/tla/CloseFlush.tla). Must produce exactly
 * what Excalidraw's decodePngMetadata reads; excalidraw-bundle/src/png-metadata.test.js
 * decodes [FIXTURE] with Excalidraw's own PNG libraries to check that.
 */
class PngSceneEmbedderTest {

    companion object {
        /** 1x1 transparent PNG (IHDR, IDAT, IEND). */
        val BASE_PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="
        )
        const val SCENE = """{"type":"excalidraw","version":2,"elements":[{"id":"ä→1","type":"text","text":"héllo <&> \"q\""}],"appState":{},"files":{}}"""
        val FIXTURE = File("excalidraw-bundle/src/__fixtures__/kotlin-embedded.excalidraw.png")
    }

    private fun chunks(png: ByteArray): List<Pair<String, ByteArray>> {
        val out = mutableListOf<Pair<String, ByteArray>>()
        var i = 8
        while (i < png.size) {
            val len = ((png[i].toInt() and 0xff) shl 24) or ((png[i + 1].toInt() and 0xff) shl 16) or
                ((png[i + 2].toInt() and 0xff) shl 8) or (png[i + 3].toInt() and 0xff)
            val type = String(png, i + 4, 4, Charsets.ISO_8859_1)
            val data = png.copyOfRange(i + 8, i + 8 + len)
            val crc = CRC32().apply { update(png, i + 4, 4 + len) }.value
            val stored = png.copyOfRange(i + 8 + len, i + 12 + len)
                .fold(0L) { acc, b -> (acc shl 8) or (b.toLong() and 0xff) }
            assertEquals(crc, stored, "CRC of $type")
            out.add(type to data)
            i += 12 + len
        }
        return out
    }

    @Test
    fun `embedded scene round-trips and the PNG stays valid`() {
        val out = PngSceneEmbedder.embed(BASE_PNG, SCENE)

        assertArrayEquals(BASE_PNG.copyOfRange(0, 8), out.copyOfRange(0, 8), "PNG signature")
        val types = chunks(out).map { it.first }
        assertEquals(listOf("IHDR", "tEXt", "IDAT", "IEND"), types,
            "the scene must be the first tEXt chunk: Excalidraw reads only the first one")
        assertEquals(SCENE, PngSceneEmbedder.extract(out))
    }

    @Test
    fun `re-embedding replaces the previous scene instead of adding a second one`() {
        val once = PngSceneEmbedder.embed(BASE_PNG, SCENE)
        val twice = PngSceneEmbedder.embed(once, """{"type":"excalidraw","elements":[]}""")

        assertEquals(1, chunks(twice).count { it.first == "tEXt" })
        assertEquals("""{"type":"excalidraw","elements":[]}""", PngSceneEmbedder.extract(twice))
    }

    @Test
    fun `a PNG without a scene has nothing to extract and a non-PNG is rejected`() {
        assertNull(PngSceneEmbedder.extract(BASE_PNG))
        assertThrows(IllegalArgumentException::class.java) { PngSceneEmbedder.embed(ByteArray(0), SCENE) }
    }

    /** Keeps the JS cross-check fixture in sync with the encoder (rewrite with REGEN_FIXTURES=true ./gradlew test). */
    @Test
    fun `the JS cross-check fixture holds the expected scene`() {
        if (System.getenv("REGEN_FIXTURES") == "true") {
            FIXTURE.parentFile.mkdirs()
            FIXTURE.writeBytes(PngSceneEmbedder.embed(BASE_PNG, SCENE))
        }
        assertEquals(SCENE, PngSceneEmbedder.extract(FIXTURE.readBytes()))
    }
}
