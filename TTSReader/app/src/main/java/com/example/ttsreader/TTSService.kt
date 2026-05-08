package com.example.ttsreader

import android.app.*
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.*
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.core.app.NotificationCompat
import java.util.*

/**
 * 前台服务：管理 TTS 朗读，黑屏状态下持续运行。
 *
 * 通过 Binder 与 Activity 交互，同时维护通知栏控制按钮（暂停/继续/停止）。
 * 持有 PARTIAL_WAKE_LOCK 确保 CPU 在屏幕关闭后不被挂起。
 */
class TTSService : Service() {

    // ─── 常量 ─────────────────────────────────────────────────────────────────

    companion object {
        private const val TAG = "TTSService"
        const val ACTION_PLAY   = "com.example.ttsreader.PLAY"
        const val ACTION_PAUSE  = "com.example.ttsreader.PAUSE"
        const val ACTION_RESUME = "com.example.ttsreader.RESUME"
        const val ACTION_STOP   = "com.example.ttsreader.STOP"

        const val EXTRA_TEXT   = "extra_text"
        const val EXTRA_SPEED  = "extra_speed"
        const val EXTRA_START_INDEX = "extra_start_index"

        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "tts_playback"

        // 讯飞语音引擎包名（优先尝试这些）
        val IFLYTEK_ENGINE_PACKAGES = listOf(
            "com.iflytek.speechcloud",   // 讯飞语音云
            "com.iflytek.vflynote",      // 讯飞有声
            "com.iflytek.inputmethod",   // 讯飞输入法内置 TTS
            "com.iflytek.tts"            // 备用包名
        )

        // 每段朗读的最大字符数（Android TTS 单次限制约 4000 字符）
        private const val MAX_CHUNK_SIZE = 500
    }

    // ─── 状态 ─────────────────────────────────────────────────────────────────

    enum class PlayState { IDLE, PLAYING, PAUSED, STOPPED }

    private var tts: TextToSpeech? = null
    private var isTtsReady = false
    private var playState = PlayState.IDLE

    private var fullText = ""
    private var speechChunks = listOf<String>()
    private var currentChunkIndex = 0
    private var speechSpeed = 1.0f

    // 回调接口（由 Activity 通过 Binder 注册）
    var onStateChanged: ((PlayState) -> Unit)? = null
    var onChunkProgress: ((chunkIndex: Int, total: Int) -> Unit)? = null
    var onEngineReady: ((engineName: String) -> Unit)? = null
    var onError: ((msg: String) -> Unit)? = null

    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null

    // ─── Binder ───────────────────────────────────────────────────────────────

    inner class TTSBinder : Binder() {
        fun getService(): TTSService = this@TTSService
    }

