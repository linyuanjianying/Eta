package io.github.mangi.eta.pet

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import org.json.JSONObject
import java.io.File
import kotlin.math.max

internal data class PetBox(val x: Int, val y: Int, val w: Int, val h: Int)
internal data class PetAnchor(val x: Float, val baseline: Float)
internal data class PetFrame(val index: Int, val ms: Int)
internal data class PetAnimation(
    val name: String, val sheet: String, val frameW: Int, val frameH: Int,
    val cols: Int, val box: PetBox, val loop: Boolean, val frames: List<PetFrame>,
) {
    val duration: Long = frames.sumOf { it.ms.toLong() }

    fun frameAt(elapsed: Long): Pair<Int, Long> {
        if (frames.isEmpty()) return 0 to Long.MAX_VALUE
        if (!loop && elapsed >= duration) return frames.lastIndex to Long.MAX_VALUE
        var rest = if (loop) elapsed.coerceAtLeast(0) % duration else elapsed.coerceAtLeast(0)
        frames.forEachIndexed { i, f ->
            if (rest < f.ms) return i to (f.ms - rest)
            rest -= f.ms
        }
        return frames.lastIndex to if (loop) frames.last().ms.toLong() else Long.MAX_VALUE
    }
}

internal data class PetHitBoxes(
    val default: PetBox,
    val wide: PetBox,
    val sleeping: PetBox,
    val byAnimation: Map<String, PetBox>,
    val wideAnimations: Set<String>,
    val sleepingAnimations: Set<String>,
) {
    fun forAnimation(name: String?, mood: PetMood): PetBox =
        (name?.let { byAnimation[it] }) ?: when {
            mood == PetMood.SLEEPING || (name != null && name in sleepingAnimations) -> sleeping
            name != null && name in wideAnimations -> wide
            else -> default
        }
}

internal data class PetBonus(val animations: List<String>, val chance: Float)
internal data class PetIdleAnimation(val name: String, val durationMs: Long, val weight: Int = 1)

