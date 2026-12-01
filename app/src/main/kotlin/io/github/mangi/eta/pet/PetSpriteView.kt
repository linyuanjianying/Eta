package io.github.mangi.eta.pet

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.random.Random

internal object PetFrameCache {
    private val mutex = Mutex()
    private val cache = object : LruCache<String, List<Bitmap>>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: List<Bitmap>) = value.distinct().sumOf { it.byteCount }
    }

    suspend fun load(pack: PetPack, animation: PetAnimation): List<Bitmap> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val image = java.io.File(pack.directory, animation.sheet)
            val key = "${pack.directory.path}:${java.io.File(pack.directory, "pack.json").lastModified()}:" +
                "${image.lastModified()}:${image.length()}:${animation.name}"
            cache.get(key) ?: decodePetFrames(pack, animation).also { cache.put(key, it) }
        }
    }
}

/** Same native Canvas renderer for in-app Compose AndroidView and WindowManager overlay. */
internal class PetSpriteView(context: Context) : View(context) {
    var onOpen: () -> Unit = {}
    /** Overlay-only query action; null preserves the in-app pet's original interaction. */
    var onSingleTap: (() -> Unit)? = null
    var onMenu: (Float, Float) -> Unit = { _, _ -> }
    var onDrag: (Float, Float, Boolean, Float, Float) -> Unit = { _, _, _, _, _ -> }
    var onWheel: (Float, Float, Boolean) -> Unit = { _, _, _ -> }
    /** Optional native-window integration; in-app AndroidView callers need not install anything. */
    var onTouchBoundsChanged: (() -> Unit)? = null
        set(value) { field = value; value?.invoke() }
    private val lastTouchBounds = Rect()

