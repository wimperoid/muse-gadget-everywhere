package ai.muse.gadgeteverywhere

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local Mint voice for calls: the irodori-cpu engine (libirodori.so, bundled in jniLibs)
 * runs as a worker process speaking JSON lines, exactly as in papadenkilab/irodori-android.
 * Sentences are queued, synthesized one at a time (PDD model, original codec decoder),
 * and played as PCM chunks arrive. Model and voice files are imported by the user into
 * filesDir/irodori/ from Settings; without them [ready] is false and calls keep the
 * original reply voice.
 */
object IrodoriVoice {
    private const val TAG = "IrodoriVoice"
    const val VOICE_NAME = "custom:mint.voice.gguf"

    fun dir(context: Context): File = File(context.filesDir, "irodori")
    fun modelFile(context: Context): File = File(dir(context), "model.gguf")
    fun voiceFile(context: Context): File = File(dir(context), "mint.voice.gguf")

    fun ready(context: Context): Boolean =
        modelFile(context).length() > 100_000_000 && voiceFile(context).length() > 1_000 &&
            File(context.applicationInfo.nativeLibraryDir, "libirodori.so").exists()

    private val queue = LinkedBlockingQueue<String>()
    private val generation = AtomicInteger(0)
    @Volatile private var worker: Process? = null
    @Volatile private var requests: BufferedWriter? = null
    @Volatile private var responses: BufferedReader? = null
    @Volatile private var sampleRate = 48000
    @Volatile private var track: AudioTrack? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var appContext: Context? = null
    private var requestId = 0

    /** Bytes of synthesized audio queued or playing, roughly; for call state only. */
    @Volatile var pendingBytes: Int = 0
        private set

    // Half-duplex: estimated wall-clock end of current playback. The microphone is
    // muted while speaking (plus a short tail) so Mint's own voice does not echo
    // back and self-trigger the call. Barge-in is off by design.
    @Volatile private var playbackEndMs: Long = 0

    fun isSpeaking(): Boolean =
        queue.isNotEmpty() || System.currentTimeMillis() < playbackEndMs + 300

    fun enqueue(context: Context, sentence: String) {
        val text = sentence.trim()
        if (text.isEmpty()) return
        appContext = context.applicationContext
        playbackEndMs = maxOf(playbackEndMs, System.currentTimeMillis() + 500)
        queue.offer(text)
        ensureThread()
    }

    /** Drop queued sentences and stop current playback (barge-in / hang-up). */
    fun flush() {
        generation.incrementAndGet()
        queue.clear()
        pendingBytes = 0
        playbackEndMs = 0
        try { track?.pause(); track?.flush(); track?.play() } catch (_: Exception) {}
    }

    fun stop() {
        flush()
        try { worker?.destroy() } catch (_: Exception) {}
        worker = null; requests = null; responses = null
        try { track?.release() } catch (_: Exception) {}
        track = null
    }

    private fun ensureThread() {
        if (thread?.isAlive == true) return
        thread = Thread({ loop() }, "irodori-voice").apply { isDaemon = true; start() }
    }

    private fun loop() {
        while (true) {
            val text = try { queue.take() } catch (_: InterruptedException) { return }
            val gen = generation.get()
            try {
                synthesize(text, gen)
            } catch (e: Exception) {
                Log.w(TAG, "synthesis failed: ${e.javaClass.simpleName}")
                stopWorkerOnly()
            }
        }
    }

    private fun stopWorkerOnly() {
        try { worker?.destroy() } catch (_: Exception) {}
        worker = null; requests = null; responses = null
    }

    private fun connect(context: Context) {
        if (worker?.isAlive == true && requests != null) return
        stopWorkerOnly()
        val engine = File(context.applicationInfo.nativeLibraryDir, "libirodori.so")
        val process = ProcessBuilder(
            engine.path, "worker", modelFile(context).path,
            "--threads", "4", "--precision", "int8",
            "--add-voice", "$VOICE_NAME=${voiceFile(context).path}",
        ).redirectError(File(context.cacheDir, "irodori-worker.log")).start()
        worker = process
        responses = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
        requests = BufferedWriter(OutputStreamWriter(process.outputStream, Charsets.UTF_8))
        val ready = JSONObject(responses!!.readLine() ?: throw IllegalStateException("engine exited"))
        if (ready.optString("type") != "ready") throw IllegalStateException("engine not ready")
        sampleRate = ready.getJSONObject("model").optInt("sample_rate", 48000)
        Log.i(TAG, "engine ready, sampleRate=$sampleRate")
    }

    private fun ensureTrack(): AudioTrack {
        track?.let { if (it.sampleRate == sampleRate) return it else it.release() }
        val min = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build(),
            AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build(),
            maxOf(min, sampleRate), AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE)
        check(t.state == AudioTrack.STATE_INITIALIZED) { "AudioTrack not initialized" }
        t.play()
        track = t
        return t
    }

    private fun synthesize(text: String, gen: Int) {
        val context = appContext ?: return
        connect(context)
        val id = (++requestId).toString()
        val request = JSONObject()
            .put("type", "synthesize").put("id", id)
            .put("text", text).put("voice", VOICE_NAME)
            .put("language", "ja").put("keep_tail", true)
            .put("seed", 1234)
            .put("codec_decoder", "original")
        requests!!.write(request.toString()); requests!!.newLine(); requests!!.flush()
        val out = ensureTrack()
        var samples = 0
        while (true) {
            val line = responses!!.readLine() ?: throw IllegalStateException("engine exited")
            val message = JSONObject(line)
            if (message.optString("id") != id) continue
            when (message.optString("type")) {
                "chunk" -> {
                    val pcm = Base64.decode(message.getString("pcm"), Base64.DEFAULT)
                    samples += pcm.size / 2
                    if (gen == generation.get()) {
                        pendingBytes += pcm.size
                        var off = 0
                        while (off < pcm.size && gen == generation.get()) {
                            val n = out.write(pcm, off, pcm.size - off)
                            if (n < 0) throw IllegalStateException("AudioTrack write $n")
                            off += n
                        }
                        pendingBytes = (pendingBytes - pcm.size).coerceAtLeast(0)
                        val chunkMs = pcm.size / 2 * 1000L / sampleRate
                        playbackEndMs = maxOf(playbackEndMs, System.currentTimeMillis()) + chunkMs
                    }
                }
                "end" -> {
                    if (message.optInt("samples") != samples) Log.w(TAG, "sample count mismatch")
                    return
                }
                else -> throw IllegalStateException("engine error")
            }
        }
    }
}
