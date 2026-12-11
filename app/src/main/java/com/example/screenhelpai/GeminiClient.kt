package com.example.screenhelpai

import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** An error message that is already safe/friendly to show to the user. */
class GeminiException(message: String) : IOException(message)

object GeminiClient {
    private const val MODEL = "gemini-3.8-flash"
    private const val HOST = "https://generativelanguage.googleapis.com"
    private const val STREAM_URL = "$HOST/v1beta/models/$MODEL:streamGenerateContent?alt=sse"

    // Gemini 3.x controls reasoning with thinkingLevel (NOT the old 2.5-style thinkingBudget, and the
    // two must never be sent together). On gemini-3.8-flash the valid levels are "low", "medium"
    // (default) and "high"; "minimal" returns an error.
    //   "low"    = fastest, fine for simple questions
    //   "medium" = balanced, good default for homework problems
    //   "high"   = slowest, best for hard multi-step math
    private const val THINKING_LEVEL = "low"

    // Thinking tokens count against maxOutputTokens, so leave plenty of room for the visible answer.
    private const val MAX_OUTPUT_TOKENS = 4096

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    // One client for the whole process: connection pool + TLS session are reused between taps.
    // Streaming may pause while Gemini analyzes an image; allow a longer idle-read window.
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .callTimeout(240, TimeUnit.SECONDS)
        .build()

    private val PROMPT = """
        You are Screen Help AI. Read the whole screenshot you are given.
        If it contains an exercise or a question, solve it accurately, step by step, in Vietnamese.
        For math and science problems, do not skip important transformations or reasoning.
        Keep the explanation concise and easy to read on a phone. Start answering as soon as the solution is clear; avoid unnecessary long introductions or repeated reasoning.
        Number the steps as Bước 1, Bước 2, ... and finish with a clear line: Đáp án: ...
        If the image has no exercise, briefly describe the main content you can see.
        Do not invent content that is hidden or unreadable.

        FORMATTING RULES (IMPORTANT):
        - Use Markdown for headings, bold text, numbered steps, and bullet lists.
        - Use LaTeX for EVERY mathematical or scientific formula.
        - Inline formulas MUST use \( ... \).
        - Important/display formulas MUST use \[ ... \] on their own line.
        - Fractions: \frac{a}{b}
        - Square roots: \sqrt{x}
        - Powers: x^2 or x^{10}
        - Vectors: \vec{AB}
        - Angles: \angle A, \theta
        - Trigonometry: \sin, \cos, \tan
        - Derivatives: \frac{dy}{dx}, f'(x)
        - Integrals: \int
        - Use \boxed{...} for the final important result when appropriate.
        - NEVER write math formulas as plain ASCII such as x^2 = -b/2a when LaTeX can express them.
        - Do not put LaTeX inside code blocks.
        - Do not explain the formatting rules in your answer.
    """.trimIndent()

    private val boldMarks = Regex("""\*\*|__|`""")
    private val headings = Regex("""(?m)^#{1,6}\s*""")
    private val starBullets = Regex("""(?m)^\s*\*\s+""")

    /** Plain-text fallback used by notifications. The floating result itself renders Markdown + LaTeX. */
    fun plain(text: String): String = text
        .replace(Regex("```[\\s\\S]*?```"), "")
        .replace(Regex("""\\\[(?s:.*?)\\\]"""), { it.value.removePrefix("\\[").removeSuffix("\\]") })
        .replace(Regex("""\\\((?s:.*?)\\\)"""), { it.value.removePrefix("\\(").removeSuffix("\\)") })
        .replace(Regex("""\\frac\{([^{}]+)\}\{([^{}]+)\}"""), "$1/$2")
        .replace(Regex("""\\sqrt\{([^{}]+)\}"""), "√$1")
        .replace(boldMarks, "")
        .replace(headings, "")
        .replace(starBullets, "• ")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()