internal data class PetPack(
    val id: String, val name: String, val author: String, val license: String,
    val width: Int, val height: Int, val body: PetBox,
    val animations: Map<String, PetAnimation>, val states: Map<String, List<String>>,
    val reactions: Map<String, String>, val tiers: Map<String, List<Pair<Int, String>>>,
    val idleAnimations: List<Pair<String, Long>>, val wakeMs: Long, val directory: File,
    val anchor: PetAnchor = PetAnchor(width / 2f, height.toFloat()),
    val hitBoxes: PetHitBoxes? = null,
    val bonuses: Map<String, PetBonus> = emptyMap(),
    val idleEntries: List<PetIdleAnimation> = emptyList(),
    val idleEveryMinMs: Long = 45_000,
    val idleEveryMeanMs: Long = 120_000,
    val idleEveryMaxMs: Long = 300_000,
    val pixelArt: Boolean = true,
) {
    fun animation(mood: PetMood, count: Int): String =
        tiers[mood.wire]?.asSequence()?.filter { count >= it.first }?.maxByOrNull { it.first }?.second
            ?: states[mood.wire]?.firstOrNull() ?: states.getValue("idle").first()

    fun hitBox(animationName: String?, mood: PetMood): PetBox =
        hitBoxes?.forAnimation(animationName, mood) ?: animations[animationName]?.box ?: body

    companion object {
        private val safeId = Regex("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}")
        private val safeSheet = Regex("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,95}\\.png")
        private const val MAX_ATLAS_BYTES = 8_388_608L
        private const val MAX_ATLAS_PIXELS = 32_000_000L
        private const val MAX_DECODED_FRAME_PIXELS = 1_000_000L

        fun validId(id: String): Boolean = id.matches(safeId)

        fun read(directory: File): PetPack {
            val file = File(directory, "pack.json")
            require(file.length() in 1..262_144) { "宠物清单过大或不存在" }
            val d = JSONObject(file.readText())
            require(d.getInt("schema") == 1) { "仅支持 pack.json schema 1" }
            val id = d.getString("id")
            require(validId(id)) { "无效的宠物编号" }
            val canvas = d.getJSONObject("canvas")
            val w = canvas.getInt("w"); val h = canvas.getInt("h")
            require(w in 1..512 && h in 1..512)

            fun box(o: JSONObject): PetBox {
                val b = PetBox(o.getInt("x"), o.getInt("y"), o.getInt("w"), o.getInt("h"))
                require(b.x >= 0 && b.y >= 0 && b.w > 0 && b.h > 0 &&
                    b.x.toLong() + b.w <= w && b.y.toLong() + b.h <= h) { "宠物坐标超出画布" }
                return b
            }

            val body = box(d.getJSONObject("contentBox"))
            val raw = d.getJSONObject("animations")
            require(raw.length() in 1..96)
            val animations = raw.keys().asSequence().associateWith { name ->
                require(name.matches(safeId))
                val a = raw.getJSONObject(name)
                val sheet = a.getString("sheet")
                require(sheet.matches(safeSheet) && ".." !in sheet) { "不安全的图片路径" }
                val fw = a.getInt("frameW"); val fh = a.getInt("frameH"); val cols = a.getInt("cols")
                require(fw in 1..4096 && fh in 1..4096 && cols in 1..128)
                val framesJson = a.getJSONArray("frames")
                require(framesJson.length() in 1..2048)
                val frames = (0 until framesJson.length()).map { i ->
                    val f = framesJson.getJSONObject(i)
                    PetFrame(f.getInt("i"), f.getInt("ms")).also {
                        require(it.index in 0..4095 && it.ms in 10..60_000)
                    }
                }
                val b = box(a.getJSONObject("box"))
                require(fw % b.w == 0 && fh % b.h == 0 && fw / b.w == fh / b.h) { "动画像素比例不一致" }
                require(fw / b.w <= 16)
                val image = File(directory, sheet)
                require(image.isFile && image.length() in 1..MAX_ATLAS_BYTES) { "动画图片不存在或过大" }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(image.path, bounds)
                require(bounds.outMimeType == "image/png" && bounds.outWidth in 1..16384 && bounds.outHeight in 1..16384)
                require(bounds.outWidth.toLong() * bounds.outHeight <= MAX_ATLAS_PIXELS) { "图片解码预算超限" }
                require(bounds.outWidth == fw * cols && bounds.outHeight % fh == 0)
                val cells = cols.toLong() * (bounds.outHeight / fh)
                require(frames.all { it.index < cells }) { "动画帧超出图集" }
                require(frames.map { it.index }.distinct().size.toLong() * b.w * b.h <= MAX_DECODED_FRAME_PIXELS) { "动画帧内存预算超限" }
                PetAnimation(name, sheet, fw, fh, cols, b, a.optBoolean("loop", true), frames)
            }

            val statesJson = d.getJSONObject("states")
            require(statesJson.length() in 1..32)
            val states = statesJson.keys().asSequence().associateWith { key ->
                val a = statesJson.getJSONArray(key)
                require(a.length() in 1..32)
                (0 until a.length()).map { a.getString(it).also { name -> require(name in animations) } }
            }
            require("idle" in states) { "宠物缺少待机状态" }

            val reactionsJson = d.optJSONObject("reactions") ?: JSONObject()
            require(reactionsJson.length() <= 32)
            val reactions = reactionsJson.keys().asSequence().associateWith {
                reactionsJson.getString(it).also { name -> require(name in animations) }
            }
            val tiersJson = d.optJSONObject("tiers") ?: JSONObject()
            require(tiersJson.length() <= 32)
            val tiers = tiersJson.keys().asSequence().associateWith { key ->
                require(key in states)
                val a = tiersJson.getJSONArray(key)
                require(a.length() <= 32)
                (0 until a.length()).map {
                    val t = a.getJSONObject(it)
                    t.getInt("min").also { n -> require(n in 1..100) } to
                        t.getString("anim").also { name -> require(name in animations) }
                }
            }

            val hitJson = d.optJSONObject("hitBoxes")
            val hitBoxes = hitJson?.let { hit ->
                val default = hit.optJSONObject("default")?.let(::box) ?: body
                val wide = hit.optJSONObject("wide")?.let(::box) ?: default
                val sleeping = hit.optJSONObject("sleeping")?.let(::box) ?: default
                val byAnimJson = hit.optJSONObject("byAnim") ?: JSONObject()
                val byAnimation = byAnimJson.keys().asSequence().associateWith { key ->
                    require(key in animations) { "命中框引用了不存在的动画" }
                    box(byAnimJson.getJSONObject(key))
                }
                fun animationNames(key: String): Set<String> {
                    val array = hit.optJSONArray(key) ?: return emptySet()
                    require(array.length() <= 96)
                    return (0 until array.length()).map {
                        array.getString(it).also { name -> require(name in animations) { "命中框引用了不存在的动画" } }
                    }.toSet()
                }
                PetHitBoxes(default, wide, sleeping, byAnimation, animationNames("wideAnims"), animationNames("sleepingAnims"))
            }

            val bonusJson = d.optJSONObject("bonus") ?: JSONObject()
            require(bonusJson.length() <= 32)
            val bonuses = bonusJson.keys().asSequence().associateWith { mood ->
                require(mood in states)
                val config = bonusJson.getJSONObject(mood)
                val names = config.optJSONArray("anims")
                require(names != null && names.length() in 1..32)
                val animationsForMood = (0 until names!!.length()).map {
                    names.getString(it).also { name -> require(name in animations) }
                }
                val chance = config.optDouble("chance", 1.0).toFloat()
                require(chance.isFinite() && chance in 0f..1f)
                PetBonus(animationsForMood, chance)
            }

            val pool = d.optJSONObject("idlePool")
            val poolAnimations = pool?.optJSONArray("anims")
            require((poolAnimations?.length() ?: 0) <= 32)
            val idleEntries = (0 until (poolAnimations?.length() ?: 0)).map { i ->
                val a = poolAnimations!!.getJSONObject(i)
                val name = a.getString("anim").also { require(it in animations) }
                val ms = a.getLong("ms").coerceIn(100, 30_000)
                val weight = a.optInt("weight", 1).also { require(it in 1..100) }
                PetIdleAnimation(name, ms, weight)
            }
            val every = pool?.optJSONObject("everyMs")
            val idleMin = (every?.optLong("min", 45_000) ?: 45_000).coerceIn(5_000, 3_600_000)
            val idleMax = (every?.optLong("max", 300_000) ?: 300_000).coerceIn(idleMin, 3_600_000)
            val idleMean = (every?.optLong("mean", 120_000) ?: 120_000).coerceIn(idleMin, idleMax)

            val anchorJson = d.optJSONObject("anchor")
            val anchor = PetAnchor(
                (anchorJson?.optDouble("x", w / 2.0) ?: w / 2.0).toFloat(),
                (anchorJson?.optDouble("baseline", h.toDouble()) ?: h.toDouble()).toFloat(),
            )
            require(anchor.x.isFinite() && anchor.x in 0f..w.toFloat() &&
                anchor.baseline.isFinite() && anchor.baseline in 0f..h.toFloat()) { "锚点超出画布" }
            val pixelArt = d.optBoolean("pixelArt", true)
            return PetPack(
                id, d.getString("name").take(80), d.optString("author").take(160), d.optString("license").take(1000),
                w, h, body, animations, states, reactions, tiers,
                idleEntries.map { it.name to it.durationMs },
                (d.optJSONObject("timings")?.optLong("wakeMs", 1500) ?: 1500).coerceIn(100, 10_000), directory,
                anchor, hitBoxes, bonuses, idleEntries, idleMin, idleMean, idleMax, pixelArt,
            )
        }
    }
}

