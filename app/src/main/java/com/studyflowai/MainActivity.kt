package com.studyflowai

import android.app.Activity
import android.content.Intent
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
import java.io.InputStreamReader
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
        private const val FALLBACK_MODEL = "gemini-2.0-flash"
    }

    private val filePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) readPickedFile(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, true)
        PDFBoxResourceLoader.init(applicationContext)
        tts = TextToSpeech(this, this)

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
        if (!arabicOk) {
            engine.setLanguage(Locale.getDefault())
        }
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
            runOnUiThread { filePicker.launch(arrayOf("application/pdf", "text/plain")) }
        }

        @JavascriptInterface fun saveSettings(apiKey: String, model: String, fontSize: Int) {
            val editor = prefs.edit()
            if (apiKey.trim().isNotBlank()) editor.putString("api_key", apiKey.trim())
            editor.putString("model", model.trim().ifBlank { "gemini-2.5-flash" })
                .putInt("font_size", fontSize.coerceIn(14, 30))
                .apply()
        }

        @JavascriptInterface fun getSettings(): String {
            return JSONObject().put("model", prefs.getString("model", "gemini-2.5-flash"))
                .put("fontSize", prefs.getInt("font_size", 18))
                .put("hasKey", !prefs.getString("api_key", "").isNullOrBlank()).toString()
        }

        @JavascriptInterface fun generate(content: String) {
            val key = prefs.getString("api_key", "").orEmpty()
            val model = prefs.getString("model", "gemini-2.5-flash").orEmpty()
            if (key.isBlank()) {
                sendJs("window.onGenerateError('أضف مفتاح Gemini API من الإعدادات أولاً.')")
                return
            }
            if (content.isBlank()) {
                sendJs("window.onGenerateError('أضف نص المحاضرة أولاً.')")
                return
            }
            worker.execute {
                try {
                    val models = if (model == FALLBACK_MODEL) listOf(model) else listOf(model, FALLBACK_MODEL)
                    var result: JSONObject? = null
                    var lastError: Exception? = null
                    for (candidate in models) {
                        try {
                            result = callGemini(key, candidate, content.take(80000))
                            break
                        } catch (e: Exception) {
                            lastError = e
                            val msg = e.message ?: ""
                            val modelProblem = msg.contains("HTTP 404") || msg.contains("HTTP 400")
                            if (!modelProblem) break
                        }
                    }
                    if (result == null) throw lastError ?: IllegalStateException("تعذر إنشاء الشرح")
                    val encoded = JSONObject.quote(result.toString())
                    sendJs("window.onGenerated(JSON.parse($encoded))")
                } catch (e: Exception) {
                    sendJs("window.onGenerateError(${JSONObject.quote(e.message ?: "تعذر إنشاء الشرح")})")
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

    private fun readPickedFile(uri: Uri) {
        worker.execute {
            try {
                val type = contentResolver.getType(uri) ?: ""
                val text = if (type == "application/pdf" || uri.toString().lowercase().endsWith(".pdf")) {
                    contentResolver.openInputStream(uri)!!.use { input ->
                        PDDocument.load(input).use { doc ->
                            PDFTextStripper().getText(doc)
                        }
                    }
                } else {
                    contentResolver.openInputStream(uri)!!.bufferedReader(Charsets.UTF_8).use(BufferedReader::readText)
                }
                val safe = JSONObject.quote(text.take(80000))
                sendJs("window.onFileLoaded($safe)")
            } catch (e: Exception) {
                sendJs("window.onGenerateError(${JSONObject.quote("تعذر قراءة الملف: ${e.message ?: "خطأ غير معروف"}")})")
            }
        }
    }

    private fun callGemini(apiKey: String, model: String, source: String): JSONObject {
        val prompt = """
            أنت مدرس عربي ممتاز. اقرأ محتوى المحاضرة التالي وأنشئ شرحاً تعليمياً واضحاً باللغة العربية.
            أعد JSON صالحاً فقط بالشكل التالي:
            {"explanation":[{"title":"عنوان قصير","text":"شرح النقطة في جملتين أو ثلاث"}],
             "quiz":[{"question":"السؤال","options":["أ","ب","ج","د"],"correctIndex":0,"explanation":"سبب صحة الإجابة"}]}
            اجعل explanation من 6 إلى 12 نقطة مرتبة، وquiz عشرة أسئلة اختيار من متعدد بالضبط.
            يجب أن تكون الأسئلة والإجابات من محتوى المحاضرة فقط. correctIndex رقم من 0 إلى 3.
            لا تستخدم Markdown ولا تضف أي نص خارج JSON.
            محتوى المحاضرة:
            $source
        """.trimIndent()

        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/${URLEncoder.encode(model, "UTF-8")}:generateContent"
        val generationConfig = JSONObject()
            .put("responseMimeType", "application/json")
            .put("maxOutputTokens", 8192)
        if (model.startsWith("gemini-2.5")) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }
        val body = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", prompt)))))
            .put("generationConfig", generationConfig)
            .toString()

        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 30000
            readTimeout = 90000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) throw IllegalStateException("Gemini HTTP $code: ${response.take(500)}")
            val text = JSONObject(response).getJSONArray("candidates")
                .getJSONObject(0).getJSONObject("content").getJSONArray("parts")
                .getJSONObject(0).getString("text")
            return JSONObject(text.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()).also {
                require(it.optJSONArray("explanation") != null && it.optJSONArray("quiz") != null) {
                    "استجابة Gemini لا تحتوي على explanation و quiz."
                }
            }
        } finally { conn.disconnect() }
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