    private val binder = TTSBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    // ─── 生命周期 ─────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "TTSReader:WakeLock"
        )

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        initTTS()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> {
                val text = intent.getStringExtra(EXTRA_TEXT) ?: return START_NOT_STICKY
                val speed = intent.getFloatExtra(EXTRA_SPEED, 1.0f)
                val startIndex = intent.getIntExtra(EXTRA_START_INDEX, 0)
                startSpeaking(text, speed, startIndex)
            }
            ACTION_PAUSE  -> pauseSpeaking()
            ACTION_RESUME -> resumeSpeaking()
            ACTION_STOP   -> stopSpeaking()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopSpeaking()
        tts?.shutdown()
        tts = null
        if (wakeLock.isHeld) wakeLock.release()
        super.onDestroy()
    }

    // ─── TTS 初始化 ───────────────────────────────────────────────────────────

    /**
     * 依次尝试讯飞各包名，找到可用引擎后初始化；若均不可用则降级到系统默认引擎。
     */
    private fun initTTS(enginePackages: List<String> = IFLYTEK_ENGINE_PACKAGES) {
        tryNextEngine(enginePackages, 0)
    }

    private fun tryNextEngine(packages: List<String>, index: Int) {
        val enginePkg = if (index < packages.size) packages[index] else null

        val listener = TextToSpeech.OnInitListener { status ->
            if (status == TextToSpeech.SUCCESS) {
                configureTTS(enginePkg)
            } else {
                Log.w(TAG, "Engine init failed: $enginePkg (status=$status)")
                tts?.shutdown()
                tts = null
                if (enginePkg != null && index + 1 < packages.size) {
                    // 尝试下一个讯飞包名
                    tryNextEngine(packages, index + 1)
                } else {
                    // 全部讯飞引擎失败，使用系统默认引擎
                    tts = TextToSpeech(this, { s ->
                        if (s == TextToSpeech.SUCCESS) {
                            configureTTS(null)
                        } else {
                            isTtsReady = false
                            onError?.invoke("语音引擎初始化失败，请检查设备 TTS 设置")
                        }
                    })
                }
            }
        }

        tts = if (enginePkg != null) {
            TextToSpeech(this, listener, enginePkg)
        } else {
            TextToSpeech(this, listener)
        }
    }

    private fun configureTTS(enginePkg: String?) {
        val t = tts ?: return
        val result = t.setLanguage(Locale.CHINESE)
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Log.w(TAG, "Chinese TTS not fully supported, trying to continue anyway")
        }
        t.setSpeechRate(speechSpeed)
        t.setOnUtteranceProgressListener(utteranceListener)
        isTtsReady = true

        val engineName = if (enginePkg != null) {
            "讯飞引擎 ($enginePkg)"
        } else {
            t.defaultEngine ?: "系统默认引擎"
        }
        Log.i(TAG, "TTS ready: $engineName")
        onEngineReady?.invoke(engineName)
    }

    // ─── 朗读控制 ─────────────────────────────────────────────────────────────

    fun startSpeaking(text: String, speed: Float = 1.0f, startChunk: Int = 0) {
        if (!isTtsReady) {
            onError?.invoke("语音引擎未就绪，请稍候再试")
            return
        }
        tts?.stop()
        fullText = text
        speechSpeed = speed
        speechChunks = splitTextIntoChunks(text)
        currentChunkIndex = startChunk.coerceIn(0, (speechChunks.size - 1).coerceAtLeast(0))

        tts?.setSpeechRate(speed)
        requestAudioFocus()
        startForeground(NOTIFICATION_ID, buildNotification(PlayState.PLAYING))
        acquireWakeLock()

        playState = PlayState.PLAYING
        onStateChanged?.invoke(playState)
        speakChunk(currentChunkIndex)
    }

    fun pauseSpeaking() {
        if (playState != PlayState.PLAYING) return
        tts?.stop()
        playState = PlayState.PAUSED
        onStateChanged?.invoke(playState)
        updateNotification(PlayState.PAUSED)
        // 保留 WakeLock，因为用户可能很快继续
    }

    fun resumeSpeaking() {
        if (playState != PlayState.PAUSED) return
        if (!isTtsReady) return
        playState = PlayState.PLAYING
        onStateChanged?.invoke(playState)
        updateNotification(PlayState.PLAYING)
        speakChunk(currentChunkIndex)
    }

    fun stopSpeaking() {
        tts?.stop()
        playState = PlayState.STOPPED
        onStateChanged?.invoke(playState)
        currentChunkIndex = 0
        releaseAudioFocus()
        releaseWakeLock()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun setSpeed(speed: Float) {
        speechSpeed = speed
        tts?.setSpeechRate(speed)
    }

    fun getPlayState() = playState

    // ─── 分段朗读 ─────────────────────────────────────────────────────────────

    /**
     * 将长文本按句子断点切分，每段不超过 MAX_CHUNK_SIZE 字符。
     * 优先在句末（。！？\n）断开，保持语义完整。
     */
    private fun splitTextIntoChunks(text: String): List<String> {
        if (text.length <= MAX_CHUNK_SIZE) return listOf(text)

        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            val end = (start + MAX_CHUNK_SIZE).coerceAtMost(text.length)
            if (end == text.length) {
                chunks.add(text.substring(start))
                break
            }
            // 向前寻找自然断点（句末标点或换行）
            var breakPoint = end
            for (i in end downTo start + 1) {
                if (text[i - 1] in "。！？\n.!?\r") {
                    breakPoint = i
                    break
                }
            }
            chunks.add(text.substring(start, breakPoint))
            start = breakPoint
        }
        return chunks.filter { it.isNotBlank() }
    }

    private fun speakChunk(index: Int) {
        if (index >= speechChunks.size) {
            // 全部朗读完毕
            playState = PlayState.STOPPED
            onStateChanged?.invoke(playState)
            releaseAudioFocus()
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        val chunk = speechChunks[index]
        val utteranceId = "chunk_$index"
        tts?.speak(chunk, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
        onChunkProgress?.invoke(index, speechChunks.size)
    }

    private val utteranceListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}

        override fun onDone(utteranceId: String?) {
            if (playState != PlayState.PLAYING) return
            currentChunkIndex++
            speakChunk(currentChunkIndex)
        }

        override fun onError(utteranceId: String?) {
            Log.e(TAG, "TTS error on utterance: $utteranceId")
            onError?.invoke("朗读出错，尝试继续下一段")
            if (playState == PlayState.PLAYING) {
                currentChunkIndex++
                speakChunk(currentChunkIndex)
            }
        }
    }

    // ─── 音频焦点 ─────────────────────────────────────────────────────────────

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> pauseSpeaking()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> pauseSpeaking()
            AudioManager.AUDIOFOCUS_GAIN -> if (playState == PlayState.PAUSED) resumeSpeaking()
        }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setOnAudioFocusChangeListener(focusChangeListener)
                .build()
            audioFocusRequest = req
            audioManager.requestAudioFocus(req)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                focusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK
            )
        }
    }

    private fun releaseAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(focusChangeListener)
        }
    }

    // ─── WakeLock ─────────────────────────────────────────────────────────────

    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            // 最多持锁 2 小时，防止忘记释放
            wakeLock.acquire(2 * 60 * 60 * 1000L)
        }
    }

    private fun releaseWakeLock() {
        if (wakeLock.isHeld) wakeLock.release()
    }

    // ─── 通知 ─────────────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "讯飞有声朗读前台服务通知"
                setSound(null, null)
                enableVibration(false)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(state: PlayState): Notification {
        val mainIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val pauseOrResume = if (state == PlayState.PLAYING) {
            PendingIntent.getService(
                this, 1,
                Intent(this, TTSService::class.java).apply { action = ACTION_PAUSE },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ) to getString(R.string.notification_action_pause)
        } else {
            PendingIntent.getService(
                this, 2,
                Intent(this, TTSService::class.java).apply { action = ACTION_RESUME },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            ) to getString(R.string.notification_action_resume)
        }

        val stopIntent = PendingIntent.getService(
            this, 3,
            Intent(this, TTSService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (state == PlayState.PLAYING)
            getString(R.string.notification_text_playing)
        else
            getString(R.string.notification_text_paused)

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(mainIntent)
            .addAction(
                if (state == PlayState.PLAYING) android.R.drawable.ic_media_pause
                else android.R.drawable.ic_media_play,
                pauseOrResume.second,
                pauseOrResume.first
            )
            .addAction(android.R.drawable.ic_media_next, getString(R.string.notification_action_stop), stopIntent)
            .setOngoing(state == PlayState.PLAYING)
            .setSilent(true)
            .build()
    }

    private fun updateNotification(state: PlayState) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(state))
    }
}
