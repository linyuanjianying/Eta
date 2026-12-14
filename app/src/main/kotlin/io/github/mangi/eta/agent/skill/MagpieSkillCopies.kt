package io.github.mangi.eta.agent.skill

import android.content.Context
import android.os.Process
import io.github.mangi.eta.agent.device.BoundedRootCommandExecutor
import io.github.mangi.eta.agent.device.RootAccess
import io.github.mangi.eta.core.AndroidAgentLogger
import java.io.File
import java.nio.file.Files

/** Magpie publishes a root-owned .magpie-next directory with a rename. No service or timer. */
internal object MagpieSkillCopies {
    private val safeName = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,159}")
    private val appRoot = Regex("/data/(?:data|user/[0-9]+)/io\\.github\\.mangi\\.eta(?:\\.debug)?/files/skills")

    fun staging(name: String) = name.startsWith('.') &&
        (name.endsWith(".magpie-next") || name.contains(".magpie-old"))

    fun inaccessible(root: File): List<String> = root.listFiles().orEmpty().filter { dir ->
        safeName.matches(dir.name) && !Files.isSymbolicLink(dir.toPath()) && dir.isDirectory &&
            (!dir.canRead() || !dir.canExecute() || File(dir, "SKILL.md").let { it.isFile && !it.canRead() })
    }.map { it.name }.sorted()

    fun reconcile(context: Context, root: File): List<String> {
        val pending = inaccessible(root)
        if (pending.isEmpty() || !RootAccess.isGranted) return pending
        val uid = Process.myUid()
        if (uid != context.applicationInfo.uid || uid < 10000 || root != File(context.filesDir, "skills") ||
            !appRoot.matches(root.absolutePath) || Files.isSymbolicLink(root.toPath())) return pending
        runCatching {
            BoundedRootCommandExecutor(AndroidAgentLogger).use { executor ->
                val result = executor.execute(command(root.absolutePath, uid, pending), timeoutMillis = 5000L, maxOutputBytes = 1024)
                if (!result.ok) AndroidAgentLogger.warn("Magpie skill permissions incomplete exit=${result.exitCode}")
            }
        }.onFailure { AndroidAgentLogger.warn("Magpie copy check failed: ${it.javaClass.simpleName}") }
        return inaccessible(root)
    }

    // Enter the directory first and use only paths relative to that opened directory. A copy is
    // eligible only while still private to root. Never follow a link or grant access to a hardlink.
    internal fun command(path: String, uid: Int, names: List<String>): String {
        require(appRoot.matches(path) && uid >= 10000 && names.isNotEmpty() && names.all(safeName::matches))
        val candidates = names.take(256).joinToString(" ") { "'$it'" }
        return """
            export PATH=/system/bin
            base='$path'
            owner='$uid'
            [ ! -L "@base" ] && [ ! -L "@base/.." ] || exit 2
            cd -P "@base" || exit 2
            case "@(pwd -P)" in /data/user/0/io.github.mangi.eta/files/skills|/data/data/io.github.mangi.eta/files/skills|"@base") ;; *) exit 2;; esac
            [ "@(toybox stat -c %u .)" = "@owner" ] || exit 2
            for name in $candidates; do (
                [ ! -L "@name" ] && cd -P "@name" || exit 3
                [ "@(toybox stat -c '%u:%a' .)" = '0:700' ] || exit 3
                for file in .magpie-library SKILL.md; do
                    [ -f "@file" ] && [ ! -L "@file" ] && [ "@(toybox stat -c '%u:%h' "@file")" = '0:1' ] || exit 3
                done
                IFS= read -r origin < .magpie-library || exit 3
                case "@origin" in "copied from /data/adb/magpie/data/.config/magpie/library/skills/@name by magpie, and copied again when it changes") ;; *) exit 3;; esac
                bad=@(toybox find . \( ! -user 0 -o ! \( -type d -o \( -type f -links 1 \) \) -o -perm /6022 \) -print -quit) || exit 4
                [ -z "@bad" ] || exit 4
                toybox find . -mindepth 1 -depth -exec /system/bin/chown -h "@owner:@owner" {} + || exit 5
                toybox chown -h "@owner:@owner" . || exit 5
            ) || continue; done
        """.trimIndent().replace('@', '$')
    }
}
