package com.example.ttsreader

import android.Manifest
import android.app.AlertDialog
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.*
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.example.ttsreader.databinding.ActivityMainBinding
import java.io.*
import java.nio.charset.Charset

/**
 * 主界面：
 *  - 文本输入 / 文件打开
 *  - 语速调节
 *  - 朗读 / 暂停 / 停止控制
 *  - 文字长按菜单自定义"朗读选中文字"
 *  - 绑定 TTSService 并接收状态回调
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var ttsService: TTSService? = null
    private var serviceBound = false

    // 当前语速：0.25x ~ 3.0x，共 17 档（SeekBar max=16）
    private val speedValues = floatArrayOf(
        0.25f, 0.5f, 0.6f, 0.7f, 0.75f, 0.8f, 0.9f,
        1.0f, 1.1f, 1.2f, 1.25f, 1.5f, 1.75f,
        2.0f, 2.25f, 2.5f, 3.0f
    )

    // ─── 服务连接 ─────────────────────────────────────────────────────────────

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val b = binder as? TTSService.TTSBinder ?: return
            ttsService = b.getService()
            serviceBound = true
            registerServiceCallbacks()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            ttsService = null
        }
    }

    private fun registerServiceCallbacks() {
        val svc = ttsService ?: return
        svc.onStateChanged = { state ->
            runOnUiThread { updateUIForState(state) }
        }
        svc.onEngineReady = { engineName ->
            runOnUiThread {
                binding.tvEngineInfo.text = engineName
                binding.tvStatus.text = getString(R.string.status_ready)
                binding.tvStatus.setTextColor(getColor(R.color.status_ready))
            }
        }
        svc.onError = { msg ->
            runOnUiThread {
                binding.tvStatus.text = msg
                binding.tvStatus.setTextColor(getColor(R.color.status_error))
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }
        svc.onChunkProgress = { idx, total ->
            runOnUiThread {
                if (total > 1) {
                    binding.tvStatus.text = "朗读中… 第 ${idx + 1}/${total} 段"
                }
            }
        }
        // 同步当前状态
        updateUIForState(svc.getPlayState())
    }

    // ─── 权限与文件选择 ───────────────────────────────────────────────────────

    private val openFileLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { loadTextFromUri(it) }
    }

    private val requestStoragePermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) openFileLauncher.launch("text/plain")
        else Toast.makeText(this, "需要存储权限才能读取文件", Toast.LENGTH_SHORT).show()
    }

    private val requestNotificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 忽略结果，通知非强制 */ }

    // ─── onCreate ─────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setSupportActionBar(binding.toolbar)

        setupSpeedSeekBar()
        setupButtons()
        setupTextSelectionMenu()
        requestNotificationPermissionIfNeeded()
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        // 绑定服务（服务不存在时先启动再绑定）
        val intent = Intent(this, TTSService::class.java)
        startService(intent)
        bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        super.onStop()
        if (serviceBound) {
            // 清除 UI 回调，防止内存泄漏
            ttsService?.onStateChanged = null
            ttsService?.onEngineReady = null
            ttsService?.onError = null
            ttsService?.onChunkProgress = null
            unbindService(serviceConnection)
            serviceBound = false
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        intent?.let { handleIncomingIntent(it) }
    }

    // ─── 语速滑块 ─────────────────────────────────────────────────────────────

    private fun setupSpeedSeekBar() {
        binding.seekBarSpeed.max = speedValues.size - 1
        val defaultIndex = speedValues.indexOfFirst { it == 1.0f }.coerceAtLeast(7)
        binding.seekBarSpeed.progress = defaultIndex
        binding.tvSpeedValue.text = "1.0x"

        binding.seekBarSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val speed = speedValues[progress]
                binding.tvSpeedValue.text = String.format("%.2fx", speed).trimEnd('0').trimEnd('.')
                    .let { if (it.endsWith('.')) "${it}0x" else "${it}x" }
                ttsService?.setSpeed(speed)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun currentSpeed(): Float = speedValues[binding.seekBarSpeed.progress]

    // ─── 按钮 ─────────────────────────────────────────────────────────────────

    private fun setupButtons() {
        binding.btnOpenFile.setOnClickListener { openFile() }

        binding.btnPlay.setOnClickListener {
            val text = binding.etContent.text.toString().trim()
            if (text.isEmpty()) {
                Toast.makeText(this, getString(R.string.status_no_text), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            ensureServiceAndSpeak(text, 0)
        }

        binding.btnPause.setOnClickListener {
            val svc = ttsService ?: return@setOnClickListener
            if (svc.getPlayState() == TTSService.PlayState.PLAYING) {
                svc.pauseSpeaking()
            } else if (svc.getPlayState() == TTSService.PlayState.PAUSED) {
                svc.resumeSpeaking()
            }
        }

        binding.btnStop.setOnClickListener {
            ttsService?.stopSpeaking()
        }
    }

    // ─── 文字选中菜单：添加"朗读选中文字" ────────────────────────────────────

    private fun setupTextSelectionMenu() {
        // 自定义 ActionMode.Callback2 插入浮动菜单项
        binding.etContent.customSelectionActionModeCallback = object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                // 在系统默认选项（复制、剪切等）之前添加朗读项
                menu.add(
                    Menu.NONE,
                    R.id.action_read_selected,
                    Menu.FIRST,
                    getString(R.string.menu_read_selected)
                ).apply {
                    setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                }
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                if (item.itemId == R.id.action_read_selected) {
                    val start = binding.etContent.selectionStart
                    val end = binding.etContent.selectionEnd
                    if (start < end) {
                        val selected = binding.etContent.text.substring(start, end).trim()
                        if (selected.isNotEmpty()) {
                            mode.finish()
                            ensureServiceAndSpeak(selected, 0)
                        }
                    }
                    return true
                }
                return false
            }

            override fun onDestroyActionMode(mode: ActionMode?) {}
        }
    }

    // ─── 朗读调度 ─────────────────────────────────────────────────────────────

    /**
     * 确保服务已绑定再开始朗读，处理服务尚未绑定的竞态情况。
     */
    private fun ensureServiceAndSpeak(text: String, startChunk: Int) {
        val svc = ttsService
        if (svc != null) {
            svc.startSpeaking(text, currentSpeed(), startChunk)
        } else {
            // 服务还没绑定好，用 Intent 方式启动
            val intent = Intent(this, TTSService::class.java).apply {
                action = TTSService.ACTION_PLAY
                putExtra(TTSService.EXTRA_TEXT, text)
                putExtra(TTSService.EXTRA_SPEED, currentSpeed())
                putExtra(TTSService.EXTRA_START_INDEX, startChunk)
            }
            startService(intent)
        }
        binding.tvStatus.text = getString(R.string.status_playing)
        binding.tvStatus.setTextColor(getColor(R.color.status_playing))
    }

    // ─── UI 状态同步 ──────────────────────────────────────────────────────────

    private fun updateUIForState(state: TTSService.PlayState) {
        when (state) {
            TTSService.PlayState.PLAYING -> {
                binding.tvStatus.text = getString(R.string.status_playing)
                binding.tvStatus.setTextColor(getColor(R.color.status_playing))
                binding.btnPlay.isEnabled = false
                binding.btnPause.isEnabled = true
                binding.btnPause.text = getString(R.string.btn_pause)
                binding.btnStop.isEnabled = true
            }
            TTSService.PlayState.PAUSED -> {
                binding.tvStatus.text = getString(R.string.status_paused)
                binding.tvStatus.setTextColor(getColor(R.color.status_paused))
                binding.btnPlay.isEnabled = true
                binding.btnPause.isEnabled = true
                binding.btnPause.text = "继续"
                binding.btnStop.isEnabled = true
            }
            TTSService.PlayState.STOPPED, TTSService.PlayState.IDLE -> {
                binding.tvStatus.text = getString(R.string.status_ready)
                binding.tvStatus.setTextColor(getColor(R.color.status_ready))
                binding.btnPlay.isEnabled = true
                binding.btnPause.isEnabled = false
                binding.btnPause.text = getString(R.string.btn_pause)
                binding.btnStop.isEnabled = false
            }
        }
    }

    // ─── 文件读取 ─────────────────────────────────────────────────────────────

    private fun openFile() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val perm = Manifest.permission.READ_EXTERNAL_STORAGE
            if (ContextCompat.checkSelfPermission(this, perm) != PackageManager.PERMISSION_GRANTED) {
                requestStoragePermission.launch(perm)
                return
            }
        }
        openFileLauncher.launch("text/plain")
    }

    private fun loadTextFromUri(uri: Uri) {
        try {
            val text = readTextFromUri(uri)
            binding.etContent.setText(text)
            binding.etContent.setSelection(0)
            val fileName = getFileNameFromUri(uri)
            Toast.makeText(this, "已加载：$fileName（${text.length} 字）", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "文件读取失败：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun readTextFromUri(uri: Uri): String {
        val inputStream = contentResolver.openInputStream(uri)
            ?: throw IOException("无法打开文件")
        return inputStream.use { stream ->
            // 自动检测 UTF-8 / GBK 编码
            val bytes = stream.readBytes()
            tryDecodeBytes(bytes)
        }
    }

    /**
     * 优先尝试 UTF-8，若乱码则回退 GBK（常见中文 txt 编码）。
     */
    private fun tryDecodeBytes(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        // 启发式检测：UTF-8 乱码特征是大量替换字符 �
        return if (utf8.count { it == '�' } > utf8.length * 0.01) {
            try { String(bytes, Charset.forName("GBK")) } catch (e: Exception) { utf8 }
        } else {
            utf8
        }
    }

    private fun getFileNameFromUri(uri: Uri): String {
        return when (uri.scheme) {
            "content" -> {
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val idx = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && idx >= 0) cursor.getString(idx) else uri.lastPathSegment
                } ?: uri.lastPathSegment ?: "未知文件"
            }
            else -> uri.lastPathSegment ?: "未知文件"
        }
    }

    // ─── 其他应用共享 / Intent 处理 ───────────────────────────────────────────

    private fun handleIncomingIntent(intent: Intent) {
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!text.isNullOrBlank()) {
                    binding.etContent.setText(text)
                }
            }
            Intent.ACTION_VIEW -> {
                intent.data?.let { uri -> loadTextFromUri(uri) }
            }
        }
    }

    // ─── 顶部菜单 ─────────────────────────────────────────────────────────────

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_clear -> {
                binding.etContent.setText("")
                ttsService?.stopSpeaking()
                true
            }
            R.id.action_select_all -> {
                binding.etContent.selectAll()
                true
            }
            R.id.action_tts_settings -> {
                openTTSSettings()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ─── 讯飞引擎设置引导 ─────────────────────────────────────────────────────

    private fun openTTSSettings() {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                // 跳转到 TTS 输出设置
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            // 部分设备支持直接跳 TTS 设置
            val ttsIntent = Intent("com.android.settings.TTS_SETTINGS").apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            if (ttsIntent.resolveActivity(packageManager) != null) {
                startActivity(ttsIntent)
            } else {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        } catch (e: Exception) {
            Toast.makeText(this, "请在系统设置 → 辅助功能 → 文字转语音 中设置讯飞引擎", Toast.LENGTH_LONG).show()
        }
    }

    // ─── 通知权限 ─────────────────────────────────────────────────────────────

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
