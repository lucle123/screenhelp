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
    private const val STREAM_RENDER_INTERVAL_MS = 650L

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
        renderer?.setMarkdown(view, toMarkwonMarkdown(source))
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
            text = "Screen Help"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.rgb(125, 227, 255))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val close = TextView(context).apply {
            text = "✕"
            textSize = 18f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(4), dp(4), dp(4))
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
            setTextColor(Color.WHITE)
            setLineSpacing(0f, 1.1f)
            setTextIsSelectable(true)
            // Prevent long unbroken text/URLs from widening the overlay.
            breakStrategy = android.text.Layout.BREAK_STRATEGY_HIGH_QUALITY
            hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NORMAL
        }
        val scroll = MaxHeightScrollView(context, (metrics.heightPixels * 0.45f).toInt()).apply {
            isFillViewport = false
            addView(textView, ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = GradientDrawable().apply {
                setColor(Color.rgb(30, 34, 40))
                cornerRadius = dp(16).toFloat()
            }
            addView(header)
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
        val display = Regex("""\\\[(?s)(.*?)\\\]""")
        val inline = Regex("""\\\((.*?)\\\)""")
        return display.replace(source) { match ->
            "\n\$\$\n${match.groupValues[1].trim()}\n\$\$\n"
        }.let { converted ->
            inline.replace(converted) { match -> "\$\$${match.groupValues[1]}\$\$" }
        }
    }

    /** ScrollView that never grows past [maxHeightPx], so long answers scroll instead of overflowing. */
    private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(
                widthMeasureSpec,
                View.MeasureSpec.makeMeasureSpec(maxHeightPx, View.MeasureSpec.AT_MOST)
            )
        }
    }
}
