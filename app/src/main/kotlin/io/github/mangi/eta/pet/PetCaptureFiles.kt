package io.github.mangi.eta.pet

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import java.io.File
import java.util.UUID

/** A capture is private, temporary, and disposable once the ordinary draft pipeline stages it. */
internal object PetCaptureFiles {
    private const val DIRECTORY = "pet-captures"
    private const val PROVIDER_ROOT = "pet_captures"
    const val HANDOFF_EXPIRY_MS = 120_000L
    private val fileName = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.png")

    fun directory(context: Context) = File(context.cacheDir, DIRECTORY)

    fun next(context: Context): File {
        val dir = directory(context)
        check(dir.isDirectory || dir.mkdirs())
        val cutoff = System.currentTimeMillis() - HANDOFF_EXPIRY_MS
        dir.listFiles().orEmpty().filter { it.name.matches(fileName) && it.lastModified() < cutoff }.forEach(File::delete)
        return File(dir, "${UUID.randomUUID()}.png")
    }

    fun fromUri(context: Context, uri: Uri): File? {
        if (uri.scheme != ContentResolver.SCHEME_CONTENT || uri.authority != "${context.packageName}.fileprovider") return null
        val parts = uri.pathSegments
        if (parts.size != 2 || parts[0] != PROVIDER_ROOT || !parts[1].matches(fileName)) return null
        return File(directory(context), parts[1])
    }
}
