package com.oanda.litechart.ainews

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CoroutineScope
import java.util.Locale

internal sealed class StoryFeedRow {
    abstract val key: String
    data class Story(val story: NewsStory, val isTv: Boolean, val isDetailLoading: Boolean, val isSummaryLoading: Boolean) : StoryFeedRow() {
        override val key: String = story.storyId
    }
    data class LoadMore(val label: String, val loading: Boolean) : StoryFeedRow() {
        override val key: String = "__load_more_stories__"
    }
}

internal sealed class IdeaFeedRow {
    abstract val key: String
    data class Idea(val idea: TradingViewIdea, val isDetailLoading: Boolean) : IdeaFeedRow() {
        override val key: String = idea.ideaId
    }
    data class LoadMore(val label: String, val loading: Boolean) : IdeaFeedRow() {
        override val key: String = "__load_more_ideas__"
    }
}

internal data class CalendarFeedRow(
    val event: CalendarEvent,
    val expanded: Boolean,
    val isNextUpcoming: Boolean
)

internal object AiFeedTheme {
    const val BG_CARD = "#1A2332"
    const val BG_SUBCARD = "#121926"
    const val STROKE = "#2B384C"
    const val DIVIDER = "#222E40"
    const val ACCENT = "#E6D4AC"
    const val TEXT_PRIMARY = "#F3F4F6"
    const val TEXT_SECONDARY = "#CBD5E1"
    const val TEXT_MUTED = "#8E9BB0"
    const val BULL_GREEN = "#34D399"
    const val BEAR_RED = "#F87171"
    const val AMBER_MED = "#F59E0B"
    const val BLUE_LOW = "#60A5FA"
    const val RED_HIGH = "#EF4444"
    const val OK_BG = "#112922"
    const val ERR_BG = "#2C1619"
    const val WARN_BG = "#2A2213"

    fun dp(activity: Activity, v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), activity.resources.displayMetrics
    ).toInt()

    fun rounded(activity: Activity, fill: String, radiusDp: Int, strokeColor: String? = null): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fill))
            cornerRadius = dp(activity, radiusDp).toFloat()
            if (strokeColor != null) setStroke(dp(activity, 1), Color.parseColor(strokeColor))
        }

    fun rippleBtn(
        activity: Activity,
        label: String,
        fg: String,
        bg: String,
        stroke: String = STROKE,
        heightDp: Int = 30
    ): Button = Button(activity).apply {
        val base = rounded(activity, bg, 8, stroke)
        text = label
        isAllCaps = false
        textSize = 10.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(Color.parseColor(fg))
        background = RippleDrawable(ColorStateList.valueOf(Color.parseColor("#33E6D4AC")), base, base)
        minimumHeight = dp(activity, heightDp)
        minHeight = dp(activity, heightDp)
        minimumWidth = 0
        minWidth = 0
        stateListAnimator = null
        setPadding(dp(activity, 10), 0, dp(activity, 10), 0)
    }

    fun pill(activity: Activity, label: String, fg: String, bg: String, stroke: String = fg): TextView =
        TextView(activity).apply {
            text = label
            textSize = 9.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(fg))
            background = rounded(activity, bg, 20, stroke)
            setPadding(dp(activity, 7), dp(activity, 2), dp(activity, 7), dp(activity, 2))
            maxLines = 1
        }
}

/**
 * Fullscreen pinch-to-zoom image viewer for TradingView idea chart screenshots.
 */
