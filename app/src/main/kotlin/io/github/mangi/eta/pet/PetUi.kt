package io.github.mangi.eta.pet

import android.app.AlertDialog
import android.content.Context
import android.content.res.Resources
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.KeyEvent
import android.widget.PopupMenu
import android.widget.SeekBar
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import io.github.mangi.eta.R
import io.github.mangi.eta.ui.components.FooterHint
import io.github.mangi.eta.ui.components.ScaffoldPage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import kotlin.math.floor
import kotlin.math.roundToInt

internal val LocalPetConversation = staticCompositionLocalOf<String?> { null }

private fun petMoodLabelRes(mood: PetMood): Int = when (mood) {
    PetMood.SLEEPING -> R.string.pet_mood_sleeping
    PetMood.IDLE -> R.string.pet_mood_idle
    PetMood.WAKING -> R.string.pet_mood_waking
    PetMood.THINKING -> R.string.pet_mood_thinking
    PetMood.WORKING -> R.string.pet_mood_working
    PetMood.JUGGLING -> R.string.pet_mood_juggling
    PetMood.CARRYING -> R.string.pet_mood_carrying
    PetMood.ATTENTION -> R.string.pet_mood_attention
    PetMood.SWEEPING -> R.string.pet_mood_sweeping
    PetMood.NOTIFICATION -> R.string.pet_mood_notification
    PetMood.ERROR -> R.string.pet_mood_error
}

internal fun Resources.petMoodLabel(mood: PetMood): String = getString(petMoodLabelRes(mood))
internal fun Context.petMoodLabel(mood: PetMood): String = resources.petMoodLabel(mood)

@Composable
internal fun petMoodLabel(mood: PetMood): String = stringResource(petMoodLabelRes(mood))

internal fun Resources.petPackName(id: String, fallback: String): String = when (id) {
    "deepy-whale" -> getString(R.string.pet_pack_deepy)
    "whale-girl" -> getString(R.string.pet_pack_whale_girl)
    "pink-fish" -> getString(R.string.pet_pack_pink_fish)
    else -> fallback
}

internal fun Context.petPackName(id: String, fallback: String): String = resources.petPackName(id, fallback)

private data class PetUiSize(val bodyDp: Float, val multiplier: Float, val width: Int, val height: Int)

/** Keep the native canvas and its hit targets together; never just clip an oversized sprite. */
private fun fittedPetSize(pack: PetPack, bodyDp: Float, density: Float, width: Int, height: Int): PetUiSize? {
    if (width <= 0 || height <= 0) return null
    var fittedBodyDp = bodyDp
    var canvas = PetSpriteView.canvasSize(pack, fittedBodyDp, density)
    if (canvas.first > width || canvas.second > height) {
        val units = floor(minOf(width.toFloat() / pack.width, height.toFloat() / pack.height))
        fittedBodyDp = minOf(bodyDp, (units + .25f) * pack.body.h / density).coerceAtLeast(1f)
        canvas = PetSpriteView.canvasSize(pack, fittedBodyDp, density)
    }
    val multiplier = minOf(1f, width.toFloat() / canvas.first, height.toFloat() / canvas.second)
    if (multiplier < .5f) return null
    canvas = PetSpriteView.canvasSize(pack, fittedBodyDp, density, multiplier)
    if (canvas.first > width || canvas.second > height) return null
    return PetUiSize(fittedBodyDp, multiplier, canvas.first, canvas.second)
}