    /** Opens the TLS connection in the background so it is ready when the request is sent. */
    fun warmUp() {
        val request = Request.Builder().url(HOST).head().build()
        http.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {}
            override fun onResponse(call: Call, response: Response) {
                response.close()
            }
        })
    }

    /**
     * Sends the screenshot and streams the answer. [onPartial] receives the full text so far and is
     * called on an OkHttp thread. Cancelling the coroutine cancels the HTTP call.
     */
    suspend fun solve(apiKey: String, jpeg: ByteArray, onPartial: (String) -> Unit): String {
        val body = withContext(Dispatchers.Default) { buildBody(jpeg) }
        val request = Request.Builder()
            .url(STREAM_URL)
            // Header instead of ?key= so the key never ends up in URLs / logs.
            .header("x-goog-api-key", apiKey)
            .post(body)
            .build()

        return suspendCancellableCoroutine { cont ->
            val call = http.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val result = runCatching { readStream(it, onPartial) }
                        if (cont.isActive) cont.resumeWith(result)
                    }
                }
            })
        }
    }

    private fun buildBody(jpeg: ByteArray): RequestBody {
        val image = Base64.encodeToString(jpeg, Base64.NO_WRAP)
        val parts = JSONArray()
            // Gemini works best with the image first and the text after it.
            .put(
                JSONObject()
                    .put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", image))
                    // Recommended by Google for image analysis; helps the model read small text.
                    .put("mediaResolution", JSONObject().put("level", "media_resolution_high"))
            )
            .put(JSONObject().put("text", "This is a screenshot. Follow the instructions."))

        val json = JSONObject()
            .put(
                "systemInstruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", PROMPT)))
            )
            .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
            .put(
                "generationConfig",
                // No "temperature": Google recommends the default (1.0) for all Gemini 3 models;
                // lowering it can cause looping or worse results on math and reasoning tasks.
                JSONObject()
                    .put("maxOutputTokens", MAX_OUTPUT_TOKENS)
                    .put("thinkingConfig", JSONObject().put("thinkingLevel", THINKING_LEVEL))
            )
        return json.toString().toRequestBody(JSON_MEDIA)
    }

    private fun readStream(response: Response, onPartial: (String) -> Unit): String {
        val body = response.body
        if (!response.isSuccessful) {
            val raw = body?.string().orEmpty()
            throw GeminiException("Gemini API error ${response.code}: ${extractError(raw)}")
        }
        val source = body?.source() ?: throw GeminiException("Gemini returned no content.")

        val text = StringBuilder()
        var finishReason: String? = null
        var lastPartialAt = 0L
        var blockReason: String? = null

        while (true) {
            val line = source.readUtf8Line() ?: break
            if (!line.startsWith("data:")) continue
            val payload = line.substring(5).trim()
            if (payload.isEmpty()) continue
            val chunk = runCatching { JSONObject(payload) }.getOrNull() ?: continue

            chunk.optJSONObject("error")?.let {
                throw GeminiException("Gemini API error: ${it.optString("message")}")
            }
            chunk.optJSONObject("promptFeedback")?.optString("blockReason")
                ?.takeIf { it.isNotBlank() }?.let { blockReason = it }

            val candidate = chunk.optJSONArray("candidates")?.optJSONObject(0) ?: continue
            candidate.optString("finishReason").takeIf { it.isNotBlank() }?.let { finishReason = it }

            val delta = extractText(candidate)
            if (delta.isNotEmpty()) {
                text.append(delta)
                // Avoid flooding the main thread with one UI update per tiny SSE chunk.
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - lastPartialAt >= 120L || delta.contains('\n')) {
                    onPartial(text.toString())
                    lastPartialAt = now
                }
            }
        }

        val result = text.toString().trim()
        if (result.isNotEmpty()) onPartial(result)
        if (result.isEmpty()) {
            throw GeminiException(
                when {
                    blockReason != null -> "Gemini refused to process this image ($blockReason)."
                    finishReason == "MAX_TOKENS" -> "Gemini hit its token limit before answering. Please try again."
                    else -> "Gemini returned no content."
                }
            )
        }
        return if (finishReason == "MAX_TOKENS") "$result\n\n(The answer was cut off because it was too long.)" else result
    }

    private fun extractText(candidate: JSONObject): String {
        val parts = candidate.optJSONObject("content")?.optJSONArray("parts") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) continue
            sb.append(part.optString("text"))
        }
        return sb.toString()
    }

    private fun extractError(raw: String): String {
        return runCatching {
            JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
        }.getOrDefault("").ifBlank { raw.take(220) }
    }
}