internal object FullscreenImageViewer {
    fun show(activity: Activity, scope: CoroutineScope, title: String, imageUrl: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val root = FrameLayout(activity).apply {
            setBackgroundColor(Color.BLACK)
        }
        val img = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val matrix = Matrix()
        var scaleFactor = 1f
        val scaleDetector = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val next = (scaleFactor * detector.scaleFactor).coerceIn(1f, 4f)
                val delta = next / scaleFactor
                scaleFactor = next
                if (scaleFactor <= 1.01f) {
                    img.scaleType = ImageView.ScaleType.FIT_CENTER
                    matrix.reset()
                    scaleFactor = 1f
                } else {
                    img.scaleType = ImageView.ScaleType.MATRIX
                    matrix.postScale(delta, delta, detector.focusX, detector.focusY)
                    img.imageMatrix = matrix
                }
                return true
            }
        })
        var lastX = 0f
        var lastY = 0f
        img.setOnTouchListener { _, ev ->
            scaleDetector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lastX = ev.x; lastY = ev.y }
                MotionEvent.ACTION_MOVE -> {
                    if (scaleFactor > 1.01f && !scaleDetector.isInProgress) {
                        matrix.postTranslate(ev.x - lastX, ev.y - lastY)
                        img.imageMatrix = matrix
                    }
                    lastX = ev.x; lastY = ev.y
                }
            }
            true
        }
        root.addView(img)
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#B30D131D"))
            setPadding(AiFeedTheme.dp(activity, 14), AiFeedTheme.dp(activity, 12), AiFeedTheme.dp(activity, 12), AiFeedTheme.dp(activity, 10))
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        }
        bar.addView(TextView(activity).apply {
            text = title
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = AiFeedTheme.dp(activity, 8)
            }
        })
        bar.addView(AiFeedTheme.rippleBtn(activity, "Close", AiFeedTheme.TEXT_PRIMARY, "#222E40").apply {
            setOnClickListener { dialog.dismiss() }
        })
        root.addView(bar)
        dialog.setContentView(root)
        AiImageLoader.load(scope, img, imageUrl)
        dialog.show()
    }
}

