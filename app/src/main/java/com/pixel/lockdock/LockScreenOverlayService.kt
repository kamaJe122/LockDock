package com.pixel.lockdock

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.CalendarContract
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Mode 2: Renders each user-enabled Lock Screen block ONLY on the genuine Lock Screen.
 *
 * v1.8 Zero-Interference Unlock Engine:
 * - ZERO overlay or progress ring ("能量條") is ever placed over the Pixel ultrasonic
 *   fingerprint sensor / 🔓 unlock circle — 100% direct 0ms native hardware touch pass-through!
 * - Instant (< 50–90ms) auto-hide as soon as Keyguard unlocks (Fingerprint, Face Unlock,
 *   or Extend Unlock 延長解鎖) or when any incoming/active call, alarm, timer, or
 *   full-screen showWhenLocked app appears.
 */
class LockScreenOverlayService : AccessibilityService() {

    private var windowManager: WindowManager? = null
    private var audioManager: AudioManager? = null
    private var rootContainer: LinearLayout? = null
    private var quickDismissRow: FrameLayout? = null
    private var capsuleFrame: FrameLayout? = null
    private var shelfFrame: FrameLayout? = null
    private var hostedListContainer: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var currentNightMode: Int = Configuration.UI_MODE_NIGHT_UNDEFINED
    private var currentHostedSignature: String = ""
    private var currentShelfBelow: Boolean? = null
    private val cachedHostedContainers = HashMap<Int, AlignedHostedWidgetContainer>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var previewUntilMillis: Long = 0L

    private var dismissedUntilScreenOff: Boolean = false
    private var lastKnownDeviceLocked: Boolean = false
    private var watcherRunning: Boolean = false

    // 時鐘右邊的行程：自己一個小視窗（藍框位置）
    private var clockAgendaRoot: FrameLayout? = null
    private var clockAgendaPanel: LockAgendaPanelView? = null
    private var clockAgendaParams: WindowManager.LayoutParams? = null

    // 有通知時：行程改放在月曆（指定的嵌入小工具）右邊
    private var dockRow: LinearLayout? = null
    private var dockPanel: LockAgendaPanelView? = null

