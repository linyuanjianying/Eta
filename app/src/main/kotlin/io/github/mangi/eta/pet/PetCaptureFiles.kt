package io.github.mangi.eta.pet

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.CountDownLatch

/** Private, expiring one-use capability. No screenshot is exposed by a content provider. */
internal object PetCaptureFiles {
    const val ACTION_OPEN = "io.github.mangi.eta.pet.OPEN_CAPTURE"
    const val EXTRA_TOKEN = "io.github.mangi.eta.pet.CAPTURE_TOKEN"
    const val HANDOFF_EXPIRY_MS = 120_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var initialized = false
    private val startup = CountDownLatch(1)

    fun directory(context: Context) = File(context.cacheDir, "pet-captures")
    private fun store(context: Context) = PetCaptureHandoffs(directory(context), System::currentTimeMillis, SystemClock::elapsedRealtime)

    @Synchronized
    fun initialize(context: Context) {
        if (initialized) return
        initialized = true
        val app = context.applicationContext
        scope.launch {
            try { store(app).cleanup(recoverClaims = true) } finally { startup.countDown() }
        }
        scheduleCleanup(app)
    }

    private fun scheduleCleanup(context: Context) {
        handler.postDelayed({
            scope.launch { runCatching { store(context).cleanup() } }
            // Also reclaims tickets left valid across a process restart. Never wakes a sleeping phone.
            scheduleCleanup(context)
        }, HANDOFF_EXPIRY_MS + 1)
    }

    private fun readyStore(context: Context): PetCaptureHandoffs {
        initialize(context)
        check(Looper.myLooper() != Looper.getMainLooper()) { "Screenshot handoff I/O requires a worker" }
        startup.await()
        return store(context)
    }

    fun next(context: Context): File {
        val dir = directory(context)
        check(dir.isDirectory || dir.mkdirs())
        readyStore(context).cleanup()
        return File(dir, "${UUID.randomUUID()}.png")
    }

    fun issue(context: Context, file: File): String {
        val app = context.applicationContext
        val token = readyStore(app).issue(file)
        // The application-owned timer survives the optional overlay service stopping. No wakelock.
        handler.postDelayed({ scope.launch { store(app).cleanup() } }, HANDOFF_EXPIRY_MS + 1)
        return token
    }

    fun consume(context: Context, token: String): File? = readyStore(context).consume(token)
    fun discard(context: Context, token: String) = readyStore(context).discard(token)
    fun validToken(token: String): Boolean = PetCaptureHandoffs.validToken(token)

    /** Ordinary external shares must never read or consume the private handoff directory. */
    fun isReservedSource(context: Context, uri: Uri): Boolean {
        if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
            return uri.authority == "${context.packageName}.fileprovider" && uri.pathSegments.firstOrNull() == "pet_captures"
        }
        val path = when (uri.scheme) { null, "" -> uri.toString(); "file" -> uri.path; else -> null } ?: return false
        return runCatching {
            val root = directory(context).canonicalFile
            val source = File(path).canonicalFile
            source == root || source.path.startsWith(root.path + File.separator)
        }.getOrDefault(true)
    }
}

/** Filesystem-only core: fixed clock injection permits real expiry/replay tests without sleeping. */
internal class PetCaptureHandoffs(
    private val root: File,
    private val wallClock: () -> Long,
    private val elapsedClock: () -> Long,
) {
    private data class Ticket(val file: String, val wall: Long, val elapsed: Long)
    private fun ticketFile(token: String): File = File(root, sha256(token) + ".ticket")
    private fun safeChild(name: String): File? = File(root, name).takeIf { it.canonicalFile.parentFile == root.canonicalFile }
    private fun read(file: File): Ticket? = runCatching {
        if (file.length() !in 1..256 || file.canonicalFile.parentFile != root.canonicalFile) return null
        val lines = file.readLines()
        if (lines.size != 3 || !lines[0].matches(imageName)) return null
        Ticket(lines[0], lines[1].toLong(), lines[2].toLong())
    }.getOrNull()
    private fun live(t: Ticket): Boolean = wallClock() - t.wall in 0 until PetCaptureFiles.HANDOFF_EXPIRY_MS &&
        elapsedClock() - t.elapsed in 0 until PetCaptureFiles.HANDOFF_EXPIRY_MS

    fun issue(file: File): String = synchronized(lock) {
        check(root.isDirectory || root.mkdirs())
        cleanup()
        require(file.name.matches(imageName) && file.canonicalFile.parentFile == root.canonicalFile && file.isFile)
        val records = root.listFiles().orEmpty().filter { it.name.matches(ticketName) }
        require(records.size < 16 && records.none { read(it)?.file == file.name }) { "截图交接过多或已签发" }
        val token = ByteArray(32).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        val dest = ticketFile(token)
        val temp = File(root, ".ticket-${UUID.randomUUID()}")
        try {
            FileOutputStream(temp).use {
                it.write("${file.name}\n${wallClock()}\n${elapsedClock()}\n".toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            check(temp.renameTo(dest)) { "无法保存截图交接" }
        } finally { temp.delete() }
        token
    }

    fun consume(token: String): File? = synchronized(lock) {
        if (!validToken(token)) return null
        val record = ticketFile(token)
        val ticket = read(record) ?: return null
        val file = safeChild(ticket.file) ?: return null
        if (!live(ticket) || !file.isFile) {
            file.delete(); record.delete()
            return null
        }
        // Rename first: even an interrupted claim can never replay the original file name.
        val claimed = File(root, ".claim-${UUID.randomUUID()}.png")
        if (!file.renameTo(claimed)) return null
        if (!record.delete()) { claimed.delete(); return null }
        claimed
    }

    fun discard(token: String) = synchronized(lock) {
        if (!validToken(token)) return@synchronized
        val record = ticketFile(token)
        read(record)?.let { safeChild(it.file)?.delete() }
        record.delete()
    }

    fun cleanup(recoverClaims: Boolean = false) = synchronized(lock) {
        val files = root.listFiles().orEmpty()
        val liveNames = hashSetOf<String>()
        files.filter { it.name.matches(ticketName) }.forEach { record ->
            val t = read(record)
            if (t != null && live(t)) liveNames += t.file else {
                t?.let { safeChild(it.file)?.delete() }
                record.delete()
            }
        }
        files.filter { it.name.matches(imageName) || it.name.matches(claimName) || it.name.matches(temporaryName) }.forEach { file ->
            val stale = wallClock() - file.lastModified() >= PetCaptureFiles.HANDOFF_EXPIRY_MS || file.lastModified() > wallClock()
            if (file.name !in liveNames && (stale || (recoverClaims && file.name.matches(claimName)))) {
                safeChild(file.name)?.delete()
            }
        }
    }

    companion object {
        private val lock = Any()
        private val random = SecureRandom()
        private val uuid = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        private val imageName = Regex("$uuid\\.png")
        private val claimName = Regex("\\.claim-$uuid\\.png")
        private val temporaryName = Regex("\\.ticket-$uuid")
        private val ticketName = Regex("[0-9a-f]{64}\\.ticket")
        private val tokenPattern = Regex("[0-9a-f]{64}")
        fun validToken(token: String): Boolean = token.matches(tokenPattern)
        private fun sha256(value: String) = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.US_ASCII)).joinToString("") { "%02x".format(it) }
    }
}
