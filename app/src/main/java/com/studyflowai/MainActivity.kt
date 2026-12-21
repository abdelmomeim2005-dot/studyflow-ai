package com.studyflowai

import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity(), TextToSpeech.OnInitListener {
    private lateinit var web: WebView
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("studyflow_settings", MODE_PRIVATE) }

    companion object {
        private const val DEFAULT_MODEL = "gemini-2.5-flash"
        private val FALLBACK_MODELS = listOf("gemini-2.5-flash", "gemini-2.0-flash", "gemini-1.5-flash")
    }

    private class GeminiHttpException(
        val code: Int,
        val googleMessage: String,
        val reason: String
    ) : Exception("HTTP $code: $googleMessage" + if (reason.isNotBlank()) " [$reason]" else "")

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) readPickedFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        PDFBoxResourceLoader.init(applicationContext)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.javaScriptCanOpenWindowsAutomatically = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            addJavascriptInterface(Bridge(), "Android")
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        tts = TextToSpeech(this, this)
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ttsReady = false
            sendJs("window.onTtsReady && window.onTtsReady(false)")
            return
        }
        val engine = tts ?: return
        var res = engine.setLanguage(Locale("ar", "EG"))
        if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
            res = engine.setLanguage(Locale("ar"))
        }
        val arabicOk = res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED
        if (!arabicOk) engine.setLanguage(Locale.getDefault())
        engine.setSpeechRate(1.0f)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                sendJs("window.onSpeechDone && window.onSpeechDone(" + JSONObject.quote(utteranceId ?: "") + ")")
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                sendJs("window.onSpeechDone && window.onSpeechDone(" + JSONObject.quote(utteranceId ?: "") + ")")
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                sendJs("window.onSpeechDone && window.onSpeechDone(" + JSONObject.quote(utteranceId ?: "") + ")")
            }
        })
        ttsReady = true
        sendJs("window.onTtsReady && window.onTtsReady($arabicOk)")
    }

    private inner class Bridge {
        @JavascriptInterface fun pickFile() {
            runOnUiThread { filePicker.launch(arrayOf("application/pdf", "text/plain", "*/*")) }
        }

        @JavascriptInterface fun saveSettings(apiKey: String, model: String, fontSize: Int) {
            val editor = prefs.edit()
            val cleanKey = sanitizeKey(apiKey)
            if (cleanKey.isNotBlank()) editor.putString("api_key", cleanKey)
            editor.putString("model", model.trim().ifBlank { DEFAULT_MODEL })
                .putInt("font_size", fontSize.coerceIn(14, 30))
                .apply()
        }

        @JavascriptInterface fun getSettings(): String {
            return JSONObject()
                .put("model", prefs.getString("model", DEFAULT_MODEL))
                .put("fontSize", prefs.getInt("font_size", 18))
                .put("hasKey", sanitizeKey(prefs.getString("api_key", "").orEmpty()).isNotBlank())
                .toString()
        }

        @JavascriptInterface fun hasKey(): Boolean {
            return sanitizeKey(prefs.getString("api_key", "").orEmpty()).isNotBlank()
        }

        @JavascriptInterface fun generate(content: String) {
            val key = sanitizeKey(prefs.getString("api_key", "").orEmpty())
            if (key.isBlank()) {
                sendJs("window.onGenerateError && window.onGenerateError(" + JSONObject.quote(
                    "مفيش مفتاح Gemini محفوظ على الجهاز. افتح الإعدادات ← الصق المفتاح ← اضغط «حفظ الإعدادات» ← وبعدها «جرب المفتاح»."
                ) + ")")
                return
            }
            if (content.isBlank()) {
                sendJs("window.onGenerateError && window.onGenerateError(" + JSONObject.quote("النص فاضي. اختار ملف أو الزق كلام المحاضرة الأول.") + ")")
                return
            }
            worker.execute {
                val models = modelChain()
                val errors = mutableListOf<String>()
                for (m in models) {
                    sendJs("window.onGenerateProgress && window.onGenerateProgress(" + JSONObject.quote("ببعت للموديل $m ...") + ")")
                    try {
                        val text = callGemini(key, m, content.take(80000), tiny = false)
                        sendJs("window.onGenerated && window.onGenerated(" + JSONObject.quote(text) + "," + JSONObject.quote(m) + ")")
                        return@execute
                    } catch (e: GeminiHttpException) {
                        errors.add(describe(m, e))
                        if (e.reason == "API_KEY_INVALID" || e.code == 401 || e.code == 403) break
                    } catch (e: Exception) {
                        errors.add("$m → " + (e.message ?: e.javaClass.simpleName))
                    }
                }
                sendJs("window.onGenerateError && window.onGenerateError(" + JSONObject.quote(errors.joinToString("\n")) + ")")
            }
        }

        @JavascriptInterface fun testKey(typedKey: String) {
            val key = sanitizeKey(typedKey).ifBlank { sanitizeKey(prefs.getString("api_key", "").orEmpty()) }
            if (key.isBlank()) {
                sendJs("window.onKeyTestResult && window.onKeyTestResult(false," + JSONObject.quote("مفيش مفتاح. الصق المفتاح في الخانة الأول.") + ")")
                return
            }
            sendJs("window.onKeyTestResult && window.onKeyTestResult(null," + JSONObject.quote("بجرب المفتاح...") + ")")
            worker.execute {
                val models = modelChain()
                val errors = mutableListOf<String>()
                for (m in models) {
                    try {
                        val reply = callGemini(key, m, "قل: تمام", tiny = true)
                        sendJs("window.onKeyTestResult && window.onKeyTestResult(true," + JSONObject.quote(
                            "المفتاح شغال ✅ — الموديل اللي رد: $m\nرد الموديل: " + reply.take(160)
                        ) + ")")
                        return@execute
                    } catch (e: GeminiHttpException) {
                        errors.add(describe(m, e))
                        if (e.reason == "API_KEY_INVALID" || e.code == 401 || e.code == 403) break
                    } catch (e: Exception) {
                        errors.add("$m → " + (e.message ?: e.javaClass.simpleName))
                    }
                }
                sendJs("window.onKeyTestResult && window.onKeyTestResult(false," + JSONObject.quote(errors.joinToString("\n")) + ")")
            }
        }

        @JavascriptInterface fun speak(text: String, utteranceId: String) {
            val id = utteranceId.ifBlank { "studyflow-utterance" }
            runOnUiThread {
                val engine = tts
                if (ttsReady && engine != null) {
                    engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, id)
                } else {
                    sendJs("window.onSpeechDone && window.onSpeechDone(" + JSONObject.quote(id) + ")")
                }
            }
        }

        @JavascriptInterface fun stopSpeaking() {
            runOnUiThread { tts?.stop() }
        }

        @JavascriptInterface fun setSpeechRate(rate: Float) {
            runOnUiThread { tts?.setSpeechRate(rate.coerceIn(0.5f, 2.0f)) }
        }

        @JavascriptInterface fun saveLesson(json: String) {
            try { openFileOutput("last_lesson.json", MODE_PRIVATE).use { it.write(json.toByteArray(Charsets.UTF_8)) } }
            catch (_: Exception) { }
        }

        @JavascriptInterface fun loadLesson(): String {
            return try { openFileInput("last_lesson.json").bufferedReader().use { it.readText() } }
            catch (_: Exception) { "" }
        }
    }

    private fun sanitizeKey(raw: String): String {
        return raw.replace("\u00A0", " ")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .trim('"', '\'', ' ')
            .trim()
    }

    private fun modelChain(): List<String> {
        val selected = prefs.getString("model", DEFAULT_MODEL).orEmpty().trim()
        val chain = LinkedHashSet<String>()
        if (selected.isNotBlank()) chain.add(selected)
        chain.addAll(FALLBACK_MODELS)
        return chain.toList()
    }

    private fun describe(model: String, e: GeminiHttpException): String {
        val reason = if (e.reason.isNotBlank()) " (${e.reason})" else ""
        return "$model → HTTP ${e.code}: ${e.googleMessage}$reason"
    }

    private fun readPickedFile(uri: Uri) {
        worker.execute {
            try {
                val type = contentResolver.getType(uri) ?: ""
                val name = uri.lastPathSegment ?: ""
                val isPdf = type == "application/pdf" || name.lowercase().endsWith(".pdf")
                val text = if (isPdf) {
                    contentResolver.openInputStream(uri)!!.use { input ->
                        PDDocument.load(input).use { doc -> PDFTextStripper().getText(doc) }
                    }
                } else {
                    contentResolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use(BufferedReader::readText)
                }
                if (text.isBlank()) {
                    sendJs("window.onGenerateError && window.onGenerateError(" + JSONObject.quote("الملف مفيهوش نص مقروء. لو PDF ممسوح ضوئيًا محتاج OCR، أو الزق النص يدوي.") + ")")
                } else {
                    sendJs("window.onFileLoaded && window.onFileLoaded(" + JSONObject.quote(text.take(80000)) + ")")
                }
            } catch (e: Exception) {
                sendJs("window.onGenerateError && window.onGenerateError(" + JSONObject.quote("تعذر قراءة الملف: " + (e.message ?: e.javaClass.simpleName)) + ")")
            }
        }
    }

    private fun buildPrompt(source: String): String = """
        أنت مدرس عربي ممتاز. اقرأ محتوى المحاضرة التالي وأنشئ شرحاً تعليمياً واضحاً باللغة العربية.
        أعد JSON صالحاً فقط بالشكل التالي:
        {"explanation":[{"title":"عنوان قصير","text":"شرح النقطة في جملتين أو ثلاث"}],
         "quiz":[{"question":"السؤال","options":["أ","ب","ج","د"],"correctIndex":0,"explanation":"سبب صحة الإجابة"}]}
        اجعل explanation من 6 إلى 12 نقطة مرتبة، وquiz من 5 إلى 10 أسئلة اختيار من متعدد.
        يجب أن تكون الأسئلة والإجابات من محتوى المحاضرة فقط. correctIndex رقم من 0 إلى 3.
        لا تستخدم Markdown ولا تضف أي نص خارج JSON.
        محتوى المحاضرة:
        $source
    """.trimIndent()

    private fun httpPost(urlString: String, apiKey: String, body: String, useQueryParam: Boolean): Pair<Int, String> {
        val url = if (useQueryParam) "$urlString?key=" + URLEncoder.encode(apiKey, "UTF-8") else urlString
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30000
            readTimeout = 120000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            if (!useQueryParam) setRequestProperty("x-goog-api-key", apiKey)
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream?.bufferedReader()?.use { it.readText() } ?: ""
            Pair(code, response)
        } catch (e: Exception) {
            throw IllegalStateException("فشل الاتصال بالشبكة: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            conn.disconnect()
        }
    }

    private fun callGemini(apiKey: String, model: String, source: String, tiny: Boolean): String {
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/" +
            URLEncoder.encode(model, "UTF-8") + ":generateContent"

        val generationConfig = JSONObject()
        if (tiny) {
            generationConfig.put("maxOutputTokens", 32)
        } else {
            generationConfig.put("responseMimeType", "application/json")
            generationConfig.put("maxOutputTokens", 8192)
        }
        if (model.startsWith("gemini-2.5")) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", buildPrompt(source))))))
            .put("generationConfig", generationConfig)
            .toString()

        var response = httpPost(endpoint, apiKey, body, useQueryParam = false)
        if (response.first == 401 || response.first == 403) {
            response = httpPost(endpoint, apiKey, body, useQueryParam = true)
        }
        val code = response.first
        val raw = response.second

        if (code !in 200..299) {
            var message = raw.take(400)
            var reason = ""
            try {
                val err = JSONObject(raw).optJSONObject("error")
                if (err != null) {
                    message = err.optString("message", message)
                    val status = err.optString("status", "")
                    if (status.isNotBlank()) message = "$message ($status)"
                    val details = err.optJSONArray("details")
                    if (details != null) {
                        for (i in 0 until details.length()) {
                            val d = details.optJSONObject(i) ?: continue
                            val r = d.optString("reason", "")
                            if (r.isNotBlank()) { reason = r; break }
                        }
                    }
                }
            } catch (_: Exception) { }
            throw GeminiHttpException(code, message, reason)
        }

        val json = JSONObject(raw)
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val feedback = json.optJSONObject("promptFeedback")
            val blockReason = feedback?.optString("blockReason", "").orEmpty()
            if (blockReason.isNotBlank()) throw IllegalStateException("جوجل رفضت المحتوى: $blockReason")
            throw IllegalStateException("رد جوجل مفيهوش candidates: " + raw.take(300))
        }
        val cand = candidates.getJSONObject(0)
        val parts = cand.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) {
                sb.append(parts.getJSONObject(i).optString("text", ""))
            }
        }
        val finish = cand.optString("finishReason", "")
        if (sb.isBlank()) {
            throw IllegalStateException("الموديل رجع رد فاضي" + if (finish.isNotBlank()) " (finishReason: $finish)" else "")
        }
        return sb.toString()
    }

    private fun sendJs(script: String) {
        runOnUiThread { if (::web.isInitialized) web.evaluateJavascript(script, null) }
    }

    override fun onDestroy() {
        tts?.stop()
        tts?.shutdown()
        worker.shutdownNow()
        if (::web.isInitialized) web.destroy()
        super.onDestroy()
    }
}