    private var agendaRows: List<CalendarAgendaRow> = emptyList()
    private var agendaHasPermission: Boolean = false
    private var agendaLoadGeneration: Int = 0
    private var agendaDirty: Boolean = true
    private var agendaQueryKey: String = ""
    private var calendarObserverRegistered: Boolean = false
    private val agendaExecutor = Executors.newSingleThreadExecutor()
    private val agendaReloadRunnable = Runnable { reloadAgenda() }
    private val calendarObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) {
            agendaDirty = true
            // 同步時會連續通知很多次，等一下再一起讀
            scheduleAgendaReload(700L)
        }
    }

    private val audioModeListener = AudioManager.OnModeChangedListener {
        mainHandler.post {
            evaluateVisibilityAndRefresh(rebuildViews = false, forceRebindHosted = false)
        }
    }

    private val audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            evaluateVisibilityAndRefresh(rebuildViews = false, forceRebindHosted = false)
        }
    }

    private val lockStateWatcher = object : Runnable {
        override fun run() {
            if (!watcherRunning) return
            val km = getSystemService(KeyguardManager::class.java)
            val pm = getSystemService(PowerManager::class.java)
            val isKeyguard = km?.isKeyguardLocked == true
            val isDevLocked = km?.isDeviceLocked == true
            val isInteractive = pm?.isInteractive != false
            val isPreviewing = System.currentTimeMillis() < previewUntilMillis

            if (!isInteractive) {
                hideAllOverlays()
                stopWatcher()
                return
            }

            if (!isKeyguard && !isPreviewing) {
                hideAllOverlays()
                stopWatcher()
                return
            }

            val cfg = LockDockRepository.loadConfig(this@LockScreenOverlayService)
            if (!isPreviewing && cfg.hideOnCallAndAlarm && isCallOrAlarmOrOccludingAppActive()) {
                hideAllOverlays()
                // Keep watcher alive lightly while screen is on & keyguard locked so when call/alarm
                // ends, LockDock can return cleanly
                mainHandler.postDelayed(this, 350L)
                return
            }

            if (lastKnownDeviceLocked && !isDevLocked && cfg.dismissOnBiometricUnlock) {
                dismissForCurrentSession(vibrate = false)
                return
            }
            lastKnownDeviceLocked = isDevLocked

            if (rootContainer?.visibility == View.VISIBLE ||
                clockAgendaRoot?.visibility == View.VISIBLE ||
                isPreviewing
            ) {
                // Fast 90ms poll ONLY during the few seconds LockDock is actively shown on an
                // interactive lock screen -> guarantees < 0.09s instant hide on Extend Unlock!
                mainHandler.postDelayed(this, 90L)
            } else {
                stopWatcher()
            }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    dismissedUntilScreenOff = false
                    hideAllOverlays()
                    stopWatcher()
                }
                Intent.ACTION_SCREEN_ON -> {
                    val km = getSystemService(KeyguardManager::class.java)
                    lastKnownDeviceLocked = km?.isDeviceLocked == true
                    agendaDirty = true
                    cachedHostedContainers.values.forEach {
                        it.engageWakeShield(WAKE_SHIELD_WINDOW_MS)
                    }
                    // Reuse existing hosted AppWidgetHostViews on screen wake -> zero reload flash!
                    evaluateVisibilityAndRefresh(rebuildViews = true, forceRebindHosted = false)
                    refreshRain()
                }
                Intent.ACTION_USER_PRESENT -> {
                    hideAllOverlays()
                    stopWatcher()
                }
            }
        }
    }

    private fun refreshRain() {
        val cfg = LockDockRepository.loadConfig(this)
        if (cfg.overlayEnabled && cfg.showIosShelfInOverlay && cfg.hasRainRing) RainForecast.refreshIfDue(this)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        currentNightMode = LockDockWidgetHostManager.nightModeOf(resources.configuration)
        instance = this
        windowManager = getSystemService(WindowManager::class.java)
        audioManager = getSystemService(AudioManager::class.java)
        LockDockWidgetHostManager.getHost(applicationContext)

        val km = getSystemService(KeyguardManager::class.java)
        lastKnownDeviceLocked = km?.isDeviceLocked == true

        runCatching {
            audioManager?.addOnModeChangedListener(mainExecutor, audioModeListener)
        }
        runCatching {
            audioManager?.registerAudioPlaybackCallback(audioPlaybackCallback, mainHandler)
        }

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        registerReceiver(screenReceiver, filter)

        ensureOverlayAttached()
        evaluateVisibilityAndRefresh(rebuildViews = true, forceRebindHosted = false)
    }

    /**
     * Hosted widgets keep the colors they were inflated with, so a light/dark switch needs new views.
     * Scheduled dark theme usually switches while the screen is off; the views are then created on the
     * next wake, already in the right theme.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nightMode = LockDockWidgetHostManager.nightModeOf(newConfig)
        if (nightMode == currentNightMode) return
        currentNightMode = nightMode

        hostedListContainer?.removeAllViews()
        cachedHostedContainers.clear()
        currentHostedSignature = ""
        LockDockWidgetHostManager.discardSnapshotsFromOtherTheme(this, nightMode)
        evaluateVisibilityAndRefresh(rebuildViews = true, forceRebindHosted = false)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Passive, zero-overlay long-press detection on SystemUI lock icon if user holds without unlocking
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_LONG_CLICKED &&
            event.packageName?.toString() == "com.android.systemui"
        ) {
            val km = getSystemService(KeyguardManager::class.java)
            if (km?.isKeyguardLocked == true) {
                val cfg = LockDockRepository.loadConfig(this)
                if (cfg.passiveLongPressDismiss && rootContainer?.visibility == View.VISIBLE) {
                    dismissForCurrentSession(vibrate = true)
                    return
                }
            }
        }
        evaluateVisibilityAndRefresh(rebuildViews = false, forceRebindHosted = false)
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        instance = null
        stopWatcher()
        runCatching { audioManager?.removeOnModeChangedListener(audioModeListener) }
        runCatching { audioManager?.unregisterAudioPlaybackCallback(audioPlaybackCallback) }
        runCatching { unregisterReceiver(screenReceiver) }
        if (calendarObserverRegistered) {
            runCatching { contentResolver.unregisterContentObserver(calendarObserver) }
            calendarObserverRegistered = false
        }
        mainHandler.removeCallbacks(agendaReloadRunnable)
        agendaExecutor.shutdownNow()
        removeOverlay()
        super.onDestroy()
    }

    /**
     * Returns true when the phone is NOT on the pure Lock Screen — specifically when:
     * 1) Cellular or VoIP (LINE/WhatsApp/Messenger/etc.) call is ringing or active (AudioManager.mode)
     * 2) An Alarm, Clock Timer, Ringtone, or Voice Call stream is playing (AudioPlaybackConfiguration)
     * 3) A full-screen Application window (such as Pixel Launcher during unlock transition,
     *    silent Incoming Call, vibrate-only Alarm, or Lock-screen Camera) is above Keyguard.
     */
    private fun isCallOrAlarmOrOccludingAppActive(): Boolean {
        val am = audioManager
        if (am != null) {
            val mode = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
            if (mode == AudioManager.MODE_RINGTONE ||
                mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_IN_COMMUNICATION ||
                mode == AudioManager.MODE_CALL_SCREENING
            ) {
                return true
            }

            val configs = runCatching { am.activePlaybackConfigurations }.getOrNull().orEmpty()
            val hasInterruptingAudio = configs.any { pc ->
                val usage = pc.audioAttributes?.usage ?: AudioAttributes.USAGE_UNKNOWN
                usage == AudioAttributes.USAGE_ALARM ||
                    usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
                    usage == AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                    usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
            }
            if (hasInterruptingAudio) {
                return true
            }
        }

        val winList = runCatching { windows }.getOrNull()
        if (!winList.isNullOrEmpty()) {
            val screenBounds = getPhysicalScreenBounds()
            val screenH = screenBounds.height().coerceAtLeast(1)
            val rect = Rect()

            var highestFullScreenSystemLayer = -1
            for (w in winList) {
                if (w.type == AccessibilityWindowInfo.TYPE_SYSTEM) {
                    w.getBoundsInScreen(rect)
                    if (rect.height() >= (screenH * 0.65f)) {
                        if (w.layer > highestFullScreenSystemLayer) {
                            highestFullScreenSystemLayer = w.layer
                        }
                    }
                }
            }

            for (w in winList) {
                if (w.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    w.getBoundsInScreen(rect)
                    if (rect.height() >= (screenH * 0.45f) && w.layer > highestFullScreenSystemLayer) {
                        return true
                    }
                }
            }
        }

        return false
    }

    private fun startWatcherIfNeeded() {
        if (!watcherRunning) {
            watcherRunning = true
            mainHandler.removeCallbacks(lockStateWatcher)
            mainHandler.postDelayed(lockStateWatcher, 90L)
        }
    }

    private fun stopWatcher() {
        watcherRunning = false
        mainHandler.removeCallbacks(lockStateWatcher)
    }

    private fun dismissForCurrentSession(vibrate: Boolean) {
        dismissedUntilScreenOff = true
        if (vibrate) {
            DeviceStateHelper.vibrateClick(this)
        }
        hideAllOverlays()
        stopWatcher()
    }

    private fun hideAllOverlays() {
        cachedHostedContainers.values.forEach { hosted ->
            hosted.prepareShieldForNextWake()
        }
        rootContainer?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
        clockAgendaRoot?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
    }

    private fun dpToPx(dp: Int): Int {
        return (dp * resources.displayMetrics.density).roundToInt()
    }

    private fun getPhysicalScreenBounds(): Rect {
        val wm = windowManager
        return if (wm != null) {
            wm.currentWindowMetrics.bounds
        } else {
            val dm = resources.displayMetrics
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private fun buildQuickDismissRow(): FrameLayout {
        val row = FrameLayout(this).apply {
            visibility = View.GONE
            setPadding(dpToPx(4), 0, dpToPx(4), dpToPx(4))
        }
        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpToPx(999).toFloat()
            setColor(Color.argb(115, 16, 22, 38))
            setStroke(dpToPx(1), Color.argb(110, 255, 255, 255))
        }
        val btn = TextView(this).apply {
            text = "✕ 收起"
            setTextColor(Color.argb(235, 240, 246, 255))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            background = pillBg
            setPadding(dpToPx(11), dpToPx(4), dpToPx(11), dpToPx(4))
            setOnClickListener {
                dismissForCurrentSession(vibrate = true)
            }
        }
        row.addView(
            btn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            )
        )
        return row
    }

    private fun ensureOverlayAttached() {
        val wm = windowManager ?: return
        val cfg = LockDockRepository.loadConfig(this)

        if (rootContainer == null) {
            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(0, 0, 0, 0)
                visibility = View.GONE
            }

            val dismissRow = buildQuickDismissRow()
            val capsule = FrameLayout(this)
            val shelf = FrameLayout(this)
            val hostedList = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                visibility = View.GONE
            }

            quickDismissRow = dismissRow
            capsuleFrame = capsule
            shelfFrame = shelf
            hostedListContainer = hostedList
            applyVerticalBlockOrder(container, cfg.shelfBelowHosted)

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dpToPx(cfg.overlayYOffsetDp)
            }

            runCatching {
                wm.addView(container, params)
                rootContainer = container
                layoutParams = params
            }
        }
    }

    private fun applyVerticalBlockOrder(container: LinearLayout, shelfBelowHosted: Boolean) {
        if (currentShelfBelow == shelfBelowHosted && container.childCount == 4) return
        val dismissRow = quickDismissRow ?: return
        val capsule = capsuleFrame ?: return
        val shelf = shelfFrame ?: return
        val hosted = hostedListContainer ?: return

        container.removeAllViews()
        container.addView(
            dismissRow,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        container.addView(
            capsule,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        )
        if (shelfBelowHosted) {
            container.addView(
                hosted,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            container.addView(
                shelf,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        } else {
            container.addView(
                shelf,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
            container.addView(
                hosted,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        currentShelfBelow = shelfBelowHosted
    }

    private fun removeOverlay() {
        val wm = windowManager
        rootContainer?.let { v -> if (wm != null) runCatching { wm.removeView(v) } }
        clockAgendaRoot?.let { v -> if (wm != null) runCatching { wm.removeView(v) } }
        clockAgendaRoot = null
        clockAgendaPanel = null
        clockAgendaParams = null
        dockRow = null
        dockPanel = null
        rootContainer = null
        quickDismissRow = null
        capsuleFrame = null
        shelfFrame = null
        hostedListContainer = null
        layoutParams = null
        cachedHostedContainers.clear()
        currentHostedSignature = ""
        currentShelfBelow = null
    }

    private fun evaluateVisibilityAndRefresh(
        rebuildViews: Boolean,
        forceRebindHosted: Boolean
    ) {
        ensureOverlayAttached()
        val container = rootContainer ?: return
        val wm = windowManager ?: return
        val params = layoutParams ?: return

        val cfg = LockDockRepository.loadConfig(this)
        val km = getSystemService(KeyguardManager::class.java)
        val pm = getSystemService(PowerManager::class.java)
        val isLocked = km?.isKeyguardLocked == true
        val isDeviceLocked = km?.isDeviceLocked == true
        val isInteractive = pm?.isInteractive != false
        val isPreviewing = System.currentTimeMillis() < previewUntilMillis

        if (lastKnownDeviceLocked && !isDeviceLocked && cfg.dismissOnBiometricUnlock && !isPreviewing) {
            lastKnownDeviceLocked = false
            dismissForCurrentSession(vibrate = false)
            return
        }
        lastKnownDeviceLocked = isDeviceLocked

        // Hide immediately if incoming/active call, ringing alarm, or full-screen app above Keyguard!
        val isInterruptedByCallOrAlarm = !isPreviewing &&
            cfg.hideOnCallAndAlarm && isLocked && isCallOrAlarmOrOccludingAppActive()

        if (isInterruptedByCallOrAlarm) {
            hideAllOverlays()
            if (isInteractive) startWatcherIfNeeded()
            return
        }

        val showCapsule = cfg.showTopCapsule && cfg.inlineMode != InlineMode.HIDDEN
        val showShelf = cfg.showIosShelfInOverlay &&
            (cfg.slots.any { it.enabled } || !cfg.hideEmptySlotsOnLockScreen)
        val showAnyHosted = cfg.hostedWidgets.any { it.enabled }
        val hasAnyActiveBlock = showCapsule || showShelf || showAnyHosted || cfg.clockAgendaEnabled

        val shouldShowWidgets = isInteractive && hasAnyActiveBlock &&
            (isPreviewing || (cfg.overlayEnabled && isLocked && !dismissedUntilScreenOff))

        if (!shouldShowWidgets) {
            hideAllOverlays()
            stopWatcher()
            return
        }

        applyVerticalBlockOrder(container, cfg.shelfBelowHosted)

        val screenW = getPhysicalScreenBounds().width().coerceAtLeast(dpToPx(240))
        val targetWidthPx = (screenW * WidgetCornerStyler.widthFraction(cfg))
            .roundToInt()
            .coerceIn(dpToPx(180), screenW)
        val spacingPx = dpToPx(cfg.blockSpacingDp)

        updateBlockWidthAndTopMargin(quickDismissRow, targetWidthPx, 0)
        updateBlockWidthAndTopMargin(capsuleFrame, targetWidthPx, 0)
        val shelfTopMargin = if (cfg.shelfBelowHosted) {
            if (showAnyHosted || showCapsule) spacingPx else 0
        } else {
            if (showCapsule) spacingPx else 0
        }
        updateBlockWidthAndTopMargin(shelfFrame, targetWidthPx, shelfTopMargin)
        updateBlockWidthAndTopMargin(hostedListContainer, targetWidthPx, 0)

        val targetY = dpToPx(cfg.overlayYOffsetDp)
        val targetAlpha = (cfg.overlayAlphaPercent / 100f).coerceIn(0.45f, 1f)
        container.alpha = targetAlpha

        if (params.y != targetY) {
            params.y = targetY
            runCatching { wm.updateViewLayout(container, params) }
        }

        val becameVisible = container.visibility != View.VISIBLE

        if (cfg.showQuickDismissPill) {
            quickDismissRow?.visibility = View.VISIBLE
            quickDismissRow?.setPadding(0, 0, 0, dpToPx(4))
            (quickDismissRow?.getChildAt(0) as? TextView)?.background =
                WidgetCornerStyler.createGlassDrawable(
                    context = this,
                    radiusDp = WidgetCornerStyler.capsuleRadiusDp(cfg),
                    fillColor = Color.argb(115, 16, 22, 38),
                    strokeColor = Color.argb(110, 255, 255, 255)
                )
        } else {
            quickDismissRow?.visibility = View.GONE
        }

        if (showCapsule) {
            capsuleFrame?.visibility = View.VISIBLE
            if (rebuildViews || becameVisible || capsuleFrame?.childCount == 0) {
                rebuildCapsuleOnly(cfg)
            }
        } else {
            capsuleFrame?.visibility = View.GONE
        }

        if (showShelf) {
            shelfFrame?.visibility = View.VISIBLE
            if (rebuildViews || becameVisible || shelfFrame?.childCount == 0) {
                rebuildShelfOnly(cfg)
            }
        } else {
            shelfFrame?.visibility = View.GONE
        }

        val firstHostedTopMargin = if (cfg.shelfBelowHosted) {
            if (showCapsule) spacingPx else 0
        } else {
            if (showShelf || showCapsule) spacingPx else 0
        }
        syncHostedWidgets(
            cfg = cfg,
            targetWidthPx = targetWidthPx,
            firstTopMarginPx = firstHostedTopMargin,
            betweenMarginPx = spacingPx,
            force = forceRebindHosted
        )

        if (becameVisible) {
            cachedHostedContainers.values.forEach {
                it.engageWakeShield(WAKE_SHIELD_WINDOW_MS)
            }
            container.visibility = View.VISIBLE
        }

        updateAgendaPlacement(
            cfg = cfg,
            alpha = targetAlpha,
            reload = rebuildViews || becameVisible
        )

        startWatcherIfNeeded()
    }

    private fun updateBlockWidthAndTopMargin(view: View?, widthPx: Int, topMarginPx: Int) {
        val v = view ?: return
        val lp = (v.layoutParams as? LinearLayout.LayoutParams)
            ?: LinearLayout.LayoutParams(widthPx, LinearLayout.LayoutParams.WRAP_CONTENT)
        if (lp.width != widthPx || lp.topMargin != topMarginPx || lp.gravity != Gravity.CENTER_HORIZONTAL) {
            lp.width = widthPx
            lp.topMargin = topMarginPx
            lp.gravity = Gravity.CENTER_HORIZONTAL
            v.layoutParams = lp
        }
    }

    private fun rebuildCapsuleOnly(cfg: LockDockConfig) {
        val cap = capsuleFrame ?: return
        runCatching {
            val rv = IosShelfWidgetProvider.buildShelfRemoteViews(
                context = this,
                config = cfg,
                showCapsuleBlock = true,
                showShelfRowBlock = false
            )
            val inflated = rv.apply(applicationContext, cap)
            WidgetCornerStyler.applyShelfInflatedCorners(this, inflated, cfg)
            cap.removeAllViews()
            cap.addView(inflated)
        }
    }

    private fun rebuildShelfOnly(cfg: LockDockConfig) {
        val shelf = shelfFrame ?: return
        runCatching {
            val rv = IosShelfWidgetProvider.buildShelfRemoteViews(
                context = this,
                config = cfg,
                showCapsuleBlock = false,
                showShelfRowBlock = true
            )
            val inflated = rv.apply(applicationContext, shelf)
            WidgetCornerStyler.applyShelfInflatedCorners(this, inflated, cfg)
            shelf.removeAllViews()
            shelf.addView(inflated)
        }
    }

    private fun syncHostedWidgets(
        cfg: LockDockConfig,
        targetWidthPx: Int,
        firstTopMarginPx: Int,
        betweenMarginPx: Int,
        force: Boolean
    ) {
        val listLayout = hostedListContainer ?: return
        val allConfiguredIds = cfg.hostedWidgets.map { it.appWidgetId }.toHashSet()
        cachedHostedContainers.keys.retainAll(allConfiguredIds)
        if (force) {
            cachedHostedContainers.clear()
        }

        val enabledEntries = cfg.hostedWidgets.filter { it.enabled }

        if (enabledEntries.isEmpty()) {
            listLayout.removeAllViews()
            listLayout.visibility = View.GONE
            currentHostedSignature = ""
            return
        }

        val dockId = if (isAgendaDockActive(cfg)) cfg.agendaDockWidgetId else -1
        val dockGapPx = betweenMarginPx.coerceAtLeast(dpToPx(4))
        val dockedHostedWidthPx = ((targetWidthPx - dockGapPx) * cfg.agendaDockSplitPercent / 100f)
            .roundToInt()
            .coerceAtLeast(dpToPx(120))
        val dockedWidthFactor = dockedHostedWidthPx.toFloat() / targetWidthPx.coerceAtLeast(1)
        fun hostedWidthFor(entry: HostedWidgetEntry): Int =
            if (entry.appWidgetId == dockId) dockedHostedWidthPx else targetWidthPx
        fun widthFactorFor(entry: HostedWidgetEntry): Float =
            if (entry.appWidgetId == dockId) dockedWidthFactor else 1f

        val sig = enabledEntries.joinToString("|") { "${it.appWidgetId}" } + "#dock=$dockId"

        if (!force && sig == currentHostedSignature && listLayout.childCount == enabledEntries.size) {
            for (i in enabledEntries.indices) {
                val entry = enabledEntries[i]
                val wrapper = cachedHostedContainers[entry.appWidgetId] ?: continue
                val desiredH = dpToPx(entry.heightDp)
                val desiredTop = if (i == 0) firstTopMarginPx else betweenMarginPx
                val desiredW = hostedWidthFor(entry)
                if (entry.appWidgetId == dockId) {
                    dockRow?.let { row ->
                        val rowLp = row.layoutParams as? LinearLayout.LayoutParams
                        if (rowLp != null && (rowLp.width != targetWidthPx || rowLp.height != desiredH || rowLp.topMargin != desiredTop)) {
                            rowLp.width = targetWidthPx
                            rowLp.height = desiredH
                            rowLp.topMargin = desiredTop
                            row.layoutParams = rowLp
                        }
                    }
                    dockPanel?.let { panel ->
                        val plp = panel.layoutParams as? LinearLayout.LayoutParams
                        if (plp != null && plp.leftMargin != dockGapPx) {
                            plp.leftMargin = dockGapPx
                            panel.layoutParams = plp
                        }
                    }
                }
                val wrapperTop = if (entry.appWidgetId == dockId) 0 else desiredTop
                val lp = wrapper.layoutParams as? LinearLayout.LayoutParams
                if (lp != null && (lp.width != desiredW || lp.height != desiredH || lp.topMargin != wrapperTop)) {
                    lp.width = desiredW
                    lp.height = desiredH
                    lp.topMargin = wrapperTop
                    wrapper.layoutParams = lp
                }
                wrapper.setSizeWidthFactor(widthFactorFor(entry))
                wrapper.updateAlignmentConfig(
                    heightDp = entry.heightDp,
                    scalePercent = entry.scalePercent,
                    widthPercent = cfg.widgetWidthPercent,
                    radiusDp = cfg.widgetCornerRadiusDp,
                    autoAlign = cfg.autoAlignHostedWidgetEdges,
                    trimDp = entry.extraTrimDp
                )
            }
            listLayout.visibility = View.VISIBLE
            return
        }

        listLayout.removeAllViews()

        var addedCount = 0
        enabledEntries.forEachIndexed { idx, entry ->
            val desiredH = dpToPx(entry.heightDp)
            val desiredTop = if (idx == 0) firstTopMarginPx else betweenMarginPx
            val desiredW = hostedWidthFor(entry)

            val wrapper = cachedHostedContainers[entry.appWidgetId]?.also { existing ->
                (existing.parent as? ViewGroup)?.removeView(existing)
                existing.layoutParams = LinearLayout.LayoutParams(desiredW, desiredH).apply {
                    topMargin = desiredTop
                }
                existing.setSizeWidthFactor(widthFactorFor(entry))
                existing.updateAlignmentConfig(
                    heightDp = entry.heightDp,
                    scalePercent = entry.scalePercent,
                    widthPercent = cfg.widgetWidthPercent,
                    radiusDp = cfg.widgetCornerRadiusDp,
                    autoAlign = cfg.autoAlignHostedWidgetEdges,
                    trimDp = entry.extraTrimDp
                )
            } ?: run {
                val (canonicalW, canonicalH) = LockDockWidgetHostManager.computeCanonicalWidgetSizeDp(
                    context = this,
                    heightDp = entry.heightDp,
                    scalePercent = entry.scalePercent,
                    widthPercent = cfg.widgetWidthPercent,
                    widthFactor = widthFactorFor(entry)
                )
                val hostView = LockDockWidgetHostManager.createConfiguredHostView(
                    context = this,
                    appWidgetId = entry.appWidgetId,
                    heightDp = canonicalH,
                    virtualWidthDp = canonicalW
                ) ?: return@forEachIndexed

                AlignedHostedWidgetContainer(this).apply {
                    layoutParams = LinearLayout.LayoutParams(desiredW, desiredH).apply {
                        topMargin = desiredTop
                    }
                    setSizeWidthFactor(widthFactorFor(entry))
                    bindHostView(
                        view = hostView,
                        widgetId = entry.appWidgetId,
                        heightDp = entry.heightDp,
                        scalePercent = entry.scalePercent,
                        widthPercent = cfg.widgetWidthPercent,
                        radiusDp = cfg.widgetCornerRadiusDp,
                        autoAlign = cfg.autoAlignHostedWidgetEdges,
                        trimDp = entry.extraTrimDp
                    )
                }.also { created ->
                    cachedHostedContainers[entry.appWidgetId] = created
                }
            }

            if (entry.appWidgetId == dockId) {
                // 月曆在左、行程在右，同一列
                val row = dockRow ?: LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                }.also { dockRow = it }
                (row.parent as? ViewGroup)?.removeView(row)
                row.removeAllViews()
                row.layoutParams = LinearLayout.LayoutParams(targetWidthPx, desiredH).apply {
                    topMargin = desiredTop
                }
                wrapper.layoutParams = LinearLayout.LayoutParams(desiredW, desiredH)
                row.addView(wrapper)

                val panel = obtainDockPanel()
                (panel.parent as? ViewGroup)?.removeView(panel)
                row.addView(
                    panel,
                    LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        leftMargin = dockGapPx
                    }
                )
                listLayout.addView(row)
            } else {
                listLayout.addView(wrapper)
            }
            addedCount++
        }

        currentHostedSignature = sig
        listLayout.visibility = if (addedCount > 0) View.VISIBLE else View.GONE
    }

    // ===================== 時鐘旁／月曆右邊的 KM 風格行程 =====================

    /** 指定的月曆小工具有開、而且模式會用到「月曆右邊」 */
    private fun isAgendaDockActive(cfg: LockDockConfig): Boolean =
        cfg.clockAgendaEnabled &&
            cfg.clockAgendaMode != ClockAgendaMode.CLOCK_ONLY &&
            cfg.agendaDockWidgetId >= 0 &&
            cfg.hostedWidgets.any { it.enabled && it.appWidgetId == cfg.agendaDockWidgetId }

    /** 現在行程應該在月曆右邊（而不是時鐘右邊） */
    private fun agendaWantsDock(cfg: LockDockConfig): Boolean = when (cfg.clockAgendaMode) {
        ClockAgendaMode.CLOCK_ONLY -> false
        ClockAgendaMode.DOCK_ONLY -> true
        // 有通知時 Pixel 的時鐘會縮小，時鐘右邊就不放了
        ClockAgendaMode.AUTO -> LockNotificationListener.hasLockScreenNotifications
    }

    private fun obtainDockPanel(): LockAgendaPanelView {
        dockPanel?.let { return it }
        return LockAgendaPanelView(this).also { panel ->
            panel.visibility = View.INVISIBLE
            panel.bind(agendaRows, agendaHasPermission)
            dockPanel = panel
        }
    }

    private fun updateAgendaPlacement(cfg: LockDockConfig, alpha: Float, reload: Boolean) {
        val wantDock = agendaWantsDock(cfg)
        val showDock = isAgendaDockActive(cfg) && wantDock
        val showClock = cfg.clockAgendaEnabled && !wantDock
        val radius = WidgetCornerStyler.outerRadiusDp(cfg)

        dockPanel?.let { panel ->
            panel.setCornerRadiusDp(radius)
            // 沒輪到時用 INVISIBLE：月曆位置不動、不會重排閃一下
            val v = if (showDock) View.VISIBLE else View.INVISIBLE
            if (panel.visibility != v) panel.visibility = v
        }
        updateClockAgendaWindow(cfg, showClock, alpha, radius)

        if (!cfg.clockAgendaEnabled) return
        ensureCalendarObserver()
        val key = "${cfg.calendarDaysAhead}|${cfg.calendarShowAllDay}"
        if (reload || agendaDirty || key != agendaQueryKey) {
            scheduleAgendaReload(0L)
        }
    }

    private fun updateClockAgendaWindow(cfg: LockDockConfig, show: Boolean, alpha: Float, radiusDp: Int) {
        if (!show) {
            clockAgendaRoot?.let { if (it.visibility != View.GONE) it.visibility = View.GONE }
            return
        }
        val wm = windowManager ?: return
        val screenW = getPhysicalScreenBounds().width().coerceAtLeast(dpToPx(240))
        val x = (screenW * cfg.clockAgendaStartPercent / 100f).roundToInt()
        val w = (screenW - x - dpToPx(cfg.clockAgendaEndMarginDp)).coerceAtLeast(dpToPx(110))
        val h = dpToPx(cfg.clockAgendaHeightDp)
        val y = dpToPx(cfg.clockAgendaTopDp)

        if (clockAgendaRoot == null) {
            val root = FrameLayout(this).apply { visibility = View.GONE }
            val panel = LockAgendaPanelView(this)
            panel.bind(agendaRows, agendaHasPermission)
            root.addView(panel, FrameLayout.LayoutParams(w, h))
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT
            ).apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                setFitInsetsTypes(0)
                gravity = Gravity.TOP or Gravity.START
                this.x = x
                this.y = y
            }
            val added = runCatching { wm.addView(root, params) }.isSuccess
            if (!added) return
            clockAgendaRoot = root
            clockAgendaPanel = panel
            clockAgendaParams = params
        }

        val root = clockAgendaRoot ?: return
        val panel = clockAgendaPanel ?: return
        val params = clockAgendaParams ?: return

        val plp = panel.layoutParams as? FrameLayout.LayoutParams
        if (plp != null && (plp.width != w || plp.height != h)) {
            plp.width = w
            plp.height = h
            panel.layoutParams = plp
        }
        if (params.x != x || params.y != y) {
            params.x = x
            params.y = y
            runCatching { wm.updateViewLayout(root, params) }
        }
        panel.setCornerRadiusDp(radiusDp)
        root.alpha = alpha
        if (root.visibility != View.VISIBLE) root.visibility = View.VISIBLE
    }

    private fun ensureCalendarObserver() {
        if (calendarObserverRegistered) return
        if (!KmCalendarHelper.hasCalendarPermission(this)) return
        calendarObserverRegistered = runCatching {
            contentResolver.registerContentObserver(CalendarContract.CONTENT_URI, true, calendarObserver)
        }.isSuccess
    }

    private fun scheduleAgendaReload(delayMs: Long) {
        mainHandler.removeCallbacks(agendaReloadRunnable)
        mainHandler.postDelayed(agendaReloadRunnable, delayMs)
    }

    private fun reloadAgenda() {
        val cfg = LockDockRepository.loadConfig(this)
        if (!cfg.clockAgendaEnabled) return
        val gen = ++agendaLoadGeneration
        agendaDirty = false
        val days = cfg.calendarDaysAhead
        val includeAllDay = cfg.calendarShowAllDay
        agendaQueryKey = "$days|$includeAllDay"
        val appCtx = applicationContext
        runCatching {
            agendaExecutor.execute {
                val hasPerm = KmCalendarHelper.hasCalendarPermission(appCtx)
                val rows = if (hasPerm) {
                    runCatching { KmCalendarHelper.queryAgendaRows(appCtx, days, includeAllDay) }
                        .getOrDefault(emptyList())
                } else {
                    emptyList()
                }
                mainHandler.post {
                    if (gen != agendaLoadGeneration) return@post
                    agendaRows = rows
                    agendaHasPermission = hasPerm
                    clockAgendaPanel?.bind(rows, hasPerm)
                    dockPanel?.bind(rows, hasPerm)
                }
            }
        }
    }

    private fun triggerPreview(durationMs: Long) {
        dismissedUntilScreenOff = false
        previewUntilMillis = System.currentTimeMillis() + durationMs
        evaluateVisibilityAndRefresh(rebuildViews = true, forceRebindHosted = false)
        mainHandler.postDelayed(
            { evaluateVisibilityAndRefresh(rebuildViews = false, forceRebindHosted = false) },
            durationMs + 100L
        )
    }

    companion object {
        private const val WAKE_SHIELD_WINDOW_MS = 680L

        @Volatile
        private var instance: LockScreenOverlayService? = null

        fun requestRefresh(forceRebindHosted: Boolean = false) {
            val svc = instance ?: return
            svc.mainHandler.post {
                svc.evaluateVisibilityAndRefresh(
                    rebuildViews = true,
                    forceRebindHosted = forceRebindHosted
                )
            }
        }

        fun onLockScreenNotificationsChanged() {
            val svc = instance ?: return
            svc.mainHandler.post {
                svc.evaluateVisibilityAndRefresh(
                    rebuildViews = false,
                    forceRebindHosted = false
                )
            }
        }

        fun requestTestPreview(durationMs: Long = 5000L): Boolean {
            val svc = instance ?: return false
            svc.mainHandler.post {
                svc.triggerPreview(durationMs)
            }
            return true
        }
    }
}
