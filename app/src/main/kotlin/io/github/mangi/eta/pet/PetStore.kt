package io.github.mangi.eta.pet

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Bundle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

internal data class PetCatalogEntry(val id: String, val name: String, val bytes: Long)

internal object PetStore {
    private lateinit var context: Context
    private val mutableSettings = MutableStateFlow(PetSettings())
    val settings = mutableSettings.asStateFlow()
    private val mutableLibrary = MutableStateFlow<Map<String, PetPack>>(emptyMap())
    val library = mutableLibrary.asStateFlow()
    private val mutableForeground = MutableStateFlow(false)
    val foreground = mutableForeground.asStateFlow()
    private val installLock = Mutex()
    private val root: File get() = File(context.noBackupFilesDir, "pets/packs")
    private val prefs get() = context.getSharedPreferences("eta_native_pet", Context.MODE_PRIVATE)
    private var initialized = false

    @Synchronized fun initialize(app: Application) {
        if (initialized) return
        initialized = true
        context = app.applicationContext
        val p = prefs
        fun finite(v: Float, fallback: Float) = v.takeIf { it.isFinite() } ?: fallback
        mutableSettings.value = PetSettings(
            packId = p.getString("pack", "deepy-whale")?.takeIf(PetPack::validId) ?: "deepy-whale",
            enabled = p.getBoolean("enabled", true), overlay = p.getBoolean("overlay", false),
            always = p.getBoolean("always", false), quiet = p.getBoolean("quiet", false),
            bodyDp = finite(p.getFloat("size", 30f), 30f).coerceIn(15f, 90f),
            perch = finite(p.getFloat("perch", .25f), .25f).coerceIn(0f, 1f),
            rightEdge = p.getBoolean("right", false), vertical = finite(p.getFloat("vertical", .65f), .65f).coerceIn(0f, 1f),
            hiddenUntil = p.getLong("hidden", 0), dismissedUntil = p.getLong("dismissed", 0),
        )
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            private var started = 0
            override fun onActivityStarted(activity: Activity) {
                started++
                mutableForeground.value = true
                if (settings.value.overlay) PetOverlayService.start(activity)
            }
            override fun onActivityStopped(activity: Activity) {
                started = (started - 1).coerceAtLeast(0)
                mutableForeground.value = started > 0
            }
            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivityResumed(a: Activity) = Unit
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
        PetRuntime.initialize()
    }

    @Synchronized fun update(transform: (PetSettings) -> PetSettings) {
        val s = transform(settings.value)
        require(PetPack.validId(s.packId) && s.bodyDp.isFinite() && s.bodyDp in 15f..90f)
        mutableSettings.value = s
        prefs.edit().putString("pack", s.packId).putBoolean("enabled", s.enabled)
            .putBoolean("overlay", s.overlay).putBoolean("always", s.always).putBoolean("quiet", s.quiet)
            .putFloat("size", s.bodyDp).putFloat("perch", s.perch.coerceIn(0f, 1f))
            .putFloat("vertical", s.vertical.coerceIn(0f, 1f)).putBoolean("right", s.rightEdge)
            .putLong("hidden", s.hiddenUntil).putLong("dismissed", s.dismissedUntil).apply()
    }

    fun hideHour() = update { it.copy(hiddenUntil = System.currentTimeMillis() + 3_600_000) }
    fun dismissToday() = update {
        it.copy(dismissedUntil = LocalDate.now().plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli())
    }
    fun restore() = update { it.copy(hiddenUntil = 0, dismissedUntil = 0, enabled = true) }
    fun select(id: String) = update { it.copy(packId = id, enabled = true, hiddenUntil = 0, dismissedUntil = 0) }

    suspend fun refresh() = withContext(Dispatchers.IO) {
        installLock.withLock { refreshLocked() }
    }
    private fun refreshLocked() {
        mutableLibrary.value = root.listFiles().orEmpty().filter { it.isDirectory && PetPack.validId(it.name) }
            .take(32).mapNotNull { runCatching { PetPack.read(it) }.getOrNull() }.associateBy { it.id }
    }

