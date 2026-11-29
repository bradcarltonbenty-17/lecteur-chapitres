package com.lecteur.chapitres

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Voix neuronales hors ligne : Supertonic 3 (intégrée) et voix Piper téléchargeables. */
class VoiceEngines(private val ctx: Context, private val js: (String) -> Unit) {
    private val tag = "Voix"
    private val stDir = "sherpa-onnx-supertonic-3-tts-int8-2026-05-11"
    private val base = "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/"

    class Model(val key: String, val label: String, val desc: String, val archive: String?, val speakers: List<String>)

    val models = listOf(
        Model("st", "Supertonic 3", "La plus naturelle et expressive · 10 voix · intégrée", null, (1..10).map { "voix $it" }),
        Model("miro", "Miro (homme)", "Haute qualité, très claire · prononciation précise · 67 Mo", "vits-piper-fr_FR-miro-high", listOf("Miro")),
        Model("siwis", "Siwis (femme)", "Voix féminine douce · prononciation précise · 67 Mo", "vits-piper-fr_FR-siwis-medium", listOf("Siwis")),
        Model("upmc", "Jessica et Pierre", "Une voix de femme et une d'homme · prononciation précise · 80 Mo", "vits-piper-fr_FR-upmc-medium", listOf("Jessica", "Pierre")),
        Model("tom", "Tom (homme)", "Voix masculine posée · prononciation précise · 67 Mo", "vits-piper-fr_FR-tom-medium", listOf("Tom")),
        Model("tjiho", "Tjiho (homme)", "Voix masculine expressive · prononciation précise · 67 Mo", "vits-piper-fr_FR-tjiho-model3", listOf("Tjiho")),
    )

    private val lock = Object()
    private var curKey: String? = null
    private var cur: OfflineTts? = null
    @Volatile var libOk = false
    private val voicesDir = File(ctx.filesDir, "voices")
    private val progress = ConcurrentHashMap<String, Int>()
    private val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    fun init() { libOk = engine("st") != null }

    private fun installed(m: Model) = m.archive == null || File(voicesDir, "${m.key}/.ok").exists()

    private fun modelDir(key: String): File? {
        val root = File(voicesDir, key)
        if (!File(root, ".ok").exists()) return null
        return root.walkTopDown().maxDepth(3).firstOrNull { d -> d.isDirectory && d.listFiles()?.any { it.name.endsWith(".onnx") } == true }
    }

    /** Charge (ou réutilise) le moteur d'une voix. Un seul en mémoire à la fois. */
    fun engine(key: String): OfflineTts? { synchronized(lock) {
        if (curKey == key && cur != null) return cur
        js("window.__voiceLoading&&window.__voiceLoading(1)")
        try { cur?.release() } catch (_: Throwable) { }
        cur = null; curKey = null
        val e = try {
            if (key == "st") {
                val st = OfflineTtsSupertonicModelConfig(
                    durationPredictor = "$stDir/duration_predictor.int8.onnx",
                    textEncoder = "$stDir/text_encoder.int8.onnx",
                    vectorEstimator = "$stDir/vector_estimator.int8.onnx",
                    vocoder = "$stDir/vocoder.int8.onnx",
                    ttsJson = "$stDir/tts.json",
                    unicodeIndexer = "$stDir/unicode_indexer.bin",
                    voiceStyle = "$stDir/voice.bin",
                )
                OfflineTts(assetManager = ctx.assets, config = OfflineTtsConfig(model = OfflineTtsModelConfig(supertonic = st, numThreads = threads)))
            } else {
                val d = modelDir(key) ?: return null
                val onnx = d.listFiles()!!.first { it.name.endsWith(".onnx") }
                val vits = OfflineTtsVitsModelConfig(
                    model = onnx.absolutePath,
                    tokens = File(d, "tokens.txt").absolutePath,
                    dataDir = File(d, "espeak-ng-data").absolutePath,
                )
                OfflineTts(assetManager = null, config = OfflineTtsConfig(model = OfflineTtsModelConfig(vits = vits, numThreads = threads)))
            }
        } catch (t: Throwable) { Log.e(tag, "chargement $key", t); null }
        cur = e; curKey = if (e != null) key else null
        js("window.__voiceLoading&&window.__voiceLoading(0)")
        return e
    } }

