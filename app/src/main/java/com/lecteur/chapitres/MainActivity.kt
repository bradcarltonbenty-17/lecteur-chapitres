package com.lecteur.chapitres

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.util.Log
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {
    private val tag = "Lecteur"
    private val pickFile = 1

    private lateinit var web: WebView
    private var sys: TextToSpeech? = null
    @Volatile private var sysReady = false
    private val engines by lazy { VoiceEngines(this) { c -> js(c) } }
    private val gen = AtomicInteger(0)
    private var fileCb: ValueCallback<Array<Uri>>? = null
    private var wake: PowerManager.WakeLock? = null
    private val recognizer by lazy { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
    private val langClient by lazy { LanguageIdentification.getClient() }
    private val translators = java.util.concurrent.ConcurrentHashMap<String, Translator>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = true
            @Suppress("DEPRECATION") allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION") allowUniversalAccessFromFileURLs = true
            mediaPlaybackRequiresUserGesture = false
        }
        web.webViewClient = WebViewClient()
        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                fileCb?.onReceiveValue(null)
                fileCb = cb
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "application/epub+zip", "image/*", "application/octet-stream"))
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, params.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                }
                return try { startActivityForResult(i, pickFile); true } catch (e: Exception) { fileCb = null; false }
            }
        }

        sys = TextToSpeech(this) { s ->
            if (s != TextToSpeech.SUCCESS) return@TextToSpeech
            sys?.language = Locale.FRANCE
            sys?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String) { callId("__ttsStart", id) }
                override fun onDone(id: String) { callId("__ttsDone", id) }
                @Deprecated("") override fun onError(id: String) { callId("__ttsDone", id) }
            })
            sysReady = true
            notifyReady()
        }

        /* chargement de la voix neuronale intégrée (quelques secondes) */
        Thread { engines.init(); notifyReady() }.start()

        web.addJavascriptInterface(Bridge(), "AndroidTTS")
        web.loadUrl("file:///android_asset/index.html")
    }

    private fun notifyReady() { web.post { web.evaluateJavascript("window.__ttsReady&&window.__ttsReady()", null) } }

    private fun js(code: String) { web.post { web.evaluateJavascript(code, null) } }

    private fun callId(fn: String, id: String?) {
        val p = id?.split(":") ?: return
        if (p.size != 2) return
        js("window.$fn&&window.$fn(${p[0].toInt()},${p[1].toInt()})")
    }

    private fun holdWake(on: Boolean) {
        if (on) {
            if (wake == null) wake = (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lecteur:lecture").apply { setReferenceCounted(false) }
            wake?.acquire(4 * 60 * 60 * 1000L)
        } else wake?.let { if (it.isHeld) it.release() }
    }

    inner class Bridge {
        @JavascriptInterface
        fun voices(): String {
            val arr = JSONArray()
            engines.addVoices(arr)
            if (sysReady) try {
                for (v in sys!!.voices) {
                    if (v.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) == true) continue
                    arr.put(JSONObject().put("name", v.name).put("lang", v.locale.toLanguageTag()).put("q", v.quality).put("net", v.isNetworkConnectionRequired))
                }
            } catch (_: Exception) { }
            return arr.toString()
        }

        @JavascriptInterface fun catalog(): String = engines.catalogJson()
        @JavascriptInterface fun download(key: String) = engines.download(key)
        @JavascriptInterface fun deleteVoice(key: String) = engines.delete(key)

        @JavascriptInterface
        fun speakList(g: Int, json: String, pausesJson: String, start: Int, voice: String, rate: Float, steps: Int) {
            gen.set(g)
            sys?.stop()
            val list = try { JSONArray(json) } catch (e: Exception) { return }
            val pauses = try { JSONArray(pausesJson) } catch (e: Exception) { JSONArray() }
            holdWake(true)
            if (voice.startsWith("neural:") && engines.libOk) {
                val p = voice.split(":")
                engines.play(gen, g, list, pauses, maxOf(0, start), p.getOrElse(1) { "st" }, p.getOrNull(2)?.toIntOrNull() ?: 0, rate, steps.coerceIn(2, 32),
                    { i -> callId("__ttsStart", "$g:$i") }, { i -> callId("__ttsDone", "$g:$i") })
                return
            }
            val t = sys ?: return
            if (!sysReady) return
            if (voice.isNotEmpty()) t.voices?.firstOrNull { it.name == voice }?.let { t.voice = it }
            t.setSpeechRate(rate)
            for (i in maxOf(0, start) until list.length()) {
                t.speak(list.getString(i), TextToSpeech.QUEUE_ADD, null, "$g:$i")
                t.playSilentUtterance(pauses.optInt(i, 200).toLong(), TextToSpeech.QUEUE_ADD, "pause")
            }
        }

        @JavascriptInterface
        fun stop() {
            gen.incrementAndGet()
            sys?.stop()
            holdWake(false)
        }

        @JavascriptInterface
        fun langId(id: Int, text: String) {
            fun done(c: String) = js("window.__langDone&&window.__langDone($id,${JSONObject.quote(c)})")
            try {
                langClient.identifyLanguage(text)
                    .addOnSuccessListener { c -> done(c ?: "und") }
                    .addOnFailureListener { done("und") }
            } catch (t: Throwable) { done("und") }
        }

        /* traduit une liste de morceaux vers le français, un par un, avec progression */
        @JavascriptInterface
        fun translate(id: Int, src: String, json: String) {
            fun done(arr: JSONArray?) = js("window.__trDone&&window.__trDone($id,${if (arr == null) "null" else JSONObject.quote(arr.toString())})")
            try {
                val from = TranslateLanguage.fromLanguageTag(src) ?: return done(null)
                val input = JSONArray(json)
                val tr = translators.getOrPut(from) {
                    Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(TranslateLanguage.FRENCH).build())
                }
                tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
                    .addOnSuccessListener {
                        val out = arrayOfNulls<String>(input.length())
                        fun step(i: Int) {
                            if (i >= input.length()) { done(JSONArray(out.map { it ?: "" })); return }
                            if (i % 3 == 0) js("window.__trProg&&window.__trProg($id,$i,${input.length()})")
                            val s = input.getString(i)
                            tr.translate(s)
                                .addOnSuccessListener { r -> out[i] = r; step(i + 1) }
                                .addOnFailureListener { out[i] = s; step(i + 1) }
                        }
                        step(0)
                    }
                    .addOnFailureListener { done(null) }
            } catch (t: Throwable) { Log.e(tag, "traduction", t); done(null) }
        }

        @JavascriptInterface
        fun ocr(id: Int, b64: String) {
            fun done(s: String): Unit = js("window.__ocrDone&&window.__ocrDone($id,${JSONObject.quote(s)})")
            try {
                val bytes = Base64.decode(b64, Base64.DEFAULT)
                val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return done("")
                recognizer.process(InputImage.fromBitmap(bmp, 0))
                    .addOnSuccessListener { r ->
                        val text = r.textBlocks.joinToString("\n\n") { b ->
                            val sb = StringBuilder()
                            for (l in b.lines) {
                                val s = l.text.trim()
                                if (sb.endsWith("-")) { sb.setLength(sb.length - 1); sb.append(s) }
                                else { if (sb.isNotEmpty()) sb.append(' '); sb.append(s) }
                            }
                            sb.toString()
                        }
                        done(text)
                    }
                    .addOnFailureListener { done("") }
            } catch (t: Throwable) { done("") }
        }
    }

    @Deprecated("")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        if (req == pickFile) {
            val uris = mutableListOf<Uri>()
            if (res == RESULT_OK && data != null) {
                data.clipData?.let { c -> for (i in 0 until c.itemCount) uris.add(c.getItemAt(i).uri) }
                if (uris.isEmpty()) data.data?.let { uris.add(it) }
            }
            fileCb?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
            fileCb = null
            return
        }
        @Suppress("DEPRECATION") super.onActivityResult(req, res, data)
    }

    @Deprecated("")
    override fun onBackPressed() { moveTaskToBack(true) }

    override fun onDestroy() {
        gen.incrementAndGet()
        sys?.shutdown()
        holdWake(false)
        web.destroy()
        super.onDestroy()
    }
}
