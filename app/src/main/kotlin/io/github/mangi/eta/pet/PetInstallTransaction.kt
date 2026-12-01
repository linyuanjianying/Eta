package io.github.mangi.eta.pet

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Crash-recoverable replacement of one installed pack directory.
 *
 * The journal, staging directory and backup are direct children of the no-backup
 * pack root. Recovery is deliberately fail-closed: it only touches names that
 * match the transaction's strict id-scoped formats and only directories whose
 * canonical parent is the pack root.
 */
internal object PetInstallTransaction {
    internal const val JOURNAL_FILE_NAME = ".pet-install-journal"
    private const val JOURNAL_TEMP_PREFIX = ".pet-install-journal.tmp-"
    private const val STAGE_PREFIX = ".pet-stage-"
    private const val BACKUP_PREFIX = ".pet-backup-"
    private const val MAX_JOURNAL_BYTES = 4096

    private val tokenPattern = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val idPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")
    private val stageAnyPattern = Regex("\\Q$STAGE_PREFIX\\E$idPattern-$tokenPattern")
    private val journalTempPattern = Regex("\\Q$JOURNAL_TEMP_PREFIX\\E$tokenPattern")

    private enum class Phase { PREPARED }

    private data class Journal(
        val id: String,
        val stageName: String,
        val backupName: String,
        val phase: Phase,
    )

    fun createStage(root: File, id: String): File {
        require(validId(id)) { "无效的宠物编号" }
        check(ensureRoot(root)) { "无法创建宠物库目录" }
        val stage = File(root, "$STAGE_PREFIX$id-${UUID.randomUUID()}")
        check(stage.mkdir()) { "无法创建宠物包暂存目录" }
        return stage
    }

    /**
     * Recover the last replacement before any library enumeration or new install.
     * A false result means the journal remains and callers must not start another
     * mutating transaction.
     */
    fun recover(
        root: File,
        validatePack: (directory: File, id: String) -> Boolean,
    ): Boolean {
        if (!ensureRoot(root)) return false
        cleanupJournalTemps(root)
        val journalFile = File(root, JOURNAL_FILE_NAME)
        if (!journalFile.exists()) return cleanupOrphanStages(root)

        val journal = readJournal(root) ?: return false
        val target = safeChild(root, journal.id, idPattern) ?: return false
        val stage = safeChild(root, journal.stageName, stagePattern(journal.id)) ?: return false
        val backup = safeChild(root, journal.backupName, backupPattern(journal.id)) ?: return false
        if (!validDirectoryOrAbsent(target) || !validDirectoryOrAbsent(stage) || !validDirectoryOrAbsent(backup)) {
            return false
        }

        val targetExists = target.exists()
        val stageExists = stage.exists()
        val backupExists = backup.exists()

        return when {
            targetExists && backupExists -> {
                if (isValidPack(validatePack, target, journal.id)) {
                    deleteChecked(backup) && clearJournal(root)
                } else {
                    // The new target is incomplete or tampered with; restore the old one.
                    deleteChecked(target) && renameChecked(backup, target) &&
                        (!stageExists || deleteChecked(stage)) && clearJournal(root)
                }
            }

            targetExists -> {
                if (stageExists) {
                    // The journal was written before the old target was moved.
                    deleteChecked(stage) && clearJournal(root)
                } else if (isValidPack(validatePack, target, journal.id)) {
                    // A replacement with no old target completed before cleanup.
                    clearJournal(root)
                } else {
                    false
                }
            }

            backupExists -> {
                // Preserve the old package if the staged replacement was lost or incomplete.
                renameChecked(backup, target) &&
                    (!stageExists || deleteChecked(stage)) && clearJournal(root)
            }

            stageExists -> {
                if (!isValidPack(validatePack, stage, journal.id)) {
                    deleteChecked(stage) && clearJournal(root)
                } else {
                    renameChecked(stage, target) &&
                        isValidPack(validatePack, target, journal.id) && clearJournal(root)
                }
            }

            else -> clearJournal(root)
        }
    }

