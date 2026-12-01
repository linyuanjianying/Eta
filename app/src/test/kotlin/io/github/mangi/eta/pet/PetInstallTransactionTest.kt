package io.github.mangi.eta.pet

import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PetInstallTransactionTest {
    private lateinit var root: File

    @Before
    fun setUp() {
        root = Files.createTempDirectory("eta-pet-install-").toFile()
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun commitReplacesTargetAndLeavesNoTransactionArtifacts() {
        val id = "test-pet"
        val target = File(root, id).apply { mkdirs() }
        File(target, "marker").writeText("old")
        val stage = stage(id, "new")

        PetInstallTransaction.commit(root, id, stage, ::validStage)

        assertEquals("new", File(File(root, id), "marker").readText())
        assertFalse(File(root, PetInstallTransaction.JOURNAL_FILE_NAME).exists())
        assertTrue(root.listFiles().orEmpty().none { it.name.startsWith(".pet-backup-") })
    }

    @Test
    fun recoverBeforeNewRenameRestoresOldTargetAndDiscardsStage() {
        val id = "test-pet"
        val target = File(root, id).apply { mkdirs() }
        File(target, "marker").writeText("old")
        val stage = stage(id, "new")
        val backup = File(root, ".pet-backup-$id-${token()}")
        assertTrue(target.renameTo(backup))
        writeJournal(id, stage, backup)

        assertTrue(PetInstallTransaction.recover(root, ::validStage))

        assertEquals("old", File(File(root, id), "marker").readText())
        assertFalse(stage.exists())
        assertFalse(backup.exists())
        assertFalse(File(root, PetInstallTransaction.JOURNAL_FILE_NAME).exists())
    }

    @Test
    fun recoverAfterNewRenameKeepsValidNewTargetAndRemovesBackup() {
        val id = "test-pet"
        val target = File(root, id).apply { mkdirs() }
        File(target, "marker").writeText("old")
        val stage = stage(id, "new")
        val backup = File(root, ".pet-backup-$id-${token()}")
        assertTrue(target.renameTo(backup))
        assertTrue(stage.renameTo(target))
        writeJournal(id, stage, backup)

        assertTrue(PetInstallTransaction.recover(root, ::validStage))

        assertEquals("new", File(File(root, id), "marker").readText())
        assertFalse(backup.exists())
        assertFalse(File(root, PetInstallTransaction.JOURNAL_FILE_NAME).exists())
    }

    @Test
    fun malformedJournalDoesNotTouchPackDirectories() {
        val id = "test-pet"
        val target = File(root, id).apply { mkdirs() }
        File(target, "marker").writeText("old")
        val stage = stage(id, "new")
        File(root, PetInstallTransaction.JOURNAL_FILE_NAME).writeText(
            "version=1\nid=../outside\nstage=${stage.name}\nbackup=.pet-backup-$id-${token()}\nphase=PREPARED\n",
        )

        assertFalse(PetInstallTransaction.recover(root, ::validStage))

        assertEquals("old", File(target, "marker").readText())
        assertTrue(stage.exists())
    }

    private fun stage(id: String, marker: String): File =
        PetInstallTransaction.createStage(root, id).also { File(it, "marker").writeText(marker) }

    private fun validStage(directory: File, id: String): Boolean =
        directory.isDirectory && File(directory, "marker").takeIf(File::isFile)?.readText() == "new"

    private fun writeJournal(id: String, stage: File, backup: File) {
        File(root, PetInstallTransaction.JOURNAL_FILE_NAME).writeText(
            "version=1\nid=$id\nstage=${stage.name}\nbackup=${backup.name}\nphase=PREPARED\n",
        )
    }

    private fun token(): String = "01234567-89ab-cdef-0123-456789abcdef"
}
