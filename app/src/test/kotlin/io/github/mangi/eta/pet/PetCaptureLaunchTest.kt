package io.github.mangi.eta.pet

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import io.github.mangi.eta.ui.IncomingShareRequest
import io.github.mangi.eta.ui.MainActivityLaunchRequests
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class PetCaptureLaunchTest {
    private val token = "ab".repeat(32)

    @Test
    fun `internal capture action accepts only a valid token`() {
        val intent = Intent(PetCaptureFiles.ACTION_OPEN)
            .setType("image/png")
            .putExtra(PetCaptureFiles.EXTRA_TOKEN, token)
            .putExtra(Intent.EXTRA_TEXT, "ordinary text must not cross the capture boundary")
            .putExtra(Intent.EXTRA_STREAM, Uri.parse("content://example/capture.png"))

        val request = MainActivityLaunchRequests().accept(intent)

        assertEquals(
            IncomingShareRequest(petCaptureToken = token),
            request.sharedContent,
        )
        assertEquals(emptyList<String>(), request.sharedContent?.uris)
        assertNull(request.sharedContent?.mimeType)
        assertNull(request.sharedContent?.text)
    }

    @Test
    fun `invalid or missing internal token leaves an existing request unchanged`() {
        val existing = MainActivityLaunchRequests(
            assistantConversationKey = "keep-me",
            sharedContent = IncomingShareRequest(
                uris = listOf("content://example/already-shared"),
                mimeType = "text/plain",
                text = "existing request",
            ),
        )
        val invalid = Intent(PetCaptureFiles.ACTION_OPEN)
            .putExtra(PetCaptureFiles.EXTRA_TOKEN, "g".repeat(64))
        val missing = Intent(PetCaptureFiles.ACTION_OPEN)

        assertSame(existing, existing.accept(invalid))
        assertEquals(existing, existing.accept(invalid))
        assertSame(existing, existing.accept(missing))
        assertEquals(existing, existing.accept(missing))
    }

    @Test
    fun `saved and restored launch state retains the capture token`() {
        val accepted = MainActivityLaunchRequests().accept(
            Intent(PetCaptureFiles.ACTION_OPEN).putExtra(PetCaptureFiles.EXTRA_TOKEN, token),
        )
        val state = Bundle()
        accepted.saveTo(state)

        val restored = MainActivityLaunchRequests.restore(state, null)

        assertEquals(accepted, restored)
        assertEquals(token, restored.sharedContent?.petCaptureToken)
        assertEquals(emptyList<String>(), restored.sharedContent?.uris)
        assertNull(restored.sharedContent?.text)
        assertNull(restored.sharedContent?.mimeType)
    }

    @Test
    fun `empty saved state after consumption does not replay the original capture intent`() {
        val originalIntent = Intent(PetCaptureFiles.ACTION_OPEN)
            .putExtra(PetCaptureFiles.EXTRA_TOKEN, token)
        val consumedState = Bundle()
        MainActivityLaunchRequests().saveTo(consumedState)

        val restored = MainActivityLaunchRequests.restore(consumedState, originalIntent)

        assertEquals(MainActivityLaunchRequests(), restored)
        assertNull(restored.sharedContent)
    }

    @Test
    fun `ordinary send with capture extra remains a normal share`() {
        val sharedUri = Uri.parse("content://example/shared.png")
        val intent = Intent(Intent.ACTION_SEND)
            .setType("image/png")
            .putExtra(PetCaptureFiles.EXTRA_TOKEN, token)
            .putExtra(Intent.EXTRA_STREAM, sharedUri)
            .putExtra(Intent.EXTRA_TEXT, "share text")

        val request = MainActivityLaunchRequests().accept(intent)

        assertEquals(
            IncomingShareRequest(
                uris = listOf(sharedUri.toString()),
                mimeType = "image/png",
                text = "share text",
            ),
            request.sharedContent,
        )
        assertNull(request.sharedContent?.petCaptureToken)
        assertEquals(listOf(sharedUri.toString()), request.sharedContent?.uris)
    }
}