/** Region-decode bounded cells, not entire high-resolution atlases; substitute a valid neighbor for a bad cell. */
internal fun decodePetFrames(pack: PetPack, animation: PetAnimation): List<Bitmap> {
    @Suppress("DEPRECATION")
    val decoder = BitmapRegionDecoder.newInstance(File(pack.directory, animation.sheet).path, false)
        ?: error("无法解码宠物图集")
    try {
        val decoded = linkedMapOf<Int, Bitmap>()
        var sample = 1
        val ratio = animation.frameW / animation.box.w
        while (sample * 2 <= ratio) sample *= 2
        animation.frames.asSequence().map { it.index }.distinct().forEach { index ->
            val x = index % animation.cols * animation.frameW
            val y = index / animation.cols * animation.frameH
            val options = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val raw = try {
                decoder.decodeRegion(Rect(x, y, x + animation.frameW, y + animation.frameH), options)
            } catch (_: Exception) {
                null
            } ?: return@forEach
            try {
                val small = if (raw.width == animation.box.w && raw.height == animation.box.h) raw else
                    Bitmap.createScaledBitmap(raw, max(1, animation.box.w), max(1, animation.box.h), !pack.pixelArt)
                if (small !== raw) raw.recycle()
                decoded[index] = small
            } catch (e: Exception) {
                if (!raw.isRecycled) raw.recycle()
            }
        }
        require(decoded.isNotEmpty()) { "无法解码任何宠物帧" }
        val goodIndices = decoded.keys.toList()
        return animation.frames.map { frame ->
            decoded[frame.index] ?: decoded.getValue(goodIndices.minBy { kotlin.math.abs(it - frame.index) })
        }
    } finally {
        decoder.recycle()
    }
}
