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
        installLock.withLock { refreshLocked(); Unit }
    }

    /** Recover an interrupted replacement before exposing or mutating the library. */
    private fun refreshLocked(): Boolean {
        if (!root.isDirectory && !root.mkdirs()) {
            mutableLibrary.value = emptyMap()
            return false
        }
        val recovered = PetInstallTransaction.recover(root, ::isValidPack)
        val packs = root.listFiles().orEmpty()
            .filter { isSafeLibraryDirectory(it) && PetPack.validId(it.name) }
            .mapNotNull { directory -> runCatching { PetPack.read(directory) }.getOrNull() }
            .filter { pack -> pack.id == pack.directory.name }
        mutableLibrary.value = packs.take(32).associateBy { it.id }
        return recovered
    }

    private fun isValidPack(directory: File, id: String): Boolean =
        runCatching { isSafeLibraryDirectory(directory) && PetPack.read(directory).id == id }.getOrDefault(false)

    private fun isSafeLibraryDirectory(directory: File): Boolean = runCatching {
        directory.isDirectory && directory.canonicalFile.parentFile == root.canonicalFile
    }.getOrDefault(false)

    private fun installedPackIdsLocked(): Set<String> = root.listFiles().orEmpty()
        .filter { isSafeLibraryDirectory(it) && PetPack.validId(it.name) }
        .mapNotNull { directory -> runCatching { PetPack.read(directory).takeIf { it.id == directory.name }?.id }.getOrNull() }
        .toSet()

    private fun flattenImportedStage(stage: File, folder: File) {
        if (folder.canonicalFile == stage.canonicalFile) return
        check(folder.canonicalFile.path.startsWith(stage.canonicalFile.path + File.separator)) {
            "宠物清单目录不在暂存目录内"
        }
        moveStageContents(folder, stage)
    }

    private fun moveStageContents(from: File, to: File) {
        from.listFiles().orEmpty().forEach { child ->
            val destination = File(to, child.name)
            check(!destination.exists()) { "宠物包暂存目录包含冲突文件" }
            check(child.renameTo(destination) || (!child.exists() && destination.exists())) {
                "无法整理宠物包暂存目录"
            }
        }
        check(!from.exists() || from.deleteRecursively()) { "无法整理宠物包暂存目录" }
    }

    private fun cleanupStage(stage: File) {
        if (!PetInstallTransaction.isStageReferenced(root, stage)) {
            runCatching { stage.deleteRecursively() }
        }
    }

    fun catalog(): List<PetCatalogEntry> {
        val c = JSONObject(context.assets.open("pets/upstream-catalog.json").bufferedReader().use { it.readText() })
        val entries = c.getJSONArray("packs")
        return (0 until entries.length()).map { i -> entries.getJSONObject(i).let { PetCatalogEntry(it.getString("id"), it.getString("name"), it.getLong("bytes")) } }
    }

    /** User initiated, hash-pinned download from the original author, NOT bundled/rehosted artwork. */
    suspend fun installOriginal(id: String, progress: (Int, Int) -> Unit = { _, _ -> }) = withContext(Dispatchers.IO) {
        installLock.withLock {
            check(refreshLocked()) { "无法恢复上一次宠物包安装事务" }
            require(PetPack.validId(id))
            val installed = installedPackIdsLocked()
            require(installed.size < 32 || id in installed) { "最多安装 32 只宠物" }
            val c = JSONObject(context.assets.open("pets/upstream-catalog.json").bufferedReader().use { it.readText() })
            val entries = c.getJSONArray("packs")
            val p = (0 until entries.length()).map { entries.getJSONObject(it) }.first { it.getString("id") == id }
            val stage = PetInstallTransaction.createStage(root, id)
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
                require(isValidPack(stage, id))
                commitPack(stage, id)
                refreshLocked()
            } finally { cleanupStage(stage) }
        }
    }

    /** ZIP import never follows archive paths outside an isolated staging directory. */
    suspend fun importPack(uri: Uri): String = withContext(Dispatchers.IO) {
        installLock.withLock {
            check(refreshLocked()) { "无法恢复上一次宠物包安装事务" }
            val extractionStage = PetInstallTransaction.createStage(root, "import")
            var commitStage: File? = null
            try {
                val pack = context.contentResolver.openInputStream(uri)?.use { source ->
                    PetArchive.unpack(source, extractionStage)
                } ?: error("无法读取宠物包")
                flattenImportedStage(extractionStage, pack.directory)
                require(isValidPack(extractionStage, pack.id))
                val installed = installedPackIdsLocked()
                require(installed.size < 32 || pack.id in installed) { "最多安装 32 只宠物" }
                commitStage = PetInstallTransaction.createStage(root, pack.id)
                moveStageContents(extractionStage, commitStage!!)
                require(isValidPack(commitStage!!, pack.id))
                commitPack(commitStage!!, pack.id)
                refreshLocked()
                pack.id
            } finally {
                commitStage?.let(::cleanupStage)
                cleanupStage(extractionStage)
            }
        }
    }

    private fun commitPack(stage: File, id: String) {
        PetInstallTransaction.commit(root, id, stage, ::isValidPack)
    }

    suspend fun remove(id: String) = withContext(Dispatchers.IO) {
        installLock.withLock {
            require(PetPack.validId(id))
            check(refreshLocked()) { "无法恢复上一次宠物包安装事务" }
            val target = File(root, id)
            check(!target.exists() || isSafeLibraryDirectory(target)) { "宠物目标路径不安全" }
            check(!target.exists() || target.deleteRecursively())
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
