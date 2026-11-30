package io.github.mangi.eta.pet

import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Bounded extraction into a newly-created private staging directory, not the installed library. */
internal object PetArchive {
    fun unpack(source: InputStream, stage: File): PetPack {
        var total = 0L
        var files = 0
        val seen = hashSetOf<String>()
        ZipInputStream(source).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                require(++files <= 128) { "宠物包文件过多" }
                val name = entry.name
                require(name.isNotEmpty() && name.length <= 192 && name.split('/').filter { it.isNotEmpty() }.all {
                    it.matches(Regex("[a-zA-Z0-9_.-]+")) && it != "." && it != ".."
                } && !name.startsWith('/') && '\\' !in name && name.count { it == '/' } <= 3) { "不安全的压缩包路径" }
                require(seen.add(name.lowercase())) { "压缩包包含重名文件" }
                val dest = File(stage, name)
                require(dest.canonicalPath.startsWith(stage.canonicalPath + File.separator))
                if (entry.isDirectory) dest.mkdirs() else {
                    require(name.endsWith(".png", true) || name.endsWith(".json", true)) { "宠物包只接受 JSON 与 PNG 文件" }
                    dest.parentFile?.mkdirs()
                    val fileLimit = if (name.endsWith(".json", true)) 262_144L else 8_388_608L
                    dest.outputStream().use { out ->
                        copyBounded(zip, fileLimit) { b, off, len ->
                            total += len
                            require(total <= 33_554_432) { "宠物包解压后过大" }
                            out.write(b, off, len)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        val manifests = stage.walkTopDown().maxDepth(4).filter { it.isFile && it.name == "pack.json" }.toList()
        require(manifests.size == 1) { "压缩包必须包含且只包含一份 pack.json" }
        return PetPack.read(manifests.single().parentFile!!)
    }
}