    /**
     * Replace [id] with an already validated direct-child staging directory.
     * If the final cleanup fails, the installed target and journal are retained;
     * the next refresh can retry cleanup without rolling back a valid install.
     */
    fun commit(
        root: File,
        id: String,
        stage: File,
        validatePack: (directory: File, id: String) -> Boolean,
    ) {
        require(validId(id)) { "无效的宠物编号" }
        check(ensureRoot(root)) { "无法创建宠物库目录" }
        // PetStore performs recovery before creating this unjournaled staging directory.
        check(!File(root, JOURNAL_FILE_NAME).exists()) { "宠物包安装事务仍未完成" }

        val target = safeChild(root, id, idPattern) ?: error("宠物目标路径不安全")
        val stageChild = safeChild(root, stage.name, stagePattern(id)) ?: error("宠物暂存路径不安全")
        val backup = File(root, "$BACKUP_PREFIX$id-${UUID.randomUUID()}")
        val backupChild = safeChild(root, backup.name, backupPattern(id)) ?: error("宠物备份路径不安全")
        check(stageChild == stage || stageChild.canonicalFile == stage.canonicalFile) { "宠物暂存目录不在库目录内" }
        check(stageChild.isDirectory) { "宠物暂存目录不存在" }
        check(isValidPack(validatePack, stageChild, id)) { "宠物包校验失败" }
        check(!backupChild.exists()) { "宠物备份路径已存在" }
        check(!target.exists() || target.isDirectory) { "宠物目标不是目录" }

        val hadOld = target.exists()
        writeJournal(root, Journal(id, stageChild.name, backupChild.name, Phase.PREPARED), replace = false)
        var oldMoved = false
        try {
            if (hadOld) {
                check(renameChecked(target, backupChild)) { "无法保存已有宠物包" }
                oldMoved = true
            }
            check(renameChecked(stageChild, target)) { "无法保存新宠物包" }
            check(!stageChild.exists() && target.isDirectory) { "宠物包提交状态不明确" }
            check(isValidPack(validatePack, target, id)) { "提交后的宠物包校验失败" }

            // A failed cleanup is recoverable. Keep the journal rather than claiming
            // that no backup exists; recovery will delete it on the next refresh.
            if (oldMoved && !deleteChecked(backupChild)) return
            clearJournal(root) // The target is already valid even if journal deletion is delayed.
        } catch (failure: Throwable) {
            if (rollback(root, target, stageChild, backupChild, hadOld)) {
                throw failure
            }
            throw IllegalStateException("宠物包提交失败，原包状态未确认", failure)
        }
    }

    /** Keep a failed transaction's stage for the journal-driven recovery path. */
    fun isStageReferenced(root: File, stage: File): Boolean {
        val journalFile = File(root, JOURNAL_FILE_NAME)
        if (!journalFile.exists()) return false
        val journal = readJournal(root) ?: return true
        return journal.stageName == stage.name
    }

    private fun rollback(
        root: File,
        target: File,
        stage: File,
        backup: File,
        hadOld: Boolean,
    ): Boolean {
        var ok = true
        if (hadOld) {
            if (backup.exists()) {
                if (target.exists()) ok = deleteChecked(target) && ok
                if (!target.exists()) ok = renameChecked(backup, target) && ok
            } else {
                // The old target was never moved, so its continued existence is the
                // only safe confirmation that the original was preserved.
                ok = target.exists() && target.isDirectory && ok
            }
        } else {
            if (target.exists()) ok = deleteChecked(target) && ok
            if (backup.exists()) ok = false
        }
        if (stage.exists()) ok = deleteChecked(stage) && ok
        if (ok) ok = clearJournal(root) && ok
        return ok
    }

    private fun validId(id: String): Boolean = id.matches(idPattern) && PetPack.validId(id)

    private fun stagePattern(id: String) = Regex("\\Q$STAGE_PREFIX$id-\\E$tokenPattern")

    private fun backupPattern(id: String) = Regex("\\Q$BACKUP_PREFIX$id-\\E$tokenPattern")

