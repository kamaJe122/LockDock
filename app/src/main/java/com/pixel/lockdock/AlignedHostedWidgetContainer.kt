package com.pixel.lockdock

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Wraps any hosted 3rd-party AppWidgetHostView so that:
 * 1) Its outer container width strictly equals LockDock's unified widget width.
 * 2) Detected visual card insets are cached per appWidgetId so displays and screen wakes
 *    apply exact alignment on frame 0 with zero 140ms secondary scale jump.
 * 3) Widget size options are reported only via LockDockWidgetHostManager's deduplicated
 *    canonical dp dimensions so 3rd-party widgets never reload unnecessarily.
 * 4) Topmost SnapshotShieldView + background 120x60 pixel diff engine masks transient
 *    wake/reload flashes (e.g. 發票存摺 carrier barcodes), silently hiding on VSYNC when
 *    unchanged or smoothly crossfading in 150ms when content genuinely updates.
 */
class AlignedHostedWidgetContainer(context: Context) : FrameLayout(context) {

    private class SnapshotShieldView(context: Context) : View(context) {
        private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        private val dstRect = Rect()
        private var snapshotBitmap: Bitmap? = null

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            visibility = GONE
        }

        fun setSnapshot(bitmap: Bitmap?) {
            if (snapshotBitmap !== bitmap) {
                snapshotBitmap = bitmap
                invalidate()
            }
        }

        fun hasValidSnapshot(): Boolean {
            val bmp = snapshotBitmap
            return bmp != null && !bmp.isRecycled
        }

        override fun dispatchTouchEvent(event: MotionEvent?): Boolean {
            // 100% pass-through so taps, PendingIntents, and scrollable lists hit AppWidgetHostView directly
            return false
        }

        override fun onDraw(canvas: Canvas) {
            val bmp = snapshotBitmap ?: return
            if (bmp.isRecycled) return
            val w = width
            val h = height
            if (w <= 0 || h <= 0) return
            if (bmp.width == w && bmp.height == h) {
                canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
            } else {
                dstRect.set(0, 0, w, h)
                canvas.drawBitmap(bmp, null, dstRect, bitmapPaint)
            }
        }
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val shieldView = SnapshotShieldView(context)

    private var hostView: AppWidgetHostView? = null
    private var appWidgetId: Int = -1
    private var entryHeightDp: Int = 195
    private var entryScalePercent: Int = 100
    private var globalWidthPercent: Int = WidgetCornerStyler.DEFAULT_WIDTH_PERCENT
    private var contentScale: Float = 1f
    private var cornerRadiusDp: Int = WidgetCornerStyler.DEFAULT_CORNER_RADIUS_DP
    private var autoAlignEdges: Boolean = true
    private var extraTrimDp: Int = 0

    private var hasResolvedInsets: Boolean = false
    private var cachedInsets: Rect = Rect()
    private var lastLayoutW: Int = 0
    private var lastLayoutH: Int = 0
    private var sizeWidthFactor: Float = 1f

    private var shieldActive: Boolean = false
    private var currentShieldOpaque: Boolean = true
    private var shieldHoldUntilUptimeMs: Long = 0L
    private var transientGuardUntilUptimeMs: Long = 0L
    private var verifyGeneration: Int = 0
    private var verifyPending: Boolean = false
    private var verifyScheduledTargetUptimeMs: Long = 0L
    private var verifyInFlight: Boolean = false
    private var fadeAnimator: ValueAnimator? = null

    private var touchDownX: Float = 0f
    private var touchDownY: Float = 0f

    private val initialFallbackProbeRunnable = Runnable {
        if (!hasResolvedInsets) {
            tryResolveAndCacheInsets()
            refreshTransformOnly()
        }
    }

    private val verifySnapshotRunnable = Runnable {
        verifyPending = false
        verifyScheduledTargetUptimeMs = 0L
        performSnapshotVerificationStep()
    }

    private val passiveBaselineRunnable = Runnable {
        if (!shieldActive) {
            performSnapshotVerificationStep()
        }
    }