@Composable
internal fun PetPerch() {
    val settings by PetStore.settings.collectAsStateWithLifecycle()
    val library by PetStore.library.collectAsStateWithLifecycle()
    val scene by PetRuntime.scene.collectAsStateWithLifecycle()
    val conversation = LocalPetConversation.current
    val context = LocalContext.current
    val resources by rememberUpdatedState(LocalResources.current)
    val lifecycle = LocalLifecycleOwner.current
    val pack = library[settings.packId]
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    var dragPerch by remember(pack?.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(settings.enabled) { if (settings.enabled) PetStore.refresh() }
    // Wake only for reducer deadlines; no package, disabled, stopped or sleeping means no polling.
    LaunchedEffect(settings.enabled, pack, settings.hiddenUntil, scene, lifecycle) {
        if (!settings.enabled || pack == null) return@LaunchedEffect
        lifecycle.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                now = System.currentTimeMillis()
                PetRuntime.tick()
                val current = PetRuntime.scene.value
                val next = listOfNotNull(
                    settings.hiddenUntil.takeIf { it > now },
                    current.nextUpdateAt?.takeIf { it > now },
                ).minOrNull() ?: break
                delay((next - System.currentTimeMillis()).coerceAtLeast(1L))
            }
        }
    }
    if (!settings.enabled || pack == null || now < settings.hiddenUntil) return
    val density = LocalDensity.current
    val note = scene.notice?.takeIf { it.target.conversationId != conversation && !settings.quiet }
    BoxWithConstraints(Modifier.fillMaxWidth().clipToBounds()) {
        val bubbleReserve = if (note != null) with(density) { 48.dp.roundToPx() } else 0
        val size = remember(pack, settings.bodyDp, density.density, constraints.maxWidth, constraints.maxHeight, bubbleReserve) {
            fittedPetSize(pack, settings.bodyDp, density.density, constraints.maxWidth,
                (constraints.maxHeight - bubbleReserve).coerceAtLeast(0))
        } ?: return@BoxWithConstraints
        val availablePx = (constraints.maxWidth - size.width).coerceAtLeast(0).toFloat()
        val latestAvailablePx by rememberUpdatedState(availablePx)
        val anchor = PetSpriteView.anchorPositionPx(pack, size.bodyDp, density.density, size.multiplier)
        val position = dragPerch ?: settings.perch
        Layout(
            modifier = Modifier.fillMaxWidth(),
            content = {
                if (note != null) Text(
                    text = stringResource(R.string.pet_bubble_open, petMoodLabel(note.mood)),
                    modifier = Modifier.clickable { PetActions.open(context, note.target) }
                        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                AndroidView(
                    modifier = Modifier.size((size.width / density.density).dp, (size.height / density.density).dp),
                    factory = { PetSpriteView(it).apply { isFocusable = true } },
                    update = { view ->
                        fun showMenu() {
                            PopupMenu(context, view).apply {
                                menu.add(resources.getString(R.string.pet_switch)).setOnMenuItemClickListener {
                                    val ids = PetStore.library.value.keys.toList()
                                    if (ids.isNotEmpty()) PetStore.select(ids[(ids.indexOf(PetStore.settings.value.packId) + 1) % ids.size])
                                    true
                                }
                                menu.add(resources.getString(R.string.pet_hide_hour)).setOnMenuItemClickListener { PetStore.hideHour(); true }
                                menu.add(resources.getString(R.string.pet_settings)).setOnMenuItemClickListener { PetActions.settings(context); true }
                            }.show()
                        }
                        view.onOpen = { PetActions.open(context, PetRuntime.scene.value.target) }
                        view.onMenu = { _, _ -> showMenu() }
                        view.setOnLongClickListener { showMenu(); true }
                        view.setOnKeyListener { _, code, event ->
                            when (code) {
                                KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_SPACE -> {
                                    if (event.action == KeyEvent.ACTION_UP) view.onOpen()
                                    true
                                }
                                KeyEvent.KEYCODE_MENU -> { if (event.action == KeyEvent.ACTION_UP) showMenu(); true }
                                else -> false
                            }
                        }
                        // AndroidView.update refreshes callbacks after layout/density changes, too.
                        view.onDrag = { dx, _, end, _, _ ->
                            if (end) {
                                dragPerch?.let { perch -> PetStore.update { it.copy(perch = perch) } }
                                dragPerch = null
                            } else if (latestAvailablePx > 0f) {
                                dragPerch = ((dragPerch ?: PetStore.settings.value.perch) + dx / latestAvailablePx).coerceIn(0f, 1f)
                            }
                        }
                        view.bind(pack, scene, size.bodyDp, size.multiplier)
                        view.contentDescription = resources.getString(R.string.pet_sprite_description,
                            resources.petPackName(pack.id, pack.name), resources.petMoodLabel(scene.mood))
                    },
                )
            },
        ) { measurables, bounds ->
            val pet = measurables.last().measure(Constraints.fixed(size.width, size.height))
            val bubble = if (note != null) measurables.first().measure(Constraints(
                maxWidth = minOf(bounds.maxWidth, 240.dp.roundToPx()),
                maxHeight = if (bounds.hasBoundedHeight) (bounds.maxHeight - pet.height).coerceAtLeast(0) else Constraints.Infinity,
            )) else null
            val height = bounds.constrainHeight(pet.height + (bubble?.height ?: 0))
            layout(bounds.maxWidth, height) {
                val x = (availablePx * position.coerceIn(0f, 1f)).roundToInt()
                pet.place(x, height - pet.height)
                bubble?.let { it.place((x + anchor.first - it.width / 2f).roundToInt()
                    .coerceIn(0, (bounds.maxWidth - it.width).coerceAtLeast(0)), 0) }
            }
        }
    }
}

