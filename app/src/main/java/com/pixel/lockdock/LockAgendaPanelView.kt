package com.pixel.lockdock

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * KM 行事曆同款的行程清單（時鐘右邊、或月曆右邊）。
 * LockDock 自己讀手機行事曆畫的，可以上下滑，點行程解鎖後打開那個行程，點「＋」新增行程。
 */
class LockAgendaPanelView(context: Context) : FrameLayout(context) {

    private val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        overScrollMode = View.OVER_SCROLL_NEVER
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(10))
    }
    private val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val addButton = TextView(context).apply {
        text = "+"
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        typeface = Typeface.DEFAULT_BOLD
        includeFontPadding = false
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ACCENT)
        }
        contentDescription = "新增行程"
        setOnClickListener { openInsert() }
    }

    private var lastRows: List<CalendarAgendaRow>? = null
    private var lastHasPermission: Boolean? = null
    private var radiusDp: Int = -1

    init {
        setPadding(dp(9), dp(6), dp(7), dp(4))
        scroll.addView(list, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(
            addButton,
            LayoutParams(dp(20), dp(20), Gravity.TOP or Gravity.END)
        )
        setCornerRadiusDp(WidgetCornerStyler.DEFAULT_CORNER_RADIUS_DP)
    }

    fun setCornerRadiusDp(radius: Int) {
        if (radius == radiusDp) return
        radiusDp = radius
        background = WidgetCornerStyler.createGlassDrawable(
            context = context,
            radiusDp = radius,
            fillColor = Color.argb(150, 34, 36, 42),
            strokeColor = Color.argb(38, 255, 255, 255)
        )
    }

    /** 內容一樣就不重畫（也不會跳回最上面） */
    fun bind(rows: List<CalendarAgendaRow>, hasPermission: Boolean) {
        if (rows == lastRows && hasPermission == lastHasPermission) return
        val sameFirstDay = lastRows?.firstOrNull() == rows.firstOrNull()
        val keepScrollY = if (sameFirstDay) scroll.scrollY else 0
        lastRows = rows
        lastHasPermission = hasPermission

        list.removeAllViews()
        if (!hasPermission) {
            list.addView(messageView("點這裡授權「日曆」\n就能在鎖定畫面看到行程") { openLockDock() })
        } else if (rows.isEmpty()) {
            list.addView(messageView("近期沒有行程 🎉", null))
        } else {
            var headerIndex = 0
            rows.forEach { row ->
                if (row.isHeader) {
                    list.addView(headerView(row, isFirst = headerIndex == 0))
                    headerIndex++
                } else {
                    list.addView(eventView(row))
                }
            }
        }
        scroll.post { scroll.scrollTo(0, keepScrollY) }
    }

    private fun headerView(row: CalendarAgendaRow, isFirst: Boolean): TextView {
        val text = SpannableStringBuilder().apply {
            append(row.headerDow)
            setSpan(ForegroundColorSpan(Color.argb(235, 226, 228, 232)), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            val start = length
            append(row.headerDayNum)
            setSpan(ForegroundColorSpan(ACCENT), start, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return TextView(context).apply {
            setText(text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isFirst) 13.5f else 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            // 第一列右邊留給「＋」
            setPadding(0, if (isFirst) dp(2) else dp(7), dp(24), dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
    }

    private fun eventView(row: CalendarAgendaRow): View {
        val rowLayout = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(3))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val bar = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(2).toFloat()
                setColor(row.colorInt)
            }
        }
        rowLayout.addView(
            bar,
            LinearLayout.LayoutParams(dp(3), LinearLayout.LayoutParams.MATCH_PARENT).apply {
                marginEnd = dp(6)
            }
        )
        val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(context).apply {
            text = row.title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(context).apply {
            text = row.timeLabel
            setTextColor(Color.argb(220, 180, 184, 191))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        })
        rowLayout.addView(
            texts,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        if (row.eventId >= 0) {
            rowLayout.isClickable = true
            rowLayout.setOnClickListener { openEvent(row) }
        }
        return rowLayout
    }

    private fun messageView(message: String, onClick: (() -> Unit)?): TextView =
        TextView(context).apply {
            text = message
            setTextColor(Color.argb(225, 214, 218, 224))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), dp(24), dp(4))
            if (onClick != null) setOnClickListener { onClick() }
        }

    private fun openEvent(row: CalendarAgendaRow) {
        launch(Intent(context, LockLaunchActivity::class.java).apply {
            putExtra(LockLaunchActivity.EXTRA_OPEN_CALENDAR_EVENT, true)
            putExtra(LockLaunchActivity.EXTRA_CALENDAR_EVENT_ID, row.eventId)
            putExtra(LockLaunchActivity.EXTRA_CALENDAR_BEGIN_MS, row.beginMillis)
        })
    }

    private fun openInsert() {
        launch(Intent(context, LockLaunchActivity::class.java).apply {
            putExtra(LockLaunchActivity.EXTRA_OPEN_CALENDAR_INSERT, true)
        })
    }

    private fun openLockDock() {
        launch(Intent(context, LockLaunchActivity::class.java).apply {
            putExtra(LockLaunchActivity.EXTRA_TARGET_PACKAGE, context.packageName)
        })
    }

    private fun launch(intent: Intent) {
        DeviceStateHelper.vibrateClick(context)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        runCatching { context.startActivity(intent) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    companion object {
        /** KM 行事曆的橘紅色（日期數字與「＋」） */
        private val ACCENT = Color.rgb(232, 124, 86)
    }
}