    init {
        clipChildren = true
        clipToPadding = false
        addView(shieldView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    fun bindHostView(
        view: AppWidgetHostView?,
        widgetId: Int,
        heightDp: Int,
        scalePercent: Int,
        widthPercent: Int,
        radiusDp: Int,
        autoAlign: Boolean,
        trimDp: Int
    ) {
        uiHandler.removeCallbacks(initialFallbackProbeRunnable)
        uiHandler.removeCallbacks(verifySnapshotRunnable)
        uiHandler.removeCallbacks(passiveBaselineRunnable)
        verifyPending = false
        verifyGeneration++

        val clampedRadius = radiusDp.coerceIn(
            WidgetCornerStyler.MIN_CORNER_RADIUS_DP,
            WidgetCornerStyler.MAX_CORNER_RADIUS_DP
        )
        val clampedTrim = trimDp.coerceIn(-12, 24)
        val widgetChanged = appWidgetId != widgetId

        if (hostView !== view) {
            hostView?.let { old ->
                old.alpha = 1f
                if (old.parent === this) removeView(old)
            }
            hostView = view
            if (view != null) {
                (view.parent as? FrameLayout)?.removeView(view)
                view.alpha = 1f
                addView(view, 0, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            }
        }
        if (shieldView.parent !== this) {
            addView(shieldView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        } else {
            bringChildToFront(shieldView)
        }

        if (widgetChanged) {
            lastLayoutW = 0
            lastLayoutH = 0
        }

        appWidgetId = widgetId
        entryHeightDp = heightDp
        entryScalePercent = scalePercent
        globalWidthPercent = widthPercent
        contentScale = (scalePercent / 100f).coerceIn(0.75f, 1f)
        cornerRadiusDp = clampedRadius
        autoAlignEdges = autoAlign
        extraTrimDp = clampedTrim

        val preCached = LockDockWidgetHostManager.getCachedInsets(context, widgetId)
        hasResolvedInsets = preCached != null
        if (preCached == null) {
            cachedInsets.setEmpty()
            uiHandler.postDelayed(initialFallbackProbeRunnable, 140L)
        }

        // Frame 0 protection (including cold start / reboot via disk PNG snapshot cache)
        val snap = LockDockWidgetHostManager.getCachedSnapshot(context, widgetId)
        if (snap != null) {
            val now = SystemClock.uptimeMillis()
            transientGuardUntilUptimeMs = maxOf(transientGuardUntilUptimeMs, now + TRANSIENT_GUARD_MAX_MS)
            activateShield(snap)
            scheduleStabilizedVerification(delayMs = 240L, forceReschedule = true)
        } else {
            hideShieldImmediate()
            schedulePassiveBaselineCapture(delayMs = 260L)
        }

        applyOuterCornerOutline()
        requestLayout()
    }

    fun updateAlignmentConfig(
        heightDp: Int,
        scalePercent: Int,
        widthPercent: Int,
        radiusDp: Int,
        autoAlign: Boolean,
        trimDp: Int
    ) {
        val nextScale = (scalePercent / 100f).coerceIn(0.75f, 1f)
        val clampedRadius = radiusDp.coerceIn(
            WidgetCornerStyler.MIN_CORNER_RADIUS_DP,
            WidgetCornerStyler.MAX_CORNER_RADIUS_DP
        )
        val clampedTrim = trimDp.coerceIn(-12, 24)
        val scaleChanged = abs(nextScale - contentScale) > 0.005f
        val sizeInputsChanged = entryHeightDp != heightDp ||
            entryScalePercent != scalePercent ||
            globalWidthPercent != widthPercent
        val cropOrGeometryChanged = sizeInputsChanged ||
            autoAlignEdges != autoAlign ||
            extraTrimDp != clampedTrim ||
            cornerRadiusDp != clampedRadius

        entryHeightDp = heightDp
        entryScalePercent = scalePercent
        globalWidthPercent = widthPercent
        contentScale = nextScale
        cornerRadiusDp = clampedRadius
        autoAlignEdges = autoAlign
        extraTrimDp = clampedTrim

        if (sizeInputsChanged) {
            maybeReportCanonicalSizeOptions()
        }

        if (cropOrGeometryChanged) {
            invalidateSnapshotForGeometryChange()
        }

        applyOuterCornerOutline()
        if (scaleChanged) {
            requestLayout()
        } else {
            refreshTransformOnly()
        }
    }

    /**
     * Synchronously invoked BEFORE AppWidgetHostView.updateAppWidget(remoteViews) mutates
     * or clears the child hierarchy, raising the static snapshot shield on the exact same frame.
     */
    fun onBeforeHostWidgetUpdate() {
        if (appWidgetId < 0) return
        val now = SystemClock.uptimeMillis()
        transientGuardUntilUptimeMs = maxOf(transientGuardUntilUptimeMs, now + TRANSIENT_GUARD_MAX_MS)

        val cached: WidgetSnapshotEntry? = LockDockWidgetHostManager.getCachedSnapshot(context, appWidgetId)
        val snap: WidgetSnapshotEntry? = if (cached == null && hasResolvedInsets && width > 0 && height > 0) {
            val captured = captureLiveValidSnapshot(prev = null)
            if (captured != null) {
                LockDockWidgetHostManager.saveCachedSnapshot(context, appWidgetId, captured)
            }
            captured
        } else {
            cached
        }
        if (snap != null) {
            activateShield(snap)
        }
    }

    /**
     * Invoked right AFTER super.updateAppWidget(remoteViews) completes.
     */
    fun onAfterHostWidgetUpdate(isNullRemoteViews: Boolean) {
        if (hasResolvedInsets) {
            post { applyOuterCornerOutline() }
        } else {
            post {
                tryResolveAndCacheInsets()
                refreshTransformOnly()
            }
        }

        val now = SystemClock.uptimeMillis()
        if (isNullRemoteViews) {
            transientGuardUntilUptimeMs = maxOf(transientGuardUntilUptimeMs, now + TRANSIENT_GUARD_MAX_MS)
            if (shieldActive) {
                scheduleStabilizedVerification(delayMs = 260L, forceReschedule = false)
            }
        } else if (shieldActive) {
            scheduleStabilizedVerification(delayMs = 120L, forceReschedule = false)
        } else {
            schedulePassiveBaselineCapture(delayMs = 220L)
        }
    }

    /**
     * Captures Android 12+ RemoteViews AsyncApplyTask child inflation completion.
     */
    fun onHostViewContentMutated() {
        if (!hasResolvedInsets) {
            post {
                tryResolveAndCacheInsets()
                refreshTransformOnly()
            }
        } else {
            applyOuterCornerOutline()
        }
        if (shieldActive) {
            scheduleStabilizedVerification(delayMs = 110L, forceReschedule = false)
        } else {
            schedulePassiveBaselineCapture(delayMs = 220L)
        }
    }

    /**
     * Captures asynchronous ImageView / Icon bitmap decoding completion inside AppWidgetHostView.
     */
    fun onHostDescendantInvalidated() {
        if (!hasResolvedInsets) {
            uiHandler.removeCallbacks(initialFallbackProbeRunnable)
            uiHandler.postDelayed(initialFallbackProbeRunnable, 90L)
        }
        if (shieldActive) {
            scheduleStabilizedVerification(delayMs = 95L, forceReschedule = false)
        } else if (LockDockWidgetHostManager.getMemorySnapshot(appWidgetId) == null) {
            schedulePassiveBaselineCapture(delayMs = 180L)
        } else {
            schedulePassiveBaselineCapture(delayMs = 450L)
        }
    }

    /**
     * Called by LockScreenOverlayService.hideAllOverlays() right BEFORE rootContainer becomes GONE,
     * ensuring the latest crisp snapshot is already raised on top before the next screen wake.
     */
    fun prepareShieldForNextWake() {
        if (appWidgetId < 0) return
        fadeAnimator?.cancel()
        fadeAnimator = null

        val cached: WidgetSnapshotEntry? = LockDockWidgetHostManager.getCachedSnapshot(context, appWidgetId)
        val canCaptureLive = !shieldActive && isShown && hasResolvedInsets && width > 0 && height > 0
        val needsFresh = cached == null || cached.width != width || cached.height != height
        var fresh: WidgetSnapshotEntry? = null
        if (canCaptureLive && needsFresh) {
            fresh = captureLiveValidSnapshot(prev = cached)
            if (fresh != null) {
                LockDockWidgetHostManager.saveCachedSnapshot(context, appWidgetId, fresh)
            }
        }

        val ready = fresh ?: cached ?: return
        uiHandler.removeCallbacks(verifySnapshotRunnable)
        uiHandler.removeCallbacks(passiveBaselineRunnable)
        verifyPending = false
        verifyGeneration++
        activateShield(ready)
    }

    /**
     * Called on ACTION_SCREEN_ON and becameVisible to hold a ~680ms wake protection window
     * across delayed 3rd-party screen-on widget refreshes (such as 發票存摺).
     */
    fun engageWakeShield(windowMs: Long = DEFAULT_WAKE_WINDOW_MS) {
        if (appWidgetId < 0) return
        val now = SystemClock.uptimeMillis()
        shieldHoldUntilUptimeMs = maxOf(shieldHoldUntilUptimeMs, now + windowMs)
        transientGuardUntilUptimeMs = maxOf(
            transientGuardUntilUptimeMs,
            now + maxOf(windowMs + 1900L, TRANSIENT_GUARD_MAX_MS)
        )

        val snap = LockDockWidgetHostManager.getCachedSnapshot(context, appWidgetId)
        if (snap != null) {
            activateShield(snap)
            scheduleStabilizedVerification(delayMs = windowMs, forceReschedule = true)
        } else {
            schedulePassiveBaselineCapture(delayMs = 260L)
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (ev != null) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchDownX = ev.x
                    touchDownY = ev.y
                }
                MotionEvent.ACTION_MOVE -> {
                    if (shieldActive) {
                        val dx = ev.x - touchDownX
                        val dy = ev.y - touchDownY
                        val slopPx = WidgetCornerStyler.dpToPxFloat(context, 8f)
                        if ((dx * dx + dy * dy) > (slopPx * slopPx)) {
                            releaseShieldForScroll()
                        }
                    }
                }
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> {
                    if (!shieldActive) {
                        schedulePassiveBaselineCapture(delayMs = 450L)
                    }
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun activateShield(entry: WidgetSnapshotEntry) {
        if (entry.bitmap.isRecycled) return
        verifyGeneration++
        fadeAnimator?.cancel()
        fadeAnimator = null

        currentShieldOpaque = entry.opaqueRatio >= 0.92f
        shieldView.setSnapshot(entry.bitmap)
        shieldView.alpha = 1f
        if (shieldView.visibility != View.VISIBLE) {
            shieldView.visibility = View.VISIBLE
        }
        bringChildToFront(shieldView)
        if (!currentShieldOpaque) {
            hostView?.alpha = 0.01f
        } else {
            hostView?.alpha = 1f
        }
        shieldActive = true
    }

    private fun hideShieldImmediate() {
        verifyGeneration++
        fadeAnimator?.cancel()
        fadeAnimator = null
        shieldHoldUntilUptimeMs = 0L
        transientGuardUntilUptimeMs = 0L
        hostView?.alpha = 1f
        shieldView.visibility = View.GONE
        shieldView.alpha = 1f
        shieldActive = false
    }

    private fun releaseShieldForScroll() {
        uiHandler.removeCallbacks(verifySnapshotRunnable)
        verifyPending = false
        hideShieldImmediate()
    }

    private fun invalidateSnapshotForGeometryChange() {
        uiHandler.removeCallbacks(verifySnapshotRunnable)
        uiHandler.removeCallbacks(passiveBaselineRunnable)
        verifyPending = false
        LockDockWidgetHostManager.invalidateSnapshot(context, appWidgetId)
        hideShieldImmediate()
        schedulePassiveBaselineCapture(delayMs = 340L)
    }

    private fun scheduleStabilizedVerification(delayMs: Long, forceReschedule: Boolean) {
        val now = SystemClock.uptimeMillis()
        val effectiveTarget = maxOf(now + delayMs, shieldHoldUntilUptimeMs)
        val waitMs = (effectiveTarget - now).coerceAtLeast(32L)

        // Throttle continuous 60fps invalidations (e.g. loading ProgressBar) so verification isn't starved
        if (!forceReschedule && verifyPending && verifyScheduledTargetUptimeMs in now..(now + 190L)) {
            return
        }

        uiHandler.removeCallbacks(verifySnapshotRunnable)
        verifyPending = true
        verifyScheduledTargetUptimeMs = now + waitMs
        uiHandler.postDelayed(verifySnapshotRunnable, waitMs)
    }

    private fun schedulePassiveBaselineCapture(delayMs: Long) {
        if (shieldActive) return
        uiHandler.removeCallbacks(passiveBaselineRunnable)
        uiHandler.postDelayed(passiveBaselineRunnable, delayMs)
    }

    private fun performSnapshotVerificationStep() {
        if (!isAttachedToWindow || appWidgetId < 0) return
        if (!isShown || width <= 0 || height <= 0) {
            return
        }

        val now = SystemClock.uptimeMillis()
        if (shieldActive && now < shieldHoldUntilUptimeMs) {
            scheduleStabilizedVerification(
                delayMs = (shieldHoldUntilUptimeMs - now).coerceAtLeast(32L),
                forceReschedule = true
            )
            return
        }

        if (!hasResolvedInsets) {
            tryResolveAndCacheInsets()
            refreshTransformOnly()
            if (!hasResolvedInsets) {
                if (shieldActive && now < transientGuardUntilUptimeMs) {
                    scheduleStabilizedVerification(delayMs = 160L, forceReschedule = true)
                }
                return
            }
        }

        if (verifyInFlight) {
            if (shieldActive) {
                scheduleStabilizedVerification(delayMs = 110L, forceReschedule = true)
            }
            return
        }

        val capturedBmp = captureContainerSnapshotBitmap()
        if (capturedBmp == null) {
            if (shieldActive) {
                if (now < transientGuardUntilUptimeMs) {
                    scheduleStabilizedVerification(delayMs = 160L, forceReschedule = true)
                } else {
                    fadeOutShieldSmoothly()
                }
            }
            return
        }

        val gen = verifyGeneration
        val widgetIdSnapshot = appWidgetId
        val appCtx = context.applicationContext
        verifyInFlight = true

        LockDockWidgetHostManager.runOnSnapshotAnalyzer {
            val cand = runCatching {
                LockDockWidgetHostManager.buildSnapshotEntry(capturedBmp)
            }.getOrNull()
            val prev = LockDockWidgetHostManager.getCachedSnapshot(appCtx, widgetIdSnapshot)
            val renderable = cand != null && LockDockWidgetHostManager.isRenderableSnapshot(cand)
            val transient = if (cand == null) {
                prev != null
            } else {
                LockDockWidgetHostManager.isLikelyTransientLoadingFrame(prev, cand)
            }
            val visuallyDifferent = if (!renderable || cand == null) {
                false
            } else if (prev == null) {
                true
            } else {
                LockDockWidgetHostManager.hasVisualDifference(prev, cand)
            }

            uiHandler.post {
                verifyInFlight = false
                var keepBitmapAlive = false
                try {
                    if (gen != verifyGeneration || !isAttachedToWindow || appWidgetId != widgetIdSnapshot) {
                        return@post
                    }

                    val uiNow = SystemClock.uptimeMillis()
                    if (!shieldActive) {
                        if (renderable && cand != null && !transient) {
                            val shouldSave = prev == null ||
                                visuallyDifferent ||
                                (cand.width > prev.width || cand.height > prev.height)
                            if (shouldSave) {
                                keepBitmapAlive = true
                                LockDockWidgetHostManager.saveCachedSnapshot(context, widgetIdSnapshot, cand)
                            }
                        }
                        return@post
                    }

                    if (uiNow < shieldHoldUntilUptimeMs) {
                        scheduleStabilizedVerification(
                            delayMs = (shieldHoldUntilUptimeMs - uiNow).coerceAtLeast(32L),
                            forceReschedule = true
                        )
                        return@post
                    }

                    if ((transient || !renderable || cand == null) && uiNow < transientGuardUntilUptimeMs) {
                        // Still showing an incomplete / blank loading card -> hold static shield!
                        scheduleStabilizedVerification(delayMs = 180L, forceReschedule = true)
                        return@post
                    }

                    if (!renderable || cand == null) {
                        fadeOutShieldSmoothly()
                        return@post
                    }

                    if (!visuallyDifferent) {
                        // Identical content (e.g. same 發票載具條碼): upgrade resolution if needed,
                        // then silently hide shield on the next VSYNC with 0% pixel change and 0 flash!
                        val shouldSaveExact = prev == null ||
                            (cand.width >= prev.width && cand.height >= prev.height &&
                                (cand.width != prev.width || cand.height != prev.height))
                        if (shouldSaveExact) {
                            keepBitmapAlive = true
                            LockDockWidgetHostManager.saveCachedSnapshot(context, widgetIdSnapshot, cand)
                        }
                        hideShieldSilentlyOnNextVsync(gen)
                    } else {
                        // Real visual update -> persist new snapshot & smooth 150ms alpha crossfade!
                        keepBitmapAlive = true
                        LockDockWidgetHostManager.saveCachedSnapshot(context, widgetIdSnapshot, cand)
                        fadeOutShieldSmoothly()
                    }
                } finally {
                    if (!keepBitmapAlive && !capturedBmp.isRecycled) {
                        capturedBmp.recycle()
                    }
                }
            }
        }
    }

    private fun hideShieldSilentlyOnNextVsync(expectedGen: Int) {
        postOnAnimation {
            if (expectedGen == verifyGeneration && shieldActive) {
                fadeAnimator?.cancel()
                fadeAnimator = null
                shieldHoldUntilUptimeMs = 0L
                transientGuardUntilUptimeMs = 0L
                hostView?.alpha = 1f
                shieldView.visibility = View.GONE
                shieldView.alpha = 1f
                shieldActive = false
            }
        }
    }

    private fun fadeOutShieldSmoothly() {
        if (!shieldActive || shieldView.visibility != View.VISIBLE) {
            hideShieldImmediate()
            return
        }
        fadeAnimator?.cancel()
        val startAlpha = shieldView.alpha.coerceIn(0.05f, 1f)
        val opaqueMode = currentShieldOpaque
        if (opaqueMode) {
            hostView?.alpha = 1f
        }

        val anim = ValueAnimator.ofFloat(startAlpha, 0f).apply {
            duration = 150L
            interpolator = DecelerateInterpolator()
            addUpdateListener { va ->
                val a = (va.animatedValue as Float).coerceIn(0f, 1f)
                shieldView.alpha = a
                if (!opaqueMode) {
                    hostView?.alpha = (1f - a).coerceIn(0.01f, 1f)
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (fadeAnimator === animation) {
                        fadeAnimator = null
                    }
                    if (!cancelled) {
                        shieldHoldUntilUptimeMs = 0L
                        transientGuardUntilUptimeMs = 0L
                        hostView?.alpha = 1f
                        shieldView.visibility = View.GONE
                        shieldView.alpha = 1f
                        shieldActive = false
                    }
                }
            })
        }
        fadeAnimator = anim
        anim.start()
    }

    /**
     * Captures a container-sized ARGB_8888 Bitmap applying the exact same
     * translate(child.translationX, child.translationY) + scale(child.scaleX, child.scaleY)
     * transform used on screen -> 0-pixel discrepancy between shield and live widget.
     */
    private fun captureContainerSnapshotBitmap(): Bitmap? {
        val child = hostView ?: return null
        val w = width
        val h = height
        val virtW = child.width
        val virtH = child.height
        if (w <= 0 || h <= 0 || virtW <= 0 || virtH <= 0 || child.childCount == 0) {
            return null
        }
        applyChildTransform(child, w, h, virtW, virtH)
        return runCatching {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(bmp)
            canvas.save()
            canvas.translate(child.translationX, child.translationY)
            canvas.scale(child.scaleX, child.scaleY)
            child.draw(canvas)
            canvas.restore()
            bmp
        }.getOrNull()
    }

    private fun captureLiveValidSnapshot(prev: WidgetSnapshotEntry?): WidgetSnapshotEntry? {
        val bmp = captureContainerSnapshotBitmap() ?: return null
        val entry = runCatching { LockDockWidgetHostManager.buildSnapshotEntry(bmp) }.getOrNull()
        if (entry == null ||
            !LockDockWidgetHostManager.isRenderableSnapshot(entry) ||
            LockDockWidgetHostManager.isLikelyTransientLoadingFrame(prev, entry)
        ) {
            if (!bmp.isRecycled) bmp.recycle()
            return null
        }
        return entry
    }

    private fun applyOuterCornerOutline() {
        val outerPx = WidgetCornerStyler.dpToPxFloat(context, cornerRadiusDp.toFloat())
        WidgetCornerStyler.applyRoundRectOutline(this, outerPx)

        val child = hostView ?: return
        if (cornerRadiusDp == 0 && child.childCount > 0) {
            val rootChild = child.getChildAt(0)
            rootChild?.findViewById<View>(android.R.id.background)?.let { bg ->
                WidgetCornerStyler.applyRoundRectOutline(bg, 0f)
            }
            if (rootChild != null) {
                WidgetCornerStyler.applyRoundRectOutline(rootChild, 0f)
            }
        }
    }

    private fun refreshTransformOnly() {
        val child = hostView ?: return
        val w = width
        val h = height
        val virtW = child.width
        val virtH = child.height
        if (w <= 0 || h <= 0 || virtW <= 0 || virtH <= 0) return

        LockDockWidgetHostManager.getCachedInsets(context, appWidgetId)?.let { norm ->
            cachedInsets.set(norm.toPixelRect(virtW, virtH))
            hasResolvedInsets = true
        }
        applyOuterCornerOutline()
        applyChildTransform(child, w, h, virtW, virtH)
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!hasResolvedInsets) {
            uiHandler.removeCallbacks(initialFallbackProbeRunnable)
            uiHandler.postDelayed(initialFallbackProbeRunnable, 140L)
        }
        if (shieldActive) {
            val now = SystemClock.uptimeMillis()
            val remaining = (shieldHoldUntilUptimeMs - now).coerceAtLeast(110L)
            scheduleStabilizedVerification(delayMs = remaining, forceReschedule = false)
        } else if (LockDockWidgetHostManager.getMemorySnapshot(appWidgetId) == null) {
            schedulePassiveBaselineCapture(delayMs = 240L)
        }
    }

    override fun onDetachedFromWindow() {
        uiHandler.removeCallbacks(initialFallbackProbeRunnable)
        uiHandler.removeCallbacks(verifySnapshotRunnable)
        uiHandler.removeCallbacks(passiveBaselineRunnable)
        verifyPending = false
        fadeAnimator?.let { anim ->
            anim.cancel()
            fadeAnimator = null
            if (shieldActive) {
                shieldView.alpha = 1f
            }
        }
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val h = MeasureSpec.getSize(heightMeasureSpec).coerceAtLeast(1)
        setMeasuredDimension(w, h)

        shieldView.measure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY)
        )

        val child = hostView ?: return
        val virtW = (w / contentScale).roundToInt().coerceAtLeast(1)
        val virtH = (h / contentScale).roundToInt().coerceAtLeast(1)
        child.measure(
            MeasureSpec.makeMeasureSpec(virtW, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(virtH, MeasureSpec.EXACTLY)
        )
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val w = (right - left).coerceAtLeast(1)
        val h = (bottom - top).coerceAtLeast(1)

        if (lastLayoutW > 0 && lastLayoutH > 0 && (lastLayoutW != w || lastLayoutH != h)) {
            invalidateSnapshotForGeometryChange()
        }
        lastLayoutW = w
        lastLayoutH = h

        shieldView.layout(0, 0, w, h)

        val child = hostView ?: return
        val virtW = child.measuredWidth.coerceAtLeast(1)
        val virtH = child.measuredHeight.coerceAtLeast(1)
        child.layout(0, 0, virtW, virtH)

        maybeReportCanonicalSizeOptions()

        val existing = LockDockWidgetHostManager.getCachedInsets(context, appWidgetId)
        if (existing != null) {
            cachedInsets.set(existing.toPixelRect(virtW, virtH))
            hasResolvedInsets = true
            uiHandler.removeCallbacks(initialFallbackProbeRunnable)
        } else {
            tryResolveAndCacheInsets()
        }

        applyOuterCornerOutline()
        applyChildTransform(child, w, h, virtW, virtH)
    }

    /**
     * 這個小工具只佔整條寬度的一部分時（例如月曆右邊要放行程），回報給小工具的尺寸也跟著變窄，
     * 小工具才會選對版面。
     */
    fun setSizeWidthFactor(factor: Float) {
        val next = factor.coerceIn(0.2f, 1f)
        if (abs(next - sizeWidthFactor) < 0.005f) return
        sizeWidthFactor = next
        maybeReportCanonicalSizeOptions()
        requestLayout()
    }

    private fun maybeReportCanonicalSizeOptions() {
        val child = hostView ?: return
        if (appWidgetId < 0) return
        val (canonicalW, canonicalH) = LockDockWidgetHostManager.computeCanonicalWidgetSizeDp(
            context = context,
            heightDp = entryHeightDp,
            scalePercent = entryScalePercent,
            widthPercent = globalWidthPercent,
            widthFactor = sizeWidthFactor
        )
        val mgr = AppWidgetManager.getInstance(context.applicationContext)
        LockDockWidgetHostManager.applyWidgetSizeOptions(
            mgr = mgr,
            view = child,
            appWidgetId = appWidgetId,
            widthDp = canonicalW,
            heightDp = canonicalH
        )
    }

    private fun tryResolveAndCacheInsets() {
        val child = hostView ?: return
        val virtW = child.width
        val virtH = child.height
        if (virtW <= 0 || virtH <= 0 || child.childCount == 0) return

        val detected = detectVisualCardInsetsNormalized(child, virtW, virtH) ?: return
        LockDockWidgetHostManager.saveCachedInsets(context, appWidgetId, detected)
        cachedInsets.set(detected.toPixelRect(virtW, virtH))
        hasResolvedInsets = true
        uiHandler.removeCallbacks(initialFallbackProbeRunnable)
    }

    private fun applyChildTransform(
        child: AppWidgetHostView,
        containerW: Int,
        containerH: Int,
        virtW: Int,
        virtH: Int
    ) {
        val baseL = if (autoAlignEdges) cachedInsets.left else 0
        val baseT = if (autoAlignEdges) cachedInsets.top else 0
        val baseR = if (autoAlignEdges) cachedInsets.right else 0
        val baseB = if (autoAlignEdges) cachedInsets.bottom else 0

        val extraVirtPx = (WidgetCornerStyler.dpToPxFloat(context, extraTrimDp.toFloat()) / contentScale).roundToInt()
        val maxTrimX = virtW / 5
        val maxTrimY = virtH / 5
        val minTrimX = -(virtW / 8)

        val trimL = (baseL + extraVirtPx).coerceIn(minTrimX, maxTrimX)
        val trimR = (baseR + extraVirtPx).coerceIn(minTrimX, maxTrimX)
        val trimT = baseT.coerceIn(0, maxTrimY)
        val trimB = baseB.coerceIn(0, maxTrimY)

        val visibleW = (virtW - trimL - trimR).coerceAtLeast(1)
        val visibleH = (virtH - trimT - trimB).coerceAtLeast(1)

        val sx = containerW.toFloat() / visibleW.toFloat()
        val sy = containerH.toFloat() / visibleH.toFloat()

        child.pivotX = 0f
        child.pivotY = 0f
        child.scaleX = sx
        child.scaleY = sy
        child.translationX = -trimL * sx
        child.translationY = -trimT * sy
    }

    companion object {
        private const val SAMPLE_W = 360
        private const val SAMPLE_H = 180
        private const val DEFAULT_WAKE_WINDOW_MS = 680L
        private const val TRANSIENT_GUARD_MAX_MS = 2600L

        /**
         * Returns null if the widget has not drawn any visible pixels yet (maxAlpha < 40),
         * or NormalizedWidgetInsets once actual widget content is rendered.
         */
        private fun detectVisualCardInsetsNormalized(
            hostView: AppWidgetHostView,
            virtW: Int,
            virtH: Int
        ): NormalizedWidgetInsets? {
            if (virtW <= 0 || virtH <= 0) return null
            return runCatching {
                val bmp = Bitmap.createBitmap(SAMPLE_W, SAMPLE_H, Bitmap.Config.ARGB_8888)
                try {
                    bmp.eraseColor(Color.TRANSPARENT)
                    val canvas = Canvas(bmp)
                    canvas.save()
                    canvas.scale(SAMPLE_W.toFloat() / virtW.toFloat(), SAMPLE_H.toFloat() / virtH.toFloat())
                    hostView.draw(canvas)
                    canvas.restore()

                    val pixels = IntArray(SAMPLE_W * SAMPLE_H)
                    bmp.getPixels(pixels, 0, SAMPLE_W, 0, 0, SAMPLE_W, SAMPLE_H)

                    var maxAlpha = 0
                    for (px in pixels) {
                        val a = px ushr 24
                        if (a > maxAlpha) maxAlpha = a
                    }
                    if (maxAlpha < 40) {
                        return null
                    }

                    val threshold = if (maxAlpha >= 180) {
                        115
                    } else {
                        (maxAlpha * 0.55f).roundToInt().coerceAtLeast(32)
                    }

                    val yStart = (SAMPLE_H * 0.25f).roundToInt()
                    val yEnd = (SAMPLE_H * 0.62f).roundToInt()
                    val minVerticalHits = ((yEnd - yStart) * 0.30f).roundToInt().coerceAtLeast(6)
                    val maxScanX = (SAMPLE_W * 0.16f).roundToInt()

                    var leftSample = -1
                    for (x in 0..maxScanX) {
                        var hits = 0
                        for (y in yStart..yEnd) {
                            if ((pixels[y * SAMPLE_W + x] ushr 24) >= threshold) {
                                hits++
                                if (hits >= minVerticalHits) break
                            }
                        }
                        if (hits >= minVerticalHits) {
                            leftSample = x
                            break
                        }
                    }

                    var rightSample = -1
                    for (x in (SAMPLE_W - 1) downTo (SAMPLE_W - 1 - maxScanX)) {
                        var hits = 0
                        for (y in yStart..yEnd) {
                            if ((pixels[y * SAMPLE_W + x] ushr 24) >= threshold) {
                                hits++
                                if (hits >= minVerticalHits) break
                            }
                        }
                        if (hits >= minVerticalHits) {
                            rightSample = (SAMPLE_W - 1) - x
                            break
                        }
                    }

                    val xStart = (SAMPLE_W * 0.22f).roundToInt()
                    val xEnd = (SAMPLE_W * 0.70f).roundToInt()
                    val minHorizontalHits = ((xEnd - xStart) * 0.30f).roundToInt().coerceAtLeast(12)
                    val maxScanY = (SAMPLE_H * 0.18f).roundToInt()

                    var topSample = -1
                    for (y in 0..maxScanY) {
                        var hits = 0
                        val rowOffset = y * SAMPLE_W
                        for (x in xStart..xEnd) {
                            if ((pixels[rowOffset + x] ushr 24) >= threshold) {
                                hits++
                                if (hits >= minHorizontalHits) break
                            }
                        }
                        if (hits >= minHorizontalHits) {
                            topSample = y
                            break
                        }
                    }

                    var bottomSample = -1
                    for (y in (SAMPLE_H - 1) downTo (SAMPLE_H - 1 - maxScanY)) {
                        var hits = 0
                        val rowOffset = y * SAMPLE_W
                        for (x in xStart..xEnd) {
                            if ((pixels[rowOffset + x] ushr 24) >= threshold) {
                                hits++
                                if (hits >= minHorizontalHits) break
                            }
                        }
                        if (hits >= minHorizontalHits) {
                            bottomSample = (SAMPLE_H - 1) - y
                            break
                        }
                    }

                    val lRatio = if (leftSample >= 0 && rightSample >= 0) {
                        leftSample.toFloat() / SAMPLE_W
                    } else 0f
                    val rRatio = if (leftSample >= 0 && rightSample >= 0) {
                        rightSample.toFloat() / SAMPLE_W
                    } else 0f
                    val tRatio = if (topSample >= 0 && bottomSample >= 0) {
                        topSample.toFloat() / SAMPLE_H
                    } else 0f
                    val bRatio = if (topSample >= 0 && bottomSample >= 0) {
                        bottomSample.toFloat() / SAMPLE_H
                    } else 0f

                    NormalizedWidgetInsets(lRatio, tRatio, rRatio, bRatio)
                } finally {
                    bmp.recycle()
                }
            }.getOrNull()
        }
    }
}