internal class StoryListAdapter(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val onBookmark: (NewsStory) -> Unit,
    private val onFullText: (NewsStory) -> Unit,
    private val onSummary: (NewsStory) -> Unit,
    private val onOpenUrl: (String?) -> Unit,
    private val onZoomImage: (String, String) -> Unit,
    private val onLoadMore: () -> Unit
) : ListAdapter<StoryFeedRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int =
        if (getItem(position) is StoryFeedRow.LoadMore) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == 1) {
            val btn = AiFeedTheme.rippleBtn(activity, "Load More", AiFeedTheme.ACCENT, "#1F2A3C", "#3D4C63", heightDp = 36).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AiFeedTheme.dp(activity, 36)).apply {
                    bottomMargin = AiFeedTheme.dp(activity, 12)
                }
            }
            object : RecyclerView.ViewHolder(btn) {}
        } else {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = AiFeedTheme.rounded(activity, AiFeedTheme.BG_CARD, 12, AiFeedTheme.STROKE)
                setPadding(AiFeedTheme.dp(activity, 13), AiFeedTheme.dp(activity, 11), AiFeedTheme.dp(activity, 13), AiFeedTheme.dp(activity, 10))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = AiFeedTheme.dp(activity, 9)
                }
            }
            object : RecyclerView.ViewHolder(card) {}
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = getItem(position)
        if (row is StoryFeedRow.LoadMore) {
            val btn = holder.itemView as Button
            btn.text = if (row.loading) "Loading more…" else row.label
            btn.isEnabled = !row.loading
            btn.setOnClickListener { onLoadMore() }
            return
        }
        val item = row as StoryFeedRow.Story
        val s = item.story
        val card = holder.itemView as LinearLayout
        card.removeAllViews()

        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, AiFeedTheme.dp(activity, 5))
        }
        s.currency?.let {
            badgeRow.addView(AiFeedTheme.pill(activity, it, AiFeedTheme.ACCENT, "#221F17", "#52462A").apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = AiFeedTheme.dp(activity, 5)
                }
            })
        }
        if (s.isAnalysis) {
            badgeRow.addView(AiFeedTheme.pill(activity, "ANALYSIS", AiFeedTheme.BLUE_LOW, AiFeedTheme.BG_SUBCARD, "#2B405E").apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = AiFeedTheme.dp(activity, 5)
                }
            })
        }
        val timeText = if (s.publishedAtMs != null) MarketTextUtils.formatIstDateTime(s.publishedAtMs) else s.publishedAtIso.orEmpty()
        badgeRow.addView(TextView(activity).apply {
            text = listOfNotNull(s.source, timeText.takeIf { it.isNotEmpty() }).joinToString(" · ")
            textSize = 10f
            setTextColor(Color.parseColor(AiFeedTheme.TEXT_MUTED))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(badgeRow)

        val contentRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.TOP
        }
        val textCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        textCol.addView(TextView(activity).apply {
            text = s.headline
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(AiFeedTheme.TEXT_PRIMARY))
            setLineSpacing(AiFeedTheme.dp(activity, 1).toFloat(), 1f)
        })
        val snippet = s.summary ?: s.body?.take(240)
        if (!snippet.isNullOrBlank()) {
            textCol.addView(TextView(activity).apply {
                text = snippet
                textSize = 11.2f
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(Color.parseColor(AiFeedTheme.TEXT_SECONDARY))
                setLineSpacing(AiFeedTheme.dp(activity, 1).toFloat(), 1f)
                setPadding(0, AiFeedTheme.dp(activity, 4), 0, AiFeedTheme.dp(activity, 2))
            })
        }
        contentRow.addView(textCol)
        if (!s.imageUrl.isNullOrBlank()) {
            val thumb = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = AiFeedTheme.rounded(activity, AiFeedTheme.BG_SUBCARD, 8, AiFeedTheme.DIVIDER)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(AiFeedTheme.dp(activity, 76), AiFeedTheme.dp(activity, 58)).apply {
                    leftMargin = AiFeedTheme.dp(activity, 9)
                    topMargin = AiFeedTheme.dp(activity, 2)
                }
                setOnClickListener { onZoomImage(s.headline, s.imageUrl) }
            }
            contentRow.addView(thumb)
            AiImageLoader.load(scope, thumb, s.imageUrl)
        }
        card.addView(contentRow)

        val metaFoot = buildList {
            when {
                MarketTextUtils.hasStoryDetail(s) -> add("Full article")
                !s.summary.isNullOrBlank() -> add("Preview")
                else -> add("Headline only")
            }
            s.author?.takeIf { it != s.source }?.let { add("By $it") }
            s.commentCount?.let { if (it > 0) add("$it comments") }
        }.joinToString(" · ")
        card.addView(TextView(activity).apply {
            text = metaFoot
            textSize = 9.5f
            setTextColor(Color.parseColor(if (MarketTextUtils.hasStoryDetail(s)) AiFeedTheme.BULL_GREEN else AiFeedTheme.TEXT_MUTED))
            setPadding(0, AiFeedTheme.dp(activity, 4), 0, AiFeedTheme.dp(activity, 6))
        })

        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(AiFeedTheme.rippleBtn(
            activity,
            if (s.isBookmarked) "★ Saved" else "☆ Save",
            if (s.isBookmarked) AiFeedTheme.ACCENT else AiFeedTheme.TEXT_MUTED,
            AiFeedTheme.BG_SUBCARD,
            if (s.isBookmarked) "#52462A" else AiFeedTheme.STROKE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, AiFeedTheme.dp(activity, 30)).apply {
                rightMargin = AiFeedTheme.dp(activity, 5)
            }
            setOnClickListener { onBookmark(s) }
        })
        if (!item.isTv) {
            actions.addView(AiFeedTheme.rippleBtn(
                activity,
                if (item.isDetailLoading) "…" else "Full Text",
                AiFeedTheme.TEXT_PRIMARY, AiFeedTheme.BG_SUBCARD
            ).apply {
                isEnabled = !item.isDetailLoading
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, AiFeedTheme.dp(activity, 30)).apply {
                    rightMargin = AiFeedTheme.dp(activity, 5)
                }
                setOnClickListener { onFullText(s) }
            })
        }
        actions.addView(AiFeedTheme.rippleBtn(
            activity,
            if (item.isSummaryLoading) "…" else "Summary",
            AiFeedTheme.ACCENT, "#1F2A3C", "#3D4C63"
        ).apply {
            isEnabled = !item.isSummaryLoading
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, AiFeedTheme.dp(activity, 30)).apply {
                rightMargin = AiFeedTheme.dp(activity, 5)
            }
            setOnClickListener { onSummary(s) }
        })
        if (s.articleUrl != null) {
            actions.addView(AiFeedTheme.rippleBtn(activity, "Source ↗", AiFeedTheme.BLUE_LOW, AiFeedTheme.BG_SUBCARD, "#2B405E").apply {
                setOnClickListener { onOpenUrl(s.articleUrl) }
            })
        }
        card.addView(HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            addView(actions)
        })
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<StoryFeedRow>() {
            override fun areItemsTheSame(a: StoryFeedRow, b: StoryFeedRow): Boolean = a.key == b.key
            override fun areContentsTheSame(a: StoryFeedRow, b: StoryFeedRow): Boolean = a == b
        }
    }
}

