package io.github.mangi.eta.pet

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PetPackArchiveTest {
    private lateinit var temp: File
    private var stageIndex = 0

    @Before
    fun createTempDirectory() {
        temp = Files.createTempDirectory("eta-pet-pack-test-").toFile()
    }

    @After
    fun removeTempDirectory() {
        temp.deleteRecursively()
    }

    @Test
    fun `generated ordinary PNG traverses archive manifest and native region decode`() {
        val expected = Color.rgb(12, 34, 56)
        val pack = unpack(
            listOf(
                "pack.json" to manifest().toByteArray(Charsets.UTF_8),
                "frame.png" to png(expected),
            ),
        )

        assertEquals("test-pet", pack.id)
        val animation = pack.animations.getValue("idle")
        val decoded = decodePetFrames(pack, animation)
        try {
            assertEquals(1, decoded.size)
            assertEquals(2, decoded.single().width)
            assertEquals(2, decoded.single().height)
            assertEquals(expected, decoded.single().getPixel(0, 0))
        } finally {
            decoded.distinct().forEach(Bitmap::recycle)
        }
    }

    @Test
    fun `frame timing honors exact edges and looping`() {
        val animation = animation(loop = true)

        assertEquals(0 to 100L, animation.frameAt(0))
        assertEquals(0 to 1L, animation.frameAt(99))
        assertEquals(1 to 250L, animation.frameAt(100))
        assertEquals(1 to 1L, animation.frameAt(349))
        assertEquals(2 to 50L, animation.frameAt(350))
        assertEquals(2 to 1L, animation.frameAt(399))
        assertEquals(0 to 100L, animation.frameAt(400))
        assertEquals(0 to 100L, animation.frameAt(-1))
    }

    @Test
    fun `non-looping animation clamps before start and stops on its last frame at completion`() {
        val animation = animation(loop = false)

        assertEquals(0 to 100L, animation.frameAt(-500))
        assertEquals(2 to Long.MAX_VALUE, animation.frameAt(400))
        assertEquals(2 to Long.MAX_VALUE, animation.frameAt(50_000))
    }

    @Test
    fun `working animation selects the highest eligible tier regardless of declaration order`() {
        val document = JSONObject(manifest())
        val animations = document.getJSONObject("animations")
        for (name in listOf("working-default", "working-1", "working-2", "working-3")) {
            animations.put(name, JSONObject(animations.getJSONObject("idle").toString()))
        }
        document.getJSONObject("states").put("working", JSONArray().put("working-default"))
        document.put("tiers", JSONObject().put("working", JSONArray()
            .put(JSONObject().put("min", 3).put("anim", "working-3"))
            .put(JSONObject().put("min", 1).put("anim", "working-1"))
            .put(JSONObject().put("min", 2).put("anim", "working-2"))))
        val pack = unpack(
            listOf(
                "pack.json" to document.toString().toByteArray(Charsets.UTF_8),
                "frame.png" to png(Color.GREEN),
            ),
        )

        for ((count, expected) in listOf(
            0 to "working-default",
            1 to "working-1",
            2 to "working-2",
            3 to "working-3",
            4 to "working-3",
        )) {
            assertEquals("working animation at count=$count", expected, pack.animation(PetMood.WORKING, count))
        }
    }

    @Test
    fun `archive rejects traversal absolute and backslash paths before extraction`() {
        val validPng = png(Color.RED)
        for (unsafe in listOf("../escape.png", "/absolute.png", "folder/../../escape.png", "..\\escape.png")) {
            assertThrows(IllegalArgumentException::class.java) {
                unpack(listOf(unsafe to validPng))
            }
        }
        assertFalse(File(temp, "escape.png").exists())
        assertFalse(File(temp, "absolute.png").exists())
    }

    @Test
    fun `archive enforces its entry count limit`() {
        val directories = (0..128).map { "folder-$it/" to ByteArray(0) }
        assertThrows(IllegalArgumentException::class.java) { unpack(directories) }
    }

    @Test
    fun `archive rejects a single extracted file above its per-file budget`() {
        val oversized = ByteArray(8_388_609)
        assertThrows(IllegalArgumentException::class.java) {
            unpack(listOf("oversized.png" to oversized))
        }
    }

    @Test
    fun `archive enforces cumulative decompressed size across files`() {
        val sevenMiB = ByteArray(7 * 1024 * 1024)
        val entries = (0 until 5).map { "frame-$it.png" to sevenMiB }
        assertThrows(IllegalArgumentException::class.java) { unpack(entries) }
    }

    @Test
    fun `archive rejects file types other than JSON and PNG`() {
        assertThrows(IllegalArgumentException::class.java) {
            unpack(listOf("notes.txt" to "not a pet asset".toByteArray(Charsets.UTF_8)))
        }
    }

    @Test
    fun `decoded manifest exposes bounded animation frame definitions`() {
        val pack = unpack(
            listOf(
                "pack.json" to manifest().toByteArray(Charsets.UTF_8),
                "frame.png" to png(Color.GREEN),
            ),
        )
        val frame = pack.animations.getValue("idle").frameAt(100)
        assertEquals(0, frame.first)
        assertTrue(frame.second in 1L..100L)
        assertNotNull(File(pack.directory, "frame.png").takeIf(File::isFile))
    }

    private fun unpack(entries: List<Pair<String, ByteArray>>): PetPack {
        val stage = File(temp, "stage-${stageIndex++}").apply { mkdirs() }
        return PetArchive.unpack(ByteArrayInputStream(zip(entries)), stage)
    }

    private fun zip(entries: List<Pair<String, ByteArray>>): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { output ->
            entries.forEach { (name, contents) ->
                output.putNextEntry(ZipEntry(name))
                output.write(contents)
                output.closeEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun png(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun manifest(): String = """
        {
          "schema": 1,
          "id": "test-pet",
          "name": "Generated Fixture",
          "canvas": {"w": 2, "h": 2},
          "contentBox": {"x": 0, "y": 0, "w": 2, "h": 2},
          "animations": {
            "idle": {
              "sheet": "frame.png",
              "frameW": 2,
              "frameH": 2,
              "cols": 1,
              "box": {"x": 0, "y": 0, "w": 2, "h": 2},
              "loop": true,
              "frames": [{"i": 0, "ms": 100}]
            }
          },
          "states": {"idle": ["idle"]}
        }
    """.trimIndent()

    private fun animation(loop: Boolean) = PetAnimation(
        name = "fixture",
        sheet = "frame.png",
        frameW = 2,
        frameH = 2,
        cols = 1,
        box = PetBox(0, 0, 2, 2),
        loop = loop,
        frames = listOf(PetFrame(3, 100), PetFrame(7, 250), PetFrame(8, 50)),
    )
}
