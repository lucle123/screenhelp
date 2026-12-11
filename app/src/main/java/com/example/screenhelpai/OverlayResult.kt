package com.example.screenhelpai

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.noties.markwon.Markwon
import io.noties.markwon.inlineparser.MarkwonInlineParserPlugin
import io.noties.markwon.ext.latex.JLatexMathPlugin
import java.util.concurrent.Executors
import kotlin.math.min

/** Floating answer card. LaTeX is rendered natively; no WebView or network-loaded renderer. */
object OverlayResult {
    private const val AUTO_DISMISS_MS = 120_000L
    private const val STREAM_RENDER_INTERVAL_MS = 500L

    private val handler = Handler(Looper.getMainLooper())
    private val dismissRunnable = Runnable { dismiss() }

    private var windowManager: WindowManager? = null
    private var card: View? = null
    private var body: TextView? = null
    private var scrollView: ScrollView? = null
    private var renderer: Markwon? = null
    // One background worker avoids the cached thread pool growing during repeated formula updates.
    private val latexExecutor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "ScreenHelp-LaTeX").apply { isDaemon = true }
    }
    private var pendingMarkdown: String = ""
    private var lastRenderedMarkdown: String = ""

    // Throttle expensive Markdown/LaTeX layout while still showing the answer progressively.
    // A single queued render always uses the newest text received from the stream.
    private val renderRunnable = Runnable {
        val view = body ?: return@Runnable
        val source = pendingMarkdown
        if (source == lastRenderedMarkdown) return@Runnable
        lastRenderedMarkdown = source
        runCatching { renderer?.setMarkdown(view, toMarkwonMarkdown(source)) }
            .onFailure { view.text = source } // Never lose the answer if a formula is malformed.
        scrollView?.post { scrollView?.fullScroll(View.FOCUS_DOWN) }
    }

    fun show(context: Context, message: String) {
        if (card != null) {
            update(message)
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
            // Prevent long unbroken text/URLs from widening the overlay.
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

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(17), dp(13), dp(17), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(24, 30, 39))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.rgb(54, 72, 91))
            }
            elevation = dp(12).toFloat()
            addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            val divider = View(context).apply {
                setBackgroundColor(Color.rgb(53, 67, 83))
            }
            addView(divider, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(9)
            })
            addView(scroll)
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
            // Keep one renderer for the life of the process; it uses Android TextView drawables.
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

    fun update(message: String) {
        if (body == null) return
        pendingMarkdown = message
        if (!handler.hasCallbacks(renderRunnable)) {
            handler.postDelayed(renderRunnable, STREAM_RENDER_INTERVAL_MS)
        }
        handler.removeCallbacks(dismissRunnable)
        handler.postDelayed(dismissRunnable, AUTO_DISMISS_MS)
    }

    fun dismiss() {
        handler.removeCallbacks(dismissRunnable)
        handler.removeCallbacks(renderRunnable)
        val view = card
        if (view != null) runCatching { windowManager?.removeView(view) }
        card = null
        body = null
        scrollView = null
        windowManager = null
        pendingMarkdown = ""
        lastRenderedMarkdown = ""
    }

    /** Convert the model's standard LaTeX delimiters to Markwon's native JLatexMath syntax. */
    private fun toMarkwonMarkdown(source: String): String {
        // JLatexMath uses $...$ for inline math and $$...$$ for display math.
        // Keeping these distinct prevents inline equations from expanding to full-width blocks.
        val display = Regex("""\\\[(?s:(.*?))\\\]""")
        val inline = Regex("""\\\((.*?)\\\)""")
        val withBlocks = display.replace(source) { match ->
            "\n\$\$\n${match.groupValues[1].trim()}\n\$\$\n"
        }
        return inline.replace(withBlocks) { match -> "\$${match.groupValues[1]}\$" }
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
}