internal class IdeaListAdapter(
    private val activity: Activity,
    private val scope: CoroutineScope,
    private val onFullIdea: (TradingViewIdea) -> Unit,
    private val onOpenUrl: (String?) -> Unit,
    private val onZoomImage: (String, String) -> Unit,
    private val onLoadMore: () -> Unit
) : ListAdapter<IdeaFeedRow, RecyclerView.ViewHolder>(DIFF) {

    override fun getItemViewType(position: Int): Int =
        if (getItem(position) is IdeaFeedRow.LoadMore) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == 1) {
            val btn = AiFeedTheme.rippleBtn(activity, "Load More Ideas", AiFeedTheme.ACCENT, "#1F2A3C", "#3D4C63", heightDp = 36).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AiFeedTheme.dp(activity, 36)).apply {
                    bottomMargin = AiFeedTheme.dp(activity, 12)
                }
            }
            object : RecyclerView.ViewHolder(btn) {}
        } else {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = AiFeedTheme.rounded(activity, AiFeedTheme.BG_CARD, 12, AiFeedTheme.STROKE)
                setPadding(AiFeedTheme.dp(activity, 12), AiFeedTheme.dp(activity, 11), AiFeedTheme.dp(activity, 12), AiFeedTheme.dp(activity, 10))
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = AiFeedTheme.dp(activity, 9)
                }
            }
            object : RecyclerView.ViewHolder(card) {}
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = getItem(position)
        if (row is IdeaFeedRow.LoadMore) {
            val btn = holder.itemView as Button
            btn.text = if (row.loading) "Loading more…" else row.label
            btn.isEnabled = !row.loading
            btn.setOnClickListener { onLoadMore() }
            return
        }
        val item = row as IdeaFeedRow.Idea
        val idea = item.idea
        val card = holder.itemView as LinearLayout
        card.removeAllViews()

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, AiFeedTheme.dp(activity, 5))
        }
        topRow.addView(AiFeedTheme.pill(activity, "COMMUNITY", AiFeedTheme.AMBER_MED, AiFeedTheme.WARN_BG, "#59451F").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = AiFeedTheme.dp(activity, 5)
            }
        })
        idea.direction?.let { dir ->
            val isLong = dir == "long"
            topRow.addView(AiFeedTheme.pill(
                activity,
                if (isLong) "▲ LONG" else "▼ SHORT",
                if (isLong) AiFeedTheme.BULL_GREEN else AiFeedTheme.BEAR_RED,
                if (isLong) AiFeedTheme.OK_BG else AiFeedTheme.ERR_BG
            ).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = AiFeedTheme.dp(activity, 5)
                }
            })
        }
        idea.timeframe?.let { tf ->
            topRow.addView(AiFeedTheme.pill(activity, tf, AiFeedTheme.TEXT_SECONDARY, AiFeedTheme.BG_SUBCARD, AiFeedTheme.STROKE).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = AiFeedTheme.dp(activity, 5)
                }
            })
        }
        topRow.addView(TextView(activity).apply {
            text = listOfNotNull(idea.author, idea.createdAtMs?.let { MarketTextUtils.formatIstDateTime(it) }).joinToString(" · ")
            textSize = 9.5f
            setTextColor(Color.parseColor(AiFeedTheme.TEXT_MUTED))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(topRow)

        card.addView(TextView(activity).apply {
            text = idea.title
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(AiFeedTheme.TEXT_PRIMARY))
            setPadding(0, 0, 0, AiFeedTheme.dp(activity, 5))
        })
        if (!idea.imageUrl.isNullOrBlank()) {
            val img = ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = AiFeedTheme.rounded(activity, AiFeedTheme.BG_SUBCARD, 8, AiFeedTheme.DIVIDER)
                clipToOutline = true
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, AiFeedTheme.dp(activity, 160)).apply {
                    bottomMargin = AiFeedTheme.dp(activity, 6)
                }
                setOnClickListener { onZoomImage(idea.title, idea.imageUrl) }
            }
            card.addView(img)
            AiImageLoader.load(scope, img, idea.imageUrl)
        }
        if (!idea.description.isNullOrBlank()) {
            card.addView(TextView(activity).apply {
                text = idea.description.take(260)
                textSize = 11.5f
                setTextColor(Color.parseColor(AiFeedTheme.TEXT_SECONDARY))
                setLineSpacing(AiFeedTheme.dp(activity, 1).toFloat(), 1f)
                setPadding(0, 0, 0, AiFeedTheme.dp(activity, 6))
            })
        }
        val stats = buildList {
            idea.likes?.let { add("♥ $it") }
            idea.comments?.let { add("💬 $it") }
            if (idea.isVideo) add("Video")
            if (idea.isEducation) add("Edu")
        }.joinToString(" · ")
        if (stats.isNotEmpty()) {
            card.addView(TextView(activity).apply {
                text = stats
                textSize = 10f
                setTextColor(Color.parseColor(AiFeedTheme.TEXT_MUTED))
                setPadding(0, 0, 0, AiFeedTheme.dp(activity, 6))
            })
        }
        val actions = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(AiFeedTheme.rippleBtn(
            activity,
            if (item.isDetailLoading) "…" else "Full Idea",
            AiFeedTheme.TEXT_PRIMARY, AiFeedTheme.BG_SUBCARD
        ).apply {
            isEnabled = !item.isDetailLoading
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, AiFeedTheme.dp(activity, 30)).apply {
                rightMargin = AiFeedTheme.dp(activity, 5)
            }
            setOnClickListener { onFullIdea(idea) }
        })
        if (idea.url != null) {
            actions.addView(AiFeedTheme.rippleBtn(activity, "TradingView ↗", AiFeedTheme.BLUE_LOW, AiFeedTheme.BG_SUBCARD, "#2B405E").apply {
                setOnClickListener { onOpenUrl(idea.url) }
            })
        }
        card.addView(actions)
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<IdeaFeedRow>() {
            override fun areItemsTheSame(a: IdeaFeedRow, b: IdeaFeedRow): Boolean = a.key == b.key
            override fun areContentsTheSame(a: IdeaFeedRow, b: IdeaFeedRow): Boolean = a == b
        }
    }
}