    fun addVoices(arr: JSONArray) {
        if (!libOk) return
        for (m in models) {
            if (!installed(m)) continue
            m.speakers.forEachIndexed { i, sp ->
                val label = if (m.key == "st") "★ Supertonic 3 — $sp (la plus naturelle)" else "★ ${m.label.substringBefore(" (")}${if (m.speakers.size > 1) " — $sp" else ""} (prononciation précise)"
                arr.put(JSONObject().put("name", "neural:${m.key}:$i").put("lang", "fr-FR").put("q", 900).put("net", false).put("neural", true).put("label", label))
            }
        }
    }

    fun catalogJson(): String {
        val arr = JSONArray()
        if (!libOk) return arr.toString()
        for (m in models) arr.put(JSONObject().put("key", m.key).put("label", m.label).put("desc", m.desc)
            .put("bundled", m.archive == null).put("installed", installed(m)).put("progress", progress[m.key] ?: -1))
        return arr.toString()
    }

    fun delete(key: String) {
        synchronized(lock) { if (curKey == key) { try { cur?.release() } catch (_: Throwable) { }; cur = null; curKey = null } }
        File(voicesDir, key).deleteRecursively()
    }

    /** Télécharge une voix depuis les modèles publics sherpa-onnx et la décompresse sur le téléphone. */
    fun download(key: String) {
        val m = models.firstOrNull { it.key == key && it.archive != null } ?: return
        if (progress.containsKey(key)) return
        progress[key] = 0
        Thread {
            val tmp = File(voicesDir, "$key.part")
            var ok = false
            try {
                tmp.deleteRecursively(); tmp.mkdirs()
                var url = URL(base + m.archive + ".tar.bz2")
                var conn: HttpURLConnection
                var hops = 0
                while (true) {
                    conn = url.openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 20000; conn.readTimeout = 60000
                    val code = conn.responseCode
                    if (code in 300..399 && hops++ < 5) { url = URL(url, conn.getHeaderField("Location")); conn.disconnect(); continue }
                    if (code != 200) throw IllegalStateException("HTTP $code")
                    break
                }
                val total = conn.contentLengthLong.coerceAtLeast(1)
                var read = 0L; var last = -1
                val counting = object : FilterInputStream(BufferedInputStream(conn.inputStream, 1 shl 16)) {
                    private fun count(n: Long) {
                        read += n
                        val p = ((read * 100) / total).toInt().coerceIn(0, 99)
                        if (p != last) { last = p; progress[key] = p; js("window.__dlProg&&window.__dlProg('$key',$p)") }
                    }
                    override fun read(): Int { val r = super.read(); if (r >= 0) count(1); return r }
                    override fun read(b: ByteArray, off: Int, len: Int): Int { val r = super.read(b, off, len); if (r > 0) count(r.toLong()); return r }
                }
                val canon = tmp.canonicalPath + File.separator
                TarArchiveInputStream(BZip2CompressorInputStream(counting as InputStream)).use { tar ->
                    var e = tar.nextEntry
                    while (e != null) {
                        val f = File(tmp, e.name)
                        if (!f.canonicalPath.startsWith(canon)) throw SecurityException("chemin invalide")
                        if (e.isDirectory) f.mkdirs() else { f.parentFile?.mkdirs(); f.outputStream().use { tar.copyTo(it) } }
                        e = tar.nextEntry
                    }
                }
                val dest = File(voicesDir, key)
                dest.deleteRecursively()
                if (!tmp.renameTo(dest)) throw IllegalStateException("renommage")
                File(dest, ".ok").writeText("ok")
                ok = modelDir(key) != null
            } catch (t: Throwable) {
                Log.e(tag, "téléchargement $key", t)
            } finally {
                tmp.deleteRecursively()
                progress.remove(key)
                js("window.__dlDone&&window.__dlDone('$key',${ok})")
            }
        }.start()
    }

    /** Lecture : la phrase suivante est synthétisée pendant que la précédente est jouée. */
    fun play(gen: AtomicInteger, g: Int, list: JSONArray, pauses: JSONArray, start: Int, key: String, sid: Int, speed: Float, steps: Int,
             onStart: (Int) -> Unit, onDone: (Int) -> Unit) {
        Thread {
            val eng = engine(key) ?: return@Thread
            if (gen.get() != g) return@Thread
            val sr = eng.sampleRate()
            val q = ArrayBlockingQueue<Pair<Int, FloatArray>>(3)
            val producer = Thread {
                for (i in start until list.length()) {
                    if (gen.get() != g) break
                    val samples = try {
                        synchronized(lock) {
                            val e = engine(key) ?: throw IllegalStateException("voix")
                            if (key == "st") e.generateWithConfig(list.getString(i), GenerationConfig(sid = sid, speed = speed, numSteps = steps, extra = mapOf("lang" to "fr"))).samples
                            else e.generate(list.getString(i), sid, speed).samples
                        }
                    } catch (t: Throwable) { Log.e(tag, "synthèse", t); FloatArray(0) }
                    while (gen.get() == g && !q.offer(i to samples, 200, TimeUnit.MILLISECONDS)) { }
                }
                while (gen.get() == g && !q.offer(-1 to FloatArray(0), 200, TimeUnit.MILLISECONDS)) { }
            }
            producer.start()

            val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(minBuf * 2)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track.play()
            var last = -1
            var finished = false
            while (gen.get() == g) {
                val item = q.poll(200, TimeUnit.MILLISECONDS) ?: continue
                if (item.first < 0) { finished = true; break }
                onStart(item.first)
                val s = fade(trim(item.second, sr), sr)
                var off = 0
                while (off < s.size && gen.get() == g) {
                    val w = track.write(s, off, minOf(2048, s.size - off), AudioTrack.WRITE_BLOCKING)
                    if (w <= 0) break
                    off += w
                }
                val ms = pauses.optInt(item.first, 220)
                if (gen.get() == g) { val p = FloatArray((sr * ms / 1000.0 / speed).toInt()); track.write(p, 0, p.size, AudioTrack.WRITE_BLOCKING) }
                last = item.first
            }
            if (finished && gen.get() == g) {
                track.stop(); Thread.sleep(250)
                onDone(last)
            } else { track.pause(); track.flush() }
            track.release()
        }.start()
    }

    /** Retire les silences au début et à la fin : les pauses sont gérées par nous, de façon régulière. */
    private fun trim(s: FloatArray, sr: Int): FloatArray {
        if (s.isEmpty()) return s
        val th = 0.012f
        var a = 0; while (a < s.size && kotlin.math.abs(s[a]) < th) a++
        var b = s.size - 1; while (b > a && kotlin.math.abs(s[b]) < th) b--
        val pad = sr / 50
        return s.copyOfRange(maxOf(0, a - pad), minOf(s.size, b + pad))
    }

    /** Fondu de 8 ms pour éviter les petits clics entre phrases. */
    private fun fade(s: FloatArray, sr: Int): FloatArray {
        val n = minOf(s.size / 2, sr / 125)
        for (i in 0 until n) { val k = i.toFloat() / n; s[i] *= k; s[s.size - 1 - i] *= k }
        return s
    }
}