    private fun ensureRoot(root: File): Boolean = runCatching {
        (root.isDirectory || root.mkdirs()) && root.isDirectory
    }.getOrDefault(false)

    private fun safeChild(root: File, name: String, pattern: Regex): File? = runCatching {
        if (!pattern.matches(name)) return@runCatching null
        val child = File(root, name)
        val canonicalRoot = root.canonicalFile
        if (child.parentFile?.canonicalFile != canonicalRoot || child.canonicalFile.parentFile != canonicalRoot) {
            return@runCatching null
        }
        child
    }.getOrNull()

    private fun validDirectoryOrAbsent(file: File): Boolean = !file.exists() || file.isDirectory

    private fun isValidPack(
        validatePack: (directory: File, id: String) -> Boolean,
        directory: File,
        id: String,
    ): Boolean = runCatching { directory.isDirectory && validatePack(directory, id) }.getOrDefault(false)

    private fun renameChecked(from: File, to: File): Boolean {
        val renamed = runCatching { from.renameTo(to) }.getOrDefault(false)
        return (renamed || (!from.exists() && to.exists())) && !from.exists() && to.exists()
    }

    private fun deleteChecked(file: File): Boolean {
        if (!file.exists()) return true
        val deleted = runCatching { file.deleteRecursively() }.getOrDefault(false)
        return deleted || !file.exists()
    }

    private fun clearJournal(root: File): Boolean = deleteChecked(File(root, JOURNAL_FILE_NAME))

    private fun cleanupJournalTemps(root: File) {
        root.listFiles().orEmpty().filter { journalTempPattern.matches(it.name) && safeChild(root, it.name, journalTempPattern) != null }
            .forEach { deleteChecked(it) }
    }

    private fun cleanupOrphanStages(root: File): Boolean {
        var ok = true
        root.listFiles().orEmpty().filter {
            stageAnyPattern.matches(it.name) && safeChild(root, it.name, stageAnyPattern) != null
        }.forEach { if (!deleteChecked(it)) ok = false }
        return ok
    }

    private fun readJournal(root: File): Journal? = runCatching {
        val file = File(root, JOURNAL_FILE_NAME)
        if (file.length() !in 1..MAX_JOURNAL_BYTES) return@runCatching null
        val fields = linkedMapOf<String, String>()
        file.readBytes().toString(StandardCharsets.UTF_8).split('\n').filter(String::isNotEmpty).forEach { line ->
            val separator = line.indexOf('=')
            if (separator <= 0 || fields.put(line.substring(0, separator), line.substring(separator + 1)) != null) {
                return@runCatching null
            }
        }
        if (fields.keys != setOf("version", "id", "stage", "backup", "phase") || fields["version"] != "1") {
            return@runCatching null
        }
        val id = fields.getValue("id")
        val stage = fields.getValue("stage")
        val backup = fields.getValue("backup")
        val phase = runCatching { Phase.valueOf(fields.getValue("phase")) }.getOrNull() ?: return@runCatching null
        if (!validId(id) || !stagePattern(id).matches(stage) || !backupPattern(id).matches(backup)) {
            return@runCatching null
        }
        Journal(id, stage, backup, phase)
    }.getOrNull()

    private fun writeJournal(root: File, journal: Journal, replace: Boolean) {
        val journalFile = File(root, JOURNAL_FILE_NAME)
        check(replace || !journalFile.exists()) { "宠物包安装事务已存在" }
        val temporary = File(root, "$JOURNAL_TEMP_PREFIX${UUID.randomUUID()}")
        try {
            FileOutputStream(temporary).use { output ->
                output.write((
                    "version=1\nid=${journal.id}\nstage=${journal.stageName}\n" +
                        "backup=${journal.backupName}\nphase=${journal.phase.name}\n"
                    ).toByteArray(StandardCharsets.UTF_8))
                output.fd.sync()
            }
            check(temporary.renameTo(journalFile) || (!temporary.exists() && journalFile.exists())) {
                "无法写入宠物包安装事务记录"
            }
        } finally {
            if (temporary.exists()) temporary.deleteRecursively()
        }
    }
}