    fun catalog(): List<PetCatalogEntry> {
        val c = JSONObject(context.assets.open("pets/upstream-catalog.json").bufferedReader().use { it.readText() })
        val entries = c.getJSONArray("packs")
        return (0 until entries.length()).map { i -> entries.getJSONObject(i).let { PetCatalogEntry(it.getString("id"), it.getString("name"), it.getLong("bytes")) } }
    }

    /** User initiated, hash-pinned download from the original author, NOT bundled/rehosted artwork. */
    suspend fun installOriginal(id: String, progress: (Int, Int) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        installLock.withLock {
            val c = JSONObject(context.assets.open("pets/upstream-catalog.json").bufferedReader().use { it.readText() })
            val entries = c.getJSONArray("packs")
            val p = (0 until entries.length()).map { entries.getJSONObject(it) }.first { it.getString("id") == id }
            require(PetPack.validId(id))
            val stage = File(context.cacheDir, "pet-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                val files = p.getJSONArray("files")
                for (i in 0 until files.length()) {
                    val f = files.getJSONObject(i)
                    val name = f.getString("name")
                    require(name.matches(Regex("[a-zA-Z0-9_.-]+")) && ".." !in name)
                    val url = URI("https://raw.githubusercontent.com/ccch1mneyyy/dsh-go/${c.getString("commit")}/app/assets/pets/$id/$name").toURL()
                    val connection = (url.openConnection() as HttpURLConnection).apply {
                        connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = false
                    }
                    try {
                        require(connection.responseCode == 200) { "原仓库下载失败：HTTP ${connection.responseCode}" }
                        val dest = File(stage, name)
                        connection.inputStream.use { input -> dest.outputStream().use { output -> copyBounded(input, f.getLong("bytes"), output::write) } }
                        require(dest.length() == f.getLong("bytes")) { "素材大小校验失败" }
                        val hash = MessageDigest.getInstance("SHA-256").digest(dest.readBytes()).joinToString("") { "%02x".format(it) }
                        require(hash == f.getString("sha256")) { "素材 SHA-256 校验失败" }
                    } finally { connection.disconnect() }
                    progress(i + 1, files.length())
                }
                require(PetPack.read(stage).id == id)
                commitPack(stage, id)
                refreshLocked()
            } finally { stage.deleteRecursively() }
        }
    }

    /** ZIP import never follows archive paths outside an isolated staging directory. */
    suspend fun importPack(uri: Uri): String = withContext(Dispatchers.IO) {
        installLock.withLock {
            val stage = File(context.cacheDir, "pet-import-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                val source = context.contentResolver.openInputStream(uri) ?: error("无法读取宠物包")
                val pack = PetArchive.unpack(source, stage)
                val folder = pack.directory
                require(library.value.size < 32 || pack.id in library.value) { "最多安装 32 只宠物" }
                commitPack(folder, pack.id)
                refreshLocked()
                pack.id
            } finally { stage.deleteRecursively() }
        }
    }

    private fun commitPack(stage: File, id: String) {
        root.mkdirs()
        val destination = File(root, id)
        val backup = File(root, ".backup-${UUID.randomUUID()}")
        val hadOld = destination.exists()
        if (hadOld) check(destination.renameTo(backup)) { "无法备份已有宠物" }
        if (!stage.renameTo(destination)) {
            if (hadOld) backup.renameTo(destination)
            error("无法保存宠物包，原宠物保持不变")
        }
        backup.deleteRecursively()
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        installLock.withLock {
            require(PetPack.validId(id))
            check(!File(root, id).exists() || File(root, id).deleteRecursively())
            refreshLocked()
            if (settings.value.packId == id) update { it.copy(enabled = false) }
        }
    }
}

internal fun copyBounded(input: InputStream, limit: Long, write: (ByteArray, Int, Int) -> Unit): Long {
    val buffer = ByteArray(16_384)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        require(total <= limit) { "文件超过允许大小" }
        write(buffer, 0, n)
    }
    return total
}
