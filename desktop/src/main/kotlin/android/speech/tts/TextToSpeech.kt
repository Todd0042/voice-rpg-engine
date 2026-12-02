package android.speech.tts

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import com.google.gson.JsonParser
import java.io.File
import java.util.Collections
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

class Voice(
    val name: String,
    val locale: Locale = Locale.US,
    val quality: Int = 400,
    val latency: Int = 200,
    val isNetworkConnectionRequired: Boolean = false,
    val features: Set<String>? = emptySet()
)

abstract class UtteranceProgressListener {
    abstract fun onStart(utteranceId: String?)
    abstract fun onDone(utteranceId: String?)
    open fun onStop(utteranceId: String?, interrupted: Boolean) {}
    abstract fun onError(utteranceId: String?)
    open fun onError(utteranceId: String?, errorCode: Int) {}
}

class TextToSpeech(context: Context?, private val listener: OnInitListener?) {

    interface OnInitListener {
        fun onInit(status: Int)
    }

    object Engine {
        const val ACTION_INSTALL_TTS_DATA: String = "android.speech.tts.engine.INSTALL_TTS_DATA"
        const val KEY_FEATURE_NOT_INSTALLED: String = "notInstalled"
        const val KEY_PARAM_VOLUME: String = "volume"
    }

    private data class PiperModel(
        val name: String,
        val file: File,
        val locale: Locale,
        val sampleRate: Int
    )

    private enum class AudioPlayerKind { PW_PLAY, PAPLAY, APLAY }

    private data class AudioPlayer(val binary: File, val kind: AudioPlayerKind) {
        fun command(sampleRate: Int): List<String> = when (kind) {
            AudioPlayerKind.PW_PLAY -> listOf(
                binary.absolutePath, "--rate", sampleRate.toString(), "--channels", "1", "--format", "s16", "-"
            )
            AudioPlayerKind.PAPLAY -> listOf(
                binary.absolutePath, "--raw", "--rate=$sampleRate", "--channels=1", "--format=s16le"
            )
            AudioPlayerKind.APLAY -> listOf(
                binary.absolutePath, "-q", "-t", "raw", "-r", sampleRate.toString(), "-c", "1", "-f", "S16_LE", "-"
            )
        }
    }

    private val models: Map<String, PiperModel> = discoverModels()
    val voices: Set<Voice> = models.values.map { Voice(name = it.name, locale = it.locale) }.toSet()
    var voice: Voice? = voices.firstOrNull()

    private var speechRate: Float = 1.0f
    private var pitch: Float = 1.0f
    @Volatile private var progressListener: UtteranceProgressListener? = null
    @Volatile private var activeProcesses: List<Process> = emptyList()
    @Volatile private var activeCancelFlag: AtomicBoolean? = null
    @Volatile private var isShutdown: Boolean = false

    init {
        activeEngines.add(this)
        val ready = models.isNotEmpty() && piperBinary != null && audioPlayer != null
        val status = if (ready) SUCCESS else ERROR
        // Post asynchronously so callers assigning `tts = TextToSpeech(ctx, this)` see a non-null field in onInit.
        SwingUtilities.invokeLater {
            if (!isShutdown) {
                listener?.onInit(status)
            }
        }
    }

    fun setLanguage(loc: Locale): Int = isLanguageAvailable(loc)

    fun isLanguageAvailable(loc: Locale): Int {
        if (models.isEmpty()) return LANG_MISSING_DATA
        val hasLang = models.values.any { it.locale.language.equals(loc.language, ignoreCase = true) }
        return if (hasLang || loc.language.equals("en", ignoreCase = true)) LANG_AVAILABLE else LANG_NOT_SUPPORTED
    }

    fun setAudioAttributes(audioAttributes: AudioAttributes): Int = SUCCESS

    fun setSpeechRate(speechRate: Float): Int {
        this.speechRate = speechRate.coerceIn(0.5f, 2.0f)
        return SUCCESS
    }

    fun setPitch(pitch: Float): Int {
        this.pitch = pitch.coerceIn(0.5f, 2.0f)
        return SUCCESS
    }

