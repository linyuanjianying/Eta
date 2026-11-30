package io.github.mangi.eta.pet

import android.app.KeyguardManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import io.github.mangi.eta.R
import io.github.mangi.eta.agent.accessibility.AgentAccessibilityService
import io.github.mangi.eta.agent.voice.EtaAssistantOverlayService
import io.github.mangi.eta.ui.MainActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

/** Opt-in foreground service. Windows cover only the pet, its bubble and a user-opened menu. */
internal class PetOverlayService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val handler = Handler(Looper.getMainLooper())
    private var renderPending = false
    private val renderTask = Runnable { renderPending = false; renderNow() }
    private lateinit var wm: WindowManager
    private lateinit var accessibility: AccessibilityManager
    private var sprite: PetSpriteView? = null
    private var spriteHost: SpriteTouchHost? = null
    private var spriteParams: WindowManager.LayoutParams? = null
    private var boundPack: PetPack? = null
    private var boundScene: PetScene? = null
    private var boundBodyDp = Float.NaN
    private var layoutBounds: Rect? = null
    private var bubble: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var menu: View? = null
    private var wheel: PetWheelView? = null
    private var menuParams: WindowManager.LayoutParams? = null
    private var trash: TextView? = null
    private var trashHovered = false
    private var dragging = false
    private var spriteTouchActive = false
    private var gestureCancelled = true
    private var gestureBounds: Rect? = null
    private var touchX = 0f
    private var touchY = 0f
    private var touchStartX = 0
    private var touchStartY = 0
    private var capturing = false
    private var suppressUntil = 0L
    private var longX = 0f
    private var longY = 0f
    private var longMoved = false
    private var alive = true
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!unlocked()) removeAll()
            render()
        }
    }
    private val explorationListener = AccessibilityManager.TouchExplorationStateChangeListener {
        dismissMenu(); render()
    }
    private val labels: List<String> get() = listOf(
        R.string.pet_open_chat, R.string.pet_ask_voice, R.string.pet_capture_ask, R.string.pet_switch,
        R.string.pet_hide_hour, R.string.pet_hide_today, R.string.pet_settings,
    ).map { getString(it) }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        accessibility = getSystemService(AccessibilityManager::class.java)
        accessibility.addTouchExplorationStateChangeListener(explorationListener)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.pet_notification_channel), NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 800, Intent(this, MainActivity::class.java).setAction(PetActions.OPEN_SETTINGS), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 801, Intent(this, PetOverlayService::class.java).setAction(STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        startForeground(NOTIFICATION, NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle(getString(R.string.pet_notification_started))
            .setContentText(getString(R.string.pet_notification_summary))
            .setContentIntent(open).setOngoing(true).setSilent(true)
            .addAction(0, getString(R.string.pet_notification_stop), stop).build())
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF); addAction(Intent.ACTION_SCREEN_ON); addAction(Intent.ACTION_USER_PRESENT)
        }, RECEIVER_NOT_EXPORTED)
        scope.launch { PetStore.refresh(); render() }
        scope.launch { PetStore.settings.collect { render() } }
        scope.launch { PetStore.library.collect { render() } }
        scope.launch { PetStore.foreground.collect { if (it) removeAll(); render() } }
        scope.launch { PetRuntime.scene.collect { if (it.guiBusy) removeAll(); render() } }
        // No wakelock. Coalesce state emissions and the time-based visibility check into one pass.
        scope.launch {
            while (alive) {
                if (unlocked()) PetRuntime.tick()
                render()
                delay(1000)
            }
        }
    }
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) PetStore.update { it.copy(overlay = false) }
        if (!PetStore.settings.value.overlay || !PetStore.settings.value.enabled) stopSelf()
        else render()
        return START_NOT_STICKY
    }
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        alive = false; handler.removeCallbacks(renderTask); renderPending = false
        removeAll(); scope.cancel()
        accessibility.removeTouchExplorationStateChangeListener(explorationListener)
        runCatching { unregisterReceiver(screenReceiver) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        removeAll(); render()
    }
    private fun unlocked(): Boolean = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked
    private fun dp(n: Int): Int = (n * resources.displayMetrics.density).roundToInt()
    private fun bounds(): Rect {
        val metrics = wm.currentWindowMetrics
        val stable = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.mandatorySystemGestures(),
        )
        val ime = metrics.windowInsets.getInsets(WindowInsets.Type.ime())
        val w = metrics.bounds.width(); val h = metrics.bounds.height()
        val left = max(stable.left, ime.left).coerceIn(0, w)
        val top = max(stable.top, ime.top).coerceIn(0, h)
        return Rect(left, top, (w - max(stable.right, ime.right)).coerceIn(left, w),
            (h - max(stable.bottom, ime.bottom)).coerceIn(top, h))
    }
    private fun params(w: Int, h: Int, x: Int, y: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT; this.x = x; this.y = y
        // One coordinate space for layout and raw touch. Insets are applied manually above.
        setFitInsetsTypes(0)
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }
    private fun add(view: View, p: WindowManager.LayoutParams): Boolean = runCatching { wm.addView(view, p); true }.getOrElse {
        remove(view) // addView can fail after allocating a root; do not leave an unowned window.
        toast(R.string.pet_overlay_unavailable)
        PetStore.update { s -> s.copy(overlay = false) }; removeAll(); stopSelf(); false
    }
    private fun update(view: View, p: WindowManager.LayoutParams): Boolean = runCatching { wm.updateViewLayout(view, p); true }.getOrElse {
        removeAll(); stopSelf(); false
    }
    private fun remove(view: View?) { if (view != null) runCatching { wm.removeViewImmediate(view) } }
    private fun canInteract(): Boolean {
        val now = System.currentTimeMillis()
        return alive && !capturing && SystemClock.uptimeMillis() >= suppressUntil && !EtaAssistantOverlayService.hasPetBlockingWindow() &&
            Settings.canDrawOverlays(this) &&
            PetVisibility.overlay(PetStore.settings.value, PetRuntime.scene.value, PetStore.foreground.value, unlocked(), now)
    }
    private fun render() {
        if (alive && !renderPending) { renderPending = true; handler.post(renderTask) }
    }
    private fun renderNow() {
        if (!alive) return
        val s = PetStore.settings.value
        val scene = PetRuntime.scene.value
        val now = System.currentTimeMillis()
        if (!s.overlay || !s.enabled) { removeAll(); stopSelf(); return }
        if (!Settings.canDrawOverlays(this)) {
            PetStore.update { it.copy(overlay = false) }; removeAll(); stopSelf(); return
        }
        if (!canInteract()) { removeAll(); return }
        val nextPack = PetStore.library.value[s.packId] ?: run { removeAll(); return }
        val screen = bounds()
        if (screen.isEmpty) { removeAll(); return }
        // Insets/rotation invalidate the gesture, never reinterpret its old raw coordinates.
        if (layoutBounds != null && layoutBounds != screen) removeAll()
        val frozen = spriteTouchActive || dragging || menu != null
        val pack = if (frozen) boundPack ?: nextPack else nextPack
        val requestedBodyDp = if (frozen) boundBodyDp.takeIf { it.isFinite() } ?: s.bodyDp else s.bodyDp
        val density = resources.displayMetrics.density
        val desiredScale = max(1, floor(requestedBodyDp * density / pack.body.h).toInt())
        val fittingScale = minOf(screen.width() / pack.width, screen.height() / pack.height)
        if (fittingScale < 1) { removeAll(); return }
        val scale = minOf(desiredScale, fittingScale)
        // Keep the renderer's integer-pixel contract if the usable area cannot fit the chosen size.
        val bodyDp = if (scale == desiredScale) requestedBodyDp else (scale + .5f) * pack.body.h / density
        val w = pack.width * scale; val h = pack.height * scale
        val x = if (s.rightEdge) screen.right - w else screen.left
        val y = screen.top + (s.vertical * (screen.height() - h)).roundToInt()
        val view = sprite ?: PetSpriteView(this).also { v ->
            val host = SpriteTouchHost(this).apply {
                addView(v, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                setOnApplyWindowInsetsListener { _, insets -> render(); insets }
            }
            val p = params(w, h, x, y)
            if (!add(host, p)) return
            sprite = v; spriteHost = host; spriteParams = p
            v.onOpen = { if (sprite === v && canInteract()) safeAction { PetActions.open(this, PetRuntime.scene.value.target) } }
            v.onMenu = { rx, ry -> if (sprite === v) showMenu(rx, ry) }
            v.onWheel = { rx, ry, up -> if (sprite === v) wheelMove(rx, ry, up) }
            v.onDrag = { dx, dy, end, rx, ry -> if (sprite === v) drag(dx, dy, end, rx, ry) }
            // TalkBack invokes the native long-click action, not GestureDetector's timer.
            v.setOnLongClickListener {
                val location = IntArray(2); v.getLocationOnScreen(location)
                if (sprite === v) showMenu(location[0] + v.width / 2f, location[1] + v.height / 2f)
                true
            }
        }
        if (!frozen) {
            if (boundPack !== pack || boundBodyDp != bodyDp || boundScene?.mood != scene.mood || boundScene?.count != scene.count) {
                view.bind(pack, scene, bodyDp); boundPack = pack; boundScene = scene; boundBodyDp = bodyDp
            }
            spriteParams?.let { p ->
                if (p.x != x || p.y != y || p.width != w || p.height != h) {
                    p.x = x; p.y = y; p.width = w; p.height = h
                    if (!update(spriteHost ?: return, p)) return
                }
            }
        }
        layoutBounds = Rect(screen)
        val alpha = if (!frozen && scene.count == 0 && scene.notice == null && now - scene.lastActivity > 10_000) .55f else 1f
        if (view.alpha != alpha) view.alpha = alpha
        if (!s.quiet && scene.notice != null && !frozen) showBubble(scene.notice, screen)
        else dismissBubble()
    }
    private fun showBubble(notice: PetNotice, screen: Rect) {
        val pet = spriteParams ?: return
        val b = bubble ?: TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 13f; maxLines = 3
            setPadding(dp(12), dp(8), dp(12), dp(8)); background = rounded(Color.rgb(40, 46, 66))
            setOnClickListener {
                if (canInteract()) safeAction { PetActions.open(this@PetOverlayService, PetRuntime.scene.value.notice?.target) }
            }
            var downX = 0f; var downY = 0f
            setOnTouchListener { v, e ->
                if (e.actionMasked == MotionEvent.ACTION_DOWN) { downX = e.rawX; downY = e.rawY }
                if (e.actionMasked == MotionEvent.ACTION_UP && downY - e.rawY > dp(24) && abs(e.rawX - downX) < downY - e.rawY) {
                    v.isPressed = false; PetRuntime.dismissNotice(); dismissBubble(); true
                } else false
            }
        }
        val text = getString(R.string.pet_bubble_open, petMoodLabel(notice.mood))
        if (b.text.toString() != text) b.text = text
        val w = dp(172).coerceAtMost(screen.width())
        b.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(screen.height(), View.MeasureSpec.AT_MOST))
        val h = b.measuredHeight
        val y = when {
            pet.y - dp(8) - h >= screen.top -> pet.y - dp(8) - h
            pet.y + pet.height + dp(8) + h <= screen.bottom -> pet.y + pet.height + dp(8)
            else -> { dismissBubble(); return }
        }
        val x = (pet.x + pet.width / 2 - w / 2).coerceIn(screen.left, screen.right - w)
        val p = bubbleParams
        if (p == null) {
            val next = params(w, h, x, y)
            if (add(b, next)) { bubble = b; bubbleParams = next }
        } else if (p.x != x || p.y != y || p.width != w || p.height != h) {
            p.x = x; p.y = y; p.width = w; p.height = h; update(b, p)
        }
    }
    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(18).toFloat() }
    private fun dismissBubble() { val old = bubble; bubble = null; bubbleParams = null; remove(old) }
    private fun dismissMenu() {
        val old = menu; menu = null; wheel = null; menuParams = null; longMoved = false
        remove(old)
    }
    private fun removeTrash() { val old = trash; trash = null; trashHovered = false; remove(old) }
    private fun cancelInteraction() {
        gestureCancelled = true; spriteTouchActive = false; gestureBounds = null; dragging = false
        dismissMenu(); removeTrash()
    }
    private fun removeAll() {
        cancelInteraction(); dismissBubble()
        val old = spriteHost; sprite = null; spriteHost = null; spriteParams = null
        boundPack = null; boundScene = null; boundBodyDp = Float.NaN; layoutBounds = null
        remove(old)
    }
    /** Observe the actual child dispatch without changing PetSpriteView's callback interface. */
    private inner class SpriteTouchHost(context: Context) : FrameLayout(context) {
        private var cancelledStream = false
        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            if (spriteHost !== this) return false
            val action = event.actionMasked
            if (action == MotionEvent.ACTION_DOWN) {
                if (!canInteract()) { render(); return false }
                cancelledStream = false; gestureCancelled = false; spriteTouchActive = true
                touchX = event.rawX; touchY = event.rawY
                touchStartX = spriteParams?.x ?: 0; touchStartY = spriteParams?.y ?: 0
                gestureBounds = bounds(); dismissMenu(); dismissBubble()
            }
            if (cancelledStream) return true
            if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_POINTER_DOWN || !canInteract()) {
                gestureCancelled = true
                val cancel = MotionEvent.obtain(event).apply { this.action = MotionEvent.ACTION_CANCEL }
                try { super.dispatchTouchEvent(cancel) } finally { cancel.recycle() }
                cancelledStream = true; cancelInteraction(); render(); return true
            }
            val handled = super.dispatchTouchEvent(event)
            if (action == MotionEvent.ACTION_DOWN && handled) PetRuntime.touch()
            if ((action == MotionEvent.ACTION_DOWN && !handled) || action == MotionEvent.ACTION_UP) {
                spriteTouchActive = false; gestureBounds = null; render()
            }
            return handled
        }
    }
    @Suppress("UNUSED_PARAMETER") // raw coordinates remain stable while the overlay itself moves; local deltas do not.
    private fun drag(dx: Float, dy: Float, end: Boolean, rx: Float, ry: Float) {
        val host = spriteHost ?: return
        val p = spriteParams ?: return
        val screen = gestureBounds
        if (gestureCancelled || !canInteract() || screen == null || screen != bounds()) {
            cancelInteraction(); render(); return
        }
        if (!dragging && end) return
        if (!dragging) { dragging = true; dismissMenu(); dismissBubble() }
        val x = (touchStartX + rx - touchX).roundToInt().coerceIn(screen.left, screen.right - p.width)
        val y = (touchStartY + ry - touchY).roundToInt().coerceIn(screen.top, screen.bottom - p.height)
        if (p.x != x || p.y != y) { p.x = x; p.y = y; if (!update(host, p)) return }
        if (!end) {
            if (trash == null) {
                val size = dp(64).coerceAtMost(minOf(screen.width(), screen.height()))
                val t = TextView(this).apply {
                    text = "×"; textSize = 32f; gravity = Gravity.CENTER; setTextColor(Color.WHITE)
                    contentDescription = getString(R.string.pet_trash_target)
                    background = rounded(Color.rgb(120, 50, 64)).apply { cornerRadius = size / 2f }
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val pTrash = params(size, size, screen.centerX() - size / 2, screen.bottom - size - dp(16).coerceAtMost(screen.height() - size)).apply {
                    flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    alpha = .75f // Passive decoration must not become an untrusted touch blocker.
                }
                if (!add(t, pTrash)) return
                trash = t
            }
            val hovered = hitTrash(rx, ry)
            if (hovered != trashHovered) {
                trashHovered = hovered
                (trash?.background as? GradientDrawable)?.setColor(if (hovered) Color.rgb(210, 65, 80) else Color.rgb(120, 50, 64))
            }
        } else {
            val dropped = hitTrash(rx, ry)
            dragging = false; removeTrash()
            if (dropped) PetStore.dismissToday()
            else PetStore.update { it.copy(
                rightEdge = p.x + p.width / 2 > screen.centerX(),
                vertical = ((p.y - screen.top).toFloat() / (screen.height() - p.height).coerceAtLeast(1)).coerceIn(0f, 1f),
            ) }
            render()
        }
    }
    private fun hitTrash(rx: Float, ry: Float): Boolean {
        val target = trash ?: return false
        if (target.width <= 0 || target.height <= 0) return false
        val location = IntArray(2); target.getLocationOnScreen(location)
        return hypot(rx - (location[0] + target.width / 2f), ry - (location[1] + target.height / 2f)) <= minOf(target.width, target.height) / 2f
    }
    private fun showMenu(rx: Float, ry: Float) {
        if (!canInteract() || dragging) return
        dismissMenu(); dismissBubble()
        longX = rx; longY = ry; longMoved = false
        val b = bounds()
        if (b.isEmpty) return
        val right = PetStore.settings.value.rightEdge
        val required = PetWheelView.requiredSize(this, labels)
        val listMode = accessibility.isTouchExplorationEnabled || resources.configuration.fontScale > 1.3f ||
            b.width() < required.first || b.height() < required.second
        val w = if (listMode) dp(248).coerceAtMost(b.width()) else required.first
        val h = if (listMode) dp(350).coerceAtMost(b.height()) else required.second
        val x = if (right) b.right - w else b.left
        val y = (ry.roundToInt() - h / 2).coerceIn(b.top, b.bottom - h)
        val p = params(w, h, x, y).apply { flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH }
        val v = if (listMode) {
            ScrollView(this).apply {
                background = rounded(Color.rgb(30, 34, 48))
                addView(LinearLayout(this@PetOverlayService).apply {
                    orientation = LinearLayout.VERTICAL
                    (labels + getString(R.string.pet_menu_close)).forEachIndexed { i, label ->
                        addView(Button(this@PetOverlayService).apply {
                            text = label; isAllCaps = false; minHeight = dp(48)
                            setOnClickListener { if (i == labels.size) { dismissMenu(); render() } else execute(i) }
                        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
                    }
                })
            }
        } else PetWheelView(this, right, labels, ::execute).also { it.onDismiss = { dismissMenu(); render() }; wheel = it }
        v.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { dismissMenu(); render(); true } else false
        }
        if (add(v, p)) { menu = v; menuParams = p }
    }
    private fun overPet(rx: Float, ry: Float): Boolean {
        val view = sprite ?: return false
        val pack = boundPack ?: return false
        val location = IntArray(2); view.getLocationOnScreen(location)
        val scale = view.width.toFloat() / pack.width
        val body = pack.body
        return rx >= location[0] + body.x * scale - dp(8) && rx <= location[0] + (body.x + body.w) * scale + dp(8) &&
            ry >= location[1] + body.y * scale - dp(8) && ry <= location[1] + (body.y + body.h) * scale + dp(8)
    }
    private fun wheelMove(rx: Float, ry: Float, up: Boolean) {
        if (gestureCancelled || !canInteract()) { dismissMenu(); render(); return }
        val v = wheel ?: return // A list is operated only after releasing the original long press.
        if (menuParams == null) return
        if (hypot(rx - longX, ry - longY) > dp(16)) longMoved = true
        val location = IntArray(2); v.getLocationOnScreen(location)
        val selected = if (overPet(rx, ry) || hypot(rx - longX, ry - longY) < dp(24)) {
            v.clearSelection(); null
        } else v.point(rx - location[0], ry - location[1])
        if (up) {
            if (longMoved) { if (selected != null) execute(selected) else { dismissMenu(); render() } }
            else v.clearSelection()
        }
    }
    private fun execute(index: Int) {
        if (index !in labels.indices) return
        if (!canInteract()) { dismissMenu(); render(); return }
        dismissMenu()
        safeAction {
            when (index) {
                0 -> PetActions.open(this, PetRuntime.scene.value.target)
                1 -> {
                    suppressUntil = SystemClock.uptimeMillis() + 1000
                    removeAll()
                    EtaAssistantOverlayService.show(this, null)
                }
                2 -> screenshot()
                3 -> {
                    val ids = PetStore.library.value.keys.toList()
                    if (ids.isNotEmpty()) PetStore.select(ids[(ids.indexOf(PetStore.settings.value.packId) + 1) % ids.size])
                }
                4 -> PetStore.hideHour()
                5 -> PetStore.dismissToday()
                6 -> PetActions.settings(this)
            }
        }
        render()
    }
    private fun safeAction(action: () -> Unit) {
        runCatching(action).onFailure { toast(R.string.pet_open_failed) }
    }

    private fun screenshot() {
        val service = AgentAccessibilityService.current() ?: run {
            toast(R.string.pet_capture_permission)
            return
        }
        capturing = true
        removeAll()
        scope.launch {
            var capture: File? = null
            try {
                delay(180) // Wait for WindowManager to unregister the pet before the system snapshot.
                if (!canCapture()) return@launch
                val file = withContext(Dispatchers.IO) {
                    val result = service.captureScreenshotExcludingOverlays()
                    val bitmap = result.bitmap ?: return@withContext null
                    try {
                        if (!result.complete || !unlocked()) return@withContext null
                        PetCaptureFiles.next(this@PetOverlayService).also { temporary ->
                            capture = temporary
                            temporary.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
                if (file == null) { toast(R.string.pet_capture_unavailable); return@launch }
                if (!canCapture()) return@launch
                val uri = FileProvider.getUriForFile(this@PetOverlayService, "$packageName.fileprovider", file)
                val intent = Intent(this@PetOverlayService, MainActivity::class.java)
                    .setAction(Intent.ACTION_SEND).setDataAndType(uri, "image/png")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                // The existing ACTION_SEND pipeline stages the image, never submits a prompt.
                capture = null
                val started = runCatching { PetActions.launch(this@PetOverlayService, intent) }.isSuccess
                if (started) delay(1200)
                if (file.isFile && !PetStore.foreground.value && unlocked()) showCaptureLink(intent)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                toast(R.string.pet_capture_failed)
            } finally {
                capture?.delete()
                capturing = false
                render()
            }
        }
    }

    private fun canCapture(): Boolean = unlocked() && !PetStore.foreground.value &&
        !PetRuntime.scene.value.guiBusy && PetStore.settings.value.overlay && Settings.canDrawOverlays(this)

    @android.annotation.SuppressLint("MissingPermission")
    private fun showCaptureLink(intent: Intent) {
        val manager = getSystemService(NotificationManager::class.java)
        if (!manager.areNotificationsEnabled()) { toast(R.string.pet_open_failed); return }
        val pending = PendingIntent.getActivity(this, CAPTURE_NOTIFICATION, intent,
            PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(CAPTURE_NOTIFICATION, NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.pet_capture_notification))
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .setContentIntent(pending).setAutoCancel(true).setSilent(true)
            .setTimeoutAfter(PetCaptureFiles.HANDOFF_EXPIRY_MS).build())
    }

    private fun toast(message: Int) { Toast.makeText(this, message, Toast.LENGTH_LONG).show() }
    companion object {
        private const val CHANNEL = "eta_native_pet"
        private const val NOTIFICATION = 817
        private const val CAPTURE_NOTIFICATION = 818
        private const val STOP = "io.github.mangi.eta.pet.STOP"
        fun start(context: Context) {
            if (!PetStore.settings.value.overlay || !Settings.canDrawOverlays(context)) return
            runCatching { context.startForegroundService(Intent(context, PetOverlayService::class.java)) }
        }
        fun stop(context: Context) { context.stopService(Intent(context, PetOverlayService::class.java)) }
    }
}
