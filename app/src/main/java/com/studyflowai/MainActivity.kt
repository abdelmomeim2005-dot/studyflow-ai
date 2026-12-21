package com.studyflowai

import android.net.Uri
import android.provider.OpenableColumns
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
        private const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
        private const val BASE = "https://generativelanguage.googleapis.com/v1beta"
        private val PRIORITY_MODELS = listOf(
            "gemini-3.5-flash-lite",
            "gemini-3.8-flash",
            "gemini-flash-latest",
            "gemini-3.5-flash"
        )
    }

    private class GeminiHttpException(val code: Int, val googleMessage: String, val reason: String) :
        Exception("HTTP $code: $googleMessage" + if (reason.isNotBlank()) " [$reason]" else "")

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

    // ---------------- JS bridge ----------------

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
                .put("lastModel", prefs.getString("last_model", ""))
                .put("hasKey", sanitizeKey(prefs.getString("api_key", "").orEmpty()).isNotBlank())
                .toString()
        }

        @JavascriptInterface fun hasKey(): Boolean =
            sanitizeKey(prefs.getString("api_key", "").orEmpty()).isNotBlank()

        @JavascriptInterface fun generate(content: String) {
            val key = sanitizeKey(prefs.getString("api_key", "").orEmpty())
            if (key.isBlank()) {
                fail("مفيش مفتاح Gemini محفوظ على الجهاز. افتح الإعدادات ← الصق المفتاح ← «حفظ الإعدادات» ← وبعدها «جرب المفتاح».")
                return
            }
            if (content.isBlank()) {
                fail("النص فاضي. اختار ملف أو الزق كلام المحاضرة الأول.")
                return
            }
            worker.execute { runGeneration(key, content.take(80000)) }
        }

        @JavascriptInterface fun testKey(typedKey: String) {
            val key = sanitizeKey(typedKey).ifBlank { sanitizeKey(prefs.getString("api_key", "").orEmpty()) }
            if (key.isBlank()) {
                sendJs("window.onKeyTestResult && window.onKeyTestResult(false," + JSONObject.quote("مفيش مفتاح. الصق المفتاح في الخانة الأول.") + ")")
                return
            }
            sendJs("window.onKeyTestResult && window.onKeyTestResult(null," + JSONObject.quote("بجرب المفتاح...") + ")")
            worker.execute {
                val notes = mutableListOf<String>()
                val chain = buildModelChain(mutableListOf())
                for (m in chain) {
                    try {
                        val reply = callWithRetry(key, m, "قل: تمام", useInteractions = false, tiny = true)
                        prefs.edit().putString("last_model", m).apply()
                        notes.add(m + ": شغال ✅")
                        sendJs("window.onKeyTestResult && window.onKeyTestResult(true," + JSONObject.quote(
                            "المفتاح شغال ✅\n" + notes.joinToString("\n") + "\n\nرد الموديل: " + reply.take(120)
                        ) + ")")
                        return@execute
                    } catch (e: GeminiHttpException) {
                        notes.add(m + ": " + if (e.code == 503) "503 (جوجل مشغولة)" else "HTTP " + e.code + " — " + e.googleMessage.take(90))
                        if (authFailure(e)) break
                    } catch (e: Exception) {
                        notes.add(m + ": " + (e.message ?: e.javaClass.simpleName))
                    }
                }
                val first = chain.firstOrNull() ?: DEFAULT_MODEL
                try {
                    val reply = callWithRetry(key, first, "قل: تمام", useInteractions = true, tiny = true)
                    prefs.edit().putString("last_model", first + " (Interactions)").apply()
                    notes.add("Interactions/" + first + ": شغال ✅")
                    sendJs("window.onKeyTestResult && window.onKeyTestResult(true," + JSONObject.quote(
                        "المفتاح شغال ✅ (Interactions API)\n" + notes.joinToString("\n") + "\n\nرد الموديل: " + reply.take(120)
                    ) + ")")
                } catch (e: Exception) {
                    notes.add("Interactions/" + first + ": " + (e.message ?: e.javaClass.simpleName))
                    sendJs("window.onKeyTestResult && window.onKeyTestResult(false," + JSONObject.quote(notes.joinToString("\n")) + ")")
                }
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

    // ---------------- generation ----------------

    private fun runGeneration(key: String, content: String) {
        val errors = mutableListOf<String>()
        var busy = 0
        var other = 0
        val chain = buildModelChain(errors)
        progress("الموديلات اللي هنجربها: " + chain.joinToString(", "))

        for (m in chain) {
            progress("ببعت للموديل " + m + " ...")
            try {
                val text = callWithRetry(key, m, buildPrompt(content), useInteractions = false)
                prefs.edit().putString("last_model", m).apply()
                sendJs("window.onGenerated && window.onGenerated(" + JSONObject.quote(text) + "," + JSONObject.quote(m) + ")")
                return
            } catch (e: GeminiHttpException) {
                if (e.code == 503) busy++ else other++
                errors.add(describe(m, e))
                if (authFailure(e)) { failWith(errors); return }
            } catch (e: Exception) {
                other++
                errors.add(m + " → " + (e.message ?: e.javaClass.simpleName))
            }
        }

        progress("generateContent مش نافع، بجرب Interactions API ...")
        for (m in chain.take(4)) {
            try {
                val text = callWithRetry(key, m, buildPrompt(content), useInteractions = true)
                prefs.edit().putString("last_model", m + " (Interactions)").apply()
                sendJs("window.onGenerated && window.onGenerated(" + JSONObject.quote(text) + "," + JSONObject.quote(m + " (Interactions)") + ")")
                return
            } catch (e: GeminiHttpException) {
                if (e.code == 503) busy++ else other++
                errors.add("Interactions/" + m + " → " + (e.message ?: e.javaClass.simpleName))
            } catch (e: Exception) {
                other++
                errors.add("Interactions/" + m + " → " + (e.message ?: e.javaClass.simpleName))
            }
        }

        if (busy > 0 && other == 0) {
            sendJs("window.onBusy && window.onBusy(" + JSONObject.quote(errors.joinToString("\n")) + ")")
        } else {
            failWith(errors)
        }
    }

    private fun callWithRetry(key: String, model: String, prompt: String, useInteractions: Boolean, tiny: Boolean = false): String {
        val waits = longArrayOf(0L, 2000L, 4000L)
        var lastError: Exception? = null
        for (wait in waits) {
            if (wait > 0) Thread.sleep(wait)
            try {
                return if (useInteractions) callInteractions(key, model, prompt)
                else callGenerateContent(key, model, prompt, tiny)
            } catch (e: GeminiHttpException) {
                lastError = e
                if (e.code != 503) throw e
            }
        }
        throw lastError ?: IllegalStateException("فشل غير معروف")
    }

    private fun fail(msg: String) {
        sendJs("window.onGenerateError && window.onGenerateError(" + JSONObject.quote(msg) + ")")
    }

    private fun failWith(errors: List<String>) {
        fail(errors.joinToString("\n").ifBlank { "فشل غير معروف." })
    }

    private fun progress(msg: String) {
        sendJs("window.onGenerateProgress && window.onGenerateProgress(" + JSONObject.quote(msg) + ")")
    }

    private fun authFailure(e: GeminiHttpException): Boolean =
        e.reason == "API_KEY_INVALID" || e.code == 401 || e.code == 403

    private fun describe(model: String, e: GeminiHttpException): String {
        val reason = if (e.reason.isNotBlank()) " (${e.reason})" else ""
        return "$model → HTTP ${e.code}: ${e.googleMessage}$reason"
    }

    private fun buildModelChain(errors: MutableList<String>): List<String> {
        val chain = LinkedHashSet<String>()
        val selected = prefs.getString("model", DEFAULT_MODEL).orEmpty().trim()
        if (selected.isNotBlank() && selected != "auto") chain.add(selected)
        chain.addAll(PRIORITY_MODELS)
        try {
            val discovered = listModels(sanitizeKey(prefs.getString("api_key", "").orEmpty()))
            if (discovered.isEmpty()) errors.add("اكتشاف الموديلات: القائمة رجعت فاضية.")
            discovered.filter { it.contains("flash") || it.contains("lite") }.forEach { chain.add(it) }
        } catch (e: Exception) {
            errors.add("اكتشاف الموديلات: " + (e.message ?: e.javaClass.simpleName))
        }
        return chain.toList().take(8)
    }

    private fun listModels(apiKey: String): List<String> {
        var r = httpGet("$BASE/models?pageSize=200", apiKey, useQueryParam = false)
        if (r.first == 401 || r.first == 403) r = httpGet("$BASE/models?pageSize=200", apiKey, useQueryParam = true)
        if (r.first !in 200..299) {
            val parsed = parseGoogleError(r.second)
            throw GeminiHttpException(r.first, parsed.first, parsed.second)
        }
        val arr = JSONObject(r.second).optJSONArray("models") ?: return emptyList()
        val names = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name", "").removePrefix("models/")
            if (name.isBlank()) continue
            val methods = o.optJSONArray("supportedGenerationMethods")
            var supports = methods == null
            if (methods != null) {
                for (j in 0 until methods.length()) {
                    if (methods.optString(j) == "generateContent") { supports = true; break }
                }
            }
            if (supports) names.add(name)
        }
        fun score(n: String): Int {
            var s = 0
            if (n.contains("flash-latest")) s -= 200
            if (n.contains("3.8-flash")) s -= 150
            if (n.contains("flash")) s -= 80
            if (n.contains("lite")) s += 40
            if (n.contains("pro")) s += 60
            if (n.contains("tts") || n.contains("image") || n.contains("live") ||
                n.contains("embedding") || n.contains("vision") || n.contains("audio")) s += 1000
            return s
        }
        return names.filter { score(it) < 1000 }.sortedBy { score(it) }
    }

    private fun sanitizeKey(raw: String): String {
        return raw.replace("\u00A0", " ")
            .replace("\r", "")
            .replace("\n", "")
            .trim()
            .trim('"', '\'', ' ')
            .trim()
    }

    // ---------------- http ----------------

    private fun httpPost(urlString: String, apiKey: String, body: String, useQueryParam: Boolean): Pair<Int, String> {
        val url = if (useQueryParam) "$urlString" + (if (urlString.contains("?")) "&" else "?") + "key=" + URLEncoder.encode(apiKey, "UTF-8") else urlString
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
            Pair(code, stream?.bufferedReader()?.use { it.readText() } ?: "")
        } catch (e: Exception) {
            throw IllegalStateException("فشل الاتصال بالشبكة: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            conn.disconnect()
        }
    }

    private fun httpGet(urlString: String, apiKey: String, useQueryParam: Boolean): Pair<Int, String> {
        val url = if (useQueryParam) "$urlString" + (if (urlString.contains("?")) "&" else "?") + "key=" + URLEncoder.encode(apiKey, "UTF-8") else urlString
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 30000
            readTimeout = 60000
            if (!useQueryParam) setRequestProperty("x-goog-api-key", apiKey)
        }
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            Pair(code, stream?.bufferedReader()?.use { it.readText() } ?: "")
        } catch (e: Exception) {
            throw IllegalStateException("فشل الاتصال بالشبكة: " + e.javaClass.simpleName + ": " + (e.message ?: ""))
        } finally {
            conn.disconnect()
        }
    }

    private fun parseGoogleError(raw: String): Pair<String, String> {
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
        return Pair(message, reason)
    }

    // ---------------- gemini calls ----------------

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

    private fun callGenerateContent(apiKey: String, model: String, prompt: String, tiny: Boolean = false): String {
        val endpoint = "$BASE/models/" + URLEncoder.encode(model, "UTF-8") + ":generateContent"
        val generationConfig = JSONObject()
        if (tiny) {
            generationConfig.put("maxOutputTokens", 32)
        } else {
            generationConfig.put("responseMimeType", "application/json")
            generationConfig.put("maxOutputTokens", 8192)
            if (model.startsWith("gemini-2.5")) {
                generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
            }
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", generationConfig)
            .toString()

        var response = httpPost(endpoint, apiKey, body, useQueryParam = false)
        if (response.first == 401 || response.first == 403) response = httpPost(endpoint, apiKey, body, useQueryParam = true)
        val code = response.first
        val raw = response.second
        if (code !in 200..299) {
            val parsed = parseGoogleError(raw)
            throw GeminiHttpException(code, parsed.first, parsed.second)
        }
        val json = JSONObject(raw)
        val candidates = json.optJSONArray("candidates")
        if (candidates == null || candidates.length() == 0) {
            val blockReason = json.optJSONObject("promptFeedback")?.optString("blockReason", "").orEmpty()
            if (blockReason.isNotBlank()) throw IllegalStateException("جوجل رفضت المحتوى: $blockReason")
            throw IllegalStateException("رد جوجل مفيهوش candidates: " + raw.take(300))
        }
        val cand = candidates.getJSONObject(0)
        val parts = cand.optJSONObject("content")?.optJSONArray("parts")
        val sb = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) sb.append(parts.getJSONObject(i).optString("text", ""))
        }
        val finish = cand.optString("finishReason", "")
        if (sb.isBlank()) throw IllegalStateException("الموديل رجع رد فاضي" + if (finish.isNotBlank()) " (finishReason: $finish)" else "")
        return sb.toString()
    }

    private fun callInteractions(apiKey: String, model: String, prompt: String): String {
        val endpoint = "$BASE/interactions"
        val body = JSONObject().put("model", model).put("input", prompt).toString()
        var response = httpPost(endpoint, apiKey, body, useQueryParam = false)
        if (response.first == 401 || response.first == 403) response = httpPost(endpoint, apiKey, body, useQueryParam = true)
        val code = response.first
        val raw = response.second
        if (code !in 200..299) {
            val parsed = parseGoogleError(raw)
            throw GeminiHttpException(code, parsed.first, parsed.second)
        }
        val sb = StringBuilder()
        collectText(JSONObject(raw), sb)
        val text = sb.toString().trim()
        if (text.isBlank()) throw IllegalStateException("رد Interactions مفيهوش نص: " + raw.take(300))
        return text
    }

    private fun collectText(node: Any?, sb: StringBuilder) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (v is String) {
                        val lk = k.lowercase()
                        if (lk == "text" || lk == "output_text" || lk == "content") sb.append(v).append("\n")
                    } else {
                        collectText(v, sb)
                    }
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collectText(node.opt(i), sb)
        }
    }

    // ---------------- files ----------------

    private fun readPickedFile(uri: Uri) {
        worker.execute {
            var name = uri.lastPathSegment ?: "ملف"
            try {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0 && c.moveToFirst()) name = c.getString(idx) ?: name
                }
            } catch (_: Exception) { }
            try {
                val type = contentResolver.getType(uri) ?: ""
                val isPdf = type == "application/pdf" || name.lowercase().endsWith(".pdf")
                var pages = 0
                val text = if (isPdf) {
                    contentResolver.openInputStream(uri)!!.use { input ->
                        PDDocument.load(input).use { doc ->
                            pages = doc.numberOfPages
                            PDFTextStripper().getText(doc)
                        }
                    }
                } else {
                    contentResolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use(BufferedReader::readText)
                }
                if (text.isBlank()) {
                    fail("الملف مفيهوش نص مقروء. لو PDF ممسوح ضوئيًا محتاج OCR، أو الزق النص يدوي.")
                } else {
                    sendJs("window.onFileLoaded && window.onFileLoaded(" +
                        JSONObject.quote(text.take(80000)) + "," +
                        JSONObject.quote(name) + "," + pages + ")")
                }
            } catch (e: Exception) {
                fail("تعذر قراءة الملف: " + (e.message ?: e.javaClass.simpleName))
            }
        }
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
