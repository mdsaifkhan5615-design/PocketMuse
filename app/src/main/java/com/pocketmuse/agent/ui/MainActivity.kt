package com.pocketmuse.agent.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.speech.RecognizerIntent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.button.MaterialButton
import com.pocketmuse.agent.PocketMuseApp
import com.pocketmuse.agent.R
import com.pocketmuse.agent.ai.EmbeddedLocalLlm
import com.pocketmuse.agent.ai.LocalAiStatus
import com.pocketmuse.agent.data.AppPrefs
import com.pocketmuse.agent.data.BrainMode
import com.pocketmuse.agent.data.ProviderSlot
import com.pocketmuse.agent.data.ScheduledTask
import com.pocketmuse.agent.databinding.ActivityMainBinding
import com.pocketmuse.agent.services.AgentAccessibilityService
import com.pocketmuse.agent.services.AgentForegroundService
import com.pocketmuse.agent.services.AgentNotificationListener
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var app: PocketMuseApp
    private lateinit var chatAdapter: ChatAdapter

    private val voiceLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            if (res.resultCode == RESULT_OK) {
                val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                if (!spoken.isNullOrBlank()) {
                    app.agentEngine.submitUserMessage(spoken)
                }
            }
        }

    private val permsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshSetupStatus()
            startJarvisServiceIfAllowed()
            Toast.makeText(this, "Permissions updated", Toast.LENGTH_SHORT).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        app = application as PocketMuseApp

        setupHeaderAndTabs()
        setupChat()
        setupTasksTab()
        setupHonorTab()
        setupSettingsTab()

        val neededPerms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            neededPerms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (app.prefs.wakeWordEnabled &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED
        ) {
            neededPerms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (neededPerms.isNotEmpty()) {
            permsLauncher.launch(neededPerms.toTypedArray())
        } else {
            startJarvisServiceIfAllowed()
        }

        lifecycleScope.launch {
            app.agentEngine.events.collect {
                runOnUiThread {
                    refreshChat()
                    refreshTasksAndNotes()
                    updateHeaderPill()
                }
            }
        }

        lifecycleScope.launch {
            app.agentEngine.visualState.collect { st ->
                runOnUiThread {
                    val liveOn = app.agentEngine.geminiLive.isActive()
                    val stayAwake = app.agentEngine.wakeEngine.isStayAwake()
                    binding.jarvisOrb.setState(st)
                    binding.tvJarvisState.text = when {
                        liveOn -> "LIVE • AWAKE"
                        stayAwake && st == JarvisVisualState.COMMAND_LISTEN -> "AWAKE"
                        st == JarvisVisualState.WAKE_ARMED -> "SLEEPING"
                        else -> st.label
                    }
                    binding.tvJarvisState.setTextColor(android.graphics.Color.parseColor(st.hexColor))
                    binding.btnHudTestVoice.text = if (liveOn || stayAwake) "Sleep" else "Wake"
                    binding.tvJarvisHint.text = when {
                        liveOn -> "AWAKE (Live) — \"sleep\" bolen tab soyega!"
                        stayAwake && st == JarvisVisualState.COMMAND_LISTEN -> "AWAKE — bolen Boss (\"sleep\" par soyega)"
                        st == JarvisVisualState.WAKE_ARMED -> {
                            val eng = if (app.agentEngine.wakeEngine.isUsingSherpa()) "Sherpa-ONNX" else "Speech"
                            val lock = if (app.prefs.voiceMatchEnabled && app.agentEngine.voiceMatch.isEnrolled()) " • Voice Lock ON" else ""
                            "SLEEPING ($eng$lock) — bolein \"Jarvis\""
                        }
                        st == JarvisVisualState.COMMAND_LISTEN -> "Boliye Boss, main sun raha hoon..."
                        st == JarvisVisualState.THINKING -> "Processing..."
                        st == JarvisVisualState.SPEAKING -> "Jawab de raha hoon..."
                        st == JarvisVisualState.APPROVAL -> "Safety confirm: bolein \"Haan\" ya \"Cancel\""
                        else -> "Orb tap karein ya WAKE ON karein"
                    }
                    updateHeaderPill()
                }
            }
        }

        lifecycleScope.launch {
            app.agentEngine.activeAudioLevel.collect { lvl ->
                runOnUiThread {
                    binding.jarvisOrb.setAudioLevel(lvl)
                }
            }
        }

        lifecycleScope.launch {
            app.agentEngine.liveStatusHint.collect { hint ->
                if (hint.isNotBlank()) {
                    runOnUiThread {
                        binding.tvJarvisHint.text = hint
                    }
                }
            }
        }

        lifecycleScope.launch {
            app.agentEngine.embeddedLlm.uiState.collect { st ->
                runOnUiThread {
                    binding.tvLocalAiStatus.text = "Status: ${st.detail}"
                    binding.pbLocalDownload.visibility =
                        if (st.status == LocalAiStatus.DOWNLOADING) View.VISIBLE else View.GONE
                    binding.pbLocalDownload.progress = st.progressPct
                    binding.btnDownloadLocal.isEnabled =
                        st.status != LocalAiStatus.DOWNLOADING && st.status != LocalAiStatus.LOADING
                    binding.btnLoadLocal.text =
                        if (st.status == LocalAiStatus.LOADED) "Unload AI" else "Load Local AI"
                    binding.btnLoadLocal.isEnabled =
                        st.status != LocalAiStatus.DOWNLOADING && st.status != LocalAiStatus.LOADING
                }
            }
        }

        refreshChat()
        refreshTasksAndNotes()
        refreshSetupStatus()
        updateHeaderPill()

        // If previous run crashed, show exact stack trace so we can diagnose immediately
        val lastCrash = com.pocketmuse.agent.core.CrashGuard.consumeLastCrash(this)
        if (lastCrash != null) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Previous Crash Report")
                .setMessage(lastCrash.take(1500))
                .setPositiveButton("Copy") { _, _ ->
                    val cm = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("crash", lastCrash))
                    Toast.makeText(this, "Crash log copied!", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Close", null)
                .show()
        } else if (app.prefs.sherpaDisabledReason.isNotBlank()) {
            Toast.makeText(this, app.prefs.sherpaDisabledReason, Toast.LENGTH_LONG).show()
            app.prefs.sherpaDisabledReason = ""
        } else if (app.prefs.speakerModelDisabledReason.isNotBlank()) {
            Toast.makeText(this, app.prefs.speakerModelDisabledReason, Toast.LENGTH_LONG).show()
            app.prefs.speakerModelDisabledReason = ""
        }
    }

    private fun startJarvisServiceIfAllowed() {
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (app.prefs.backgroundServiceEnabled) {
            AgentForegroundService.start(this, useMic = app.prefs.wakeWordEnabled && hasMic)
        } else if (app.prefs.wakeWordEnabled && hasMic) {
            app.agentEngine.wakeEngine.start()
        }
        if (app.prefs.overlayOrbEnabled && Settings.canDrawOverlays(this)) {
            com.pocketmuse.agent.services.FloatingOrbService.start(this)
        }
    }

    override fun onResume() {
        super.onResume()
        app.agentEngine.wakeEngine.isAppForeground = true
        refreshSetupStatus()
        updateHeaderPill()
        refreshVoiceMatchUi()
        app.agentEngine.embeddedLlm.refreshStateFromDisk()
        // Pre-warm Gemini Live silently while app is open for 0ms Siri-speed start!
        app.agentEngine.geminiLive.prewarmIfReady()
    }

    override fun onPause() {
        super.onPause()
        app.agentEngine.wakeEngine.isAppForeground = false
        app.agentEngine.geminiLive.releaseIdlePrewarm()
    }

    private fun setupHeaderAndTabs() {
        binding.btnClearChat.setOnClickListener {
            app.agentEngine.clearHistory()
        }
        binding.tvLockPill.setOnClickListener { selectTab(3) }
        binding.tvModePill.setOnClickListener { selectTab(3) }
        binding.tvWakePill.setOnClickListener {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                permsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@setOnClickListener
            }
            val next = !app.prefs.wakeWordEnabled
            app.prefs.wakeWordEnabled = next
            binding.cbWakeEnabled.isChecked = next
            if (next) {
                AgentForegroundService.start(this, useMic = true)
                app.agentEngine.wakeEngine.start()
                val label = if (app.agentEngine.wakeEngine.isUsingSherpa()) "Sherpa-ONNX offline wake ON" else "Wake Word ON"
                Toast.makeText(this, "$label — bolein \"Jarvis\"", Toast.LENGTH_SHORT).show()
            } else {
                app.agentEngine.wakeEngine.stop()
                if (app.prefs.backgroundServiceEnabled) AgentForegroundService.start(this, useMic = false)
                Toast.makeText(this, "Wake Word OFF", Toast.LENGTH_SHORT).show()
            }
            updateHeaderPill()
        }

        binding.jarvisOrb.setOnClickListener {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                permsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            } else {
                app.agentEngine.activateJarvisVoice()
            }
        }
        binding.btnHudTestVoice.setOnClickListener {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                permsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            } else {
                app.agentEngine.activateJarvisVoice()
            }
        }

        binding.navChat.setOnClickListener { selectTab(0) }
        binding.navTasks.setOnClickListener { selectTab(1) }
        binding.navSetup.setOnClickListener { selectTab(2) }
        binding.navSettings.setOnClickListener { selectTab(3) }
    }

    private fun selectTab(index: Int) {
        binding.tabChat.visibility = if (index == 0) View.VISIBLE else View.GONE
        binding.tabTasks.visibility = if (index == 1) View.VISIBLE else View.GONE
        binding.tabSetup.visibility = if (index == 2) View.VISIBLE else View.GONE
        binding.tabSettings.visibility = if (index == 3) View.VISIBLE else View.GONE

        val active = ContextCompat.getColor(this, R.color.accent_cyan)
        val inactive = ContextCompat.getColor(this, R.color.text_secondary)
        binding.navChat.setTextColor(if (index == 0) active else inactive)
        binding.navTasks.setTextColor(if (index == 1) active else inactive)
        binding.navSetup.setTextColor(if (index == 2) active else inactive)
        binding.navSettings.setTextColor(if (index == 3) active else inactive)

        if (index == 1) refreshTasksAndNotes()
        if (index == 2) refreshSetupStatus()
        if (index == 3) {
            app.agentEngine.embeddedLlm.refreshStateFromDisk()
            refreshVoiceMatchUi()
        }
    }

    private fun updateHeaderPill() {
        val lockOn = app.prefs.voiceMatchEnabled && app.agentEngine.voiceMatch.isEnrolled()
        binding.tvLockPill.text = if (lockOn) "LOCK: ON" else "LOCK"
        binding.tvLockPill.setTextColor(
            ContextCompat.getColor(this, if (lockOn) R.color.accent_emerald else R.color.text_secondary)
        )
        val wakeOn = app.agentEngine.wakeEngine.isRunning()
        binding.tvWakePill.text = if (wakeOn) "WAKE: ON" else "WAKE: OFF"
        binding.tvWakePill.setTextColor(
            ContextCompat.getColor(this, if (wakeOn) R.color.accent_emerald else R.color.text_secondary)
        )
        binding.tvModePill.text = if (app.agentEngine.embeddedLlm.isLoaded() && app.prefs.brainMode == BrainMode.OFFLINE_ONLY) {
            "LOCAL AI"
        } else {
            app.prefs.brainMode.shortTag
        }
    }

    private fun setupChat() {
        chatAdapter = ChatAdapter(
            onApprove = { id -> app.agentEngine.resolveApproval(id, true) },
            onCancel = { id -> app.agentEngine.resolveApproval(id, false) }
        )
        binding.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChat.adapter = chatAdapter

        val quickChips = listOf(
            "Time" to "time kya hua hai",
            "Weather" to "aaj mosam kaisa hai",
            "Rain?" to "barish hogi kya",
            "News" to "aaj ki news sunao",
            "Antigravity" to "antigravity kholo",
            "Battery" to "battery kitni hai",
            "Torch ON" to "torch on",
            "Notifications" to "notifications parho",
            "Read Screen" to "screen par kya hai",
            "Scorecard" to "self review"
        )
        for ((label, cmd) in quickChips) {
            val tv = TextView(this).apply {
                text = label
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_cyan))
                textSize = 12f
                setBackgroundResource(R.drawable.bg_pill_cyan)
                setPadding(28, 12, 28, 12)
                setOnClickListener { app.agentEngine.submitUserMessage(cmd) }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 12 }
            binding.chipRow.addView(tv, lp)
        }

        val send = {
            val text = binding.etCommand.text.toString().trim()
            if (text.isNotEmpty()) {
                binding.etCommand.setText("")
                app.agentEngine.submitUserMessage(text)
            }
        }
        binding.btnSend.setOnClickListener { send() }
        binding.etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                send()
                true
            } else false
        }
        binding.btnVoice.setOnClickListener { launchVoiceInput() }
    }

    private fun launchVoiceInput() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PROMPT, "PocketMuse ko command bolein...")
        }
        runCatching { voiceLauncher.launch(intent) }
            .onFailure { Toast.makeText(this, "Voice input available nahi hai", Toast.LENGTH_SHORT).show() }
    }

    private fun refreshChat() {
        val msgs = app.memoryStore.loadMessages()
        chatAdapter.submitList(msgs)
        if (msgs.isNotEmpty()) {
            binding.rvChat.scrollToPosition(msgs.lastIndex)
        }
    }

    private fun setupTasksTab() {
        binding.btnAddTask.setOnClickListener {
            val title = binding.etTaskTitle.text.toString().trim()
            if (title.isEmpty()) {
                Toast.makeText(this, "Task title likhein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val cmdInput = binding.etTaskCommand.text.toString().trim()
            val delayMin = binding.etTaskDelay.text.toString().toLongOrNull()?.coerceAtLeast(1L) ?: 10L
            val repeatMin = binding.etTaskRepeat.text.toString().toLongOrNull()?.coerceAtLeast(0L) ?: 0L
            val task = ScheduledTask(
                id = UUID.randomUUID().toString(),
                title = title,
                command = cmdInput.ifBlank { "speak:$title" },
                triggerAtMillis = System.currentTimeMillis() + delayMin * 60_000L,
                repeatMinutes = repeatMin,
                enabled = true
            )
            app.memoryStore.saveTask(task)
            app.taskScheduler.schedule(task)
            binding.etTaskTitle.setText("")
            binding.etTaskCommand.setText("")
            refreshTasksAndNotes()
            Toast.makeText(this, "Background task scheduled!", Toast.LENGTH_SHORT).show()
        }

        binding.btnAddNote.setOnClickListener {
            val c = binding.etNewNote.text.toString().trim()
            if (c.isNotEmpty()) {
                app.memoryStore.addNote(c)
                binding.etNewNote.setText("")
                refreshTasksAndNotes()
            }
        }

        binding.btnRunReview.setOnClickListener {
            binding.btnRunReview.isEnabled = false
            lifecycleScope.launch {
                val summary = app.agentEngine.selfImprover.runDailyAiEnhancement(app.agentEngine.llmRouter)
                refreshTasksAndNotes()
                binding.btnRunReview.isEnabled = true
                Toast.makeText(this@MainActivity, summary, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnClearShortcuts.setOnClickListener {
            app.memoryStore.clearShortcuts()
            refreshTasksAndNotes()
            Toast.makeText(this, "Learned shortcuts reset", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveAlias.setOnClickListener {
            val alias = binding.etAliasName.text.toString().trim()
            val target = binding.etAliasTarget.text.toString().trim()
            if (alias.isEmpty() || target.isEmpty()) {
                Toast.makeText(this, "Alias aur number/naam dono likhein", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            app.memoryStore.saveAlias(alias, target)
            binding.etAliasName.setText("")
            binding.etAliasTarget.setText("")
            refreshTasksAndNotes()
            Toast.makeText(this, "Saved alias: $alias -> $target", Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshTasksAndNotes() {
        val fmt = SimpleDateFormat("dd MMM, hh:mm a", Locale.getDefault())

        binding.llTaskList.removeAllViews()
        val tasks = app.memoryStore.loadTasks()
        if (tasks.isEmpty()) {
            binding.llTaskList.addView(emptyHint("Koi scheduled task nahi hai."))
        } else {
            tasks.forEach { t ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(28, 22, 20, 22)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val info = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val statusTag = if (t.enabled) "ACTIVE" else "DONE"
                val repeatTag = if (t.repeatMinutes > 0) " • Every ${t.repeatMinutes}m" else ""
                info.addView(TextView(this).apply {
                    text = t.title
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    textSize = 14f
                })
                info.addView(TextView(this).apply {
                    text = "$statusTag • ${fmt.format(Date(t.triggerAtMillis))}$repeatTag"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
                    textSize = 11.5f
                })
                val del = MaterialButton(this).apply {
                    text = "Del"
                    isAllCaps = false
                    textSize = 11f
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_surface))
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_rose))
                    setOnClickListener {
                        app.taskScheduler.cancel(t.id)
                        app.memoryStore.deleteTask(t.id)
                        refreshTasksAndNotes()
                    }
                }
                card.addView(info)
                card.addView(del)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 12 }
                binding.llTaskList.addView(card, lp)
            }
        }

        binding.llNoteList.removeAllViews()
        val notes = app.memoryStore.loadNotes()
        if (notes.isEmpty()) {
            binding.llNoteList.addView(emptyHint("Koi saved note nahi hai."))
        } else {
            notes.forEach { n ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(28, 20, 20, 20)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val tv = TextView(this).apply {
                    text = n.content
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    textSize = 13.5f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val del = MaterialButton(this).apply {
                    text = "X"
                    textSize = 11f
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_surface))
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_rose))
                    setOnClickListener {
                        app.memoryStore.deleteNote(n.id)
                        refreshTasksAndNotes()
                    }
                }
                card.addView(tv)
                card.addView(del)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 10 }
                binding.llNoteList.addView(card, lp)
            }
        }

        val stats = app.agentEngine.selfImprover.buildScorecard()
        binding.tvScorecard.text =
            "Commands: ${stats.totalCommands}  |  Success: ${stats.successRatePct}%\n" +
                "Avg Speed: ${stats.avgLatencyMs} ms  |  Offline/Local: ${stats.offlinePct}%\n" +
                "Auto-Shortcuts: ${stats.promotedShortcuts}  |  Contact Aliases: ${stats.aliasCount}\n" +
                "Last Review: ${stats.lastReviewSummary}"

        binding.llAliasList.removeAllViews()
        val aliases = app.memoryStore.loadAliases()
        if (aliases.isEmpty()) {
            binding.llAliasList.addView(emptyHint("Koi alias nahi hai (e.g. Ammi -> +971...)."))
        } else {
            aliases.forEach { a ->
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setBackgroundResource(R.drawable.bg_card)
                    setPadding(24, 16, 16, 16)
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val tv = TextView(this).apply {
                    text = "${a.alias}  →  ${a.target}"
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                    textSize = 13f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val del = MaterialButton(this).apply {
                    text = "X"
                    textSize = 11f
                    setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.bg_surface))
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.accent_rose))
                    setOnClickListener {
                        app.memoryStore.deleteAlias(a.alias)
                        refreshTasksAndNotes()
                    }
                }
                card.addView(tv)
                card.addView(del)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = 8 }
                binding.llAliasList.addView(card, lp)
            }
        }
    }

    private fun emptyHint(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_secondary))
        textSize = 12.5f
        setPadding(4, 6, 4, 10)
    }

    @SuppressLint("BatteryLife")
    private fun setupHonorTab() {
        binding.btnPermAccessibility.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        }
        binding.btnPermNotifications.setOnClickListener {
            runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        }
        binding.btnPermBattery.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }.onFailure {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        binding.btnPermAppInfo.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                )
            }
        }
        binding.btnPermRuntime.setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.SEND_SMS,
                Manifest.permission.READ_CONTACTS
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                perms.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            permsLauncher.launch(perms.toTypedArray())
        }
        binding.btnPermOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                    )
                }
            } else {
                app.prefs.overlayOrbEnabled = true
                binding.cbOverlayOrb.isChecked = true
                com.pocketmuse.agent.services.FloatingOrbService.start(this)
                Toast.makeText(this, "Floating Jarvis Orb ON!", Toast.LENGTH_SHORT).show()
            }
        }
        binding.cbOverlayOrb.isChecked = app.prefs.overlayOrbEnabled
        binding.cbOverlayOrb.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !Settings.canDrawOverlays(this)) {
                binding.cbOverlayOrb.isChecked = false
                Toast.makeText(this, "Pehle button 6 se Overlay permission dein", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            app.prefs.overlayOrbEnabled = isChecked
            if (isChecked) com.pocketmuse.agent.services.FloatingOrbService.start(this)
            else com.pocketmuse.agent.services.FloatingOrbService.stop(this)
        }
        binding.btnStartBg.setOnClickListener {
            app.prefs.backgroundServiceEnabled = true
            AgentForegroundService.start(this)
            refreshSetupStatus()
            Toast.makeText(this, "Background service ON", Toast.LENGTH_SHORT).show()
        }
        binding.btnStopBg.setOnClickListener {
            app.prefs.backgroundServiceEnabled = false
            AgentForegroundService.stop(this)
            refreshSetupStatus()
            Toast.makeText(this, "Background service paused", Toast.LENGTH_SHORT).show()
        }
        binding.btnRunTroubleshooter.setOnClickListener {
            binding.btnRunTroubleshooter.isEnabled = false
            binding.tvTroubleshootReport.text = "Diagnostics chal rahi hai..."
            lifecycleScope.launch {
                val report = app.agentEngine.troubleshooter.runFullDiagnostics()
                binding.tvTroubleshootReport.text = report.summaryText
                binding.btnRunTroubleshooter.isEnabled = true
                refreshSetupStatus()
            }
        }
        binding.btnAutoFix.setOnClickListener {
            binding.btnAutoFix.isEnabled = false
            binding.tvTroubleshootReport.text = "Auto-fix chal raha hai..."
            lifecycleScope.launch {
                val fixMsg = app.agentEngine.troubleshooter.autoFix()
                val report = app.agentEngine.troubleshooter.runFullDiagnostics()
                binding.tvTroubleshootReport.text = "$fixMsg\n\n${report.summaryText}"
                binding.btnAutoFix.isEnabled = true
                refreshSetupStatus()
            }
        }
    }

    private fun refreshSetupStatus() {
        val acc = if (AgentAccessibilityService.isConnected()) "ON" else "OFF"
        val notif = if (AgentNotificationListener.isConnected()) "ON" else "OFF"
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        val batt = if (pm.isIgnoringBatteryOptimizations(packageName)) "Unrestricted" else "Restricted"
        val bg = if (AgentForegroundService.isRunning) "RUNNING" else "STOPPED"
        val overlay = if (Settings.canDrawOverlays(this)) (if (com.pocketmuse.agent.services.FloatingOrbService.isRunning) "ACTIVE" else "ALLOWED") else "OFF"
        val kws = if (app.agentEngine.wakeEngine.isUsingSherpa()) "Sherpa-ONNX ON" else "Speech Fallback"
        val live = if (app.agentEngine.geminiLive.canUseLive()) "READY (${app.prefs.geminiLiveModel})" else "Needs Gemini Key"
        val vm = when {
            !app.agentEngine.voiceMatch.isEnrolled() -> "Not trained (${app.agentEngine.voiceMatch.activeEngineLabel()})"
            app.prefs.voiceMatchEnabled -> {
                val info = app.agentEngine.voiceMatch.getEnrollInfo()
                val pct = (app.agentEngine.voiceMatch.effectiveThreshold() * 100).toInt()
                "LOCKED (${info.modelLabel}, $pct%)"
            }
            else -> "Trained (OFF)"
        }
        val mic = if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) "OK" else "Missing"
        val call = if (ContextCompat.checkSelfPermission(this, Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED) "OK" else "Missing"
        val localAi = if (app.agentEngine.embeddedLlm.isLoaded()) "LOADED"
        else if (app.agentEngine.embeddedLlm.isModelDownloaded()) "DOWNLOADED"
        else "NOT DOWNLOADED"

        binding.tvSetupStatus.text =
            "Offline Wake Engine: $kws\n" +
                "Gemini Live Voice: $live\n" +
                "Voice Match Lock: $vm\n" +
                "Floating Orb Overlay: $overlay\n" +
                "Built-in Local AI: $localAi\n" +
                "Accessibility (Apps Control): $acc\n" +
                "Notification Reader: $notif\n" +
                "Battery Mode: $batt  |  BG: $bg\n" +
                "Mic: $mic  |  Call: $call"
    }

    private fun setupSettingsTab() {
        val p = app.prefs
        val emb = app.agentEngine.embeddedLlm

        when (p.embeddedModelId) {
            EmbeddedLocalLlm.MODEL_PRO_ID -> binding.rbModelPro.isChecked = true
            EmbeddedLocalLlm.MODEL_STANDARD_ID -> binding.rbModelStandard.isChecked = true
            else -> binding.rbModelCompact.isChecked = true
        }
        binding.cbEmbeddedGpu.isChecked = p.embeddedUseGpu

        binding.rgLocalModel.setOnCheckedChangeListener { _, checkedId ->
            p.embeddedModelId = when (checkedId) {
                R.id.rbModelPro -> EmbeddedLocalLlm.MODEL_PRO_ID
                R.id.rbModelStandard -> EmbeddedLocalLlm.MODEL_STANDARD_ID
                else -> EmbeddedLocalLlm.MODEL_COMPACT_ID
            }
            emb.refreshStateFromDisk()
        }
        binding.cbEmbeddedGpu.setOnCheckedChangeListener { _, isChecked ->
            p.embeddedUseGpu = isChecked
        }

        binding.btnDownloadLocal.setOnClickListener {
            saveSettingsFromUi()
            lifecycleScope.launch {
                val res = emb.downloadSelectedModel()
                if (res.isSuccess) {
                    Toast.makeText(this@MainActivity, "Model downloaded! Loading...", Toast.LENGTH_SHORT).show()
                    emb.loadModel()
                }
            }
        }
        binding.btnLoadLocal.setOnClickListener {
            saveSettingsFromUi()
            lifecycleScope.launch {
                if (emb.isLoaded()) {
                    emb.unload()
                    updateHeaderPill()
                } else {
                    emb.loadModel()
                    updateHeaderPill()
                }
            }
        }
        binding.btnTestEmbedded.setOnClickListener {
            binding.tvTestResult.text = "Testing built-in Local AI..."
            lifecycleScope.launch {
                val res = emb.generate("Reply briefly in 5 words or less.", "Say hello!")
                binding.tvTestResult.text = res.fold(
                    onSuccess = { "OK (${it.sourceName}): ${it.text}" },
                    onFailure = { "LOCAL AI FAILED: ${it.message}" }
                )
            }
        }
        binding.btnDeleteLocal.setOnClickListener {
            if (emb.uiState.value.status == LocalAiStatus.DOWNLOADING) {
                emb.cancelDownload()
            } else {
                lifecycleScope.launch {
                    emb.deleteModel()
                    Toast.makeText(this@MainActivity, "Local model deleted", Toast.LENGTH_SHORT).show()
                }
            }
        }

        when (p.brainMode) {
            BrainMode.AUTO -> binding.rbAuto.isChecked = true
            BrainMode.OFFLINE_ONLY -> binding.rbOffline.isChecked = true
            BrainMode.LOCAL_LLM -> binding.rbLocalLlm.isChecked = true
            BrainMode.ONLINE_ONLY -> binding.rbOnline.isChecked = true
        }
        binding.cbSafety.isChecked = p.safetyGateEnabled
        binding.cbVoiceReply.isChecked = p.voiceReplyEnabled
        binding.cbBatteryAlert.isChecked = p.batteryAlertEnabled
        binding.cbSelfImprove.isChecked = p.selfImproveEnabled
        binding.cbVoiceConfirm.isChecked = p.voiceConfirmEnabled
        binding.cbSpeakerCalls.isChecked = p.speakerphoneCalls
        binding.etUserCity.setText(p.userCity)
        binding.etNewsRegion.setText(p.newsRegion)

        binding.cbWakeEnabled.isChecked = p.wakeWordEnabled
        binding.cbSherpaKws.isChecked = p.useSherpaKws
        binding.cbUseGeminiLive.isChecked = p.useGeminiLive
        binding.etGeminiLiveModel.setText(p.geminiLiveModel)
        binding.cbDirectReply.isChecked = p.directReplyInApp
        binding.cbDirectReply.setOnCheckedChangeListener { _, isChecked ->
            p.directReplyInApp = isChecked
        }
        binding.cbLivePrewarm.isChecked = p.liveAutoPrewarm
        binding.cbLivePrewarm.setOnCheckedChangeListener { _, isChecked ->
            p.liveAutoPrewarm = isChecked
            if (isChecked) app.agentEngine.geminiLive.prewarmIfReady()
            else app.agentEngine.geminiLive.releaseIdlePrewarm()
        }
        binding.cbScreenOffWakeLock.isChecked = p.screenOffWakeLock
        binding.cbScreenOffWakeLock.setOnCheckedChangeListener { _, isChecked ->
            p.screenOffWakeLock = isChecked
            startJarvisServiceIfAllowed()
        }

        // Neural Voice Match Lock UI
        refreshVoiceMatchUi()
        binding.btnDownloadNeuralVoice.setOnClickListener {
            binding.btnDownloadNeuralVoice.isEnabled = false
            binding.pbNeuralDownload.visibility = View.VISIBLE
            binding.pbNeuralDownload.progress = 0
            lifecycleScope.launch {
                val res = app.agentEngine.voiceMatch.downloadNeuralModel { pct, status ->
                    runOnUiThread {
                        binding.pbNeuralDownload.progress = pct
                        binding.tvVoiceEngineLabel.text = status
                    }
                }
                binding.pbNeuralDownload.visibility = View.GONE
                binding.btnDownloadNeuralVoice.isEnabled = true
                res.fold(
                    onSuccess = {
                        refreshVoiceMatchUi()
                        Toast.makeText(
                            this@MainActivity,
                            "Neural CAM++_LM READY! Ab \"Train Voice (3x)\" dabayein.",
                            Toast.LENGTH_LONG
                        ).show()
                    },
                    onFailure = { err ->
                        binding.tvVoiceEngineLabel.text = "Download fail: ${err.message}"
                        Toast.makeText(this@MainActivity, "Download failed: ${err.message}", Toast.LENGTH_LONG).show()
                    }
                )
            }
        }
        binding.cbVoiceMatch.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !app.agentEngine.voiceMatch.isEnrolled()) {
                binding.cbVoiceMatch.isChecked = false
                Toast.makeText(this, "Pehle \"Train Voice (3x)\" se apni awaz save karein!", Toast.LENGTH_SHORT).show()
                return@setOnCheckedChangeListener
            }
            p.voiceMatchEnabled = isChecked
            updateHeaderPill()
            refreshVoiceMatchUi()
        }
        binding.rgVoiceMatchLevel.setOnCheckedChangeListener { _, checkedId ->
            p.voiceMatchStrict = (checkedId == R.id.rbVoiceStrict)
            p.voiceMatchThreshold = app.agentEngine.voiceMatch.effectiveThreshold(p.voiceMatchStrict)
            refreshVoiceMatchUi()
            updateHeaderPill()
        }
        binding.btnTrainVoice.setOnClickListener {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                permsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@setOnClickListener
            }
            startVoiceEnrollmentFlow()
        }
        binding.btnTestVoiceMatch.setOnClickListener {
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (!hasMic) {
                permsLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
                return@setOnClickListener
            }
            testVoiceMatchNow()
        }
        binding.btnResetVoiceMatch.setOnClickListener {
            app.agentEngine.voiceMatch.reset()
            p.voiceMatchEnabled = false
            binding.cbVoiceMatch.isChecked = false
            refreshVoiceMatchUi()
            updateHeaderPill()
            Toast.makeText(this, "Voiceprint reset ho gaya.", Toast.LENGTH_SHORT).show()
        }

        binding.cbJarvisSfx.isChecked = p.jarvisSfxEnabled
        binding.cbOfflineSpeech.isChecked = p.preferOfflineSpeech
        binding.cbUseGeminiTts.isChecked = p.useGeminiTts
        binding.btnPickGeminiVoice.text = "HD Voice: ${p.geminiTtsVoice}"
        binding.btnPickOfflineVoice.text = if (p.offlineVoiceName.isBlank()) "Offline Voice: Auto" else "Offline Voice"
        binding.etWakePhrases.setText(p.wakePhrasesCsv)
        when (p.voiceLangTag) {
            "en-US" -> binding.rbLangUs.isChecked = true
            "ur-PK" -> binding.rbLangUr.isChecked = true
            else -> binding.rbLangAuto.isChecked = true
        }
        binding.btnPickGeminiVoice.setOnClickListener {
            val voices = com.pocketmuse.agent.ai.GeminiTtsClient.VOICE_OPTIONS
            val labels = voices.map { it.second }.toTypedArray()
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Choose HD Neural Voice (Free)")
                .setItems(labels) { _, idx ->
                    val chosen = voices[idx].first
                    p.geminiTtsVoice = chosen
                    p.useGeminiTts = true
                    binding.cbUseGeminiTts.isChecked = true
                    binding.btnPickGeminiVoice.text = "HD Voice: $chosen"
                    app.agentEngine.testJarvisVoice()
                }
                .show()
        }
        binding.btnPickOfflineVoice.setOnClickListener {
            app.agentEngine.listInstalledOfflineVoices { voices ->
                if (voices.isEmpty()) {
                    Toast.makeText(this, "Koi extra offline voice installed nahi mili.", Toast.LENGTH_SHORT).show()
                    return@listInstalledOfflineVoices
                }
                val labels = arrayOf("Auto (Best Match)") + voices.map { it.second }.toTypedArray()
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle("Choose Offline Phone Voice")
                    .setItems(labels) { _, idx ->
                        if (idx == 0) {
                            p.offlineVoiceName = ""
                            binding.btnPickOfflineVoice.text = "Offline Voice: Auto"
                        } else {
                            p.offlineVoiceName = voices[idx - 1].first
                            binding.btnPickOfflineVoice.text = "Offline Voice"
                        }
                        app.agentEngine.speakText("Ji Boss, ab yeh awaz set ho gayi hai!", force = true)
                    }
                    .show()
            }
        }
        binding.btnTestVoice.setOnClickListener {
            saveSettingsFromUi()
            app.agentEngine.testJarvisVoice()
        }

        binding.etGeminiKey.setText(p.geminiApiKey)
        binding.etGeminiModel.setText(p.geminiModel)
        binding.etGroqKey.setText(p.groqApiKey)
        binding.etGroqModel.setText(p.groqModel)
        binding.etOrKey.setText(p.openRouterApiKey)
        binding.etOrModel.setText(p.openRouterModel)
        binding.cbLocalEnabled.isChecked = p.localServerEnabled
        binding.etLocalUrl.setText(p.localServerUrl)
        binding.etLocalModel.setText(p.localServerModel)

        binding.btnGetGemini.setOnClickListener { openUrl("https://aistudio.google.com/app/apikey") }
        binding.btnGetGroq.setOnClickListener { openUrl("https://console.groq.com/keys") }
        binding.btnGetOr.setOnClickListener { openUrl("https://openrouter.ai/settings/keys") }

        binding.btnSaveSettings.setOnClickListener {
            saveSettingsFromUi()
            startJarvisServiceIfAllowed()
            Toast.makeText(this, "Settings saved!", Toast.LENGTH_SHORT).show()
        }

        binding.btnTestGemini.setOnClickListener {
            saveSettingsFromUi()
            testSlot(
                ProviderSlot(
                    "gemini",
                    "GEMINI FREE",
                    AppPrefs.GEMINI_OPENAI_URL,
                    p.geminiApiKey,
                    p.geminiModel
                )
            )
        }
        binding.btnTestGroq.setOnClickListener {
            saveSettingsFromUi()
            testSlot(
                ProviderSlot(
                    "groq",
                    "GROQ FREE",
                    AppPrefs.GROQ_OPENAI_URL,
                    p.groqApiKey,
                    p.groqModel
                )
            )
        }
        binding.btnTestOr.setOnClickListener {
            saveSettingsFromUi()
            testSlot(
                ProviderSlot(
                    "openrouter",
                    "OPENROUTER FREE",
                    AppPrefs.OPENROUTER_OPENAI_URL,
                    p.openRouterApiKey,
                    p.openRouterModel
                )
            )
        }
        binding.btnTestLocal.setOnClickListener {
            saveSettingsFromUi()
            testSlot(
                ProviderSlot(
                    "local_llm",
                    "LOCAL LLM",
                    AppPrefs.normalizeChatUrl(p.localServerUrl),
                    "local",
                    p.localServerModel,
                    isLocal = true
                )
            )
        }
    }

    private fun refreshVoiceMatchUi() {
        val vm = app.agentEngine.voiceMatch
        val info = vm.getEnrollInfo()
        val p = app.prefs
        val neuralReady = vm.isNeuralDownloaded()
        val neuralActive = (neuralReady && !info.enrolled) || info.isNeural

        binding.tvVoiceEngineLabel.text = "Engine: ${vm.activeEngineLabel()}"
        binding.tvVoiceEngineLabel.setTextColor(
            ContextCompat.getColor(
                this,
                if (neuralReady) R.color.accent_emerald else R.color.accent_amber
            )
        )
        binding.btnDownloadNeuralVoice.visibility = if (neuralReady) View.GONE else View.VISIBLE

        if (neuralActive) {
            binding.rbVoiceBalanced.text = "Balanced (${(com.pocketmuse.agent.core.VoiceMatchEngine.NEURAL_BALANCED_THRESHOLD * 100).toInt()}%)"
            binding.rbVoiceStrict.text = "Strict (${(com.pocketmuse.agent.core.VoiceMatchEngine.NEURAL_STRICT_THRESHOLD * 100).toInt()}%)"
        } else {
            binding.rbVoiceBalanced.text = "Balanced (${(com.pocketmuse.agent.core.VoiceMatchEngine.MFCC_BALANCED_THRESHOLD * 100).toInt()}%)"
            binding.rbVoiceStrict.text = "Strict (${(com.pocketmuse.agent.core.VoiceMatchEngine.MFCC_STRICT_THRESHOLD * 100).toInt()}%)"
        }

        binding.cbVoiceMatch.isChecked = p.voiceMatchEnabled && info.enrolled
        if (p.voiceMatchStrict) binding.rbVoiceStrict.isChecked = true
        else binding.rbVoiceBalanced.isChecked = true

        binding.tvVoiceMatchStatus.text = when {
            vm.needsRetrainForNeural() ->
                "Neural CAM++ ready! Purana MFCC voiceprint replace karne ke liye \"Train Voice (3x)\" dabayein."
            info.enrolled -> {
                val state = if (p.voiceMatchEnabled) "LOCK ON" else "Trained (OFF)"
                val pct = (vm.effectiveThreshold(p.voiceMatchStrict) * 100).toInt()
                "Status: $state • ${info.modelLabel} ($pct%) • Consistency: ${info.consistencyPct}%"
            }
            else -> "Status: Not trained yet — pehle model download aur 3x apni awaz record karein."
        }
        binding.tvVoiceMatchStatus.setTextColor(
            ContextCompat.getColor(
                this,
                when {
                    vm.needsRetrainForNeural() -> R.color.accent_amber
                    info.enrolled && p.voiceMatchEnabled -> R.color.accent_emerald
                    else -> R.color.text_secondary
                }
            )
        )
    }

    private fun startVoiceEnrollmentFlow() {
        val prompts = listOf(
            "Clip 1/3: Bolein \"Hey Jarvis, aaj mosam kaisa hai\"",
            "Clip 2/3: Bolein \"Jarvis, Antigravity kholo\"",
            "Clip 3/3: Bolein \"Jarvis, time kya hua hai\""
        )
        val captured = mutableListOf<ShortArray>()
        val tvMsg = TextView(this).apply {
            text = "Shuru karne par 3 short clips (2.6s each) record hongi.\nEngine: ${app.agentEngine.voiceMatch.activeEngineLabel()}\nPehle: ${prompts[0]}"
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
            textSize = 13.5f
            setPadding(48, 32, 48, 24)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Train Voice Match (3x)")
            .setView(tvMsg)
            .setCancelable(false)
            .setPositiveButton("Start") { _, _ -> }
            .setNegativeButton("Cancel", null)
            .create()

        dialog.setOnShowListener {
            val btn = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
            btn.setOnClickListener {
                btn.isEnabled = false
                lifecycleScope.launch {
                    app.agentEngine.stopSpeaking()
                    app.agentEngine.geminiLive.stopSession()
                    app.agentEngine.wakeEngine.pauseForVoiceCheck()
                    try {
                        for (i in captured.size until prompts.size) {
                            tvMsg.text = "${prompts[i]}\n\nRecording in 3...2..."
                            kotlinx.coroutines.delay(900L)
                            var peak = 0
                            val res = app.agentEngine.voiceMatch.recordClip(2600L) { lvl ->
                                val pct = (lvl * 100f).toInt().coerceIn(0, 100)
                                if (pct > peak) peak = pct
                                runOnUiThread {
                                    tvMsg.text = "● RECORDING ${i + 1}/3\n${prompts[i]}\n\nMic Level: $pct%"
                                }
                            }
                            if (res.isFailure) {
                                tvMsg.text = "Mic error: ${res.exceptionOrNull()?.message}"
                                btn.text = "Retry"
                                btn.isEnabled = true
                                return@launch
                            }
                            val pcm = res.getOrThrow()
                            if (!app.agentEngine.voiceMatch.hasEnoughSpeech(pcm)) {
                                tvMsg.text = "Clip ${i + 1} bahut quiet thi (peak $peak%). Thoda qareeb/tez bol kar Retry dabayein."
                                btn.text = "Retry"
                                btn.isEnabled = true
                                return@launch
                            }
                            captured.add(pcm)
                            tvMsg.text = "Clip ${i + 1}/3 saved! (peak $peak%)"
                            kotlinx.coroutines.delay(500L)
                        }

                        val enrollRes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            app.agentEngine.voiceMatch.enrollFromSamples(captured)
                        }
                        enrollRes.fold(
                            onSuccess = { info ->
                                app.prefs.voiceMatchEnabled = true
                                app.prefs.voiceMatchThreshold = app.agentEngine.voiceMatch.effectiveThreshold(app.prefs.voiceMatchStrict)
                                refreshVoiceMatchUi()
                                updateHeaderPill()
                                Toast.makeText(
                                    this@MainActivity,
                                    "${info.modelLabel} ON! Consistency: ${info.consistencyPct}%",
                                    Toast.LENGTH_LONG
                                ).show()
                                dialog.dismiss()
                            },
                            onFailure = { err ->
                                tvMsg.text = "Train fail: ${err.message}"
                                captured.clear()
                                btn.text = "Retry"
                                btn.isEnabled = true
                            }
                        )
                    } finally {
                        app.agentEngine.wakeEngine.resumeAfterVoiceCheck()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun testVoiceMatchNow() {
        if (!app.agentEngine.voiceMatch.isEnrolled()) {
            Toast.makeText(this, "Pehle \"Train Voice (3x)\" dabayein!", Toast.LENGTH_SHORT).show()
            return
        }
        binding.tvVoiceMatchStatus.text = "● Testing... 2.4s bolen: \"Hey Jarvis\""
        lifecycleScope.launch {
            app.agentEngine.stopSpeaking()
            app.agentEngine.geminiLive.stopSession()
            app.agentEngine.wakeEngine.pauseForVoiceCheck()
            try {
                val res = app.agentEngine.voiceMatch.recordClip(2400L)
                if (res.isFailure) {
                    binding.tvVoiceMatchStatus.text = "Mic error: ${res.exceptionOrNull()?.message}"
                    return@launch
                }
                val vr = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    app.agentEngine.voiceMatch.verify(res.getOrThrow(), app.prefs.voiceMatchStrict)
                }
                val label = if (vr.matched) "MATCHED ✅" else "BLOCKED ❌"
                binding.tvVoiceMatchStatus.text = "Test Result: $label — ${vr.reason}"
                binding.tvVoiceMatchStatus.setTextColor(
                    ContextCompat.getColor(
                        this@MainActivity,
                        if (vr.matched) R.color.accent_emerald else R.color.accent_rose
                    )
                )
                if (vr.matched) com.pocketmuse.agent.core.JarvisSoundFx.playAckChime(app.prefs.jarvisSfxEnabled)
                else com.pocketmuse.agent.core.JarvisSoundFx.playRejectChime(app.prefs.jarvisSfxEnabled)
            } finally {
                app.agentEngine.wakeEngine.resumeAfterVoiceCheck()
            }
        }
    }

    private fun saveSettingsFromUi() {
        val p = app.prefs
        p.embeddedModelId = when {
            binding.rbModelPro.isChecked -> EmbeddedLocalLlm.MODEL_PRO_ID
            binding.rbModelStandard.isChecked -> EmbeddedLocalLlm.MODEL_STANDARD_ID
            else -> EmbeddedLocalLlm.MODEL_COMPACT_ID
        }
        p.embeddedUseGpu = binding.cbEmbeddedGpu.isChecked
        p.brainMode = when (binding.rgMode.checkedRadioButtonId) {
            R.id.rbOffline -> BrainMode.OFFLINE_ONLY
            R.id.rbLocalLlm -> BrainMode.LOCAL_LLM
            R.id.rbOnline -> BrainMode.ONLINE_ONLY
            else -> BrainMode.AUTO
        }
        p.safetyGateEnabled = binding.cbSafety.isChecked
        p.voiceReplyEnabled = binding.cbVoiceReply.isChecked
        p.batteryAlertEnabled = binding.cbBatteryAlert.isChecked
        p.selfImproveEnabled = binding.cbSelfImprove.isChecked
        p.voiceConfirmEnabled = binding.cbVoiceConfirm.isChecked
        p.speakerphoneCalls = binding.cbSpeakerCalls.isChecked
        p.userCity = binding.etUserCity.text.toString()
        p.newsRegion = binding.etNewsRegion.text.toString()
        p.wakeWordEnabled = binding.cbWakeEnabled.isChecked
        p.useSherpaKws = binding.cbSherpaKws.isChecked
        p.useGeminiLive = binding.cbUseGeminiLive.isChecked
        p.geminiLiveModel = binding.etGeminiLiveModel.text.toString()
        p.directReplyInApp = binding.cbDirectReply.isChecked
        p.liveAutoPrewarm = binding.cbLivePrewarm.isChecked
        p.screenOffWakeLock = binding.cbScreenOffWakeLock.isChecked
        p.voiceMatchEnabled = binding.cbVoiceMatch.isChecked && app.agentEngine.voiceMatch.isEnrolled()
        p.voiceMatchStrict = binding.rbVoiceStrict.isChecked
        p.voiceMatchThreshold = app.agentEngine.voiceMatch.effectiveThreshold(p.voiceMatchStrict)
        p.jarvisSfxEnabled = binding.cbJarvisSfx.isChecked
        p.preferOfflineSpeech = binding.cbOfflineSpeech.isChecked
        p.useGeminiTts = binding.cbUseGeminiTts.isChecked
        p.wakePhrasesCsv = binding.etWakePhrases.text.toString()
        p.voiceLangTag = when (binding.rgVoiceLang.checkedRadioButtonId) {
            R.id.rbLangUs -> "en-US"
            R.id.rbLangUr -> "ur-PK"
            else -> ""
        }
        if (!p.wakeWordEnabled) {
            app.agentEngine.wakeEngine.stop()
        }

        p.geminiApiKey = binding.etGeminiKey.text.toString()
        p.geminiModel = binding.etGeminiModel.text.toString()
        p.groqApiKey = binding.etGroqKey.text.toString()
        p.groqModel = binding.etGroqModel.text.toString()
        p.openRouterApiKey = binding.etOrKey.text.toString()
        p.openRouterModel = binding.etOrModel.text.toString()
        p.localServerEnabled = binding.cbLocalEnabled.isChecked
        p.localServerUrl = binding.etLocalUrl.text.toString()
        p.localServerModel = binding.etLocalModel.text.toString()
        updateHeaderPill()
        refreshVoiceMatchUi()
    }

    private fun testSlot(slot: ProviderSlot) {
        if (!slot.isLocal && slot.apiKey.isBlank()) {
            binding.tvTestResult.text = "${slot.displayName}: Pehle free API key paste karein."
            return
        }
        binding.tvTestResult.text = "Testing ${slot.displayName}..."
        lifecycleScope.launch {
            val res = app.agentEngine.llmRouter.testSlot(slot)
            binding.tvTestResult.text = res.getOrElse {
                "FAILED (${slot.displayName}): ${it.message}"
            }
        }
    }

    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }
}
