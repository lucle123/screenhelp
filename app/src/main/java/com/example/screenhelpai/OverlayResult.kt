package com.example.screenhelpai

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.noties.markwon.Markwon
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin
import io.noties.markwon.ext.latex.JLatexMathPlugin
import java.util.concurrent.Executors
import kotlin.math.min

/** Floating answer card. LaTeX is rendered natively; no WebView or remote renderer. */
object OverlayResult {
    private const val AUTO_DISMISS_MS = 120_000L
    private const val STREAM_RENDER_INTERVAL_MS = 500L

    private val handler = Handler(Looper.getMainLooper())
    private val dismissRunnable = Runnable { dismiss() }

    private var windowManager: WindowManager? = null
    private var card: View? = null
    private var body: TextView? = null
    private var scrollView: ScrollView? = null
    private var progressView: GoogleProgressView? = null
    private var renderer: Markwon? = null

    // One bounded worker is used by JLatexMath instead of its default cached thread pool.
    private val latexExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ScreenHelp-LaTeX").apply { isDaemon = true }
    }

    @Volatile private var pendingMarkdown: String = ""
    private var lastRenderedMarkdown: String = ""

    // A single debounced render always uses the newest stream text.
    private val renderRunnable = Runnable {
        val view = body ?: return@Runnable
        val source = pendingMarkdown
        if (source == lastRenderedMarkdown) return@Runnable

        val safeMarkdown = toMarkwonMarkdown(source)
        if (safeMarkdown.isBlank()) return@Runnable

        val rendered = runCatching {
            renderer?.setMarkdown(view, safeMarkdown)
            true
        }.getOrElse {
            // Never expose raw LaTeX commands if a malformed formula cannot be rendered.
            view.text = readableLatexFallback(source)
            false
        }
        if (rendered || view.text.isNotEmpty()) lastRenderedMarkdown = safeMarkdown
        scrollView?.post { scrollView?.fullScroll(View.FOCUS_DOWN) }
    }

    /** Show a new answer card. Set loading=true only while Gemini is working. */
    fun show(context: Context, message: String, loading: Boolean = false) {
        if (card != null) {
            update(message)
            setLoading(loading)
            return
        }
        if (!Settings.canDrawOverlays(context)) return

        val appContext = context.applicationContext
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val metrics = context.resources.displayMetrics
        fun dp(value: Int) = (value * metrics.density).toInt()

        val title = TextView(context).apply {
            text = "SCREEN HELP  /  ANSWER"
            textSize = 11f
            letterSpacing = 0.06f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(125, 227, 255))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = TextView(context).apply {
            text = "✕"
            textSize = 17f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(190, 204, 220))
            setPadding(dp(12), dp(2), dp(2), dp(2))
            setOnClickListener { dismiss() }
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title)
            addView(close)
        }

        val textView = TextView(context).apply {
            textSize = 15f
            setTextColor(Color.rgb(238, 243, 250))
            setLineSpacing(dp(2).toFloat(), 1.08f)
            setTextIsSelectable(true)
            includeFontPadding = true
            setPadding(0, dp(10), 0, dp(4))
            breakStrategy = android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NORMAL
        }
        val scroll = MaxHeightScrollView(context, (metrics.heightPixels * 0.42f).toInt()).apply {
            isFillViewport = false
            addView(textView, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        // The answer content keeps its normal inset. The progress indicator is deliberately
        // outside this padded content container so it sits flush against the card's bottom edge.
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(13), dp(17), dp(9))
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val divider = View(context).apply { setBackgroundColor(Color.rgb(53, 67, 83)) }
            addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(9)
            })
            addView(scroll)
        }

        val progress = GoogleProgressView(context).apply {
            visibility = if (loading) View.VISIBLE else View.GONE
            // Full-width 3dp strip: no top/bottom margin, touching the inside bottom edge.
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(3))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.rgb(24, 30, 39))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(54, 72, 91))
            }
            clipToOutline = true
            elevation = dp(12).toFloat()
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            // This is the bottom-edge indicator, not a separate row below the answer card.
            addView(progress, progress.layoutParams)
        }

        val params = WindowManager.LayoutParams(
            min(metrics.widthPixels - dp(24), dp(480)),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(24)
        }

        if (runCatching { wm.addView(root, params) }.isSuccess) {
            windowManager = wm
            card = root
            body = textView
            scrollView = scroll
            progressView = progress

            if (renderer == null) {
                val latexTextSizePx = 15f * metrics.scaledDensity
                renderer = Markwon.builder(appContext)
                    .usePlugin(MarkwonInlineParserPlugin.create())
                    .usePlugin(
                        JLatexMathPlugin.create(
                            latexTextSizePx,
                            JLatexMathPlugin.BuilderConfigure { builder ->
                                builder.inlinesEnabled(true)
                                builder.blocksEnabled(true)
                                builder.executorService(latexExecutor)
                                builder.theme().textColor(Color.WHITE)
                                builder.theme().blockFitCanvas(true)
                            }
                        )
                    )
                    .build()
            }

            pendingMarkdown = message
            lastRenderedMarkdown = ""
            renderRunnable.run()
            handler.postDelayed(dismissRunnable, AUTO_DISMISS_MS)
        }
    }

    /** Called for streaming chunks. The progress indicator remains active. */
    fun update(message: String) {
        if (body == null) return
        pendingMarkdown = message
        if (!handler.hasCallbacks(renderRunnable)) {
            handler.postDelayed(renderRunnable, STREAM_RENDER_INTERVAL_MS)
        }
        handler.removeCallbacks(dismissRunnable)
        handler.postDelayed(dismissRunnable, AUTO_DISMISS_MS)
    }

    /** Final answer arrived: render it and stop the moving progress bar. */
    fun complete(message: String) {
        update(message)
        setLoading(false)
        handler.removeCallbacks(renderRunnable)
        renderRunnable.run()
    }

    fun setLoading(loading: Boolean) {
        progressView?.setLoading(loading)
    }

    fun dismiss() {
        handler.removeCallbacks(dismissRunnable)
        handler.removeCallbacks(renderRunnable)
        val view = card
        if (view != null) runCatching { windowManager?.removeView(view) }
        card = null
        body = null
        scrollView = null
        progressView = null
        windowManager = null
        pendingMarkdown = ""
        lastRenderedMarkdown = ""
    }

    /**
     * Markwon's JLatexMath extension expects $$...$$ for inline formulas (not $...$),
     * and a $$ block on separate lines for display formulas. Gemini is prompted to emit
     * \(...\) and \[...\], so normalize those delimiters here.
     */
    private fun toMarkwonMarkdown(source: String): String {
        var safe = source

        // During streaming, do not show an unfinished formula as literal backslash commands.
        val lastInlineOpen = safe.lastIndexOf("\\(")
        val lastInlineClose = safe.lastIndexOf("\\)")
        if (lastInlineOpen > lastInlineClose) safe = safe.substring(0, lastInlineOpen)

        val lastBlockOpen = safe.lastIndexOf("\\[")
        val lastBlockClose = safe.lastIndexOf("\\]")
        if (lastBlockOpen > lastBlockClose) safe = safe.substring(0, lastBlockOpen)

        val display = Regex("""\\\[(.*?)\\\]""", setOf(RegexOption.DOT_MATCHES_ALL))
        safe = display.replace(safe) { match ->
            "\n\$\$\n${match.groupValues[1].trim()}\n\$\$\n"
        }

        val inline = Regex("""\\\((.*?)\\\)""", setOf(RegexOption.DOT_MATCHES_ALL))
        safe = inline.replace(safe) { match ->
            // Inline LaTeX must use exactly two dollar signs in Markwon's parser.
            "\$\$${match.groupValues[1].replace('\n', ' ').trim()}\$\$"
        }

        // Be tolerant if the model emits the common single-dollar Markdown form.
        val singleDollarInline = Regex("""(?<!\$)\$(?!\$)([^\n\$]+)(?<!\$)\$(?!\$)""")
        safe = singleDollarInline.replace(safe) { match -> "\$\$${match.groupValues[1].trim()}\$\$" }
        return safe
    }

    /** Small readable fallback for invalid formulas; never leave raw LaTeX control words visible. */
    private fun readableLatexFallback(source: String): String {
        var value = GeminiClient.plain(source)
        val replacements = linkedMapOf(
            "\\times" to "×", "\\cdot" to "·", "\\pm" to "±",
            "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥",
            "\\neq" to "≠", "\\infty" to "∞", "\\pi" to "π",
            "\\theta" to "θ", "\\alpha" to "α", "\\beta" to "β",
            "\\gamma" to "γ", "\\Delta" to "Δ", "\\sum" to "Σ",
            "\\int" to "∫", "\\sqrt" to "√", "\\left" to "", "\\right" to "",
            "\\sin" to "sin", "\\cos" to "cos", "\\tan" to "tan",
            "\\ln" to "ln", "\\log" to "log", "\\cdots" to "…"
        )
        for ((from, to) in replacements) value = value.replace(from, to)
        value = Regex("\\\\boxed\\{([^{}]*)}").replace(value, "[$1]")
        value = Regex("\\\\text\\{([^{}]*)}").replace(value, "$1")
        value = Regex("\\\\frac\\{([^{}]+)}\\{([^{}]+)}").replace(value, "($1)/($2)")
        value = Regex("\\\\sqrt\\{([^{}]+)}").replace(value, "√($1)")
        return value.replace(Regex("\\\\[A-Za-z]+"), "").replace(Regex("[{}]"), "")
    }

    /** ScrollView that never grows past [maxHeightPx], so long answers scroll instead of overflowing. */
    private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val parentLimit = if (View.MeasureSpec.getMode(heightMeasureSpec) == View.MeasureSpec.UNSPECIFIED) {
                maxHeightPx
            } else {
                min(maxHeightPx, View.MeasureSpec.getSize(heightMeasureSpec))
            }
            super.onMeasure(
                widthMeasureSpec,
                View.MeasureSpec.makeMeasureSpec(parentLimit, View.MeasureSpec.AT_MOST)
            )
        }
    }

    /** Tiny indeterminate pill; animation exists only while the card is attached and loading. */
    private class GoogleProgressView(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(54, 66, 82) }
        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(66, 133, 244) }
        private var position = 0f
        private var animator: ValueAnimator? = null

        fun setLoading(loading: Boolean) {
            visibility = if (loading) View.VISIBLE else View.GONE
            if (loading && isAttachedToWindow) startAnimation() else stopAnimation()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (visibility == View.VISIBLE) startAnimation()
        }

        override fun onDetachedFromWindow() {
            stopAnimation()
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val h = height.toFloat().coerceAtLeast(1f)
            val radius = h / 2f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), h, radius, radius, trackPaint)
            val segmentWidth = (width * 0.30f).coerceAtLeast(h * 2f)
            val left = position * (width + segmentWidth) - segmentWidth
            canvas.drawRoundRect(left, 0f, left + segmentWidth, h, radius, radius, activePaint)
        }

        private fun startAnimation() {
            if (animator?.isRunning == true) return
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 1250L
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    position = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        private fun stopAnimation() {
            animator?.cancel()
            animator = null
        }
    }
}
