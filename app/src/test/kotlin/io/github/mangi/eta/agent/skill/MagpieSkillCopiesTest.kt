package io.github.mangi.eta.agent.skill

import io.github.mangi.eta.agent.tool.AgentSkillTools
import io.github.mangi.eta.data.db.EtaDatabase
import io.github.mangi.eta.data.db.SkillRegistryEntity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MagpieSkillCopiesTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var root: File
    private lateinit var service: SkillIndexService

    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        EtaDatabase.closeForTests()
        app.deleteDatabase("eta.db")
        root = temporary.newFolder("skills")
        service = SkillIndexService(app, root)
    }

    private fun newRun() = AgentSkillTools(
        service, SkillLoader(root), SkillResourceReader(root), null, null,
        service.listForRun().map { it.id }.toSet(), null, { false },
    )

    private fun stage(text: String): File = File(root, ".demo.magpie-next").apply {
        check(mkdir())
        resolve("SKILL.md").writeText("---\nname: demo\ndescription: $text scenarios\n---\n$text")
        resolve(".magpie-library").writeText("copied from /data/adb/magpie/data/.config/magpie/library/skills/demo by magpie, and copied again when it changes\n")
        resolve("guide.md").writeText("guide $text")
    }

    @Test fun toolVisibilityAndResourcesFollowPublishedCopiesAtRunBoundaries() {
        val args = JSONObject().put("query", "demo").put("skillId", "demo").put("relativePath", "guide.md")
        val published = root.resolve("demo")
        val first = stage("first")
        newRun().use { old ->
            assertEquals(0, JSONObject(old.list(args)).getInt("count"))
            assertTrue(first.renameTo(published))
            assertEquals(0, JSONObject(old.list(args)).getInt("count"))
        }
        newRun().use { tools ->
            assertEquals(1, JSONObject(tools.list(args)).getInt("count"))
            assertEquals("first", JSONObject(tools.read(args)).getString("bodyMarkdown"))
            assertEquals("guide first", JSONObject(tools.readResource(args)).getString("text"))
        }
        val next = stage("other")
        assertTrue(next.resolve("SKILL.md").setLastModified(published.resolve("SKILL.md").lastModified()))
        assertTrue(published.renameTo(root.resolve(".demo.magpie-old-1")))
        assertTrue(next.renameTo(published))
        newRun().use { tools ->
            assertEquals("other scenarios", JSONObject(tools.read(args)).getString("description"))
            assertEquals("guide other", JSONObject(tools.readResource(args)).getString("text"))
        }
        service.setSkillEnabled("demo", false)
        newRun().use { assertEquals(0, JSONObject(it.list(args)).getInt("count")) }
        service.setSkillEnabled("demo", true)
        assertTrue(published.deleteRecursively())
        newRun().use { assertEquals(0, JSONObject(it.list(args)).getInt("count")) }
    }

    @Test fun preserveEnabledLegacyCopiesAndExplicitlyDisabledActualIds() {
        val db = EtaDatabase.get(RuntimeEnvironment.getApplication())
        runBlocking(Dispatchers.IO) {
            for ((id, enabled) in mapOf("retired" to true, "old-folder" to false, "other-folder" to false)) {
                db.skillDao().upsertRegistryEntry(SkillRegistryEntity(id, enabled, "builtin", "installed"))
            }
            db.skillDao().upsertRegistryEntry(SkillRegistryEntity("user-disabled", false, "user", "installed"))
        }
        for ((folder, id) in mapOf("retired" to "retired", "old-folder" to "user-visible", "other-folder" to "user-disabled")) {
            val dir = root.resolve(folder).apply { mkdirs() }
            dir.resolve("SKILL.md").writeText("---\nname: $id\ndescription: test\n---\nbody")
        }
        repeat(2) {
            val entries = service.listSkillsForManagement(true).associateBy { it.id }
            assertTrue(entries.getValue("retired").enabled)
            assertTrue(entries.getValue("user-visible").enabled)
            assertFalse(entries.getValue("user-disabled").enabled)
        }
    }

    @Test fun importedLibraryReadsAllBodiesAndTextResources() {
        val location = System.getenv("ETA_MAGPIE_TEST_LIBRARY")
        org.junit.Assume.assumeTrue(!location.isNullOrBlank())
        val fixtures = File(requireNotNull(location))
        val copies = fixtures.listFiles().orEmpty().filter { it.isDirectory }
        assertTrue(copies.isNotEmpty())
        newRun().close()
        copies.forEach { it.copyRecursively(root.resolve(it.name)) }
        newRun().use { tools ->
            val items = JSONObject(tools.list(JSONObject().put("limit", 200))).getJSONArray("items")
            val visible = (0 until items.length()).associate { i ->
                val item = items.getJSONObject(i)
                File(item.getString("rootPath")).name to item.getString("id")
            }
            var resources = 0
            for (copy in copies) {
                val args = JSONObject().put("skillId", visible.getValue(copy.name)).put("maxChars", 64000)
                val result = JSONObject(tools.read(args))
                assertTrue(copy.name, result.getBoolean("ok"))
                assertTrue(copy.name, result.getString("bodyMarkdown").isNotBlank())
                copy.walkTopDown().filter { it.isFile && it.name != "SKILL.md" && it.extension in setOf("md", "yaml", "txt", "js", "mjs") }.forEach { file ->
                    val path = file.relativeTo(copy).invariantSeparatorsPath
                    val response = JSONObject(tools.readResource(args.put("relativePath", path)))
                    assertTrue(path, response.getBoolean("ok"))
                    assertEquals(path, file.readText().take(64000), response.getString("text"))
                    resources++
                }
            }
            println("Magpie bodies=${copies.size}, text resources=$resources")
        }
    }

    @Test fun permissionCommandAcceptsOnlyTheAppSkillDirectoryAndSimpleNames() {
        val valid = "/data/user/0/io.github.mangi.eta/files/skills"
        for (name in listOf("../elsewhere", "test;echo", "bad'name", "x\n", ".tmp", "x/y")) {
            assertThrows(IllegalArgumentException::class.java) { MagpieSkillCopies.command(valid, 12345, listOf(name)) }
        }
        assertThrows(IllegalArgumentException::class.java) { MagpieSkillCopies.command("/tmp", 12345, listOf("demo")) }
        assertThrows(IllegalArgumentException::class.java) { MagpieSkillCopies.command(valid, 0, listOf("demo")) }
        val script = MagpieSkillCopies.command(valid, 12345, listOf("demo"))
        assertTrue(script.contains("owner='12345'"))
        assertTrue(script.contains(".magpie-library"))
        assertFalse(script.contains("chmod"))
    }
}
