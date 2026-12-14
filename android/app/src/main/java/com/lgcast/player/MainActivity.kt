package com.lgcast.player

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.lgcast.player.databinding.ActivityMainBinding
import com.lgcast.player.databinding.SheetAddMediaBinding
import com.lgcast.player.databinding.SheetFullPlayerBinding
import com.lgcast.player.databinding.SheetLogsBinding
import com.lgcast.player.databinding.SheetTvPickerBinding
import com.lgcast.player.databinding.SheetTvRemoteBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: CastRepository

    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var playlistAdapter: PlaylistAdapter

    private enum class NavTab { WATCH, PLAYLISTS, SETTINGS }

    private var currentTab = NavTab.WATCH
    private var pendingAppendM3u = false
    private var pendingPlayLocal = false
    private var isSeeking = false
    private var suppressSwitchCallbacks = false
    private var devTimerExtraText: String? = null

    private var fullSheetBinding: SheetFullPlayerBinding? = null
    private var fullSheetDialog: BottomSheetDialog? = null

    private val openM3uLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        for (uri in uris) {
            takePersistable(uri)
            loadM3uUri(uri, append = pendingAppendM3u)
        }
        pendingAppendM3u = false
    }

    private val openVideosLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { takePersistable(it) }
            repo.addLocalUris(uris, playFirst = pendingPlayLocal)
            switchTab(NavTab.WATCH)
        }
        pendingPlayLocal = false
    }

    private val saveM3uLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        if (uri != null) {
            saveActiveM3uToUri(uri)
        }
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CastService.ACTION_APP_EXIT) {
                finishAndRemoveTask()
            }
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repo = CastRepository.get(this)

        val filter = IntentFilter(CastService.ACTION_APP_EXIT)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(exitReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(exitReceiver, filter)
        }

        requestNotifPermissionIfNeeded()
        CastService.ensureRunning(this)
        maybePromptBatteryOptimization(force = false)

        setupRecyclerViews()
        setupNavigation()
        setupListeners()
        observeFlows()

        repo.scanTvs()
        handleIncomingIntent(intent)
        switchTab(NavTab.WATCH)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(exitReceiver) }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_watch -> switchTab(NavTab.WATCH)
                R.id.nav_playlists -> switchTab(NavTab.PLAYLISTS)
                R.id.nav_settings -> switchTab(NavTab.SETTINGS)
                else -> return@setOnItemSelectedListener false
            }
            true
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab == NavTab.WATCH && binding.pageWatch.searchBarCard.visibility == View.VISIBLE) {
                    toggleWatchSearch(show = false)
                } else if (currentTab != NavTab.WATCH) {
                    binding.bottomNav.selectedItemId = R.id.nav_watch
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun switchTab(tab: NavTab) {
        currentTab = tab
        binding.pageWatch.root.visibility = if (tab == NavTab.WATCH) View.VISIBLE else View.GONE
        binding.pagePlaylists.root.visibility = if (tab == NavTab.PLAYLISTS) View.VISIBLE else View.GONE
        binding.pageSettings.root.visibility = if (tab == NavTab.SETTINGS) View.VISIBLE else View.GONE

        binding.btnTopSearch.visibility = if (tab == NavTab.WATCH) View.VISIBLE else View.GONE
        binding.btnTopMore.visibility = if (tab == NavTab.WATCH) View.VISIBLE else View.GONE
        binding.miniPlayerCard.visibility = if (tab == NavTab.SETTINGS) View.GONE else View.VISIBLE

        if (tab != NavTab.WATCH) {
            hideKeyboard()
        }
        if (tab == NavTab.PLAYLISTS) {
            refreshRecentPlaylists()
        } else if (tab == NavTab.SETTINGS) {
            refreshSettingsScreen()
            probeDevSessionStatusIfNeeded()
            binding.pageSettings.root.post { binding.pageSettings.root.scrollTo(0, 0) }
        }
        updateTopBarHeader()
    }

    private fun updateTopBarHeader() {
        val tabs = repo.playlists.value
        val activeTab = tabs.firstOrNull { it.plId == repo.viewPlId.value } ?: tabs.firstOrNull()
        when (currentTab) {
            NavTab.WATCH -> {
                binding.topTitle.text = activeTab?.title ?: "Playlist"
                val cnt = activeTab?.episodes?.size ?: 0
                binding.topSubtitle.text = "$cnt ${if (cnt == 1) "item" else "items"}"
            }
            NavTab.PLAYLISTS -> {
                binding.topTitle.text = "Library"
                val cnt = tabs.size
                binding.topSubtitle.text = "$cnt ${if (cnt == 1) "playlist" else "playlists"}"
            }
            NavTab.SETTINGS -> {
                binding.topTitle.text = "Settings"
                binding.topSubtitle.text = "Proxy, cache & TV"
            }
        }
    }

    private fun toggleWatchSearch(show: Boolean) {
        val card = binding.pageWatch.searchBarCard
        if (show) {
            card.visibility = View.VISIBLE
            binding.pageWatch.searchInput.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(binding.pageWatch.searchInput, InputMethodManager.SHOW_IMPLICIT)
        } else {
            binding.pageWatch.searchInput.setText("")
            card.visibility = View.GONE
            hideKeyboard()
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        currentFocus?.let { imm?.hideSoftInputFromWindow(it.windowToken, 0) }
    }

    private fun requestNotifPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun maybePromptBatteryOptimization(force: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        val whitelisted = pm.isIgnoringBatteryOptimizations(packageName)
        if (whitelisted && !force) return

        val prefs = getSharedPreferences("lg_cast_prefs", Context.MODE_PRIVATE)
        if (!force && prefs.getBoolean("battery_prompt_asked", false)) return
        prefs.edit().putBoolean("battery_prompt_asked", true).apply()

        val msg = buildString {
            if (whitelisted) {
                append("Standard Android Battery Optimization is already Unrestricted.\n\n")
            } else {
                append("1. Tap 'Allow Unrestricted' to prevent Android Doze from killing the DLNA proxy.\n\n")
            }
            append("On Realme / OPPO / OnePlus phones, the system killer (Athena) may still stop long streams unless you also enable:\n")
            append("• App Info → Battery usage → Allow background activity\n")
            append("• Lock this app in Recents (tap ⋮ or ▾ → Lock)")
        }

        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Keep Alive in Background")
            .setMessage(msg)
            .setNeutralButton("App Settings") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }
            }
            .setNegativeButton("Close", null)

        if (!whitelisted) {
            dlg.setPositiveButton("Allow Unrestricted") { _, _ ->
                runCatching {
                    startActivity(
                        Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        ),
                    )
                }.onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
        }
        dlg.show()
    }

    private fun takePersistable(uri: Uri) {
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
    }

    private fun handleIncomingIntent(intent: Intent?) {
        val uri = intent?.data ?: return
        val name = MediaUtils.queryDisplayName(this, uri) ?: ""
        if (name.endsWith(".m3u", true) || name.endsWith(".m3u8", true)) {
            loadM3uUri(uri, append = false)
        } else {
            repo.addLocalUris(listOf(uri), playFirst = true)
        }
    }

    private fun setupRecyclerViews() {
        episodeAdapter = EpisodeAdapter(
            onPlay = { ep -> repo.playEpisode(repo.getViewTab().plId, ep.index) },
            onMore = { ep, anchor -> showEpisodeMenu(ep, anchor) },
            getSavedSec = { url -> repo.getSavedPosition(url) },
        )
        binding.pageWatch.recyclerEpisodes.layoutManager = LinearLayoutManager(this)
        binding.pageWatch.recyclerEpisodes.adapter = episodeAdapter

        playlistAdapter = PlaylistAdapter(
            onSelect = { tab ->
                repo.setViewPlaylist(tab.plId)
                binding.bottomNav.selectedItemId = R.id.nav_watch
            },
            onMore = { tab, anchor -> showPlaylistMenu(tab, anchor) },
        )
        binding.pagePlaylists.playlistsRecycler.layoutManager = LinearLayoutManager(this)
        binding.pagePlaylists.playlistsRecycler.adapter = playlistAdapter
    }

    private fun setupListeners() {
        // Top Bar
        binding.tvPillCard.setOnClickListener { showTvPickerSheet() }
        binding.btnTopSearch.setOnClickListener {
            val isVisible = binding.pageWatch.searchBarCard.visibility == View.VISIBLE
            toggleWatchSearch(show = !isVisible)
        }
        binding.btnTopMore.setOnClickListener { showWatchTopMenu(it) }

        // Watch Page
        binding.pageWatch.searchInput.doAfterTextChanged { refreshDisplayedEpisodes() }
        binding.pageWatch.searchClearBtn.setOnClickListener {
            if (!binding.pageWatch.searchInput.text.isNullOrEmpty()) {
                binding.pageWatch.searchInput.setText("")
            } else {
                toggleWatchSearch(show = false)
            }
        }
        binding.pageWatch.fabAddMedia.setOnClickListener { showAddMediaSheet() }
        binding.pageWatch.emptyAddBtn.setOnClickListener { showAddMediaSheet() }

        // Playlists Page
        binding.pagePlaylists.btnPlNew.setOnClickListener {
            repo.createNewPlaylist()
            binding.bottomNav.selectedItemId = R.id.nav_watch
        }
        binding.pagePlaylists.btnPlOpenM3u.setOnClickListener {
            pendingAppendM3u = false
            openM3uLauncher.launch(arrayOf("*/*"))
        }

        // Settings Page
        setupSettingsListeners()

        // Mini Player
        binding.miniPlayPause.setOnClickListener { repo.togglePlayPause() }
        binding.miniNext.setOnClickListener { repo.nextEpisode() }
        binding.miniPlayerCard.setOnClickListener { showFullPlayerSheet() }
    }

    private fun setupSettingsListeners() {
        val s = binding.pageSettings
        s.rowSetMode.setOnClickListener { showPlayerModeDialog() }
        s.rowSetTv.setOnClickListener { showTvPickerSheet() }
        s.rowSetKodi.setOnClickListener { showKodiConnectionDialog() }
        s.rowSetAutoplay.setOnClickListener { s.setAutoplaySwitch.toggle() }
        s.setAutoplaySwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                patchSettings(autoplay = isChecked)
            }
        }

        s.rowSetConns.setOnClickListener {
            showNumericEditDialog(
                title = "Concurrent Connections",
                subtitle = "Number of parallel HTTP range connections (1 to 16).",
                initial = repo.settings.connections.toString(),
                decimal = false,
            ) { raw ->
                val v = raw.toIntOrNull()
                if (v != null) patchSettings(connections = v.coerceIn(1, 16))
            }
        }
        s.rowSetChunk.setOnClickListener {
            showNumericEditDialog(
                title = "Proxy Chunk Size (MB)",
                subtitle = "Size of each range block fetched (e.g. 1.0, 2.0, 4.0 MB).",
                initial = repo.settings.chunkMb.toString(),
                decimal = true,
            ) { raw ->
                val v = raw.toFloatOrNull()
                if (v != null && v > 0f) patchSettings(chunkMb = v.coerceIn(0.25f, 32f))
            }
        }
        s.rowSetReadahead.setOnClickListener {
            val presets = listOf(128, 256, 384, 512, 768, 1024)
            val labels = presets.map { "$it MB" }.toTypedArray() + "Custom..."
            val curIdx = presets.indexOf(repo.settings.readAheadMb).takeIf { it >= 0 } ?: 2
            MaterialAlertDialogBuilder(this)
                .setTitle("Forward Read-Ahead Buffer")
                .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                    dlg.dismiss()
                    if (which < presets.size) {
                        patchSettings(readAheadMb = presets[which])
                    } else {
                        showNumericEditDialog(
                            title = "Custom Read-Ahead (MB)",
                            subtitle = "Prefetch window ahead of current TV position.",
                            initial = repo.settings.readAheadMb.toString(),
                            decimal = false,
                        ) { raw ->
                            raw.toIntOrNull()?.let { patchSettings(readAheadMb = it.coerceIn(32, 4096)) }
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        s.rowSetCacheGb.setOnClickListener {
            val presets = listOf(0f, 2f, 5f, 10f, 20f)
            val labels = arrayOf("OFF (0 GB)", "2.0 GB", "5.0 GB", "10.0 GB (Default)", "20.0 GB", "Custom...")
            val curIdx = presets.indexOfFirst { kotlin.math.abs(it - repo.settings.cacheMaxGb) < 0.05f }.takeIf { it >= 0 } ?: 3
            MaterialAlertDialogBuilder(this)
                .setTitle("Maximum Offline Cache Cap")
                .setSingleChoiceItems(labels, curIdx) { dlg, which ->
                    dlg.dismiss()
                    if (which < presets.size) {
                        patchSettings(cacheMaxGb = presets[which])
                    } else {
                        showNumericEditDialog(
                            title = "Custom Cache Cap (GB)",
                            subtitle = "Maximum disk space for cached stream chunks (0 disables).",
                            initial = repo.settings.cacheMaxGb.toString(),
                            decimal = true,
                        ) { raw ->
                            raw.toFloatOrNull()?.let { patchSettings(cacheMaxGb = it.coerceAtLeast(0f)) }
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        s.rowSetAutoclean.setOnClickListener {
            val dayChoices = listOf(0, 1, 3, 7, 14, 30)
            val dayLabels = arrayOf(
                "Never (manual only)",
                "After 1 day",
                "After 3 days",
                "After 7 days (default)",
                "After 14 days",
                "After 30 days",
            )
            val curIdx = dayChoices.indexOf(repo.settings.cacheAutoCleanDays).takeIf { it >= 0 } ?: 3
            MaterialAlertDialogBuilder(this)
                .setTitle("Auto-Clean Cache Retention")
                .setSingleChoiceItems(dayLabels, curIdx) { dlg, which ->
                    dlg.dismiss()
                    patchSettings(cacheAutoCleanDays = dayChoices[which])
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        s.rowSetClearCache.setOnClickListener {
            val st = repo.getCacheStats()
            if (st.usedBytes <= 0L) {
                Toast.makeText(this, "Disk cache is already empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Offline Cache?")
                .setMessage("Delete ${st.fileCount} cached chunks from device storage?")
                .setPositiveButton("Clear Cache") { _, _ ->
                    repo.clearDiskCache()
                    refreshSettingsScreen()
                    Toast.makeText(this, "Disk cache cleared", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        s.rowSetDevToken.setOnClickListener { showDevTokenDialog() }
        s.rowSetDevAuto.setOnClickListener { s.setDevAutoSwitch.toggle() }
        s.setDevAutoSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) {
                patchSettings(devModeAutoRenew = isChecked)
            }
        }
        s.setDevRenewBtn.setOnClickListener {
            s.setDevRenewBtn.isEnabled = false
            s.setDevRenewBtn.text = "Renewing..."
            repo.renewDevModeSession(tokenOverride = repo.settings.devModeToken, force = true) { ok, msg ->
                runOnUiThread {
                    s.setDevRenewBtn.isEnabled = true
                    s.setDevRenewBtn.text = "Force Renew"
                    devTimerExtraText = if (ok) msg else "Failed"
                    refreshSettingsScreen()
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        }
        s.setDevSyncTvBtn.setOnClickListener {
            repo.syncTvDevModeApp { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }

        s.rowSetBattery.setOnClickListener { maybePromptBatteryOptimization(force = true) }
        s.rowSetLogs.setOnClickListener { showLogsSheet() }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(repo.playlists, repo.viewPlId, repo.playingPlId, repo.playback) { tabs, viewId, playId, snap ->
                        Quad(tabs, viewId, playId, snap)
                    }.collect { (tabs, viewId, playId, snap) ->
                        binding.pagePlaylists.plListHdr.text = "YOUR PLAYLISTS (${tabs.size})"
                        playlistAdapter.submit(tabs, viewId, playId, snap.state)
                        updateTopBarHeader()
                        refreshDisplayedEpisodes()
                        refreshRecentPlaylists()
                        updateMiniAndFullPlayer(tabs, playId, snap)
                    }
                }
                launch {
                    combine(repo.selectedDevice, repo.playerMode, repo.serverAddress) { dev, mode, addr ->
                        Triple(dev, mode, addr)
                    }.collect { (dev, mode, addr) ->
                        val isKodi = mode.equals("KODI", ignoreCase = true)
                        val shortName = dev?.friendlyName?.removePrefix("[LG] webOS TV ")?.trim()
                        val modeTag = if (isKodi) "Kodi" else "LG"
                        binding.tvPillText.text = if (shortName != null) "$shortName • $modeTag" else "Select TV • $modeTag"
                        val dotColor = when {
                            dev == null -> R.color.status_amber
                            isKodi -> R.color.accent_cyan
                            else -> R.color.status_green
                        }
                        binding.tvStatusDot.backgroundTintList = ColorStateList.valueOf(getColor(dotColor))

                        binding.pagePlaylists.plServerMode.text = if (isKodi) {
                            "Kodi Proxy & Auto-Launch Mode"
                        } else {
                            "Local HTTP Proxy & DLNA Server"
                        }
                        binding.pagePlaylists.plServerAddr.text = "http://$addr"

                        updateTopBarHeader()
                        if (currentTab == NavTab.SETTINGS) refreshSettingsScreen()
                    }
                }
                launch {
                    repo.logs.collect { list ->
                        if (currentTab == NavTab.SETTINGS) {
                            binding.pageSettings.setLogsVal.text = "${list.size} diagnostic entries recorded"
                        }
                    }
                }
                launch {
                    repo.errors.collect { msg ->
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Playback Error")
                            .setMessage(msg)
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
                launch {
                    repo.volume.collect { (vol, muted) ->
                        fullSheetBinding?.let { b ->
                            if (!b.fpVolSlider.isPressed) b.fpVolSlider.value = vol.toFloat()
                            b.fpVolLbl.text = "$vol%"
                            b.fpMute.setImageResource(if (muted) R.drawable.ic_mute else R.drawable.ic_volume)
                        }
                    }
                }
                launch {
                    repo.subsOn.collect { on ->
                        fullSheetBinding?.fpCcBtn?.text = if (on) "CC: ON" else "CC: OFF"
                    }
                }
            }
        }
    }

    private fun refreshDisplayedEpisodes() {
        val tab = repo.getViewTab()
        val q = binding.pageWatch.searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = if (q.isEmpty()) tab.episodes else tab.episodes.filter { it.title.lowercase().contains(q) }
        val snap = repo.playback.value
        val isHere = repo.playingPlId.value == tab.plId
        episodeAdapter.submit(filtered, if (isHere) snap.currentIdx else -1)
        binding.pageWatch.emptyHint.visibility = if (tab.episodes.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshRecentPlaylists() {
        val container = binding.pagePlaylists.recentContainer
        container.removeAllViews()
        val recents = repo.settings.recentPlaylists
        if (recents.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Recently opened .m3u playlists will appear here."
                setTextColor(getColor(R.color.fg_muted))
                textSize = 13f
                setPadding(dp(4), dp(4), dp(4), dp(8))
            }
            container.addView(empty)
            return
        }
        for (item in recents) {
            val card = MaterialCardView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
                radius = dp(14).toFloat()
                cardElevation = 0f
                setCardBackgroundColor(getColor(R.color.bg_surface))
                strokeColor = getColor(R.color.border_subtle)
                strokeWidth = 1
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    loadM3uUri(Uri.parse(item.uri), append = false)
                    binding.bottomNav.selectedItemId = R.id.nav_watch
                }
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
            }
            val icon = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(12) }
                setImageResource(R.drawable.ic_history)
                imageTintList = ColorStateList.valueOf(getColor(R.color.fg_muted))
            }
            val textStack = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.VERTICAL
            }
            textStack.addView(
                TextView(this).apply {
                    text = item.title
                    setTextColor(getColor(R.color.fg_primary))
                    textSize = 14f
                    maxLines = 1
                },
            )
            textStack.addView(
                TextView(this).apply {
                    text = "Tap to load playlist"
                    setTextColor(getColor(R.color.fg_muted))
                    textSize = 12f
                },
            )
            val chevron = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                setImageResource(R.drawable.ic_chevron_right)
                imageTintList = ColorStateList.valueOf(getColor(R.color.fg_muted))
            }
            row.addView(icon)
            row.addView(textStack)
            row.addView(chevron)
            card.addView(row)
            container.addView(card)
        }
    }

    private fun refreshSettingsScreen() {
        val s = binding.pageSettings
        val st = repo.settings

        suppressSwitchCallbacks = true
        try {
            s.setModeVal.text = if (st.playerMode.equals("KODI", true)) {
                "Kodi on LG TV (JSON-RPC + Auto-Launch)"
            } else {
                "LG Media Player (Built-in DLNA)"
            }
            val dev = repo.selectedDevice.value
            s.setTvVal.text = if (dev != null) "${dev.friendlyName} (${dev.ip})" else "Not connected — tap to scan"
            s.setKodiVal.text = "Port ${st.kodiPort} • User: ${st.kodiUser.ifBlank { "(none)" }}"
            s.setAutoplaySwitch.isChecked = st.autoplay

            s.setConnsVal.text = st.connections.toString()
            s.setChunkVal.text = String.format(Locale.US, "%.1f MB", st.chunkMb)
            s.setReadaheadVal.text = "${st.readAheadMb} MB"

            val cacheStats = repo.getCacheStats()
            val usedText = if (cacheStats.usedBytes >= 1024L * 1024L * 1024L) {
                String.format(Locale.US, "%.2f GB", cacheStats.usedBytes / (1024.0 * 1024.0 * 1024.0))
            } else {
                String.format(Locale.US, "%.1f MB", cacheStats.usedBytes / (1024.0 * 1024.0))
            }
            val capText = if (st.cacheMaxGb <= 0f) "OFF" else String.format(Locale.US, "%.1f GB", st.cacheMaxGb)
            s.setCacheUsedVal.text = "$usedText / $capText"
            val pct = if (st.cacheMaxGb > 0f) {
                ((cacheStats.usedBytes.toDouble() / (st.cacheMaxGb * 1024.0 * 1024.0 * 1024.0)) * 100.0).toInt().coerceIn(0, 100)
            } else {
                0
            }
            s.setCacheProgress.progress = pct
            s.setCacheChunksVal.text = "${cacheStats.fileCount} cached chunks stored locally"
            s.setCacheGbVal.text = capText
            s.setAutocleanVal.text = when {
                st.cacheAutoCleanDays <= 0 -> "Never"
                st.cacheAutoCleanDays == 1 -> "1 day"
                else -> "${st.cacheAutoCleanDays} days"
            }

            s.setDevTokenVal.text = maskToken(st.devModeToken)
            s.setDevAutoSwitch.isChecked = st.devModeAutoRenew

            val ts = st.devModeLastRenewMs
            val timeStr = if (ts <= 0L) {
                "Never"
            } else {
                val hrs = ((System.currentTimeMillis() - ts) / 3_600_000L).coerceAtLeast(0L)
                val fmt = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault()).format(Date(ts))
                "$fmt (${hrs}h ago)"
            }
            s.setDevStatus.text = if (devTimerExtraText.isNullOrBlank()) {
                "Last renewed: $timeStr"
            } else {
                "Last renewed: $timeStr • $devTimerExtraText"
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                val unrestricted = pm?.isIgnoringBatteryOptimizations(packageName) == true
                s.setBatteryVal.text = if (unrestricted) {
                    "Unrestricted — protected from Doze sleep"
                } else {
                    "Battery optimization active — tap to allow unrestricted"
                }
            }
            s.setLogsVal.text = "${repo.logs.value.size} diagnostic entries recorded"
            val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "1.1.1"
            s.setVersionFooter.text = "LG Cast Player v$ver • HTTP Range Proxy & Kodi RPC"
        } finally {
            suppressSwitchCallbacks = false
        }
    }

    private fun probeDevSessionStatusIfNeeded() {
        val tok = repo.settings.devModeToken
        if (tok.isBlank()) return
        repo.checkDevModeSession(tok) { ok, info ->
            if (ok) {
                runOnUiThread {
                    devTimerExtraText = info
                    if (currentTab == NavTab.SETTINGS) refreshSettingsScreen()
                }
            }
        }
    }

    private fun maskToken(tok: String): String {
        val t = tok.trim()
        if (t.isEmpty()) return "Not configured — tap to paste token or renew script"
        return if (t.length <= 10) "•••••• (${t.length} chars)" else "${t.take(4)}••••••••${t.takeLast(4)}"
    }

    private fun patchSettings(
        connections: Int = repo.settings.connections,
        chunkMb: Float = repo.settings.chunkMb,
        autoplay: Boolean = repo.settings.autoplay,
        cacheMaxGb: Float = repo.settings.cacheMaxGb,
        cacheAutoCleanDays: Int = repo.settings.cacheAutoCleanDays,
        readAheadMb: Int = repo.settings.readAheadMb,
        playerMode: String = repo.settings.playerMode,
        kodiPort: Int = repo.settings.kodiPort,
        kodiUser: String = repo.settings.kodiUser,
        kodiPass: String = repo.settings.kodiPass,
        devModeToken: String = repo.settings.devModeToken,
        devModeAutoRenew: Boolean = repo.settings.devModeAutoRenew,
    ) {
        repo.updateSettings(
            connections = connections,
            chunkMb = chunkMb,
            autoplay = autoplay,
            cacheMaxGb = cacheMaxGb,
            cacheAutoCleanDays = cacheAutoCleanDays,
            readAheadMb = readAheadMb,
            playerMode = playerMode,
            kodiPort = kodiPort,
            kodiUser = kodiUser,
            kodiPass = kodiPass,
            devModeToken = devModeToken,
            devModeAutoRenew = devModeAutoRenew,
        )
        refreshSettingsScreen()
    }

    private fun formatStateLabel(rawState: String, isBuffering: Boolean): String {
        if (isBuffering) return "BUFFERING"
        return when (rawState) {
            "LG_TRANSITIONING", "TRANSITIONING", "BUFFERING" -> "BUFFERING"
            "PAUSED_PLAYBACK", "PAUSED" -> "PAUSED"
            "NO_MEDIA_PRESENT" -> "IDLE"
            else -> rawState
        }
    }

    private fun updateMiniAndFullPlayer(tabs: List<PlaylistTab>, playId: Int?, snap: PlaybackSnapshot) {
        val pTab = tabs.firstOrNull { it.plId == playId }
        val ep = pTab?.episodes?.getOrNull(snap.currentIdx)
        val playing = snap.state in listOf("PLAYING", "LG_TRANSITIONING")
        val buffering = snap.isBuffering || snap.state in listOf("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING")
        val stateLabel = formatStateLabel(snap.state, buffering)

        binding.miniPlayPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        binding.miniBuffering.visibility = if (buffering) View.VISIBLE else View.GONE
        if (ep != null) {
            binding.miniTitle.text = ep.title
            binding.miniSub.text = "${pTab.title} • ${ep.index}/${pTab.episodes.size} • $stateLabel"
        } else {
            binding.miniTitle.text = "Nothing Playing"
            binding.miniSub.text = "Tap any item or + Add"
        }

        if (snap.durSec > 0) {
            binding.miniProgress.max = snap.durSec
            binding.miniProgress.progress = snap.relSec.coerceIn(0, snap.durSec)
        } else {
            binding.miniProgress.progress = 0
        }

        fullSheetBinding?.let { b ->
            b.fpState.text = stateLabel
            b.fpState.setTextColor(
                getColor(
                    when (stateLabel) {
                        "BUFFERING" -> R.color.accent_cyan
                        "PLAYING" -> R.color.status_green
                        "PAUSED" -> R.color.status_amber
                        else -> R.color.fg_muted
                    },
                ),
            )
            b.fpBuffering.visibility = if (buffering) View.VISIBLE else View.GONE
            b.fpPlayPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            if (ep != null) {
                val cachedSize = repo.metaCache.getCached(ep.url)?.size
                val sizeTxt = if (cachedSize != null) String.format(Locale.US, " • %.1f MB", cachedSize / (1024.0 * 1024.0)) else ""
                b.fpTitle.text = ep.title
                b.fpMeta.text = "${pTab.title} • ${ep.index}/${pTab.episodes.size}$sizeTxt"
            }
            if (snap.durSec > 0) {
                val targetTo = maxOf(snap.durSec.toFloat(), 1f)
                if (!isSeeking && b.fpSeekSlider.value > targetTo) {
                    b.fpSeekSlider.value = targetTo
                }
                b.fpSeekSlider.valueTo = targetTo
                b.fpDurTime.text = snap.duration
            }
            if (!isSeeking) {
                val clamped = snap.relSec.toFloat().coerceIn(0f, b.fpSeekSlider.valueTo)
                b.fpSeekSlider.value = clamped
                b.fpRelTime.text = snap.relTime
            }
        }
    }

    // ------------------------------------------------------------------ Bottom Sheets & Dialogs
    private fun showAddMediaSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetAddMediaBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)
        b.addSheetTarget.text = "Adding to: ${repo.getViewTab().title}"

        b.addOptUrl.setOnClickListener {
            dlg.dismiss()
            showUrlDialog()
        }
        b.addOptFile.setOnClickListener {
            dlg.dismiss()
            pendingPlayLocal = true
            openVideosLauncher.launch(arrayOf("video/*", "*/*"))
        }
        b.addOptM3u.setOnClickListener {
            dlg.dismiss()
            pendingAppendM3u = false
            openM3uLauncher.launch(arrayOf("*/*"))
        }
        b.addOptAppendM3u.setOnClickListener {
            dlg.dismiss()
            pendingAppendM3u = true
            openM3uLauncher.launch(arrayOf("*/*"))
        }
        dlg.show()
    }

    private fun showWatchTopMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Save Playlist as .m3u...")
        popup.menu.add(0, 2, 1, "Append .m3u to Current...")
        popup.menu.add(0, 3, 2, "Rename Active Playlist...")
        popup.menu.add(0, 4, 3, "Clear Items")
        popup.menu.add(0, 5, 4, "TV Tracks & Remote")
        popup.setOnMenuItemClickListener { item ->
            val tab = repo.getViewTab()
            when (item.itemId) {
                1 -> triggerSaveM3u()
                2 -> {
                    pendingAppendM3u = true
                    openM3uLauncher.launch(arrayOf("*/*"))
                }
                3 -> showRenamePlaylistDialog(tab)
                4 -> repo.clearActivePlaylist()
                5 -> showTvRemoteSheet()
            }
            true
        }
        popup.show()
    }

    private fun showFullPlayerSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetFullPlayerBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)
        fullSheetBinding = b
        fullSheetDialog = dlg

        val (vol, muted) = repo.volume.value
        b.fpVolSlider.value = vol.toFloat()
        b.fpVolLbl.text = "$vol%"
        b.fpMute.setImageResource(if (muted) R.drawable.ic_mute else R.drawable.ic_volume)
        b.fpCcBtn.text = if (repo.subsOn.value) "CC: ON" else "CC: OFF"

        updateMiniAndFullPlayer(repo.playlists.value, repo.playingPlId.value, repo.playback.value)

        b.fpPlayPause.setOnClickListener { repo.togglePlayPause() }
        b.fpStop.setOnClickListener { repo.stopPlayback() }
        b.fpNext.setOnClickListener { repo.nextEpisode() }
        b.fpPrev.setOnClickListener { repo.prevEpisode() }
        b.fpBack30.setOnClickListener { repo.skipBy(-30) }
        b.fpFwd30.setOnClickListener { repo.skipBy(30) }
        b.fpSkip90.setOnClickListener { repo.skipBy(90) }
        b.fpJump.setOnClickListener { showJumpDialog() }
        b.fpMute.setOnClickListener { repo.toggleMute() }
        b.fpCcBtn.setOnClickListener { repo.setSubtitles(!repo.subsOn.value) }
        b.fpTracksBtn.setOnClickListener { showTvRemoteSheet() }

        b.fpSeekSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) { isSeeking = true }
            override fun onStopTrackingTouch(slider: Slider) {
                isSeeking = false
                repo.seekToSeconds(slider.value.toInt())
            }
        })
        b.fpSeekSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) b.fpRelTime.text = MediaUtils.formatHms(value.toInt())
        }

        b.fpVolSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) b.fpVolLbl.text = "${value.toInt()}%"
        }
        b.fpVolSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) {
                repo.setVolume(slider.value.toInt())
            }
        })

        dlg.setOnDismissListener {
            fullSheetBinding = null
            fullSheetDialog = null
        }
        dlg.show()
    }

    private fun showTvRemoteSheet() {
        val dev = repo.selectedDevice.value
        if (dev == null) {
            Toast.makeText(this, "Select an LG TV first", Toast.LENGTH_SHORT).show()
            showTvPickerSheet()
            return
        }
        val dlg = BottomSheetDialog(this)
        val b = SheetTvRemoteBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)

        val isKodi = repo.isKodiMode()
        b.trKodiPanel.visibility = if (isKodi) View.VISIBLE else View.GONE
        b.trCaptionRow.visibility = if (isKodi) View.GONE else View.VISIBLE

        if (isKodi) {
            b.trTitle.text = "Kodi Tracks, Subtitles & Remote"
            b.trStatus.text = "Kodi JSON-RPC at ${dev.ip}:${repo.settings.kodiPort}"
            b.trOpenBar.text = "Show Kodi OSD"
            b.trCcKey.text = "Subs"
            b.trAudioKey.text = "Audio"
            b.trInfoKey.text = "Info"
            b.trMenuKey.text = "OSD"
            b.trExit.text = "Home"
            b.trDpadHint.text = "Kodi Remote D-Pad (or pick Audio / Subtitle track directly above):"
            repo.refreshKodiTracks()
        } else {
            b.trTitle.text = "TV Tracks, Subtitles & Remote"
            b.trDpadHint.text = "Use D-Pad in LG Media Player to pick SUB (Track, Size, Color) or Audio Language:"
            if (repo.ssapStatus.value.state == SsapState.DISCONNECTED) {
                repo.pairOrReconnectSsap()
            }
        }

        val statusJob = lifecycleScope.launch {
            repo.ssapStatus.collect { st ->
                if (!isKodi) b.trStatus.text = st.message
                b.trPairBtn.text = when (st.state) {
                    SsapState.PAIRED -> "Re-pair"
                    SsapState.AWAITING_TV_PROMPT -> "Allow on TV"
                    SsapState.CONNECTING -> "Connecting..."
                    else -> "Pair TV"
                }
            }
        }
        val subJob = lifecycleScope.launch {
            repo.subsOn.collect { on ->
                b.trCcToggle.text = if (isKodi) {
                    if (on) "Kodi Sub: ON" else "Kodi Sub: OFF"
                } else {
                    if (on) "DLNA CC: ON" else "DLNA CC: OFF"
                }
            }
        }
        val kodiTracksJob = lifecycleScope.launch {
            repo.kodiTracks.collect { st ->
                if (!isKodi) return@collect
                if (st == null) {
                    b.trKodiAudioBtn.text = "Audio Track: Play video in Kodi first ▾"
                    b.trKodiSubBtn.text = "Subtitle Track: Play video in Kodi first ▾"
                } else {
                    val curAud = st.audioTracks.firstOrNull { it.index == st.activeAudioIdx }
                    b.trKodiAudioBtn.text = "Audio (${st.audioTracks.size}): ${curAud?.displayLabel() ?: "Default"} ▾"
                    val curSub = st.subtitleTracks.firstOrNull { it.index == st.activeSubIdx }
                    val subTxt = if (!st.subtitleEnabled) "OFF" else (curSub?.displayLabel() ?: "Default")
                    b.trKodiSubBtn.text = "Subtitle (${st.subtitleTracks.size}): $subTxt ▾"
                }
            }
        }

        fun openKodiAudioPicker() {
            val st = repo.kodiTracks.value
            if (st == null || st.audioTracks.isEmpty()) {
                repo.refreshKodiTracks { loaded ->
                    runOnUiThread {
                        if (loaded == null || loaded.audioTracks.isEmpty()) {
                            Toast.makeText(this, "No active Kodi video/audio tracks found yet", Toast.LENGTH_SHORT).show()
                        } else {
                            openKodiAudioPicker()
                        }
                    }
                }
                return
            }
            val labels = st.audioTracks.map { it.displayLabel() }.toTypedArray()
            val cur = st.audioTracks.indexOfFirst { it.index == st.activeAudioIdx }.takeIf { it >= 0 } ?: 0
            MaterialAlertDialogBuilder(this)
                .setTitle("Select Kodi Audio Track")
                .setSingleChoiceItems(labels, cur) { d, which ->
                    val chosen = st.audioTracks[which]
                    repo.selectKodiAudioTrack(chosen.index) { msg ->
                        runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                    }
                    d.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        fun openKodiSubPicker() {
            val st = repo.kodiTracks.value
            if (st == null) {
                repo.refreshKodiTracks { loaded ->
                    runOnUiThread {
                        if (loaded == null) {
                            Toast.makeText(this, "No active Kodi playback found yet", Toast.LENGTH_SHORT).show()
                        } else {
                            openKodiSubPicker()
                        }
                    }
                }
                return
            }
            val labels = (listOf("OFF (Disable Subtitles)") + st.subtitleTracks.map { it.displayLabel() }).toTypedArray()
            val cur = if (!st.subtitleEnabled) {
                0
            } else {
                val i = st.subtitleTracks.indexOfFirst { it.index == st.activeSubIdx }
                if (i >= 0) i + 1 else 0
            }
            MaterialAlertDialogBuilder(this)
                .setTitle("Select Kodi Subtitle Track")
                .setSingleChoiceItems(labels, cur) { d, which ->
                    if (which == 0) {
                        repo.setSubtitles(false)
                    } else {
                        val chosen = st.subtitleTracks[which - 1]
                        repo.selectKodiSubtitleTrack(chosen.index) { msg ->
                            runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
                        }
                    }
                    d.dismiss()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        b.trKodiAudioBtn.setOnClickListener { openKodiAudioPicker() }
        b.trKodiSubBtn.setOnClickListener { openKodiSubPicker() }
        b.trKodiLaunchBtn.setOnClickListener {
            repo.launchKodiOnTv { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }
        b.trKodiRefreshBtn.setOnClickListener {
            repo.refreshKodiTracks { st ->
                runOnUiThread {
                    val m = if (st != null) "Loaded ${st.audioTracks.size} audio, ${st.subtitleTracks.size} subtitle tracks" else "Kodi is not actively playing a video"
                    Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
                }
            }
        }

        b.trPairBtn.setOnClickListener {
            val force = repo.ssapStatus.value.state == SsapState.PAIRED
            repo.pairOrReconnectSsap(forceRepair = force)
        }
        b.trCcToggle.setOnClickListener { repo.setSubtitles(!repo.subsOn.value) }
        b.trOpenBar.setOnClickListener {
            if (isKodi) repo.sendKodiInput("MENU") else repo.sendTvButton("DOWN")
        }
        b.trCcKey.setOnClickListener {
            if (isKodi) openKodiSubPicker() else repo.sendTvButton("CC")
        }
        b.trAudioKey.setOnClickListener {
            if (isKodi) openKodiAudioPicker() else repo.sendTvButton("SAP")
        }
        b.trInfoKey.setOnClickListener {
            if (isKodi) repo.sendKodiInput("INFO") else repo.sendTvButton("INFO")
        }
        b.trMenuKey.setOnClickListener {
            if (isKodi) repo.sendKodiInput("MENU") else repo.sendTvButton("MENU")
        }

        fun applyCapSize(sz: String) {
            repo.setSystemCaptionSize(sz) { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }
        b.trSizeSmall.setOnClickListener { applyCapSize("small") }
        b.trSizeStd.setOnClickListener { applyCapSize("standard") }
        b.trSizeLarge.setOnClickListener { applyCapSize("large") }

        b.trUp.setOnClickListener { if (isKodi) repo.sendKodiInput("UP") else repo.sendTvButton("UP") }
        b.trDown.setOnClickListener { if (isKodi) repo.sendKodiInput("DOWN") else repo.sendTvButton("DOWN") }
        b.trLeft.setOnClickListener { if (isKodi) repo.sendKodiInput("LEFT") else repo.sendTvButton("LEFT") }
        b.trRight.setOnClickListener { if (isKodi) repo.sendKodiInput("RIGHT") else repo.sendTvButton("RIGHT") }
        b.trOk.setOnClickListener { if (isKodi) repo.sendKodiInput("ENTER") else repo.sendTvButton("ENTER") }
        b.trBack.setOnClickListener { if (isKodi) repo.sendKodiInput("BACK") else repo.sendTvButton("BACK") }
        b.trExit.setOnClickListener { if (isKodi) repo.sendKodiInput("HOME") else repo.sendTvButton("EXIT") }

        dlg.setOnDismissListener {
            statusJob.cancel()
            subJob.cancel()
            kodiTracksJob.cancel()
        }
        dlg.show()
    }

    private fun showPlayerModeDialog() {
        val modes = arrayOf("LG Media Player (Built-in DLNA)", "Kodi on LG TV (JSON-RPC + Auto-Launch)")
        val curIdx = if (repo.isKodiMode()) 1 else 0
        MaterialAlertDialogBuilder(this)
            .setTitle("TV Player Mode")
            .setSingleChoiceItems(modes, curIdx) { dlg, which ->
                val targetMode = if (which == 1) "KODI" else "DLNA"
                repo.setPlayerMode(targetMode)
                refreshSettingsScreen()
                Toast.makeText(
                    this,
                    if (targetMode == "KODI") "Switched to Kodi Mode" else "Switched to LG Media Player",
                    Toast.LENGTH_SHORT,
                ).show()
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showTvPickerSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetTvPickerBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)

        fun refreshModeButtons(mode: String) {
            val isKodi = mode.equals("KODI", true)
            b.tvModeDlna.setBackgroundColor(getColor(if (!isKodi) R.color.accent_crimson_container else R.color.bg_card))
            b.tvModeDlna.setTextColor(getColor(if (!isKodi) R.color.playing_text else R.color.fg_secondary))
            b.tvModeKodi.setBackgroundColor(getColor(if (isKodi) R.color.accent_cyan_container else R.color.bg_card))
            b.tvModeKodi.setTextColor(getColor(if (isKodi) R.color.accent_cyan else R.color.fg_secondary))
            b.tvKodiActions.visibility = if (isKodi) View.VISIBLE else View.GONE
        }

        fun populate() {
            b.tvListContainer.removeAllViews()
            val list = repo.devices.value
            if (list.isEmpty()) {
                val tv = TextView(this).apply {
                    text = "No DLNA TVs discovered yet. Make sure phone and TV are on the same Wi-Fi."
                    setTextColor(getColor(R.color.fg_muted))
                    setPadding(4, 8, 4, 8)
                }
                b.tvListContainer.addView(tv)
            } else {
                for (dev in list) {
                    val btn = MaterialButton(this).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { bottomMargin = dp(6) }
                        cornerRadius = dp(12)
                        val selected = repo.selectedDevice.value?.avTransportUrl == dev.avTransportUrl
                        text = if (selected) "✓  ${dev.friendlyName} (${dev.ip})" else "${dev.friendlyName} (${dev.ip})"
                        setBackgroundColor(getColor(if (selected) R.color.playing_row else R.color.bg_card))
                        setTextColor(getColor(if (selected) R.color.playing_text else R.color.fg_primary))
                        setOnClickListener {
                            repo.selectDevice(dev)
                            dlg.dismiss()
                        }
                    }
                    b.tvListContainer.addView(btn)
                }
            }
        }

        refreshModeButtons(repo.playerMode.value)
        populate()

        val devJob = lifecycleScope.launch { repo.devices.collect { populate() } }
        val modeJob = lifecycleScope.launch { repo.playerMode.collect { refreshModeButtons(it) } }

        b.tvModeDlna.setOnClickListener {
            repo.setPlayerMode("DLNA")
            Toast.makeText(this, "Switched to LG Media Player", Toast.LENGTH_SHORT).show()
        }
        b.tvModeKodi.setOnClickListener {
            repo.setPlayerMode("KODI")
            Toast.makeText(this, "Switched to Kodi Mode", Toast.LENGTH_SHORT).show()
        }
        b.tvTestKodiBtn.setOnClickListener {
            repo.testKodiConnection { _, msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }
        b.tvLaunchKodiBtn.setOnClickListener {
            repo.launchKodiOnTv { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }
        b.tvScanBtn.setOnClickListener { repo.scanTvs() }
        b.tvManualIpBtn.setOnClickListener {
            dlg.dismiss()
            showManualIpDialog()
        }
        dlg.setOnDismissListener {
            devJob.cancel()
            modeJob.cancel()
        }
        dlg.show()
    }

    private fun showManualIpDialog() {
        val input = makeStyledEditText("e.g. 10.200.200.16", repo.settings.lastTvIp ?: "")
        MaterialAlertDialogBuilder(this)
            .setTitle("Connect by TV IP")
            .setView(wrapDialogInput(input))
            .setPositiveButton("Connect") { _, _ ->
                repo.connectByIp(input.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showKodiConnectionDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val portEt = makeStyledEditText("JSON-RPC HTTP Port (default 8080)", repo.settings.kodiPort.toString()).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        val userEt = makeStyledEditText("Kodi Username (default kodi)", repo.settings.kodiUser)
        val passEt = makeStyledEditText("Kodi Password (optional)", repo.settings.kodiPass).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        container.addView(dialogFieldLabel("Kodi Web Server Port"))
        container.addView(portEt)
        container.addView(dialogFieldLabel("Username"))
        container.addView(userEt)
        container.addView(dialogFieldLabel("Password"))
        container.addView(passEt)

        MaterialAlertDialogBuilder(this)
            .setTitle("Kodi JSON-RPC Settings")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                patchSettings(
                    kodiPort = portEt.text.toString().toIntOrNull() ?: 8080,
                    kodiUser = userEt.text.toString().trim(),
                    kodiPass = passEt.text.toString(),
                )
            }
            .setNeutralButton("Test Kodi") { _, _ ->
                patchSettings(
                    kodiPort = portEt.text.toString().toIntOrNull() ?: 8080,
                    kodiUser = userEt.text.toString().trim(),
                    kodiPass = passEt.text.toString(),
                )
                repo.testKodiConnection { _, msg ->
                    runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDevTokenDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val helper = TextView(this).apply {
            text = "Paste your LG session token or full webOS Dev Manager renew.sh script. Auto-extracted cleanly on save."
            setTextColor(getColor(R.color.fg_muted))
            textSize = 12f
            setPadding(0, 0, 0, dp(10))
        }
        val tokenEt = makeStyledEditText("Session token or renew.sh text", repo.settings.devModeToken)
        container.addView(helper)
        container.addView(tokenEt)

        MaterialAlertDialogBuilder(this)
            .setTitle("LG Developer Mode Token")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                patchSettings(devModeToken = tokenEt.text.toString())
                probeDevSessionStatusIfNeeded()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showNumericEditDialog(
        title: String,
        subtitle: String,
        initial: String,
        decimal: Boolean,
        onSave: (String) -> Unit,
    ) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val sub = TextView(this).apply {
            text = subtitle
            setTextColor(getColor(R.color.fg_muted))
            textSize = 13f
            setPadding(0, 0, 0, dp(10))
        }
        val input = makeStyledEditText("", initial).apply {
            inputType = if (decimal) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_NUMBER
            }
            setSelection(text.length)
        }
        container.addView(sub)
        container.addView(input)

        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton("Save") { _, _ -> onSave(input.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLogsSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetLogsBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)
        val text = repo.logs.value.joinToString("\n").ifEmpty { "No logs recorded yet." }
        b.logsText.text = text
        b.logsScroll.post { b.logsScroll.fullScroll(View.FOCUS_DOWN) }
        b.logsCopyBtn.setOnClickListener {
            val cb = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cb?.setPrimaryClip(ClipData.newPlainText("LG Cast Logs", text))
            Toast.makeText(this, "Copied ${repo.logs.value.size} log lines", Toast.LENGTH_SHORT).show()
        }
        dlg.show()
    }

    private fun showUrlDialog(editEp: Episode? = null) {
        val v = layoutInflater.inflate(R.layout.dialog_url, null)
        val urlEt = v.findViewById<EditText>(R.id.dlg_url)
        val titleEt = v.findViewById<EditText>(R.id.dlg_title)
        if (editEp != null) {
            urlEt.setText(editEp.url)
            titleEt.setText(editEp.title)
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (editEp == null) "Open Network Stream" else "Edit Item")
            .setView(v)
            .setNegativeButton("Cancel", null)

        if (editEp == null) {
            builder.setPositiveButton("Play Now") { _, _ ->
                val url = urlEt.text.toString().trim()
                if (url.isNotEmpty()) repo.addNetworkUrl(url, titleEt.text.toString(), playNow = true)
            }
            builder.setNeutralButton("Add to List") { _, _ ->
                val url = urlEt.text.toString().trim()
                if (url.isNotEmpty()) repo.addNetworkUrl(url, titleEt.text.toString(), playNow = false)
            }
        } else {
            builder.setPositiveButton("Save") { _, _ ->
                val newUrl = urlEt.text.toString().trim()
                val newTitle = titleEt.text.toString().trim().ifEmpty { editEp.title }
                if (newUrl.isNotEmpty()) {
                    val tab = repo.getViewTab()
                    val (ext, mime) = MediaUtils.detectExtAndMime(newUrl)
                    val updated = tab.episodes.map {
                        if (it.index == editEp.index) it.copy(title = newTitle, url = newUrl, ext = ext, mimeType = mime) else it
                    }
                    repo.updateTabEpisodes(tab.plId, updated)
                }
            }
        }
        builder.show()
    }

    private fun showJumpDialog() {
        val input = makeStyledEditText("05:30 or 1:12:00 or seconds", MediaUtils.formatHms(repo.playback.value.relSec))
        MaterialAlertDialogBuilder(this)
            .setTitle("Jump to Timestamp")
            .setView(wrapDialogInput(input))
            .setPositiveButton("Seek") { _, _ ->
                val hms = MediaUtils.parseSeekTarget(input.text.toString())
                if (hms == null) {
                    Toast.makeText(this, "Invalid timestamp format", Toast.LENGTH_SHORT).show()
                } else {
                    repo.seekToSeconds(MediaUtils.parseHms(hms))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRenamePlaylistDialog(tab: PlaylistTab) {
        val input = makeStyledEditText("Playlist name", tab.title)
        MaterialAlertDialogBuilder(this)
            .setTitle("Rename Playlist")
            .setView(wrapDialogInput(input))
            .setPositiveButton("Save") { _, _ -> repo.renamePlaylist(tab.plId, input.text.toString()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ Menus & File Ops
    private fun showEpisodeMenu(ep: Episode, anchor: View) {
        val popup = PopupMenu(this, anchor)
        val savedSec = repo.getSavedPosition(ep.url)
        popup.menu.add(0, 1, 0, if (savedSec >= 10) "Resume (${MediaUtils.formatHms(savedSec)})" else "Play on TV")
        if (savedSec >= 10) {
            popup.menu.add(0, 6, 1, "Play from Beginning (00:00)")
        }
        popup.menu.add(0, 2, 2, "Move Up")
        popup.menu.add(0, 3, 3, "Move Down")
        popup.menu.add(0, 4, 4, "Edit Title / URL")
        popup.menu.add(0, 5, 5, "Remove")
        popup.setOnMenuItemClickListener { item ->
            val tab = repo.getViewTab()
            val list = tab.episodes.toMutableList()
            val idx = ep.index - 1
            when (item.itemId) {
                1 -> repo.playEpisode(tab.plId, ep.index)
                6 -> repo.playEpisode(tab.plId, ep.index, fromStart = true)
                2 -> if (idx > 0) {
                    val tmp = list[idx - 1]; list[idx - 1] = list[idx]; list[idx] = tmp
                    repo.updateTabEpisodes(tab.plId, list)
                }
                3 -> if (idx < list.lastIndex) {
                    val tmp = list[idx + 1]; list[idx + 1] = list[idx]; list[idx] = tmp
                    repo.updateTabEpisodes(tab.plId, list)
                }
                4 -> showUrlDialog(editEp = ep)
                5 -> {
                    list.removeAt(idx)
                    repo.updateTabEpisodes(tab.plId, list)
                }
            }
            true
        }
        popup.show()
    }

    private fun showPlaylistMenu(tab: PlaylistTab, anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Rename...")
        popup.menu.add(0, 2, 1, "Save as .m3u...")
        popup.menu.add(0, 3, 2, "Append .m3u...")
        popup.menu.add(0, 4, 3, "Clear Items")
        popup.menu.add(0, 5, 4, "Close Playlist")
        popup.setOnMenuItemClickListener { item ->
            repo.setViewPlaylist(tab.plId)
            when (item.itemId) {
                1 -> showRenamePlaylistDialog(tab)
                2 -> triggerSaveM3u()
                3 -> {
                    pendingAppendM3u = true
                    openM3uLauncher.launch(arrayOf("*/*"))
                }
                4 -> repo.clearActivePlaylist()
                5 -> repo.closePlaylist(tab.plId)
            }
            true
        }
        popup.show()
    }

    private fun loadM3uUri(uri: Uri, append: Boolean) {
        try {
            val eps = contentResolver.openInputStream(uri)?.use { MediaUtils.parseM3u(it) } ?: emptyList()
            if (eps.isEmpty()) {
                Toast.makeText(this, "No playable items found in M3U", Toast.LENGTH_SHORT).show()
                return
            }
            val rawName = MediaUtils.queryDisplayName(this, uri) ?: "Playlist"
            val title = rawName.substringBeforeLast('.').ifBlank { rawName }
            if (append) {
                val tab = repo.getViewTab()
                repo.updateTabEpisodes(tab.plId, tab.episodes + eps)
            } else {
                repo.addOrLoadM3u(title, uri.toString(), eps)
                binding.bottomNav.selectedItemId = R.id.nav_watch
            }
        } catch (e: Exception) {
            Toast.makeText(this, "Error reading M3U: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun triggerSaveM3u() {
        val tab = repo.getViewTab()
        if (tab.episodes.isEmpty()) {
            Toast.makeText(this, "Add at least one item before saving", Toast.LENGTH_SHORT).show()
            return
        }
        saveM3uLauncher.launch("${tab.title}.m3u")
    }

    private fun saveActiveM3uToUri(uri: Uri) {
        try {
            val tab = repo.getViewTab()
            val text = MediaUtils.formatM3u(tab.episodes)
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val name = MediaUtils.queryDisplayName(this, uri)?.substringBeforeLast('.') ?: tab.title
            repo.updateTabEpisodes(tab.plId, tab.episodes, newTitle = name, uriString = uri.toString())
            Toast.makeText(this, "Saved $name.m3u", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ UI Helpers
    private fun makeStyledEditText(hintText: String, initial: String): EditText =
        EditText(this).apply {
            hint = hintText
            setText(initial)
            setTextColor(getColor(R.color.fg_primary))
            setHintTextColor(getColor(R.color.fg_muted))
            backgroundTintList = ColorStateList.valueOf(getColor(R.color.accent_cyan))
        }

    private fun dialogFieldLabel(label: String): TextView =
        TextView(this).apply {
            text = label
            setTextColor(getColor(R.color.fg_muted))
            textSize = 12f
            setPadding(0, dp(8), 0, dp(2))
        }

    private fun wrapDialogInput(et: EditText): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(et)
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ------------------------------------------------------------------ Adapters
    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private class EpisodeAdapter(
        private val onPlay: (Episode) -> Unit,
        private val onMore: (Episode, View) -> Unit,
        private val getSavedSec: (String) -> Int,
    ) : RecyclerView.Adapter<EpisodeAdapter.VH>() {
        private var items: List<Episode> = emptyList()
        private var playingIdx: Int = -1

        fun submit(newItems: List<Episode>, playingIndex: Int) {
            items = newItems
            playingIdx = playingIndex
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val card: MaterialCardView = v.findViewById(R.id.item_card)
            val num: TextView = v.findViewById(R.id.ep_num)
            val title: TextView = v.findViewById(R.id.ep_title)
            val meta: TextView = v.findViewById(R.id.ep_meta)
            val more: ImageButton = v.findViewById(R.id.ep_more)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_episode, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val ep = items[pos]
            val active = (ep.index - 1 == playingIdx)
            val ctx = h.itemView.context
            h.num.text = if (active) "▶" else ep.index.toString()
            h.num.setTextColor(ctx.getColor(if (active) R.color.playing_text else R.color.fg_muted))
            h.num.setBackgroundColor(ctx.getColor(if (active) R.color.accent_crimson_container else R.color.bg_surface))
            h.title.text = ep.title
            h.title.setTextColor(ctx.getColor(if (active) R.color.playing_text else R.color.fg_primary))
            val src = if (ep.isLocal) "Local" else "Stream"
            val fmt = ep.ext.removePrefix(".").uppercase().ifEmpty { "MKV" }
            val savedSec = getSavedSec(ep.url)
            val resumeTxt = if (savedSec >= 10) " • Resume ${MediaUtils.formatHms(savedSec)}" else ""
            h.meta.text = "$src • $fmt$resumeTxt"
            h.card.setCardBackgroundColor(ctx.getColor(if (active) R.color.playing_row else R.color.bg_card))
            h.card.strokeColor = ctx.getColor(if (active) R.color.accent_crimson else R.color.border_subtle)
            h.card.strokeWidth = if (active) 2 else 1
            h.itemView.setOnClickListener { onPlay(ep) }
            h.more.setOnClickListener { onMore(ep, it) }
        }
    }

    private class PlaylistAdapter(
        private val onSelect: (PlaylistTab) -> Unit,
        private val onMore: (PlaylistTab, View) -> Unit,
    ) : RecyclerView.Adapter<PlaylistAdapter.VH>() {
        private var items: List<PlaylistTab> = emptyList()
        private var viewId: Int = 1
        private var playId: Int? = null
        private var playState: String = "STOPPED"

        fun submit(list: List<PlaylistTab>, vId: Int, pId: Int?, state: String) {
            items = list
            viewId = vId
            playId = pId
            playState = state
            notifyDataSetChanged()
        }

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val card: MaterialCardView = v.findViewById(R.id.pl_card)
            val name: TextView = v.findViewById(R.id.pl_name)
            val count: TextView = v.findViewById(R.id.pl_count)
            val more: ImageButton = v.findViewById(R.id.pl_more)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_playlist, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val tab = items[pos]
            val ctx = h.itemView.context
            val isViewing = tab.plId == viewId
            val isPlaying = tab.plId == playId && playState in listOf("PLAYING", "PAUSED_PLAYBACK", "LG_TRANSITIONING", "TRANSITIONING")
            h.name.text = if (isPlaying) "▶  ${tab.title}" else tab.title
            val badge = when {
                isPlaying -> "Playing on TV"
                isViewing -> "Active tab"
                else -> "Tap to view"
            }
            h.count.text = "${tab.episodes.size} items • $badge"
            h.card.setCardBackgroundColor(ctx.getColor(if (isViewing) R.color.bg_card_elevated else R.color.bg_surface))
            h.card.strokeWidth = if (isViewing) 3 else 1
            h.card.strokeColor = ctx.getColor(if (isViewing) R.color.accent_crimson else R.color.border_subtle)
            h.itemView.setOnClickListener { onSelect(tab) }
            h.more.setOnClickListener { onMore(tab, it) }
        }
    }
}
