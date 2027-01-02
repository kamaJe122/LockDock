package com.pixel.lockdock

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

data class NormalizedWidgetInsets(
    val leftRatio: Float,
    val topRatio: Float,
    val rightRatio: Float,
    val bottomRatio: Float
) {
    fun toPixelRect(virtW: Int, virtH: Int): Rect {
        return Rect(
            (leftRatio * virtW).roundToInt(),
            (topRatio * virtH).roundToInt(),
            (rightRatio * virtW).roundToInt(),
            (bottomRatio * virtH).roundToInt()
        )
    }
}

/**
 * Container-aligned ARGB_8888 snapshot + 120x60 bilinear pixel signature for zero-flicker
 * static image shielding and background visual diffing.
 */
data class WidgetSnapshotEntry(
    val bitmap: Bitmap,
    val signature: IntArray,
    val visibleRatio: Float,
    val edgeContrast: Float,
    val opaqueRatio: Float = 1f
) {
    val width: Int get() = bitmap.width
    val height: Int get() = bitmap.height

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WidgetSnapshotEntry) return false
        return bitmap === other.bitmap &&
            visibleRatio == other.visibleRatio &&
            edgeContrast == other.edgeContrast &&
            opaqueRatio == other.opaqueRatio &&
            signature.contentEquals(other.signature)
    }

    override fun hashCode(): Int {
        var result = System.identityHashCode(bitmap)
        result = 31 * result + signature.contentHashCode()
        result = 31 * result + visibleRatio.hashCode()
        result = 31 * result + edgeContrast.hashCode()
        result = 31 * result + opaqueRatio.hashCode()
        return result
    }
}

class LockDockHostView(context: Context) : AppWidgetHostView(context) {
    private var targetCornerRadiusPx: Float = 0f

    init {
        setPadding(0, 0, 0, 0)
    }

    fun setTargetCornerRadiusPx(radiusPx: Float) {
        targetCornerRadiusPx = radiusPx
        if (parent !is AlignedHostedWidgetContainer) {
            WidgetCornerStyler.applyToHostViewContent(this, radiusPx)
        }
    }

    /**
     * The framework adds its default 8dp padding here, and updateAppWidget() below removes it again.
     * Measuring card insets in between cached that padding as "transparent margin", so the next
     * widget update cropped 8dp of real content off every edge.
     */
    override fun setAppWidget(appWidgetId: Int, info: AppWidgetProviderInfo?) {
        super.setAppWidget(appWidgetId, info)
        setPadding(0, 0, 0, 0)
    }

    override fun updateAppWidget(remoteViews: RemoteViews?) {
        val preParent = parent as? AlignedHostedWidgetContainer
        preParent?.onBeforeHostWidgetUpdate()
        super.updateAppWidget(remoteViews)
        setPadding(0, 0, 0, 0)
        val alignedParent = (parent as? AlignedHostedWidgetContainer) ?: preParent
        if (alignedParent != null) {
            alignedParent.onAfterHostWidgetUpdate(remoteViews == null)
        } else {
            WidgetCornerStyler.applyToHostViewContent(this, targetCornerRadiusPx)
        }
    }

    override fun onViewAdded(child: View?) {
        super.onViewAdded(child)
        (parent as? AlignedHostedWidgetContainer)?.onHostViewContentMutated()
    }

    override fun onDescendantInvalidated(child: View, target: View) {
        super.onDescendantInvalidated(child, target)
        (parent as? AlignedHostedWidgetContainer)?.onHostDescendantInvalidated()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed && parent !is AlignedHostedWidgetContainer) {
            WidgetCornerStyler.applyToHostViewContent(this, targetCornerRadiusPx)
        }
    }
}

private class LockDockAppWidgetHost(context: Context, hostId: Int) : AppWidgetHost(context, hostId) {
    override fun onCreateView(
        context: Context,
        appWidgetId: Int,
        appWidget: AppWidgetProviderInfo?
    ): AppWidgetHostView {
        return LockDockHostView(context)
    }
}

data class SystemWidgetCandidate(
    val info: AppWidgetProviderInfo,
    val appLabel: String,
    val widgetLabel: String,
    val packageName: String,
    val cellBadge: String
)