    fun setOnUtteranceProgressListener(listener: UtteranceProgressListener): Int {
        progressListener = listener
        return SUCCESS
    }

    fun speak(text: CharSequence, queueMode: Int, params: Bundle?, utteranceId: String?): Int {
        val piper = piperBinary ?: return ERROR
        val player = audioPlayer ?: return ERROR
        val model = voice?.let { models[it.name] } ?: models.values.firstOrNull() ?: return ERROR
        val cleanText = text.toString().trim()
        if (cleanText.isEmpty()) return ERROR

        stop()
        val cancelled = AtomicBoolean(false)
        activeCancelFlag = cancelled
        val lengthScale = (1.0f / speechRate.coerceIn(0.5f, 2.0f))

        Thread({
            progressListener?.onStart(utteranceId)
            val procs = runCatching {
                val piperPb = ProcessBuilder(
                    piper.absolutePath,
                    "--quiet",
                    "--model", model.file.absolutePath,
                    "--length_scale", lengthScale.toString(),
                    "--output_raw"
                ).redirectError(ProcessBuilder.Redirect.DISCARD)

                val playerPb = ProcessBuilder(player.command(model.sampleRate))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)

                ProcessBuilder.startPipeline(listOf(piperPb, playerPb))
            }.getOrNull()

            if (procs == null || procs.size < 2) {
                if (!cancelled.get()) {
                    progressListener?.onError(utteranceId, ERROR)
                }
                return@Thread
            }

            activeProcesses = procs
            val piperProc = procs[0]
            val playerProc = procs[1]

            runCatching {
                piperProc.outputStream.use { out ->
                    out.write(cleanText.toByteArray(Charsets.UTF_8))
                }
            }

            val piperExit = runCatching { piperProc.waitFor() }.getOrDefault(-1)
            val playerExit = runCatching { playerProc.waitFor() }.getOrDefault(-1)

            if (activeProcesses === procs) {
                activeProcesses = emptyList()
            }
            if (activeCancelFlag === cancelled) {
                activeCancelFlag = null
            }

            if (cancelled.get()) {
                progressListener?.onStop(utteranceId, true)
            } else if (piperExit == 0 && playerExit == 0) {
                progressListener?.onDone(utteranceId)
            } else {
                progressListener?.onError(utteranceId, ERROR)
            }
        }, "PiperTTS").apply { isDaemon = true }.start()

