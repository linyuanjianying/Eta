package io.github.mangi.eta.pet

import java.io.File
import java.nio.file.Files
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PetCaptureHandoffsTest {
    private lateinit var root: File
    private lateinit var outside: File
    private var wallNow = 0L
    private var elapsedNow = 0L
    private lateinit var handoffs: PetCaptureHandoffs

    @Before
    fun setUp() {
        val parent = Files.createTempDirectory("pet-capture-handoffs-test-").toFile()
        root = File(parent, "captures")
        outside = File(parent, "outside").apply { mkdirs() }
        wallNow = System.currentTimeMillis()
        elapsedNow = 1_000_000L
        handoffs = PetCaptureHandoffs(root, { wallNow }, { elapsedNow })
    }

    @After
    fun tearDown() {
        root.parentFile?.deleteRecursively()
    }

    @Test
    fun `a token consumes the original image only once and returns readable claimed bytes`() {
        val bytes = byteArrayOf(0x50, 0x4e, 0x47, 0x01, 0x02)
        val image = image(bytes)
        val token = handoffs.issue(image)

        assertTrue(PetCaptureHandoffs.validToken(token))
        val claimed = handoffs.consume(token)
        assertNotNull(claimed)
        claimed!!
        assertTrue(claimed.name.matches(Regex("\\.claim-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.png")))
        assertTrue(claimed.isFile)
        assertTrue(bytes.contentEquals(claimed.readBytes()))
        assertFalse(image.exists())
        assertNull(handoffs.consume(token))
    }

    @Test
    fun `wrong well-formed token cannot consume a ticket and malformed tokens are rejected`() {
        val image = image(byteArrayOf(1, 2, 3))
        val token = handoffs.issue(image)
        val wrongToken = (if (token[0] == '0') "1" else "0") + token.substring(1)

        assertTrue(PetCaptureHandoffs.validToken(wrongToken))
        assertNull(handoffs.consume(wrongToken))
        assertNull(handoffs.consume("short"))
        assertNull(handoffs.consume("A".repeat(64)))
        assertTrue(image.isFile)
        val claimed = handoffs.consume(token)
        assertNotNull(claimed)
        assertTrue(byteArrayOf(1, 2, 3).contentEquals(claimed!!.readBytes()))
    }

    @Test
    fun `handoff is not consumable before its issue time`() {
        val image = image(byteArrayOf(4, 5))
        val token = handoffs.issue(image)
        wallNow -= 1
        elapsedNow -= 1

        assertNull(handoffs.consume(token))
        assertFalse(image.exists())
    }

    @Test
    fun `handoff remains consumable one millisecond before expiry`() {
        val image = image(byteArrayOf(6, 7))
        val token = handoffs.issue(image)
        wallNow += EXPIRY_MS - 1
        elapsedNow += EXPIRY_MS - 1

        val claimed = handoffs.consume(token)
        assertNotNull(claimed)
        assertTrue(byteArrayOf(6, 7).contentEquals(claimed!!.readBytes()))
    }

    @Test
    fun `handoff expires exactly at the 120 second boundary`() {
        val image = image(byteArrayOf(8, 9))
        val token = handoffs.issue(image)
        wallNow += EXPIRY_MS
        elapsedNow += EXPIRY_MS

        assertNull(handoffs.consume(token))
        assertFalse(image.exists())
    }

    @Test
    fun `wall clock rollback fails closed`() {
        val image = image(byteArrayOf(10))
        val token = handoffs.issue(image)
        wallNow -= 1

        assertNull(handoffs.consume(token))
        assertFalse(image.exists())
    }

    @Test
    fun `elapsed clock rollback fails closed`() {
        val image = image(byteArrayOf(11))
        val token = handoffs.issue(image)
        elapsedNow -= 1

        assertNull(handoffs.consume(token))
        assertFalse(image.exists())
    }

    @Test
    fun `expired cleanup removes ticket and original image`() {
        val image = image(byteArrayOf(12))
        val token = handoffs.issue(image)
        wallNow += EXPIRY_MS
        elapsedNow += EXPIRY_MS

        handoffs.cleanup()

        assertFalse(image.exists())
        assertNull(handoffs.consume(token))
    }

    @Test
    fun `restart cleanup recovers a freshly claimed image`() {
        val token = handoffs.issue(image(byteArrayOf(13, 14)))
        val claimed = handoffs.consume(token)!!
        assertTrue(claimed.isFile)

        handoffs.cleanup(recoverClaims = true)

        assertFalse(claimed.exists())
    }

    @Test
    fun `ticket stores no raw token and only a digest names the ticket file`() {
        val image = image(byteArrayOf(15, 16))
        val token = handoffs.issue(image)
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(token.toByteArray(Charsets.US_ASCII))
            .joinToString("") { "%02x".format(it) }
        val records = root.listFiles().orEmpty().filter { it.name.endsWith(".ticket") }

        assertEquals(1, records.size)
        assertEquals("$digest.ticket", records.single().name)
        assertFalse(File(root, "$token.ticket").exists())
        assertFalse(records.single().readText().contains(token))
        assertTrue(records.single().readText().contains(image.name))
    }

    @Test
    fun `issue rejects files outside root nested files and extra extensions`() {
        val outsideImage = File(outside, "${UUID.randomUUID()}.png").apply { writeBytes(byteArrayOf(17)) }
        val extraExtension = File(root, "${UUID.randomUUID()}.png.bak").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(18))
            setLastModified(wallNow)
        }
        val nestedDirectory = File(root, "nested").apply { mkdirs() }
        val nestedImage = File(nestedDirectory, "${UUID.randomUUID()}.png").apply { writeBytes(byteArrayOf(19)) }

        assertThrows(IllegalArgumentException::class.java) { handoffs.issue(outsideImage) }
        assertThrows(IllegalArgumentException::class.java) { handoffs.issue(extraExtension) }
        assertThrows(IllegalArgumentException::class.java) { handoffs.issue(nestedImage) }
        assertTrue(outsideImage.isFile)
        assertTrue(extraExtension.isFile)
        assertTrue(nestedImage.isFile)
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".ticket") })
    }

    @Test
    fun `discard deletes only the selected handoff and preserves unrelated files`() {
        val first = image(byteArrayOf(20, 21))
        val firstToken = handoffs.issue(first)
        val second = image(byteArrayOf(22, 23))
        val secondToken = handoffs.issue(second)
        val unrelated = File(root, "notes.bin").apply {
            writeBytes(byteArrayOf(24, 25))
            setLastModified(wallNow)
        }

        handoffs.discard(firstToken)

        assertFalse(first.exists())
        assertTrue(second.isFile)
        assertTrue(unrelated.isFile)
        assertTrue(byteArrayOf(24, 25).contentEquals(unrelated.readBytes()))
        assertNull(handoffs.consume(firstToken))
        val secondClaimed = handoffs.consume(secondToken)
        assertNotNull(secondClaimed)
        assertTrue(byteArrayOf(22, 23).contentEquals(secondClaimed!!.readBytes()))
        assertTrue(unrelated.isFile)
    }

    private fun image(bytes: ByteArray): File {
        val file = File(root, "${UUID.randomUUID()}.png")
        assertTrue(root.isDirectory || root.mkdirs())
        file.writeBytes(bytes)
        assertTrue("test fixture mtime should be set", file.setLastModified(wallNow))
        return file
    }

    private companion object {
        const val EXPIRY_MS = 120_000L
    }
}