/**
 * Shared singleton AppWidgetHost manager ensuring 100% of installed widgets
 * (including 5x2 widgets like KM 桌面行事曆小工具 and 發票存摺) can be bound, cached,
 * and displayed with zero redundant updateAppWidgetOptions reloads, zero inset jumps,
 * and zero barcode loading flashes via RAM + disk PNG snapshot shielding.
 */
object LockDockWidgetHostManager {

    const val HOST_ID = 2026
    const val SNAPSHOT_SIG_W = 120
    const val SNAPSHOT_SIG_H = 60
    private const val SNAPSHOT_SIG_LEN = SNAPSHOT_SIG_W * SNAPSHOT_SIG_H
    private const val CACHE_PREFS = "lockdock_widget_host_cache"
    private const val SNAPSHOT_DIR_NAME = "widget_snapshots"
    private const val KEY_INSETS_VERSION = "insets_version"
    /** Bump when the way insets are measured changes, so stored values are measured again. */
    private const val INSETS_VERSION = 2
    /** Light/dark mode the stored snapshots were drawn in. */
    private const val KEY_SNAPSHOT_NIGHT_MODE = "snapshot_night_mode"

    @Volatile
    private var sharedHost: AppWidgetHost? = null
    @Volatile
    private var listening = false

    private val lastSentSizeByWidgetId = ConcurrentHashMap<Int, Pair<Int, Int>>()
    private val cachedInsetsByWidgetId = ConcurrentHashMap<Int, NormalizedWidgetInsets>()
    private val snapshotCacheByWidgetId = ConcurrentHashMap<Int, WidgetSnapshotEntry>()