        return SUCCESS
    }

    fun stop(): Int {
        activeCancelFlag?.set(true)
        val procs = activeProcesses
        activeProcesses = emptyList()
        procs.forEach { p ->
            runCatching {
                p.descendants().forEach { it.destroyForcibly() }
                p.destroyForcibly()
            }
        }
        return SUCCESS
    }

    fun shutdown() {
        isShutdown = true
        stop()
        activeEngines.remove(this)
    }

    companion object {
        const val SUCCESS: Int = 0
        const val ERROR: Int = -1
        const val QUEUE_FLUSH: Int = 0
        const val LANG_AVAILABLE: Int = 0
        const val LANG_MISSING_DATA: Int = -1
        const val LANG_NOT_SUPPORTED: Int = -2

        private val activeEngines: MutableSet<TextToSpeech> = Collections.synchronizedSet(mutableSetOf())
        private val piperBinary: File? by lazy { discoverPiperBinary() }
        private val audioPlayer: AudioPlayer? by lazy { discoverAudioPlayer() }

        init {
            Runtime.getRuntime().addShutdownHook(Thread { stopAll() })
        }

        fun stopAll() {
            synchronized(activeEngines) {
                activeEngines.toList().forEach { it.stop() }
            }
        }

        private fun discoverPiperBinary(): File? {
            val home = System.getProperty("user.home")
            // Check piper-tts paths before generic `piper` (which on Linux is often the gaming-mouse GUI).
            val candidates = listOf(
                File("/usr/bin/piper-tts"),
                File("/usr/local/bin/piper-tts"),
                File("/opt/piper-tts/piper"),
                File(home, "piper/piper/piper"),
                File(home, ".local/bin/piper-tts"),
                File(home, ".local/bin/piper"),
                File("/usr/local/bin/piper"),
                File("/usr/bin/piper")
            )
            return candidates.firstOrNull { isPiperTtsExecutable(it) }
        }

        private fun isPiperTtsExecutable(file: File): Boolean {
            if (!file.isFile || !file.canExecute()) return false
            return runCatching {
                val proc = ProcessBuilder(file.absolutePath, "--help")
                    .redirectErrorStream(true)
                    .start()
                val finished = proc.waitFor(2, TimeUnit.SECONDS)
                if (!finished) {
                    proc.destroyForcibly()
                    return@runCatching false
                }
                val output = proc.inputStream.bufferedReader().readText()
                output.contains("--model") && (output.contains("--output_raw") || output.contains("--output-raw"))
            }.getOrDefault(false)
        }

        private fun discoverAudioPlayer(): AudioPlayer? {
            val candidates = listOf(
                File("/usr/bin/pw-play") to AudioPlayerKind.PW_PLAY,
                File("/usr/local/bin/pw-play") to AudioPlayerKind.PW_PLAY,
                File("/usr/bin/paplay") to AudioPlayerKind.PAPLAY,
                File("/usr/bin/aplay") to AudioPlayerKind.APLAY
            )
            return candidates.firstOrNull { (file, _) -> file.isFile && file.canExecute() }
                ?.let { (file, kind) -> AudioPlayer(file, kind) }
        }

        private fun discoverModels(): Map<String, PiperModel> {
            val home = System.getProperty("user.home")
            val dirs = listOf(
                File(home, ".local/share/piper-voices"),
                File(home, "piper/voices"),
                File("/usr/share/piper-voices"),
                File("/usr/local/share/piper-voices")
            )
            val out = linkedMapOf<String, PiperModel>()
            for (dir in dirs) {
                if (!dir.isDirectory) continue
                dir.walkTopDown()
                    .filter { it.isFile && it.extension.equals("onnx", ignoreCase = true) }
                    .sortedBy { it.name }
                    .forEach { file ->
                        val parsed = parseCompatibleModel(file) ?: return@forEach
                        out.putIfAbsent(parsed.name, parsed)
                    }
            }
            return out
        }

        private fun parseCompatibleModel(onnxFile: File): PiperModel? {
            val configFile = File("${onnxFile.absolutePath}.json")
            if (!configFile.isFile) return null
            return runCatching {
                val root = configFile.reader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }
                // rhasspy/piper 2023.11 aborts if any phoneme_id_map key spans >1 Unicode codepoint.
                val phonemeMap = root.getAsJsonObject("phoneme_id_map") ?: return@runCatching null
                val hasMultiCodepoint = phonemeMap.keySet().any { key ->
                    key.codePointCount(0, key.length) > 1
                }
                if (hasMultiCodepoint) return@runCatching null

                val sampleRate = root.getAsJsonObject("audio")
                    ?.get("sample_rate")
                    ?.asInt
                    ?.takeIf { it > 0 }
                    ?: 22050

                val locale = parseModelLocale(
                    modelName = onnxFile.nameWithoutExtension,
                    espeakVoice = root.getAsJsonObject("espeak")?.get("voice")?.asString
                )

                PiperModel(
                    name = onnxFile.nameWithoutExtension,
                    file = onnxFile,
                    locale = locale,
                    sampleRate = sampleRate
                )
            }.getOrNull()
        }

        private fun parseModelLocale(modelName: String, espeakVoice: String?): Locale {
            val prefix = modelName.substringBefore('-', "")
            val parts = prefix.split('_')
            if (parts.size >= 2 && parts[0].length == 2 && parts[1].length == 2) {
                return Locale(parts[0].lowercase(Locale.ROOT), parts[1].uppercase(Locale.ROOT))
            }
            val voiceTag = espeakVoice?.trim().orEmpty()
            if (voiceTag.contains('-')) {
                val tagParts = voiceTag.split('-', limit = 2)
                if (tagParts[0].length == 2 && tagParts[1].length == 2) {
                    return Locale(tagParts[0].lowercase(Locale.ROOT), tagParts[1].uppercase(Locale.ROOT))
                }
            }
            return Locale.US
        }
    }
}