@Composable
internal fun PetChatPerch() { PetPerch() }

@Composable
private fun PetPreview(pack: PetPack, mood: PetMood, size: Float, modifier: Modifier = Modifier) {
    val density = LocalDensity.current
    val context = LocalContext.current
    val resources by rememberUpdatedState(LocalResources.current)
    BoxWithConstraints(modifier.fillMaxWidth().heightIn(max = 200.dp), contentAlignment = Alignment.Center) {
        val fitted = remember(pack, size, density.density, constraints.maxWidth, constraints.maxHeight) {
            fittedPetSize(pack, size, density.density, constraints.maxWidth, constraints.maxHeight)
        } ?: return@BoxWithConstraints
        AndroidView(
            modifier = Modifier.size((fitted.width / density.density).dp, (fitted.height / density.density).dp),
            factory = { PetSpriteView(it) },
            update = {
                it.bind(pack, PetScene(mood = mood, count = 1), fitted.bodyDp, fitted.multiplier)
                it.contentDescription = resources.getString(R.string.pet_preview_description,
                    resources.petPackName(pack.id, pack.name), resources.petMoodLabel(mood))
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PetSettingsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val resources by rememberUpdatedState(LocalResources.current)
    val scope = rememberCoroutineScope()
    val settings by PetStore.settings.collectAsStateWithLifecycle()
    val library by PetStore.library.collectAsStateWithLifecycle()
    val catalog = remember { PetStore.catalog() }
    var busy by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var preview by rememberSaveable { mutableStateOf(PetMood.WORKING) }
    var sizeDraft by remember(settings.bodyDp) { mutableStateOf(settings.bodyDp.roundToInt().coerceIn(15, 90)) }
    var sizeDragging by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var permissionRequested by rememberSaveable { mutableStateOf(false) }
    val dialogs = remember { arrayOfNulls<AlertDialog>(1) }
    fun showDialog(builder: AlertDialog.Builder) { dialogs[0]?.dismiss(); dialogs[0] = builder.show() }
    fun saveSize(value: Int) {
        sizeDraft = value.coerceIn(15, 90)
        if (PetStore.settings.value.bodyDp != sizeDraft.toFloat()) PetStore.update { it.copy(bodyDp = sizeDraft.toFloat()) }
    }
    // Touch commits on release; keyboard/accessibility adjustments get a short debounce.
    LaunchedEffect(sizeDraft, sizeDragging) {
        if (!sizeDragging && sizeDraft.toFloat() != PetStore.settings.value.bodyDp) {
            delay(350)
            saveSize(sizeDraft)
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        granted = Settings.canDrawOverlays(context)
        if (permissionRequested) {
            PetStore.update { s -> s.copy(overlay = granted, enabled = if (granted) true else s.enabled) }
            if (granted) PetOverlayService.start(context) else message = resources.getString(R.string.pet_permission_denied)
            permissionRequested = false
        }
    }
    val lifecycle = LocalLifecycleOwner.current
    DisposableEffect(lifecycle, context) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) granted = Settings.canDrawOverlays(context) }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer); dialogs[0]?.dismiss() }
    }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true; message = resources.getString(R.string.pet_importing)
            try { val id = PetStore.importPack(uri); PetStore.select(id); message = resources.getString(R.string.pet_imported) }
            catch (e: Exception) { if (e is CancellationException) throw e; message = resources.getString(R.string.pet_import_failed) }
            finally { busy = false }
        }
    }
    LaunchedEffect(Unit) {
        try { PetStore.refresh() }
        catch (e: Exception) { if (e is CancellationException) throw e; message = resources.getString(R.string.pet_library_failed) }
        finally { loading = false }
    }
    val pack = library[settings.packId]
    ScaffoldPage(title = stringResource(R.string.pet_title), onBack = onBack) {
        item("pet-preview") {
            SmallTitle(stringResource(R.string.pet_preview_title))
            Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                if (pack != null) {
                    PetPreview(pack, preview, sizeDraft * 1.5f, Modifier.padding(16.dp))
                    FlowRow(Modifier.fillMaxWidth().selectableGroup().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(PetMood.WORKING, PetMood.ATTENTION, PetMood.NOTIFICATION, PetMood.SLEEPING).forEach { mood ->
                            Text(if (preview == mood) "● ${petMoodLabel(mood)}" else petMoodLabel(mood),
                                Modifier.selectable(selected = preview == mood, role = Role.RadioButton, onClick = { preview = mood })
                                    .heightIn(min = 48.dp).padding(12.dp))
                        }
                    }
                } else BasicComponent(title = stringResource(if (loading) R.string.pet_loading else R.string.pet_empty_title),
                    summary = stringResource(R.string.pet_empty_summary))
                SwitchPreference(title = stringResource(R.string.pet_show_in_chat), checked = settings.enabled, onCheckedChange = { enabled ->
                    PetStore.update { it.copy(enabled = enabled) }
                    if (!enabled) PetOverlayService.stop(context) else if (settings.overlay) PetOverlayService.start(context)
                })
            }
        }
        item("pet-packs") {
            SmallTitle(stringResource(R.string.pet_choose))
            Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                catalog.forEach { item ->
                    val installed = library[item.id]
                    val name = resources.petPackName(item.id, item.name)
                    ArrowPreference(
                        title = (if (settings.packId == item.id && installed != null && settings.enabled) "✓ " else "") + name,
                        summary = if (installed != null) stringResource(R.string.pet_installed) else stringResource(R.string.pet_download_summary, item.bytes / 1024),
                        enabled = !busy && !loading,
                        onClick = {
                            if (installed != null) PetStore.select(item.id) else showDialog(AlertDialog.Builder(context)
                                .setTitle(resources.getString(R.string.pet_install_title, name))
                                .setMessage(resources.getString(R.string.pet_original_assets_notice))
                                .setNegativeButton(R.string.action_cancel, null)
                                .setPositiveButton(R.string.pet_download_authorized) { _, _ -> if (!busy) scope.launch {
                                    busy = true; message = resources.getString(R.string.pet_downloading)
                                    try {
                                        PetStore.installOriginal(item.id) { i, n -> scope.launch { message = resources.getString(R.string.pet_download_progress, i, n) } }
                                        PetStore.select(item.id); message = resources.getString(R.string.pet_installed_verified, name)
                                    } catch (e: Exception) {
                                        if (e is CancellationException) throw e
                                        message = resources.getString(R.string.pet_install_failed)
                                    } finally { busy = false }
                                } })
                        },
                    )
                }
                library.values.filter { p -> catalog.none { it.id == p.id } }.forEach { custom ->
                    ArrowPreference(title = (if (settings.packId == custom.id) "✓ " else "") + resources.petPackName(custom.id, custom.name),
                        summary = "${custom.author} · ${custom.license}", enabled = !busy, onClick = { PetStore.select(custom.id) })
                }
                ArrowPreference(title = stringResource(R.string.pet_import), summary = stringResource(R.string.pet_import_summary), enabled = !busy && !loading,
                    onClick = {
                        showDialog(AlertDialog.Builder(context).setTitle(R.string.pet_import)
                            .setMessage(R.string.pet_import_assets_notice).setNegativeButton(R.string.action_cancel, null)
                            .setPositiveButton(R.string.pet_import_authorized) { _, _ ->
                                runCatching { importer.launch(arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream")) }
                                    .onFailure { message = resources.getString(R.string.pet_import_picker_failed) }
                            })
                    })
                if (pack != null) ArrowPreference(title = stringResource(R.string.pet_remove), summary = stringResource(R.string.pet_remove_summary), enabled = !busy, onClick = {
                    showDialog(AlertDialog.Builder(context).setMessage(resources.getString(R.string.pet_remove_confirm, resources.petPackName(pack.id, pack.name)))
                        .setNegativeButton(R.string.action_cancel, null).setPositiveButton(R.string.pet_uninstall) { _, _ -> if (!busy) scope.launch {
                            busy = true
                            try { PetStore.remove(pack.id); message = resources.getString(R.string.pet_removed) }
                            catch (e: Exception) { if (e is CancellationException) throw e; message = resources.getString(R.string.pet_remove_failed) }
                            finally { busy = false }
                        } })
                })
            }
            if (message.isNotBlank()) FooterHint(text = message)
        }
        item("pet-behavior") {
            SmallTitle(stringResource(R.string.pet_size_reminders))
            Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                BasicComponent(title = stringResource(R.string.pet_size_value, sizeDraft), summary = stringResource(R.string.pet_size_summary))
                Row(Modifier.fillMaxWidth().selectableGroup().padding(horizontal = 12.dp)) {
                    listOf(22 to R.string.pet_size_small, 30 to R.string.pet_size_standard, 40 to R.string.pet_size_large).forEach { (value, label) ->
                        Text(if (sizeDraft == value) "● ${stringResource(label)}" else stringResource(label), Modifier.weight(1f)
                            .selectable(selected = sizeDraft == value, role = Role.RadioButton, onClick = { saveSize(value) })
                            .heightIn(min = 48.dp).padding(8.dp), textAlign = TextAlign.Center)
                    }
                }
                AndroidView(modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 16.dp),
                    factory = { SeekBar(it).apply { max = 75 } }, update = { view ->
                        view.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                            override fun onProgressChanged(v: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) sizeDraft = p + 15 }
                            override fun onStartTrackingTouch(v: SeekBar?) { sizeDragging = true }
                            override fun onStopTrackingTouch(v: SeekBar?) { saveSize((v?.progress ?: (sizeDraft - 15)) + 15); sizeDragging = false }
                        })
                        view.progress = sizeDraft - 15
                        view.contentDescription = resources.getString(R.string.pet_size_custom, sizeDraft)
                    })
                SwitchPreference(title = stringResource(R.string.pet_quiet), summary = stringResource(R.string.pet_quiet_summary), checked = settings.quiet, onCheckedChange = { value -> PetStore.update { it.copy(quiet = value) } })
                ArrowPreference(title = stringResource(R.string.pet_hide_hour), onClick = { PetStore.hideHour() })
                if (settings.hiddenUntil > System.currentTimeMillis() || settings.dismissedUntil > System.currentTimeMillis()) {
                    ArrowPreference(title = stringResource(R.string.pet_restore), onClick = { PetStore.restore(); if (settings.overlay) PetOverlayService.start(context) })
                }
            }
        }
        item("pet-overlay") {
            SmallTitle(stringResource(R.string.pet_overlay_title))
            Card(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                SwitchPreference(title = stringResource(R.string.pet_show_outside), summary = stringResource(if (granted) R.string.pet_overlay_granted else R.string.pet_overlay_permission_summary), checked = settings.overlay && granted,
                    onCheckedChange = { enabled ->
                        if (!enabled) { PetStore.update { it.copy(overlay = false) }; PetOverlayService.stop(context) }
                        else if (granted) { PetStore.update { it.copy(overlay = true, enabled = true) }; PetOverlayService.start(context) }
                        else {
                            permissionRequested = true
                            runCatching { permission.launch(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))) }
                                .onFailure { permissionRequested = false; message = resources.getString(R.string.pet_permission_unavailable) }
                        }
                    })
                SwitchPreference(title = stringResource(R.string.pet_always), summary = stringResource(R.string.pet_always_summary), checked = settings.always, onCheckedChange = { value -> PetStore.update { it.copy(always = value) } })
            }
            FooterHint(text = stringResource(R.string.pet_overlay_gestures))
            FooterHint(text = stringResource(R.string.pet_assistant_hint))
            ArrowPreference(title = stringResource(R.string.pet_assets_title), summary = stringResource(R.string.pet_assets_summary), onClick = {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/ccch1mneyyy/dsh-go/blob/578b0432b6bcb2de538bcaff0a84cec1eb3604d1/ASSETS.md"))) }
                    .onFailure { message = resources.getString(R.string.pet_assets_open_failed) }
            })
        }
    }
}