    private val snapshotAnalyzerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LockDock-SnapshotDiff").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private val snapshotDiskExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LockDock-SnapshotDisk").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 2
        }
    }

    fun runOnSnapshotAnalyzer(task: () -> Unit) {
        runCatching { snapshotAnalyzerExecutor.execute(task) }
    }

    private fun getSnapshotDir(context: Context): File {
        return File(context.applicationContext.filesDir, SNAPSHOT_DIR_NAME).apply {
            if (!exists()) mkdirs()
        }
    }

    private fun getSnapshotFile(context: Context, appWidgetId: Int): File {
        return File(getSnapshotDir(context), "snap_$appWidgetId.png")
    }

    fun buildSnapshotEntry(bitmap: Bitmap): WidgetSnapshotEntry {
        val scaled = if (bitmap.width == SNAPSHOT_SIG_W && bitmap.height == SNAPSHOT_SIG_H) {
            bitmap
        } else {
            Bitmap.createScaledBitmap(bitmap, SNAPSHOT_SIG_W, SNAPSHOT_SIG_H, true)
        }
        val sig = IntArray(SNAPSHOT_SIG_LEN)
        try {
            scaled.getPixels(sig, 0, SNAPSHOT_SIG_W, 0, 0, SNAPSHOT_SIG_W, SNAPSHOT_SIG_H)
        } finally {
            if (scaled !== bitmap) {
                scaled.recycle()
            }
        }

        var visibleCount = 0
        var opaqueCount = 0
        for (px in sig) {
            val a = px ushr 24
            if (a >= 32) visibleCount++
            if (a >= 245) opaqueCount++
        }
        val visibleRatio = visibleCount.toFloat() / SNAPSHOT_SIG_LEN.toFloat()
        val opaqueRatio = opaqueCount.toFloat() / SNAPSHOT_SIG_LEN.toFloat()

        // Measure interior horizontal edge contrast (excluding outer card frame borders)
        val xStart = 10
        val xEnd = SNAPSHOT_SIG_W - 10
        val yStart = 8
        val yEnd = SNAPSHOT_SIG_H - 8
        var contrastSum = 0L
        var pairCount = 0
        for (y in yStart until yEnd) {
            val rowOffset = y * SNAPSHOT_SIG_W
            var prevPx = sig[rowOffset + xStart - 1]
            var prevLum = effectivePixelLuma(prevPx)
            var prevAlpha = (prevPx ushr 24) and 0xFF
            for (x in xStart until xEnd) {
                val curPx = sig[rowOffset + x]
                val curLum = effectivePixelLuma(curPx)
                val curAlpha = (curPx ushr 24) and 0xFF
                val lumDelta = abs(curLum - prevLum)
                val alphaDelta = abs(curAlpha - prevAlpha) shr 1
                contrastSum += maxOf(lumDelta, alphaDelta)
                pairCount++
                prevLum = curLum
                prevAlpha = curAlpha
            }
        }
        val edgeContrast = if (pairCount > 0 && visibleRatio >= 0.05f) {
            contrastSum.toFloat() / pairCount.toFloat()
        } else {
            0f
        }

        return WidgetSnapshotEntry(
            bitmap = bitmap,
            signature = sig,
            visibleRatio = visibleRatio,
            edgeContrast = edgeContrast,
            opaqueRatio = opaqueRatio
        )
    }

    private fun effectivePixelLuma(px: Int): Int {
        val a = (px ushr 24) and 0xFF
        if (a == 0) return 128
        val r = (px ushr 16) and 0xFF
        val g = (px ushr 8) and 0xFF
        val b = px and 0xFF
        val luma = (77 * r + 150 * g + 29 * b) shr 8
        return if (a >= 255) {
            luma
        } else {
            128 + (((luma - 128) * a) / 255)
        }
    }

    fun isRenderableSnapshot(entry: WidgetSnapshotEntry): Boolean {
        return !entry.bitmap.isRecycled &&
            entry.width > 0 &&
            entry.height > 0 &&
            entry.visibleRatio >= 0.05f
    }

    /**
     * Detects incomplete / blank loading placeholder frames (e.g., 發票存摺 dropping from
     * a high-contrast barcode with edgeContrast > 12 down to a blank loading card < 2.2,
     * or an uninflated near-transparent RemoteViews frame).
     */
    fun isLikelyTransientLoadingFrame(
        prev: WidgetSnapshotEntry?,
        cand: WidgetSnapshotEntry
    ): Boolean {
        if (cand.visibleRatio < 0.05f) {
            return prev != null && prev.visibleRatio >= 0.12f
        }
        if (prev == null) return false
        if (prev.visibleRatio > 0.45f && cand.visibleRatio < 0.12f) {
            return true
        }
        if (prev.edgeContrast > 12f && cand.edgeContrast < 2.2f) {
            return true
        }
        return false
    }

    /**
     * Compares two 120x60 bilinear signatures while ignoring minor sub-pixel / anti-aliasing
     * noise, returning true only when actual visible widget content has changed.
     */
    fun hasVisualDifference(
        old: WidgetSnapshotEntry,
        new: WidgetSnapshotEntry
    ): Boolean {
        val s1 = old.signature
        val s2 = new.signature
        if (s1.size != s2.size || s1.isEmpty()) return true

        var noticeablePixels = 0
        var strongPixels = 0
        var totalDelta = 0L

        for (i in s1.indices) {
            val p1 = s1[i]
            val p2 = s2[i]
            if (p1 == p2) continue

            val a1 = (p1 ushr 24) and 0xFF
            val a2 = (p2 ushr 24) and 0xFF
            if (a1 < 16 && a2 < 16) continue

            val maxA = maxOf(a1, a2)
            val da = abs(a1 - a2)
            val dr = (abs(((p1 ushr 16) and 0xFF) - ((p2 ushr 16) and 0xFF)) * maxA) / 255
            val dg = (abs(((p1 ushr 8) and 0xFF) - ((p2 ushr 8) and 0xFF)) * maxA) / 255
            val db = (abs((p1 and 0xFF) - (p2 and 0xFF)) * maxA) / 255
            val delta = maxOf(da, maxOf(dr, maxOf(dg, db)))

            if (delta <= 22) continue

            totalDelta += delta
            if (delta > 28) noticeablePixels++
            if (delta > 68) strongPixels++
        }

        val meanDelta = totalDelta.toFloat() / s1.size.toFloat()
        return strongPixels >= 12 || noticeablePixels >= 32 || meanDelta > 1.35f
    }

    fun getMemorySnapshot(appWidgetId: Int): WidgetSnapshotEntry? {
        if (appWidgetId < 0) return null
        val entry = snapshotCacheByWidgetId[appWidgetId] ?: return null
        return if (!entry.bitmap.isRecycled) entry else null
    }

    fun getCachedSnapshot(context: Context, appWidgetId: Int): WidgetSnapshotEntry? {
        if (appWidgetId < 0) return null
        snapshotCacheByWidgetId[appWidgetId]?.let { existing ->
            if (!existing.bitmap.isRecycled) return existing
        }
        val file = getSnapshotFile(context, appWidgetId)
        if (!file.exists() || file.length() <= 0L) return null

        val decoded = runCatching {
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeFile(file.absolutePath, opts)
        }.getOrNull() ?: run {
            runCatching { file.delete() }
            return null
        }

        val entry = runCatching { buildSnapshotEntry(decoded) }.getOrNull() ?: return null
        if (!isRenderableSnapshot(entry)) {
            runCatching { file.delete() }
            return null
        }
        snapshotCacheByWidgetId.putIfAbsent(appWidgetId, entry)
        return snapshotCacheByWidgetId[appWidgetId] ?: entry
    }

    fun saveCachedSnapshot(
        context: Context,
        appWidgetId: Int,
        entry: WidgetSnapshotEntry,
        persistToDisk: Boolean = true
    ) {
        if (appWidgetId < 0 || !isRenderableSnapshot(entry)) return
        snapshotCacheByWidgetId[appWidgetId] = entry
        if (!persistToDisk) return

        val appCtx = context.applicationContext
        runCatching {
            snapshotDiskExecutor.execute {
                if (snapshotCacheByWidgetId[appWidgetId] !== entry) return@execute
                runCatching {
                    val target = getSnapshotFile(appCtx, appWidgetId)
                    val tmp = File(target.parentFile, "${target.name}.tmp")
                    FileOutputStream(tmp).use { out ->
                        entry.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                        out.flush()
                    }
                    if (snapshotCacheByWidgetId[appWidgetId] === entry && !entry.bitmap.isRecycled) {
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    } else {
                        tmp.delete()
                    }
                }
            }
        }
    }

    fun invalidateSnapshot(context: Context, appWidgetId: Int) {
        if (appWidgetId < 0) return
        snapshotCacheByWidgetId.remove(appWidgetId)
        val appCtx = context.applicationContext
        val target = getSnapshotFile(appCtx, appWidgetId)
        runCatching { target.delete() }
        runCatching {
            snapshotDiskExecutor.execute {
                if (!snapshotCacheByWidgetId.containsKey(appWidgetId)) {
                    runCatching { target.delete() }
                    runCatching { File(target.parentFile, "${target.name}.tmp").delete() }
                }
            }
        }
    }

    fun getHost(context: Context): AppWidgetHost {
        val appCtx = context.applicationContext
        val existing = sharedHost
        if (existing != null) {
            ensureListening(existing)
            return existing
        }
        return synchronized(this) {
            val again = sharedHost
            if (again != null) {
                ensureListening(again)
                again
            } else {
                discardOutdatedInsets(appCtx)
                discardSnapshotsFromOtherTheme(appCtx, nightModeOf(appCtx.resources.configuration))
                val created = LockDockAppWidgetHost(appCtx, HOST_ID)
                ensureListening(created)
                sharedHost = created
                created
            }
        }
    }

    /** Drops insets measured by older versions, and the snapshots that were cropped with them. */
    private fun discardOutdatedInsets(appCtx: Context) {
        val prefs = appCtx.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_INSETS_VERSION, 1) >= INSETS_VERSION) return
        val editor = prefs.edit()
        prefs.all.keys
            .filter { it.startsWith("insets_") }
            .forEach { editor.remove(it) }
        editor.putInt(KEY_INSETS_VERSION, INSETS_VERSION).apply()
        cachedInsetsByWidgetId.clear()
        snapshotCacheByWidgetId.clear()
        runCatching { getSnapshotDir(appCtx).listFiles()?.forEach { it.delete() } }
    }

    fun nightModeOf(config: Configuration): Int = config.uiMode and Configuration.UI_MODE_NIGHT_MASK

    /**
     * Snapshots are plain pictures, so one taken in light mode would cover a dark widget on the next
     * wake (white card first, then black). Drops them all when the system theme is no longer the one
     * they were drawn in, including a change that happened while LockDock was not running.
     */
    fun discardSnapshotsFromOtherTheme(context: Context, nightMode: Int) {
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        if (prefs.getInt(KEY_SNAPSHOT_NIGHT_MODE, -1) == nightMode) return
        prefs.edit().putInt(KEY_SNAPSHOT_NIGHT_MODE, nightMode).apply()
        snapshotCacheByWidgetId.clear()
        val deleteAll = { getSnapshotDir(appCtx).listFiles()?.forEach { it.delete() } }
        runCatching { deleteAll() }
        // Again behind any write already queued; snapshots of the new theme are queued after this.
        runCatching { snapshotDiskExecutor.execute { runCatching { deleteAll() } } }
    }

    private fun ensureListening(host: AppWidgetHost) {
        if (!listening) {
            runCatching {
                host.startListening()
                listening = true
            }
        }
    }

    fun computeCanonicalWidgetSizeDp(
        context: Context,
        heightDp: Int,
        scalePercent: Int,
        widthPercent: Int,
        /** 1 = 佔滿整條寬度；右邊要放行程時只佔一部分（例如 0.53） */
        widthFactor: Float = 1f
    ): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val density = dm.density.coerceAtLeast(1f)
        val screenWidthDp = dm.widthPixels / density
        val scale = (scalePercent / 100f).coerceIn(0.75f, 1f)
        val wFraction = widthPercent.coerceIn(
            WidgetCornerStyler.MIN_WIDTH_PERCENT,
            WidgetCornerStyler.MAX_WIDTH_PERCENT
        ) / 100f
        val factor = widthFactor.coerceIn(0.2f, 1f)
        val minW = (390 * factor).roundToInt().coerceAtLeast(120)
        val wDp = ((screenWidthDp * wFraction * factor) / scale).roundToInt().coerceIn(minW, 520)
        val hDp = (heightDp / scale).roundToInt().coerceIn(80, 420)
        return wDp to hDp
    }

    fun getCachedInsets(context: Context, appWidgetId: Int): NormalizedWidgetInsets? {
        if (appWidgetId < 0) return null
        cachedInsetsByWidgetId[appWidgetId]?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("insets_$appWidgetId", null) ?: return null
        val parts = raw.split(',')
        if (parts.size != 4) return null
        val parsed = runCatching {
            NormalizedWidgetInsets(
                leftRatio = parts[0].toFloat().coerceIn(0f, 0.25f),
                topRatio = parts[1].toFloat().coerceIn(0f, 0.25f),
                rightRatio = parts[2].toFloat().coerceIn(0f, 0.25f),
                bottomRatio = parts[3].toFloat().coerceIn(0f, 0.25f)
            )
        }.getOrNull() ?: return null
        cachedInsetsByWidgetId[appWidgetId] = parsed
        return parsed
    }

    fun saveCachedInsets(context: Context, appWidgetId: Int, insets: NormalizedWidgetInsets) {
        if (appWidgetId < 0) return
        cachedInsetsByWidgetId[appWidgetId] = insets
        val raw = "${insets.leftRatio},${insets.topRatio},${insets.rightRatio},${insets.bottomRatio}"
        context.applicationContext
            .getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("insets_$appWidgetId", raw)
            .apply()
    }

    fun clearWidgetCache(context: Context, appWidgetId: Int) {
        lastSentSizeByWidgetId.remove(appWidgetId)
        cachedInsetsByWidgetId.remove(appWidgetId)
        invalidateSnapshot(context, appWidgetId)
        context.applicationContext
            .getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove("size_$appWidgetId")
            .remove("insets_$appWidgetId")
            .apply()
    }

    private fun getLastSentSize(
        context: Context,
        mgr: AppWidgetManager,
        appWidgetId: Int
    ): Pair<Int, Int>? {
        lastSentSizeByWidgetId[appWidgetId]?.let { return it }
        val prefs = context.applicationContext.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString("size_$appWidgetId", null)
        if (raw != null) {
            val parts = raw.split('x')
            if (parts.size == 2) {
                val w = parts[0].toIntOrNull()
                val h = parts[1].toIntOrNull()
                if (w != null && h != null) {
                    val pair = w to h
                    lastSentSizeByWidgetId[appWidgetId] = pair
                    return pair
                }
            }
        }
        val existingOpts = runCatching { mgr.getAppWidgetOptions(appWidgetId) }.getOrNull()
        if (existingOpts != null) {
            val minW = existingOpts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, -1)
            val minH = existingOpts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, -1)
            if (minW > 0 && minH > 0) {
                val pair = minW to minH
                lastSentSizeByWidgetId[appWidgetId] = pair
                return pair
            }
        }
        return null
    }

    private fun recordSentSize(context: Context, appWidgetId: Int, w: Int, h: Int) {
        lastSentSizeByWidgetId[appWidgetId] = w to h
        context.applicationContext
            .getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("size_$appWidgetId", "${w}x${h}")
            .apply()
    }

    fun loadAllInstalledWidgets(context: Context): List<SystemWidgetCandidate> {
        val pm = context.packageManager
        val mgr = AppWidgetManager.getInstance(context)
        val rawProviders = LinkedHashMap<String, AppWidgetProviderInfo>()

        runCatching {
            mgr.getInstalledProvidersForProfile(Process.myUserHandle()).forEach { info ->
                rawProviders[info.provider.flattenToString()] = info
            }
        }
        runCatching {
            mgr.installedProviders.forEach { info ->
                rawProviders.putIfAbsent(info.provider.flattenToString(), info)
            }
        }

        val density = context.resources.displayMetrics.density.coerceAtLeast(1f)

        return rawProviders.values
            .filter { it.provider.packageName != context.packageName }
            .map { info ->
                val pkg = info.provider.packageName
                val appLabel = runCatching {
                    val appInfo = pm.getApplicationInfo(pkg, 0)
                    pm.getApplicationLabel(appInfo).toString().trim()
                }.getOrDefault(pkg)

                val widgetLabel = runCatching {
                    info.loadLabel(pm)?.toString()?.trim().orEmpty()
                }.getOrDefault("").ifBlank { appLabel }

                val cellsW = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.targetCellWidth > 0) {
                    info.targetCellWidth
                } else {
                    (((info.minWidth / density) + 30f) / 70f).roundToInt().coerceIn(1, 5)
                }
                val cellsH = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.targetCellHeight > 0) {
                    info.targetCellHeight
                } else {
                    (((info.minHeight / density) + 30f) / 70f).roundToInt().coerceIn(1, 5)
                }

                SystemWidgetCandidate(
                    info = info,
                    appLabel = appLabel,
                    widgetLabel = widgetLabel,
                    packageName = pkg,
                    cellBadge = "${cellsW}×${cellsH}"
                )
            }
            .sortedWith(
                compareByDescending<SystemWidgetCandidate> {
                    val key = "${it.appLabel} ${it.widgetLabel} ${it.packageName}".lowercase()
                    key.contains("km") || key.contains("行事曆") || key.contains("月曆")
                }.thenBy { it.appLabel.lowercase() }
                    .thenBy { it.widgetLabel.lowercase() }
            )
    }

    fun createConfiguredHostView(
        context: Context,
        appWidgetId: Int,
        heightDp: Int,
        virtualWidthDp: Int = 420
    ): AppWidgetHostView? {
        if (appWidgetId < 0) return null
        val appCtx = context.applicationContext
        val mgr = AppWidgetManager.getInstance(appCtx)
        val info = mgr.getAppWidgetInfo(appWidgetId) ?: return null
        val host = getHost(appCtx)
        return try {
            val view = host.createView(appCtx, appWidgetId, info)
            view.setAppWidget(appWidgetId, info)
            applyWidgetSizeOptions(mgr, view, appWidgetId, virtualWidthDp, heightDp)
            view
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Strictly deduplicated per appWidgetId: never calls updateAppWidgetSize() or
     * mgr.updateAppWidgetOptions() when the widget's dp dimensions have not changed,
     * preventing 3rd-party widgets (such as 發票存摺) from re-triggering their loading state.
     */
    fun applyWidgetSizeOptions(
        mgr: AppWidgetManager,
        view: AppWidgetHostView,
        appWidgetId: Int,
        widthDp: Int,
        heightDp: Int
    ) {
        if (appWidgetId < 0) return
        val w = widthDp.coerceIn(240, 520)
        val h = heightDp.coerceIn(80, 420)
        val appCtx = view.context.applicationContext

        val last = getLastSentSize(appCtx, mgr, appWidgetId)
        if (last != null && abs(last.first - w) < 4 && abs(last.second - h) < 4) {
            return
        }
        recordSentSize(appCtx, appWidgetId, w, h)

        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                view.updateAppWidgetSize(
                    Bundle(),
                    listOf(SizeF(w.toFloat(), h.toFloat()))
                )
            } else {
                val opts = Bundle().apply {
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, w)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, w)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, h)
                    putInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, h)
                }
                mgr.updateAppWidgetOptions(appWidgetId, opts)
            }
        }
    }
}