    private var pack: PetPack? = null
    private var mood = PetMood.IDLE
    private var count = 0
    private var scale = 1f
    private var animation: PetAnimation? = null
    private var frames: List<Bitmap>? = null
    private var frameAnimation: PetAnimation? = null
    private var startedAt = 0L
    private var pausedElapsed = 0L
    private var clockPaused = true
    private var loadFailed = false
    private val failedAnimations = mutableSetOf<String>()
    private var loadGeneration = 0L
    private var overrideName: String? = null
    private var overrideUntil = 0L
    private var overrideIsIdle = false
    private var introName: String? = null
    private var introUntil = 0L
    private var idleNext = 0L
    private var scope: CoroutineScope? = null
    private var loading: Job? = null
    private var dragging = false
    private var wheel = false
    private var cancelledTouchStream = true
    private var pendingSingleTap = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var dragRawX = 0f
    private var dragRawY = 0f
    private val paint = Paint().apply { isFilterBitmap = false; isAntiAlias = false }
    private val destination = RectF()
    private val clock = Runnable { chooseAnimation(); invalidate() }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (!pendingSingleTap || !isAttachedToWindow) return false
            pendingSingleTap = false
            PetRuntime.touch()
            react(if (e.x < width / 2f) "tapLeft" else "tapRight")
            performClick()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            pendingSingleTap = false
            PetRuntime.touch(); react("tickle"); onOpen(); return true
        }

        override fun onLongPress(e: MotionEvent) {
            pendingSingleTap = false
            if (!dragging) { wheel = true; onMenu(e.rawX, e.rawY) }
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            pendingSingleTap = false
            if (wheel) return true
            if (!dragging) {
                dragging = true
                dragRawX = downRawX
                dragRawY = downRawY
                react("drag", held = true)
            }
            val dx = e2.rawX - dragRawX
            val dy = e2.rawY - dragRawY
            dragRawX = e2.rawX
            dragRawY = e2.rawY
            if (dx != 0f || dy != 0f) onDrag(dx, dy, false, e2.rawX, e2.rawY)
            return true
        }
    })

    init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES; isClickable = true }

    /** Existing callers retain the original size; overlays may share [canvasSize] and pass a bounded multiplier. */
    fun bind(next: PetPack, scene: PetScene, bodyDp: Float, scaleMultiplier: Float = 1f) {
        val oldPack = pack
        val changedPack = oldPack !== next
        val previousMood = mood
        val moodChanged = oldPack != null && previousMood != scene.mood
        val waking = moodChanged && previousMood == PetMood.SLEEPING &&
            scene.mood != PetMood.SLEEPING && scene.mood.rank < 5
        val nextMultiplier = safeScaleMultiplier(scaleMultiplier)
        val nextScale = scaleFor(next, bodyDp, resources.displayMetrics.density, nextMultiplier)
        val sizeChanged = nextScale != scale

        if (changedPack) {
            loading?.cancel(); loading = null; loadGeneration++
            animation = null; frames = null; frameAnimation = null; loadFailed = false
            failedAnimations.clear()
            overrideName = null; overrideUntil = 0L; overrideIsIdle = false
            introName = null; introUntil = 0L; idleNext = 0L
            pausedElapsed = 0L; clockPaused = true
        }
        if (moodChanged) {
            if (overrideIsIdle) { overrideName = null; overrideUntil = 0L; overrideIsIdle = false }
            introName = null; introUntil = 0L
        }
        pack = next
        mood = scene.mood
        count = scene.count
        if (sizeChanged || changedPack) {
            scale = nextScale
            requestLayout()
        }

        val now = SystemClock.uptimeMillis()
        if (waking) {
            overrideName = next.animation(PetMood.WAKING, 0)
            overrideUntil = now + next.wakeMs
            overrideIsIdle = false
        } else if ((moodChanged || changedPack) && !changedPack) {
            chooseBonusIntro(next, scene.mood, now)
        } else if (changedPack) {
            chooseBonusIntro(next, scene.mood, now)
        }

        val description = context.getString(if (onSingleTap != null) io.github.mangi.eta.R.string.pet_sprite_overlay_description
            else io.github.mangi.eta.R.string.pet_sprite_description, context.petPackName(next.id, next.name), context.petMoodLabel(scene.mood))
        if (contentDescription != description) contentDescription = description
        val selectionChanged = chooseAnimation()
        notifyTouchBoundsChanged()
        if (sizeChanged || changedPack || selectionChanged) invalidate()
    }

    fun react(reaction: String, held: Boolean = false) {
        val p = pack ?: return
        val name = p.reactions[reaction] ?: return
        overrideName = name
        overrideUntil = if (held) Long.MAX_VALUE else SystemClock.uptimeMillis() + p.animations.getValue(name).duration
        overrideIsIdle = false
        chooseAnimation(); invalidate()
    }

    private fun chooseBonusIntro(p: PetPack, nextMood: PetMood, now: Long) {
        val bonus = p.bonuses[nextMood.wire] ?: return
        if (Random.nextFloat() >= bonus.chance) return
        introName = bonus.animations.random()
        introUntil = now + (p.animations[introName]?.duration ?: 0L)
    }

    private fun chooseAnimation(): Boolean {
        val p = pack ?: return false
        val now = SystemClock.uptimeMillis()
        if (idleNext == 0L && mood == PetMood.IDLE) idleNext = now + nextIdleDelay(p)
        if (overrideName != null && overrideUntil <= now) {
            overrideName = null; overrideUntil = 0L; overrideIsIdle = false
        }
        if (introName != null && introUntil <= now) { introName = null; introUntil = 0L }

        val idleEntries = p.idleEntries.ifEmpty { p.idleAnimations.map { PetIdleAnimation(it.first, it.second) } }
        if (mood == PetMood.IDLE && overrideName == null && introName == null &&
            idleEntries.isNotEmpty() && now >= idleNext) {
            val entry = chooseWeighted(idleEntries)
            if (entry != null) {
                overrideName = entry.name
                overrideUntil = now + entry.durationMs
                overrideIsIdle = true
                idleNext = now + nextIdleDelay(p)
            }
        }

        val overrideAllowed = overrideName != null && now < overrideUntil &&
            if (overrideIsIdle) mood == PetMood.IDLE else mood.rank < PetMood.NOTIFICATION.rank
        val preferredName = when {
            overrideAllowed -> overrideName!!
            introName != null && now < introUntil -> introName!!
            else -> p.animation(mood, count)
        }
        val name = if (preferredName in failedAnimations) {
            (p.states[mood.wire].orEmpty() + p.states.getValue("idle") + p.animations.keys)
                .firstOrNull { it !in failedAnimations } ?: return false
        } else preferredName
        val next = p.animations[name] ?: return false
        if (animation === next) {
            if (frames == null && loading == null && !loadFailed && isAnimationVisible()) loadFrames(p, next)
            return false
        }

        animation = next
        loading?.cancel(); loading = null
        loadGeneration++
        frames = null; frameAnimation = null; loadFailed = false
        pausedElapsed = 0L; startedAt = now; clockPaused = true
        if (isAnimationVisible()) loadFrames(p, next)
        notifyTouchBoundsChanged()
        return true
    }

    private fun loadFrames(p: PetPack, a: PetAnimation) {
        val owner = scope ?: return
        val generation = ++loadGeneration
        loading = owner.launch {
            val decoded = try {
                PetFrameCache.load(p, a)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            if (pack !== p || animation !== a || generation != loadGeneration) return@launch
            loading = null
            if (decoded == null) {
                loadFailed = true
                failedAnimations += a.name
                animation = null
                frames = null; frameAnimation = null
                chooseAnimation()
                notifyTouchBoundsChanged()
                invalidate()
                return@launch
            }
            frames = decoded
            frameAnimation = a
            // Start at decode completion, not at the earlier asynchronous request time.
            chooseAnimation()
            if (animation === a && frameAnimation === a) {
                resumeAnimationClock()
                invalidate()
            }
        }
    }

    private fun chooseWeighted(entries: List<PetIdleAnimation>): PetIdleAnimation? {
        val total = entries.sumOf { it.weight }
        if (total <= 0) return null
        var ticket = Random.nextInt(total)
        entries.forEach { entry ->
            ticket -= entry.weight
            if (ticket < 0) return entry
        }
        return entries.lastOrNull()
    }

    private fun nextIdleDelay(p: PetPack): Long {
        val low = p.idleEveryMinMs.coerceAtLeast(1L)
        val high = p.idleEveryMaxMs.coerceAtLeast(low)
        val mean = p.idleEveryMeanMs.coerceIn(low, high)
        if (low == high || mean == low) return low
        if (mean == high) return high
        val range = (high - low).toDouble()
        val lowerProbability = (high - mean) / range
        return if (Random.nextDouble() < lowerProbability && mean > low) {
            Random.nextLong(low, mean + 1)
        } else if (mean < high) {
            Random.nextLong(mean, high + 1)
        } else low
    }

    private fun selectionDelay(now: Long): Long {
        val deadlines = listOfNotNull(
            overrideUntil.takeIf { overrideName != null && overrideUntil != Long.MAX_VALUE },
            introUntil.takeIf { introName != null },
            idleNext.takeIf { mood == PetMood.IDLE && idleNext > 0L &&
                overrideName == null && introName == null &&
                (pack?.idleEntries?.isNotEmpty() == true || pack?.idleAnimations?.isNotEmpty() == true) },
        )
        return deadlines.minOfOrNull { (it - now).coerceAtLeast(0L) } ?: Long.MAX_VALUE
    }

    private fun isAnimationVisible(): Boolean = isAttachedToWindow && isShown && windowVisibility == VISIBLE

    private fun resumeAnimationClock() {
        if (clockPaused && frames != null && frameAnimation === animation && isAnimationVisible()) {
            startedAt = SystemClock.uptimeMillis() - pausedElapsed
            clockPaused = false
        }
    }

    private fun pauseAnimationClock() {
        if (!clockPaused) {
            pausedElapsed = (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L)
            clockPaused = true
        }
        removeCallbacks(clock)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        animation = null; frames = null; frameAnimation = null; loading = null
        loadFailed = false; loadGeneration++
        pausedElapsed = 0L; clockPaused = true
        chooseAnimation(); resumeAnimationClock(); invalidate()
    }

    override fun onDetachedFromWindow() {
        cancelPendingGestures()
        cancelledTouchStream = true
        if (dragging) onDrag(0f, 0f, true, downRawX, downRawY)
        dragging = false; wheel = false
        pauseAnimationClock()
        scope?.cancel(); scope = null
        loading = null; loadGeneration++
        animation = null; frames = null; frameAnimation = null
        super.onDetachedFromWindow()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) {
            chooseAnimation(); resumeAnimationClock(); invalidate()
        } else pauseAnimationClock()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE && isAnimationVisible()) {
            chooseAnimation(); resumeAnimationClock(); invalidate()
        } else if (!isAnimationVisible()) pauseAnimationClock()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val p = pack
        setMeasuredDimension(
            resolveSize(scaledDimension(p?.width ?: 52, scale), widthMeasureSpec),
            resolveSize(scaledDimension(p?.height ?: 52, scale), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        removeCallbacks(clock)
        if (!isAnimationVisible()) { pauseAnimationClock(); return }
        resumeAnimationClock()
        val a = frameAnimation ?: return
        val list = frames ?: return
        val elapsed = if (clockPaused) pausedElapsed else (SystemClock.uptimeMillis() - startedAt).coerceAtLeast(0L)
        val (index, frameDelay) = a.frameAt(elapsed)
        val bitmap = list.getOrNull(index.coerceIn(list.indices)) ?: return
        val p = pack ?: return
        paint.isFilterBitmap = !p.pixelArt
        val box = a.box
        destination.set(box.x * scale.toFloat(), box.y * scale.toFloat(),
            (box.x + box.w) * scale.toFloat(), (box.y + box.h) * scale.toFloat())
        canvas.drawBitmap(bitmap, null, destination, paint)

        val nextSelection = selectionDelay(SystemClock.uptimeMillis())
        val delay = minOf(frameDelay, nextSelection)
        if (delay != Long.MAX_VALUE && isShown && windowVisibility == VISIBLE) {
            postDelayed(clock, delay.coerceAtLeast(10L))
        }
    }

    /** View-local physical pixels, shared by ACTION_DOWN and WindowManager's input region. */
    fun touchBounds(): Rect {
        val currentPack = pack ?: return Rect()
        val box = currentPack.hitBox(animation?.name, mood)
        val result = Rect(floor(box.x * scale).toInt(), floor(box.y * scale).toInt(),
            ceil((box.x + box.w) * scale).toInt(), ceil((box.y + box.h) * scale).toInt())
        if (!result.intersect(0, 0, width, height)) result.setEmpty()
        return result
    }

    private fun notifyTouchBoundsChanged() {
        if (onTouchBoundsChanged == null) return
        val next = touchBounds()
        if (lastTouchBounds != next) { lastTouchBounds.set(next); onTouchBoundsChanged?.invoke() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        notifyTouchBoundsChanged()
    }

    private fun cancelPendingGestures() {
        pendingSingleTap = false
        val cancel = MotionEvent.obtain(SystemClock.uptimeMillis(), SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try { gestures.onTouchEvent(cancel) } finally { cancel.recycle() }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            val hit = touchBounds()
            if (hit.isEmpty || event.x < hit.left || event.x >= hit.right ||
                event.y < hit.top || event.y >= hit.bottom) return false
            dragging = false; wheel = false
            cancelledTouchStream = false; pendingSingleTap = true
            downRawX = event.rawX; downRawY = event.rawY
            dragRawX = downRawX; dragRawY = downRawY
            parent?.requestDisallowInterceptTouchEvent(true)
            gestures.onTouchEvent(event)
        }
        if (action != MotionEvent.ACTION_DOWN && !cancelledTouchStream &&
            action != MotionEvent.ACTION_POINTER_DOWN && action != MotionEvent.ACTION_CANCEL) {
            gestures.onTouchEvent(event)
        }
        val cancelled = action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN
        if (cancelled) {
            if (!cancelledTouchStream) cancelPendingGestures()
            cancelledTouchStream = true
        }
        if (wheel) {
            // Force the existing wheel callback to dismiss without ever selecting on cancellation.
            if (cancelled) onWheel(-100_000f, -100_000f, true)
            else onWheel(event.rawX, event.rawY, event.actionMasked == MotionEvent.ACTION_UP)
        }
        if (event.actionMasked == MotionEvent.ACTION_UP || cancelled) {
            if (dragging) {
                dragRawX = event.rawX; dragRawY = event.rawY
                // The legacy callback has no cancel bit; use the down point so cancel cannot hit the trash target.
                onDrag(0f, 0f, true, if (cancelled) downRawX else event.rawX,
                    if (cancelled) downRawY else event.rawY)
                overrideUntil = 0L; PetRuntime.touch(); chooseAnimation(); invalidate()
            }
            if (cancelled) pendingSingleTap = false
            dragging = false; wheel = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onSingleTap?.invoke()
        return true
    }

    companion object {
        private const val MAX_VIEW_SIDE_PX = 2048
        private const val MIN_SCALE_MULTIPLIER = 0.5f
        private const val MAX_SCALE_MULTIPLIER = 2f

        fun safeScaleMultiplier(value: Float): Float =
            if (value.isFinite()) value.coerceIn(MIN_SCALE_MULTIPLIER, MAX_SCALE_MULTIPLIER) else 1f

        /** Shared sizing for WindowManager.LayoutParams; pairs with bind(..., scaleMultiplier). */
        fun canvasSize(pack: PetPack, bodyDp: Float, density: Float, scaleMultiplier: Float = 1f): Pair<Int, Int> {
            val unit = scaleFor(pack, bodyDp, density, scaleMultiplier)
            return scaledDimension(pack.width, unit) to scaledDimension(pack.height, unit)
        }

        /** Anchor coordinates in the same physical-pixel space as [canvasSize]. */
        fun anchorPositionPx(pack: PetPack, bodyDp: Float, density: Float, scaleMultiplier: Float = 1f): Pair<Float, Float> {
            val unit = scaleFor(pack, bodyDp, density, scaleMultiplier)
            return pack.anchor.x * unit to pack.anchor.baseline * unit
        }

        private fun scaledDimension(units: Int, unitScale: Float): Int =
            max(1, floor(units * unitScale + 0.5f).toInt())

        private fun scaleFor(pack: PetPack, bodyDp: Float, density: Float, scaleMultiplier: Float): Float {
            val safeBodyDp = if (bodyDp.isFinite()) bodyDp.coerceIn(1f, 512f) else 30f
            val safeDensity = if (density.isFinite()) density.coerceIn(0.5f, 8f) else 1f
            val base = max(1, floor(safeBodyDp * safeDensity / pack.body.h).toInt())
            val maximum = max(1f, MAX_VIEW_SIDE_PX / max(pack.width, pack.height).toFloat())
            return (base * safeScaleMultiplier(scaleMultiplier)).coerceIn(0.5f, maximum)
        }
    }
}