internal class CalendarListAdapter(
    private val activity: Activity,
    private val onToggleExpand: (String) -> Unit,
    private val onDetailsHistory: (CalendarEvent) -> Unit,
    private val onExplain: (CalendarEvent) -> Unit
) : ListAdapter<CalendarFeedRow, RecyclerView.ViewHolder>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val outer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = AiFeedTheme.dp(activity, 7)
            }
        }
        return object : RecyclerView.ViewHolder(outer) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val row = getItem(position)
        val e = row.event
        val col = when (e.impact) {
            CalendarImpact.HIGH -> AiFeedTheme.RED_HIGH
            CalendarImpact.MEDIUM -> AiFeedTheme.AMBER_MED
            CalendarImpact.LOW -> AiFeedTheme.BLUE_LOW
            else -> "#94A3B8"
        }
        val sym = when (e.impact) {
            CalendarImpact.HIGH -> "●"
            CalendarImpact.MEDIUM -> "▲"
            CalendarImpact.LOW -> "◆"
            else -> "·"
        }
        val outer = holder.itemView as LinearLayout
        outer.removeAllViews()
        outer.background = AiFeedTheme.rounded(activity, AiFeedTheme.BG_CARD, 10, if (row.expanded) col else if (row.isNextUpcoming) AiFeedTheme.ACCENT else AiFeedTheme.STROKE)
        outer.setOnClickListener { onToggleExpand(e.eventId) }

        outer.addView(View(activity).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor(col))
                val r = AiFeedTheme.dp(activity, 10).toFloat()
                cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            }
            layoutParams = LinearLayout.LayoutParams(AiFeedTheme.dp(activity, 4), ViewGroup.LayoutParams.MATCH_PARENT)
        })

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(AiFeedTheme.dp(activity, 11), AiFeedTheme.dp(activity, 9), AiFeedTheme.dp(activity, 12), AiFeedTheme.dp(activity, 9))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row1.addView(AiFeedTheme.pill(activity, e.currency, AiFeedTheme.ACCENT, "#221F17", "#52462A").apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = AiFeedTheme.dp(activity, 5)
            }
        })
        row1.addView(AiFeedTheme.pill(activity, "$sym ${e.impact.displayLabel}", col, AiFeedTheme.BG_SUBCARD, col).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = AiFeedTheme.dp(activity, 5)
            }
        })
        if (row.isNextUpcoming) {
            row1.addView(AiFeedTheme.pill(activity, "NEXT", "#141A24", AiFeedTheme.ACCENT, AiFeedTheme.ACCENT))
        }
        row1.addView(TextView(activity).apply {
            text = "${e.timeLabel} ${if (row.expanded) "▴" else "▾"}"
            textSize = 10.5f
            setTextColor(Color.parseColor(AiFeedTheme.TEXT_MUTED))
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(row1)
        card.addView(TextView(activity).apply {
            text = e.title
            textSize = 12.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor(AiFeedTheme.TEXT_PRIMARY))
            setPadding(0, AiFeedTheme.dp(activity, 5), 0, 0)
        })
        if (row.expanded) {
            val grid = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = AiFeedTheme.dp(activity, 8)
                    bottomMargin = AiFeedTheme.dp(activity, 6)
                }
            }
            fun metric(lbl: String, valText: String, fg: String) = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = AiFeedTheme.rounded(activity, AiFeedTheme.BG_SUBCARD, 7, AiFeedTheme.DIVIDER)
                setPadding(AiFeedTheme.dp(activity, 6), AiFeedTheme.dp(activity, 6), AiFeedTheme.dp(activity, 6), AiFeedTheme.dp(activity, 6))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = AiFeedTheme.dp(activity, 2); rightMargin = AiFeedTheme.dp(activity, 2)
                }
                addView(TextView(activity).apply { text = lbl; textSize = 9.5f; setTextColor(Color.parseColor(AiFeedTheme.TEXT_MUTED)) })
                addView(TextView(activity).apply { text = valText; textSize = 11.5f; setTypeface(null, Typeface.BOLD); setTextColor(Color.parseColor(fg)) })
            }
            grid.addView(metric("ACTUAL", e.displayActual(), if (e.actual != null) AiFeedTheme.BULL_GREEN else AiFeedTheme.TEXT_MUTED))
            grid.addView(metric("FORECAST", e.displayForecast(), AiFeedTheme.TEXT_PRIMARY))
            grid.addView(metric("PREVIOUS", e.displayPrevious(), AiFeedTheme.TEXT_SECONDARY))
            card.addView(grid)

            val extras = buildList {
                e.referencePeriod?.let { add("Period: $it") }
                e.revisedPrevious?.let { add("Revised previous: $it") }
                e.actualVsForecast?.let { add("Beat/Miss: $it") }
                e.country?.let { add("Country: $it") }
                e.category?.let { add("Category: $it") }
                e.source?.let { add("Source: $it") }
            }
            if (extras.isNotEmpty()) {
                card.addView(TextView(activity).apply {
                    text = extras.joinToString("\n")
                    textSize = 11f
                    setTextColor(Color.parseColor(AiFeedTheme.TEXT_SECONDARY))
                    setPadding(0, 0, 0, AiFeedTheme.dp(activity, 6))
                })
            }
            val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            btnRow.addView(AiFeedTheme.rippleBtn(activity, "Details & History", AiFeedTheme.TEXT_PRIMARY, AiFeedTheme.BG_SUBCARD).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, AiFeedTheme.dp(activity, 30)).apply {
                    rightMargin = AiFeedTheme.dp(activity, 6)
                }
                setOnClickListener { onDetailsHistory(e) }
            })
            btnRow.addView(AiFeedTheme.rippleBtn(activity, "Explain with AI", AiFeedTheme.ACCENT, "#1F2A3C", "#3D4C63").apply {
                setOnClickListener { onExplain(e) }
            })
            card.addView(btnRow)
        }
        outer.addView(card)
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<CalendarFeedRow>() {
            override fun areItemsTheSame(a: CalendarFeedRow, b: CalendarFeedRow): Boolean = a.event.eventId == b.event.eventId
            override fun areContentsTheSame(a: CalendarFeedRow, b: CalendarFeedRow): Boolean = a == b
        }
    }
}
