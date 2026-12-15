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
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.lgcast.player.databinding.ActivityMainBinding
import com.lgcast.player.databinding.ItemDriveEntryBinding
import com.lgcast.player.databinding.ItemEpisodeBinding
import com.lgcast.player.databinding.ItemPlaylistBinding
import com.lgcast.player.databinding.SheetAddMediaBinding
import com.lgcast.player.databinding.SheetLogsBinding
import com.lgcast.player.databinding.SheetPlaylistsBinding
import com.lgcast.player.databinding.SheetTvPickerBinding
import com.lgcast.player.databinding.SheetTvRemoteBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: CastRepository

    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var playlistAdapter: PlaylistAdapter
    private lateinit var driveAdapter: DriveEntryAdapter

    private enum class NavTab { CAST, DRIVE, SETTINGS }

    private data class DriveCrumb(val folderId: String?, val driveId: String?, val title: String)

    private var currentTab = NavTab.CAST
    private var pendingAppendM3u = false
    private var pendingPlayLocal = false
    private var isSeeking = false
    private var suppressSwitchCallbacks = false
    private var devTimerExtraText: String? = null
    private var hasActiveMedia = false

    private var driveSection = DriveSection.MY_DRIVE
    private val driveStack = mutableListOf<DriveCrumb>()
    private var driveItems: List<DriveItem> = emptyList()
    private var loadedDriveAccountId: String? = null
    private var driveLoadJob: Job? = null
    private var oauthJob: Job? = null

    private var playlistsSheetBinding: SheetPlaylistsBinding? = null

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
            repo.addMixedUris(uris, playFirst = pendingPlayLocal)
            binding.bottomNav.selectedItemId = R.id.nav_watch
        }
        pendingPlayLocal = false
    }

    private val saveM3uLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("audio/x-mpegurl")) { uri ->
        if (uri != null) saveActiveM3uToUri(uri)
    }

    private val uploadCredsJsonLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val raw = runCatching {
            contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
        }.getOrNull().orEmpty()
        if (raw.isBlank()) return@registerForActivityResult toast("Could not read JSON file")
        parseAndStartOAuth(raw)
    }

    private val notifPermLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CastService.ACTION_APP_EXIT) finishAndRemoveTask()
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

        repo.restoreLastTvIfNeeded()
        handleIncomingIntent(intent)
        switchTab(NavTab.CAST)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(exitReceiver) }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    // ------------------------------------------------------------------ Navigation & Header
    private fun setupNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_watch -> switchTab(NavTab.CAST)
                R.id.nav_drive -> switchTab(NavTab.DRIVE)
                R.id.nav_settings -> switchTab(NavTab.SETTINGS)
                else -> return@setOnItemSelectedListener false
            }
            true
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    currentTab == NavTab.CAST && binding.pageWatch.searchBarCard.visibility == View.VISIBLE ->
                        toggleSearch(binding.pageWatch.searchBarCard, binding.pageWatch.searchInput, show = false)
                    currentTab == NavTab.DRIVE && binding.pageDrive.driveSearchCard.visibility == View.VISIBLE -> {
                        toggleSearch(binding.pageDrive.driveSearchCard, binding.pageDrive.driveSearchInput, show = false)
                        loadDriveFolder(reset = false)
                    }
                    currentTab == NavTab.DRIVE && driveStack.size > 1 -> stepUpDriveFolder()
                    currentTab != NavTab.CAST -> binding.bottomNav.selectedItemId = R.id.nav_watch
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    private fun switchTab(tab: NavTab) {
        currentTab = tab
        binding.pageWatch.root.visibility = if (tab == NavTab.CAST) View.VISIBLE else View.GONE
        binding.pageDrive.root.visibility = if (tab == NavTab.DRIVE) View.VISIBLE else View.GONE
        binding.pageSettings.root.visibility = if (tab == NavTab.SETTINGS) View.VISIBLE else View.GONE

        val qNotEmpty = repo.getViewTab().episodes.isNotEmpty()
        binding.btnTopSearch.visibility = if (tab == NavTab.DRIVE || (tab == NavTab.CAST && qNotEmpty)) View.VISIBLE else View.GONE
        binding.btnTopPlaylists.visibility = View.GONE
        binding.btnTopRemote.visibility = if (tab == NavTab.SETTINGS) View.GONE else View.VISIBLE
        binding.miniPlayerCard.visibility = if (tab == NavTab.DRIVE && hasActiveMedia) View.VISIBLE else View.GONE

        if (tab != NavTab.CAST && tab != NavTab.DRIVE) hideKeyboard()
        if (tab == NavTab.DRIVE) {
            val acct = repo.getActiveDriveAccount()
            if (acct != null && (loadedDriveAccountId != acct.id || driveItems.isEmpty())) {
                resetAndLoadDriveSection(driveSection)
            }
        } else if (tab == NavTab.SETTINGS) {
            refreshSettingsScreen()
            probeDevSessionStatusIfNeeded()
            binding.pageSettings.root.post { binding.pageSettings.root.scrollTo(0, 0) }
        }
        updateTopBarHeader()
    }

    private fun updateTopBarHeader() {
        val dev = repo.selectedDevice.value
        val addr = repo.serverAddress.value
        when (currentTab) {
            NavTab.CAST -> {
                binding.topTitle.text = "LG Cast"
                val qCount = repo.getViewTab().episodes.size
                binding.topSubtitle.text = if (qCount > 0) "${repo.getViewTab().title} • $qCount queued" else "http://$addr"
            }
            NavTab.DRIVE -> {
                binding.topTitle.text = "Google Drive"
                val acct = repo.getActiveDriveAccount()
                binding.topSubtitle.text = acct?.email?.ifBlank { acct.displayName } ?: "BYO credentials.json OAuth"
            }
            NavTab.SETTINGS -> {
                binding.topTitle.text = "Settings"
                binding.topSubtitle.text = dev?.friendlyName ?: "Proxy, cache & TV"
            }
        }
    }

    private fun toggleSearch(card: View, input: EditText, show: Boolean) {
        if (show) {
            card.visibility = View.VISIBLE
            input.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        } else {
            input.setText("")
            card.visibility = View.GONE
            hideKeyboard()
        }
    }

    private fun hideKeyboard() {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(currentFocus?.windowToken ?: return, 0)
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
            if (whitelisted) append("Standard Android Battery Optimization is already Unrestricted.\n\n")
            else append("1. Tap 'Allow Unrestricted' to prevent Android Doze from stopping long casts.\n\n")
            append("On Realme / OPPO / OnePlus devices, also allow background activity in App Info or lock the app in Recents.")
        }
        val dlg = MaterialAlertDialogBuilder(this)
            .setTitle("Keep Alive in Background")
            .setMessage(msg)
            .setNeutralButton("App Settings") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
            .setNegativeButton("Close", null)
        if (!whitelisted) {
            dlg.setPositiveButton("Allow Unrestricted") { _, _ ->
                runCatching {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                }.onFailure {
                    runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                }
            }
        }
        dlg.show()
    }

    private fun takePersistable(uri: Uri) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun extractUrisFromIntent(intent: Intent?): List<Uri> {
        if (intent == null) return emptyList()
        val out = linkedSetOf<Uri>()
        intent.data?.let { out += it }
        intent.clipData?.let { cd ->
            for (i in 0 until cd.itemCount) cd.getItemAt(i)?.uri?.let { out += it }
        }
        @Suppress("DEPRECATION")
        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            intent.getParcelableExtra(Intent.EXTRA_STREAM)
        }
        streamUri?.let { out += it }
        intent.getStringExtra(Intent.EXTRA_TEXT)?.let { txt ->
            Regex("""https?://\S+""").find(txt)?.value?.let { out += Uri.parse(it) }
        }
        return out.toList()
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent?.data?.scheme == "lgcast") return
        val uris = extractUrisFromIntent(intent)
        if (uris.isEmpty()) return
        val first = uris.first()
        val isHttp = first.scheme.equals("http", true) || first.scheme.equals("https", true)
        val name = if (isHttp) first.lastPathSegment.orEmpty() else {
            takePersistable(first)
            MediaUtils.queryDisplayName(this, first).orEmpty()
        }
        if (!isHttp && (name.endsWith(".m3u", true) || name.endsWith(".m3u8", true))) {
            loadM3uUri(first, append = false)
        } else {
            repo.addMixedUris(uris, playFirst = true)
            binding.bottomNav.selectedItemId = R.id.nav_watch
        }
    }

    // ------------------------------------------------------------------ RecyclerViews & Listeners
    private fun setupRecyclerViews() {
        episodeAdapter = EpisodeAdapter(
            onPlay = { ep -> repo.playEpisode(repo.getViewTab().plId, ep.index) },
            onMore = { ep, anchor -> showEpisodeMenu(ep, anchor) },
            getSavedSec = { url -> repo.getSavedPosition(url) },
        )
        binding.pageWatch.recyclerEpisodes.layoutManager = LinearLayoutManager(this)
        binding.pageWatch.recyclerEpisodes.adapter = episodeAdapter

        playlistAdapter = PlaylistAdapter(
            onSelect = { tab -> repo.setViewPlaylist(tab.plId) },
            onMore = { tab, anchor -> showPlaylistMenu(tab, anchor) },
        )

        driveAdapter = DriveEntryAdapter(
            onClick = { item -> onDriveItemClicked(item) },
            onMore = { item, anchor -> onDriveItemMore(item, anchor) },
        )
        binding.pageDrive.driveRecycler.layoutManager = LinearLayoutManager(this)
        binding.pageDrive.driveRecycler.adapter = driveAdapter
    }

    private fun setupListeners() {
        binding.tvPillCard.setOnClickListener { showTvPickerSheet() }
        binding.btnTopSearch.setOnClickListener {
            if (currentTab == NavTab.DRIVE) {
                val d = binding.pageDrive
                val vis = d.driveSearchCard.visibility == View.VISIBLE
                toggleSearch(d.driveSearchCard, d.driveSearchInput, show = !vis)
                if (vis) loadDriveFolder(reset = false)
            } else {
                val w = binding.pageWatch
                toggleSearch(w.searchBarCard, w.searchInput, show = w.searchBarCard.visibility != View.VISIBLE)
            }
        }
        binding.btnTopPlaylists.setOnClickListener { showPlaylistsSheet() }
        binding.btnTopRemote.setOnClickListener { showTvRemoteSheet() }

        // Cast page
        val w = binding.pageWatch
        w.searchInput.doAfterTextChanged { refreshDisplayedEpisodes() }
        w.searchClearBtn.setOnClickListener {
            if (!w.searchInput.text.isNullOrEmpty()) w.searchInput.setText("")
            else toggleSearch(w.searchBarCard, w.searchInput, show = false)
        }
        w.srcDrive.setOnClickListener { binding.bottomNav.selectedItemId = R.id.nav_drive }
        w.srcUrl.setOnClickListener { showUrlDialog() }
        w.srcLocal.setOnClickListener {
            pendingPlayLocal = true
            openVideosLauncher.launch(arrayOf("video/*", "*/*"))
        }
        w.srcPlaylists.setOnClickListener { showPlaylistsSheet() }
        w.btnQueueAdd.setOnClickListener { showAddMediaSheet() }
        w.btnQueueClear.setOnClickListener { repo.clearActivePlaylist() }

        // Inline Cast Player controls
        w.castPlayPauseCard.setOnClickListener { repo.togglePlayPause() }
        w.castStop.setOnClickListener { repo.stopPlayback() }
        w.castNext.setOnClickListener { repo.nextEpisode() }
        w.castPrev.setOnClickListener { repo.prevEpisode() }
        w.castBack30.setOnClickListener { repo.skipBy(-30) }
        w.castFwd30.setOnClickListener { repo.skipBy(30) }
        w.castSkip90.setOnClickListener { repo.skipBy(90) }
        w.castJump.setOnClickListener { showJumpDialog() }
        w.castMute.setOnClickListener { repo.toggleMute() }
        w.castCcBtn.setOnClickListener { repo.setSubtitles(!repo.subsOn.value) }
        w.castTracksBtn.setOnClickListener { showTvRemoteSheet() }
        w.castSeekSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) { isSeeking = true }
            override fun onStopTrackingTouch(slider: Slider) {
                isSeeking = false
                repo.seekToSeconds(slider.value.toInt())
            }
        })
        w.castSeekSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) w.castRelTime.text = MediaUtils.formatHms(value.toInt())
        }
        w.castVolSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) w.castVolLbl.text = "${value.toInt()}%"
        }
        w.castVolSlider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(slider: Slider) {}
            override fun onStopTrackingTouch(slider: Slider) { repo.setVolume(slider.value.toInt()) }
        })

        // Drive tab
        val d = binding.pageDrive
        d.btnDriveUploadJson.setOnClickListener { uploadCredsJsonLauncher.launch(arrayOf("application/json", "text/*", "*/*")) }
        d.btnDrivePasteJson.setOnClickListener { showPasteGoogleCredsDialog() }
        d.btnDriveHelp.setOnClickListener { showGoogleOAuthHelpDialog() }
        d.btnDriveAddAcct.setOnClickListener { showAddDriveAccountOptions() }
        d.driveAccountPill.setOnClickListener { showDriveAccountSwitcher(it) }
        d.chipMyDrive.setOnClickListener { resetAndLoadDriveSection(DriveSection.MY_DRIVE) }
        d.chipSharedDrives.setOnClickListener { resetAndLoadDriveSection(DriveSection.SHARED_DRIVES) }
        d.chipSharedMe.setOnClickListener { resetAndLoadDriveSection(DriveSection.SHARED_WITH_ME) }
        d.btnDriveUp.setOnClickListener { stepUpDriveFolder() }
        d.btnDriveQueueFolder.setOnClickListener {
            val acct = repo.getActiveDriveAccount() ?: return@setOnClickListener
            val vids = driveItems.filter { !it.isDir }
            if (vids.isEmpty()) return@setOnClickListener toast("No videos in this folder")
            repo.addDriveItems(acct.id, vids, playFirst = false)
            toast("Added ${vids.size} videos to queue")
            binding.bottomNav.selectedItemId = R.id.nav_watch
        }
        d.driveSearchInput.setOnEditorActionListener { _, _, _ ->
            loadDriveFolder(reset = false)
            hideKeyboard()
            true
        }
        d.driveSearchClear.setOnClickListener {
            if (!d.driveSearchInput.text.isNullOrEmpty()) {
                d.driveSearchInput.setText("")
                loadDriveFolder(reset = false)
            } else {
                toggleSearch(d.driveSearchCard, d.driveSearchInput, show = false)
                loadDriveFolder(reset = false)
            }
        }

        // Settings & Mini Player
        setupSettingsListeners()
        binding.miniPlayPause.setOnClickListener { repo.togglePlayPause() }
        binding.miniNext.setOnClickListener { repo.nextEpisode() }
        binding.miniPlayerCard.setOnClickListener { binding.bottomNav.selectedItemId = R.id.nav_watch }
    }

    private fun setupSettingsListeners() {
        val s = binding.pageSettings
        s.rowSetMode.setOnClickListener { showPlayerModeDialog() }
        s.rowSetTv.setOnClickListener { showTvPickerSheet() }
        s.rowSetKodi.setOnClickListener { showKodiConnectionDialog() }
        s.rowSetDrive.setOnClickListener { showManageDriveAccountsDialog() }
        s.rowSetAutoplay.setOnClickListener { s.setAutoplaySwitch.toggle() }
        s.setAutoplaySwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) patchSettings { autoplay = isChecked }
        }

        s.rowSetConns.setOnClickListener {
            showInputDialog(
                "Concurrent Connections",
                "1 to 16",
                repo.settings.connections.toString(),
                "Parallel HTTP range connections (1 to 16).",
                InputType.TYPE_CLASS_NUMBER,
            ) { raw -> raw.toIntOrNull()?.let { v -> patchSettings { connections = v.coerceIn(1, 16) } } }
        }
        s.rowSetChunk.setOnClickListener {
            showInputDialog(
                "Proxy Chunk Size (MB)",
                "e.g. 2.0",
                repo.settings.chunkMb.toString(),
                "Size of each fetched range block (e.g. 1.0, 2.0, 4.0 MB).",
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL,
            ) { raw -> raw.toFloatOrNull()?.takeIf { it > 0f }?.let { v -> patchSettings { chunkMb = v.coerceIn(0.25f, 32f) } } }
        }
        s.rowSetReadahead.setOnClickListener {
            val presets = listOf(128, 256, 384, 512, 768, 1024)
            val labels = presets.map { "$it MB" }.toTypedArray() + "Custom..."
            showPresetOrCustomDialog(
                "Forward Read-Ahead Buffer",
                labels,
                presets.indexOf(repo.settings.readAheadMb).takeIf { it >= 0 } ?: 2,
                "Custom Read-Ahead (MB)",
                "Prefetch window ahead of current TV position.",
                repo.settings.readAheadMb.toString(),
                decimal = false,
                onPreset = { patchSettings { readAheadMb = presets[it] } },
                onCustom = { raw -> raw.toIntOrNull()?.let { v -> patchSettings { readAheadMb = v.coerceIn(32, 4096) } } },
            )
        }
        s.rowSetCacheGb.setOnClickListener {
            val presets = listOf(0f, 2f, 5f, 10f, 20f)
            val labels = arrayOf("OFF (0 GB)", "2.0 GB", "5.0 GB", "10.0 GB (Default)", "20.0 GB", "Custom...")
            val curIdx = presets.indexOfFirst { kotlin.math.abs(it - repo.settings.cacheMaxGb) < 0.05f }.takeIf { it >= 0 } ?: 3
            showPresetOrCustomDialog(
                "Maximum Offline Cache Cap",
                labels,
                curIdx,
                "Custom Cache Cap (GB)",
                "Max disk space for cached stream chunks (0 disables).",
                repo.settings.cacheMaxGb.toString(),
                decimal = true,
                onPreset = { patchSettings { cacheMaxGb = presets[it] } },
                onCustom = { raw -> raw.toFloatOrNull()?.let { v -> patchSettings { cacheMaxGb = v.coerceAtLeast(0f) } } },
            )
        }
        s.rowSetAutoclean.setOnClickListener {
            val dayChoices = listOf(0, 1, 3, 7, 14, 30)
            val dayLabels = arrayOf("Never (manual only)", "After 1 day", "After 3 days", "After 7 days (default)", "After 14 days", "After 30 days")
            showChoiceDialog(
                "Auto-Clean Cache Retention",
                dayLabels,
                dayChoices.indexOf(repo.settings.cacheAutoCleanDays).takeIf { it >= 0 } ?: 3,
            ) { which -> patchSettings { cacheAutoCleanDays = dayChoices[which] } }
        }
        s.rowSetClearCache.setOnClickListener {
            val st = repo.getCacheStats()
            if (st.usedBytes <= 0L) return@setOnClickListener toast("Disk cache is already empty")
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear Offline Cache?")
                .setMessage("Delete ${st.fileCount} cached chunks from device storage?")
                .setPositiveButton("Clear Cache") { _, _ ->
                    repo.clearDiskCache()
                    refreshSettingsScreen()
                    toast("Disk cache cleared")
                }
                .setNegativeButton("Cancel", null)
                .show()
        }

        s.rowSetDevToken.setOnClickListener { showDevTokenDialog() }
        s.rowSetDevAuto.setOnClickListener { s.setDevAutoSwitch.toggle() }
        s.setDevAutoSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (!suppressSwitchCallbacks) patchSettings { devModeAutoRenew = isChecked }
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
                    toast(msg, long = true)
                }
            }
        }
        s.setDevSyncTvBtn.setOnClickListener { repo.syncTvDevModeApp { toast(it, long = true) } }
        s.rowSetBattery.setOnClickListener { maybePromptBatteryOptimization(force = true) }
        s.rowSetLogs.setOnClickListener { showLogsSheet() }
    }

    // ------------------------------------------------------------------ Flow Observers
    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(repo.playlists, repo.viewPlId, repo.playingPlId, repo.playback) { tabs, viewId, playId, snap ->
                        Quad(tabs, viewId, playId, snap)
                    }.collect { (tabs, viewId, playId, snap) ->
                        playlistAdapter.submit(tabs, viewId, playId, snap.state)
                        playlistsSheetBinding?.let { ps ->
                            ps.plListHdr.text = "SAVED PLAYLISTS (${tabs.size})"
                            refreshRecentPlaylistsInto(ps.recentContainer)
                        }
                        updateTopBarHeader()
                        refreshDisplayedEpisodes()
                        updatePlayerUi(tabs, playId, snap)
                    }
                }
                launch {
                    combine(repo.driveAccounts, repo.activeDriveAccountId) { accts, activeId -> accts to activeId }
                        .collect { (accts, _) ->
                            val active = repo.getActiveDriveAccount()
                            binding.pageWatch.srcDriveSub.text = active?.email?.ifBlank { active.displayName } ?: "Connect account"
                            val d = binding.pageDrive
                            d.driveConnectCard.visibility = if (accts.isEmpty()) View.VISIBLE else View.GONE
                            d.driveBrowserGroup.visibility = if (accts.isEmpty()) View.GONE else View.VISIBLE
                            d.driveAccountLabel.text = "${active?.email?.ifBlank { active.displayName } ?: "Account"} ▾"
                            if (active != null && currentTab == NavTab.DRIVE && loadedDriveAccountId != active.id) {
                                resetAndLoadDriveSection(driveSection)
                            } else if (accts.isEmpty()) {
                                loadedDriveAccountId = null
                                driveItems = emptyList()
                                driveStack.clear()
                            }
                            if (currentTab == NavTab.SETTINGS) refreshSettingsScreen()
                            updateTopBarHeader()
                        }
                }
                launch {
                    combine(repo.selectedDevice, repo.playerMode, repo.serverAddress) { dev, mode, addr ->
                        Triple(dev, mode, addr)
                    }.collect { (dev, mode, _) ->
                        val isKodi = mode.equals("KODI", ignoreCase = true)
                        val shortName = dev?.friendlyName?.removePrefix("[LG] webOS TV ")?.trim()
                        val modeTag = if (isKodi) "Kodi" else "LG"
                        binding.tvPillText.text = if (shortName != null) "$shortName • $modeTag" else "Select TV"
                        val dotColor = when {
                            dev == null -> R.color.status_amber
                            isKodi -> R.color.accent_cyan
                            else -> R.color.status_green
                        }
                        binding.tvStatusDot.backgroundTintList = ColorStateList.valueOf(getColor(dotColor))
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
                        val w = binding.pageWatch
                        if (!w.castVolSlider.isPressed) w.castVolSlider.value = vol.toFloat()
                        w.castVolLbl.text = "$vol%"
                        w.castMute.setImageResource(if (muted) R.drawable.ic_mute else R.drawable.ic_volume)
                    }
                }
                launch {
                    repo.subsOn.collect { on ->
                        binding.pageWatch.castCcBtn.text = if (on) "CC: ON" else "CC: OFF"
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

        val w = binding.pageWatch
        w.queueSection.visibility = if (tab.episodes.isEmpty()) View.GONE else View.VISIBLE
        w.queueHdr.text = "${tab.title.uppercase()} (${tab.episodes.size})"
        w.srcPlSub.text = if (tab.episodes.isEmpty()) "Optional .m3u queue" else "${tab.title} • ${tab.episodes.size} items"
        if (currentTab == NavTab.CAST) {
            binding.btnTopSearch.visibility = if (tab.episodes.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun updatePlayerUi(tabs: List<PlaylistTab>, playId: Int?, snap: PlaybackSnapshot) {
        val pTab = tabs.firstOrNull { it.plId == playId }
        val ep = pTab?.episodes?.getOrNull(snap.currentIdx)
        hasActiveMedia = (ep != null)

        val playing = ep != null && snap.state == "PLAYING"
        val buffering = ep != null && (snap.isBuffering || snap.state in listOf("TRANSITIONING", "LG_TRANSITIONING", "BUFFERING"))
        val stateLabel = when {
            ep == null -> "IDLE"
            buffering -> "BUFFERING"
            snap.state == "PAUSED_PLAYBACK" || snap.state == "PAUSED" -> "PAUSED"
            snap.state == "NO_MEDIA_PRESENT" -> "IDLE"
            else -> snap.state
        }

        val w = binding.pageWatch
        w.heroIdleGroup.visibility = if (ep == null) View.VISIBLE else View.GONE
        w.heroActiveGroup.visibility = if (ep != null) View.VISIBLE else View.GONE

        binding.miniPlayerCard.visibility = if (currentTab == NavTab.DRIVE && ep != null) View.VISIBLE else View.GONE
        binding.miniPlayPause.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
        binding.miniBuffering.visibility = if (buffering) View.VISIBLE else View.GONE
        if (ep != null) {
            binding.miniTitle.text = ep.title
            binding.miniSub.text = "${snap.relTime} / ${snap.duration} • $stateLabel"
            binding.miniProgress.max = maxOf(1, snap.durSec)
            binding.miniProgress.progress = if (snap.durSec > 0) snap.relSec.coerceIn(0, snap.durSec) else 0

            w.castStateBadge.text = stateLabel
            w.castStateBadge.setTextColor(
                getColor(
                    when (stateLabel) {
                        "BUFFERING" -> R.color.accent_cyan
                        "PLAYING" -> R.color.status_green
                        "PAUSED" -> R.color.status_amber
                        else -> R.color.fg_muted
                    },
                ),
            )
            w.castBuffering.visibility = if (buffering) View.VISIBLE else View.GONE
            w.castPlayPauseIcon.setImageResource(if (playing) R.drawable.ic_pause else R.drawable.ic_play)
            val cachedSize = repo.metaCache.getCached(ep.url)?.size
            val sizeTxt = if (cachedSize != null) String.format(Locale.US, " • %.1f MB", cachedSize / (1024.0 * 1024.0)) else ""
            w.castTitle.text = ep.title
            w.castMeta.text = "${pTab.title} • ${ep.index}/${pTab.episodes.size}$sizeTxt"
            if (snap.durSec > 0) {
                val targetTo = maxOf(snap.durSec.toFloat(), 1f)
                if (!isSeeking && w.castSeekSlider.value > targetTo) w.castSeekSlider.value = targetTo
                w.castSeekSlider.valueTo = targetTo
                w.castDurTime.text = snap.duration
            } else {
                w.castSeekSlider.valueTo = 1f
                w.castDurTime.text = "00:00:00"
            }
            if (!isSeeking) {
                w.castSeekSlider.value = snap.relSec.toFloat().coerceIn(0f, w.castSeekSlider.valueTo)
                w.castRelTime.text = snap.relTime
            }
        } else {
            val dev = repo.selectedDevice.value
            w.heroIdleSub.text = if (dev != null) "Ready for ${dev.friendlyName}" else "Connect your LG TV above, then pick any source"
        }
    }

    // ------------------------------------------------------------------ Google Drive OAuth & Browser
    private fun showAddDriveAccountOptions() {
        showChoiceDialog(
            "Add Google Drive Account",
            arrayOf("Upload credentials.json File", "Paste JSON or Client ID", "Setup Guide (2 min)"),
            0,
        ) { which ->
            when (which) {
                0 -> uploadCredsJsonLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                1 -> showPasteGoogleCredsDialog()
                2 -> showGoogleOAuthHelpDialog()
            }
        }
    }

    private fun showGoogleOAuthHelpDialog() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Create Your Google credentials.json")
            .setMessage(
                "1. Open console.cloud.google.com and create a project.\n\n" +
                    "2. Enable 'Google Drive API' under APIs & Services.\n\n" +
                    "3. Go to OAuth consent screen → External (add your Gmail under Test users while in Testing mode).\n\n" +
                    "4. Go to Credentials → Create OAuth client ID → Application type: Desktop app → Download JSON.\n\n" +
                    "5. Upload that .json file here and sign in cleanly in your browser.",
            )
            .setPositiveButton("Upload JSON") { _, _ -> uploadCredsJsonLauncher.launch(arrayOf("*/*")) }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showPasteGoogleCredsDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val jsonOrIdEt = makeStyledEditText("Full credentials.json OR Client ID", "")
        val secretEt = makeStyledEditText("Client Secret (only if entering Client ID manually)", "")
        listOf("credentials.json text OR Client ID" to jsonOrIdEt, "Client Secret (optional)" to secretEt).forEach { (l, et) ->
            container.addView(dialogFieldLabel(l))
            container.addView(et)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Google OAuth Credentials")
            .setView(container)
            .setPositiveButton("Sign In with Google") { _, _ ->
                val raw = jsonOrIdEt.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                if (raw.startsWith("{")) {
                    parseAndStartOAuth(raw)
                } else {
                    beginGoogleOAuthFlow(OAuthClientCreds(clientId = raw, clientSecret = secretEt.text.toString().trim()))
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun parseAndStartOAuth(rawJson: String) {
        GoogleDriveClient.parseCredentialsJson(rawJson)
            .onFailure { toast("Invalid credentials JSON: ${it.message}", long = true) }
            .onSuccess { creds ->
                if (creds.isWebClient) {
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Web Client JSON Detected")
                        .setMessage("Google Cloud 'Web application' clients block loopback ports unless pre-registered. Using Application type: 'Desktop app' is recommended. Try anyway?")
                        .setPositiveButton("Continue") { _, _ -> beginGoogleOAuthFlow(creds) }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    beginGoogleOAuthFlow(creds)
                }
            }
    }

    private fun beginGoogleOAuthFlow(creds: OAuthClientCreds) {
        oauthJob?.cancel()
        val waiting = MaterialAlertDialogBuilder(this)
            .setTitle("Waiting for Google Sign-In")
            .setMessage("Complete Google authorization in your browser. You will be redirected right back here automatically.")
            .setNegativeButton("Cancel") { _, _ -> oauthJob?.cancel() }
            .create()
        waiting.show()

        oauthJob = lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                repo.driveClient.runLoopbackOAuth(creds) { authUrl ->
                    runOnUiThread {
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(authUrl))) }
                            .onFailure { toast("No browser available: ${it.message}", long = true) }
                    }
                }
            }
            waiting.dismiss()
            res.onSuccess { acct ->
                repo.addOrReplaceDriveAccount(acct)
                toast("Connected ${acct.email.ifBlank { acct.displayName }}")
                binding.bottomNav.selectedItemId = R.id.nav_drive
                resetAndLoadDriveSection(DriveSection.MY_DRIVE)
            }.onFailure { err ->
                toast(err.message ?: "Google Sign-In failed", long = true)
            }
        }
    }

    private fun showDriveAccountSwitcher(anchor: View) {
        val accounts = repo.driveAccounts.value
        val activeId = repo.activeDriveAccountId.value
        val items = mutableListOf<Pair<String, () -> Unit>>()
        accounts.forEach { a ->
            val mark = if (a.id == activeId) "✓  " else ""
            items += "$mark${a.email.ifBlank { a.displayName }}" to {
                repo.selectDriveAccount(a.id)
                resetAndLoadDriveSection(driveSection)
            }
        }
        items += "+ Add Another Account" to ::showAddDriveAccountOptions
        repo.getActiveDriveAccount()?.let { cur ->
            items += "Remove '${cur.email.ifBlank { cur.displayName }}'" to {
                repo.removeDriveAccount(cur.id)
                toast("Removed account")
            }
        }
        showPopupMenu(anchor, items)
    }

    private fun showManageDriveAccountsDialog() {
        val accts = repo.driveAccounts.value
        if (accts.isEmpty()) return showAddDriveAccountOptions()
        val labels = accts.map { "${it.email.ifBlank { it.displayName }} (${it.clientId.take(12)}...)" }.toTypedArray() + "+ Add Another Account"
        val cur = accts.indexOfFirst { it.id == repo.activeDriveAccountId.value }.takeIf { it >= 0 } ?: 0
        showChoiceDialog("Google Drive Accounts", labels, cur) { which ->
            if (which == accts.size) showAddDriveAccountOptions()
            else {
                val chosen = accts[which]
                showChoiceDialog(
                    chosen.email.ifBlank { chosen.displayName },
                    arrayOf("Set Active & Browse", "Remove Account"),
                    0,
                ) { act ->
                    if (act == 0) {
                        repo.selectDriveAccount(chosen.id)
                        binding.bottomNav.selectedItemId = R.id.nav_drive
                    } else {
                        repo.removeDriveAccount(chosen.id)
                        refreshSettingsScreen()
                        toast("Disconnected account")
                    }
                }
            }
        }
    }

    private fun resetAndLoadDriveSection(section: DriveSection) {
        driveSection = section
        driveStack.clear()
        val rootTitle = when (section) {
            DriveSection.MY_DRIVE -> "My Drive"
            DriveSection.SHARED_DRIVES -> "Shared Drives"
            DriveSection.SHARED_WITH_ME -> "Shared with Me"
        }
        driveStack += DriveCrumb(null, null, rootTitle)
        updateDriveSectionChips()
        loadDriveFolder(reset = false)
    }

    private fun updateDriveSectionChips() {
        val d = binding.pageDrive
        listOf(
            d.chipMyDrive to DriveSection.MY_DRIVE,
            d.chipSharedDrives to DriveSection.SHARED_DRIVES,
            d.chipSharedMe to DriveSection.SHARED_WITH_ME,
        ).forEach { (btn, sec) ->
            val on = sec == driveSection
            btn.backgroundTintList = ColorStateList.valueOf(getColor(if (on) R.color.accent_crimson_container else R.color.bg_card))
            btn.setTextColor(getColor(if (on) R.color.playing_text else R.color.fg_secondary))
        }
    }

    private fun stepUpDriveFolder() {
        if (driveStack.size <= 1) return
        driveStack.removeAt(driveStack.lastIndex)
        loadDriveFolder(reset = false)
    }

    private fun loadDriveFolder(reset: Boolean) {
        if (reset) resetAndLoadDriveSection(driveSection)
        val acct = repo.getActiveDriveAccount() ?: return
        loadedDriveAccountId = acct.id
        if (driveStack.isEmpty()) driveStack += DriveCrumb(null, null, "My Drive")
        val cur = driveStack.last()
        val searchQ = binding.pageDrive.driveSearchInput.text?.toString()?.trim().orEmpty()

        val d = binding.pageDrive
        d.btnDriveUp.visibility = if (driveStack.size > 1 && searchQ.isEmpty()) View.VISIBLE else View.GONE
        d.driveFolderTitle.text = if (searchQ.isNotEmpty()) "Search: \"$searchQ\"" else driveStack.joinToString(" / ") { it.title }
        d.btnDriveQueueFolder.visibility = View.GONE
        d.driveEmptyLbl.visibility = View.GONE
        d.driveLoading.visibility = View.VISIBLE

        driveLoadJob?.cancel()
        driveLoadJob = lifecycleScope.launch {
            val res = runCatching {
                withContext(Dispatchers.IO) {
                    val combined = mutableListOf<DriveItem>()
                    var tok: String? = null
                    do {
                        val page = repo.driveClient.listFiles(
                            account = acct,
                            section = driveSection,
                            folderId = cur.folderId,
                            driveId = cur.driveId,
                            searchQuery = searchQ.ifEmpty { null },
                            pageToken = tok,
                            onTokenUpdated = { repo.addOrReplaceDriveAccount(it) },
                        )
                        combined += page.items
                        tok = page.nextPageToken
                    } while (!tok.isNullOrBlank() && combined.size < 600)
                    combined
                }
            }
            d.driveLoading.visibility = View.GONE
            if (repo.getActiveDriveAccount()?.id != acct.id) return@launch
            res.onFailure { err ->
                driveItems = emptyList()
                driveAdapter.submit(emptyList())
                d.driveEmptyLbl.visibility = View.VISIBLE
                d.driveEmptyLbl.text = "Drive error: ${err.message}"
            }.onSuccess { list ->
                driveItems = list
                driveAdapter.submit(list)
                val vidCount = list.count { !it.isDir }
                d.btnDriveQueueFolder.visibility = if (vidCount > 0) View.VISIBLE else View.GONE
                d.btnDriveQueueFolder.text = "Queue ($vidCount)"
                d.driveEmptyLbl.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                if (list.isEmpty()) d.driveEmptyLbl.text = "No videos or folders here."
            }
        }
    }

    private fun onDriveItemClicked(item: DriveItem) {
        val acct = repo.getActiveDriveAccount() ?: return
        if (item.isDir) {
            if (binding.pageDrive.driveSearchCard.visibility == View.VISIBLE) {
                toggleSearch(binding.pageDrive.driveSearchCard, binding.pageDrive.driveSearchInput, show = false)
            }
            driveStack += DriveCrumb(item.id, item.driveId, item.name)
            loadDriveFolder(reset = false)
        } else {
            repo.addDriveItems(acct.id, listOf(item), playFirst = true)
            binding.bottomNav.selectedItemId = R.id.nav_watch
        }
    }

    private fun onDriveItemMore(item: DriveItem, anchor: View) {
        val acct = repo.getActiveDriveAccount() ?: return
        if (item.isDir) return onDriveItemClicked(item)
        showPopupMenu(
            anchor,
            listOf(
                "Cast Now on TV" to {
                    repo.addDriveItems(acct.id, listOf(item), playFirst = true)
                    binding.bottomNav.selectedItemId = R.id.nav_watch
                },
                "Add to Queue" to {
                    repo.addDriveItems(acct.id, listOf(item), playFirst = false)
                    toast("Added '${item.name}'")
                },
            ),
        )
    }

    // ------------------------------------------------------------------ Playlists & Media Sheets
    private fun showAddMediaSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetAddMediaBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)
        b.addSheetTarget.text = "Adding to: ${repo.getViewTab().title}"

        b.addOptUrl.setOnClickListener { dlg.dismiss(); showUrlDialog() }
        b.addOptFile.setOnClickListener {
            dlg.dismiss()
            pendingPlayLocal = true
            openVideosLauncher.launch(arrayOf("video/*", "*/*"))
        }
        b.addOptStorages.setOnClickListener {
            dlg.dismiss()
            binding.bottomNav.selectedItemId = R.id.nav_drive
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

    private fun showPlaylistsSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetPlaylistsBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)
        playlistsSheetBinding = b

        b.playlistsRecycler.layoutManager = LinearLayoutManager(this)
        b.playlistsRecycler.adapter = playlistAdapter
        b.plListHdr.text = "SAVED PLAYLISTS (${repo.playlists.value.size})"
        refreshRecentPlaylistsInto(b.recentContainer)

        b.btnPlNew.setOnClickListener { repo.createNewPlaylist() }
        b.btnPlOpenM3u.setOnClickListener {
            pendingAppendM3u = false
            openM3uLauncher.launch(arrayOf("*/*"))
        }
        b.btnPlSaveM3u.setOnClickListener { triggerSaveM3u() }
        dlg.setOnDismissListener { playlistsSheetBinding = null }
        dlg.show()
    }

    private fun refreshRecentPlaylistsInto(container: LinearLayout) {
        container.removeAllViews()
        val recents = repo.settings.recentPlaylists
        if (recents.isEmpty()) {
            container.addView(mutedHint("Recently opened .m3u playlists will appear here.", dp(4), dp(4), dp(8)))
            return
        }
        for (item in recents) {
            val row = ItemPlaylistBinding.inflate(layoutInflater, container, false)
            row.plName.text = item.title
            row.plCount.text = "Tap to load .m3u"
            row.plMore.setImageResource(R.drawable.ic_chevron_right)
            row.plMore.isClickable = false
            row.root.setOnClickListener {
                loadM3uUri(Uri.parse(item.uri), append = false)
                binding.bottomNav.selectedItemId = R.id.nav_watch
            }
            container.addView(row.root)
        }
    }

    // ------------------------------------------------------------------ TV Remote, Picker, Settings
    private fun showTvRemoteSheet() {
        val dev = repo.selectedDevice.value ?: run {
            toast("Select an LG TV first")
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
            if (repo.ssapStatus.value.state == SsapState.DISCONNECTED) repo.pairOrReconnectSsap()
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
                b.trCcToggle.text = if (isKodi) (if (on) "Kodi Sub: ON" else "Kodi Sub: OFF") else (if (on) "DLNA CC: ON" else "DLNA CC: OFF")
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

        fun openKodiPicker(isSub: Boolean) {
            val st = repo.kodiTracks.value
            if (st == null || (!isSub && st.audioTracks.isEmpty())) {
                repo.refreshKodiTracks { loaded ->
                    val empty = loaded == null || (!isSub && loaded.audioTracks.isEmpty())
                    if (empty) toast(if (isSub) "No active Kodi playback found yet" else "No active Kodi audio tracks found")
                    else runOnUiThread { openKodiPicker(isSub) }
                }
                return
            }
            if (isSub) {
                val labels = (listOf("OFF (Disable Subtitles)") + st.subtitleTracks.map { it.displayLabel() }).toTypedArray()
                val cur = if (!st.subtitleEnabled) 0 else (st.subtitleTracks.indexOfFirst { it.index == st.activeSubIdx } + 1).coerceAtLeast(0)
                showChoiceDialog("Select Kodi Subtitle Track", labels, cur) { which ->
                    if (which == 0) repo.setSubtitles(false)
                    else repo.selectKodiSubtitleTrack(st.subtitleTracks[which - 1].index) { toast(it) }
                }
            } else {
                val labels = st.audioTracks.map { it.displayLabel() }.toTypedArray()
                val cur = st.audioTracks.indexOfFirst { it.index == st.activeAudioIdx }.takeIf { it >= 0 } ?: 0
                showChoiceDialog("Select Kodi Audio Track", labels, cur) { which ->
                    repo.selectKodiAudioTrack(st.audioTracks[which].index) { toast(it) }
                }
            }
        }

        b.trKodiAudioBtn.setOnClickListener { openKodiPicker(isSub = false) }
        b.trKodiSubBtn.setOnClickListener { openKodiPicker(isSub = true) }
        b.trKodiLaunchBtn.setOnClickListener { repo.launchKodiOnTv { toast(it, long = true) } }
        b.trKodiRefreshBtn.setOnClickListener {
            repo.refreshKodiTracks { st ->
                toast(if (st != null) "Loaded ${st.audioTracks.size} audio, ${st.subtitleTracks.size} subtitle tracks" else "Kodi is not actively playing")
            }
        }
        b.trPairBtn.setOnClickListener { repo.pairOrReconnectSsap(forceRepair = repo.ssapStatus.value.state == SsapState.PAIRED) }
        b.trCcToggle.setOnClickListener { repo.setSubtitles(!repo.subsOn.value) }
        b.trCcKey.setOnClickListener { if (isKodi) openKodiPicker(isSub = true) else repo.sendTvButton("CC") }
        b.trAudioKey.setOnClickListener { if (isKodi) openKodiPicker(isSub = false) else repo.sendTvButton("SAP") }
        listOf(b.trSizeSmall to "small", b.trSizeStd to "standard", b.trSizeLarge to "large").forEach { (btn, sz) ->
            btn.setOnClickListener { repo.setSystemCaptionSize(sz) { toast(it, long = true) } }
        }
        listOf(
            b.trOpenBar to ("MENU" to "DOWN"),
            b.trInfoKey to ("INFO" to "INFO"),
            b.trMenuKey to ("MENU" to "MENU"),
            b.trUp to ("UP" to "UP"),
            b.trDown to ("DOWN" to "DOWN"),
            b.trLeft to ("LEFT" to "LEFT"),
            b.trRight to ("RIGHT" to "RIGHT"),
            b.trOk to ("ENTER" to "ENTER"),
            b.trBack to ("BACK" to "BACK"),
            b.trExit to ("HOME" to "EXIT"),
        ).forEach { (btn, keys) ->
            btn.setOnClickListener { if (isKodi) repo.sendKodiInput(keys.first) else repo.sendTvButton(keys.second) }
        }
        dlg.setOnDismissListener {
            statusJob.cancel()
            subJob.cancel()
            kodiTracksJob.cancel()
        }
        dlg.show()
    }

    private fun refreshSettingsScreen() {
        val s = binding.pageSettings
        val st = repo.settings
        suppressSwitchCallbacks = true
        try {
            s.setModeVal.text = if (st.playerMode.equals("KODI", true)) "Kodi on LG TV (JSON-RPC)" else "LG Media Player (DLNA)"
            val dev = repo.selectedDevice.value
            s.setTvVal.text = if (dev != null) "${dev.friendlyName} (${dev.ip})" else "Not connected — tap to scan"
            s.setKodiVal.text = "Port ${st.kodiPort} • User: ${st.kodiUser.ifBlank { "(none)" }}"
            val activeDrive = repo.getActiveDriveAccount()
            s.setDriveVal.text = when {
                st.googleAccounts.isEmpty() -> "No Google account connected"
                else -> "${activeDrive?.email ?: activeDrive?.displayName} (${st.googleAccounts.size} connected)"
            }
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
            s.setCacheChunksVal.text = "${cacheStats.fileCount} cached chunks on disk"
            s.setCacheGbVal.text = capText
            s.setCacheProgress.visibility = if (st.cacheMaxGb > 0f) View.VISIBLE else View.GONE
            if (st.cacheMaxGb > 0f) {
                s.setCacheProgress.progress = ((cacheStats.usedBytes.toDouble() / (st.cacheMaxGb * 1024.0 * 1024.0 * 1024.0)) * 100.0).toInt().coerceIn(0, 100)
            }
            s.setAutocleanVal.text = if (st.cacheAutoCleanDays <= 0) "Never" else "${st.cacheAutoCleanDays} days"

            s.setDevTokenVal.text = maskToken(st.devModeToken)
            s.setDevAutoSwitch.isChecked = st.devModeAutoRenew
            val lastRenewStr = if (st.devModeLastRenewMs > 0L) SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(st.devModeLastRenewMs)) else "Never"
            val extra = devTimerExtraText?.let { " • $it" } ?: ""
            s.setDevStatus.text = "Last auto-renew: $lastRenewStr$extra"

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val unrestricted = (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isIgnoringBatteryOptimizations(packageName) == true
                s.setBatteryVal.text = if (unrestricted) "Unrestricted — protected from Doze sleep" else "Battery optimization active — tap to allow"
            }
            s.setLogsVal.text = "${repo.logs.value.size} diagnostic entries recorded"
            val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "1.3.0"
            s.setVersionFooter.text = "LG Cast Player v$ver • Universal DLNA, Kodi & Google Drive"
        } finally {
            suppressSwitchCallbacks = false
        }
    }

    private fun probeDevSessionStatusIfNeeded() {
        val tok = repo.settings.devModeToken
        if (tok.isBlank()) return
        repo.checkDevModeSession(tok) { ok, info ->
            if (ok) runOnUiThread {
                devTimerExtraText = info
                if (currentTab == NavTab.SETTINGS) refreshSettingsScreen()
            }
        }
    }

    private fun maskToken(tok: String): String {
        val t = tok.trim()
        if (t.isEmpty()) return "Not configured — tap to paste token or renew script"
        return if (t.length <= 10) "•••••• (${t.length} chars)" else "${t.take(4)}••••••••${t.takeLast(4)}"
    }

    private fun patchSettings(block: AppSettings.() -> Unit) {
        repo.updateSettings(block)
        refreshSettingsScreen()
    }

    private fun showPlayerModeDialog() {
        val modes = arrayOf("LG Media Player (Built-in DLNA)", "Kodi on LG TV (JSON-RPC + Auto-Launch)")
        showChoiceDialog("TV Player Mode", modes, if (repo.isKodiMode()) 1 else 0) { which ->
            val targetMode = if (which == 1) "KODI" else "DLNA"
            repo.setPlayerMode(targetMode)
            refreshSettingsScreen()
            toast(if (targetMode == "KODI") "Switched to Kodi Mode" else "Switched to LG Media Player")
        }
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
                b.tvListContainer.addView(mutedHint("No DLNA TVs discovered yet. Check Wi-Fi / Hotspot.", 4, 8, 8))
            } else {
                for (dev in list) {
                    val btn = MaterialButton(this).apply {
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) }
                        cornerRadius = dp(12)
                        val selected = repo.selectedDevice.value?.avTransportUrl == dev.avTransportUrl
                        text = if (selected) "✓  ${dev.friendlyName} (${dev.ip})" else "${dev.friendlyName} (${dev.ip})"
                        setBackgroundColor(getColor(if (selected) R.color.playing_row else R.color.bg_card))
                        setTextColor(getColor(if (selected) R.color.playing_text else R.color.fg_primary))
                        setOnClickListener { repo.selectDevice(dev); dlg.dismiss() }
                    }
                    b.tvListContainer.addView(btn)
                }
            }
        }

        refreshModeButtons(repo.playerMode.value)
        populate()
        val devJob = lifecycleScope.launch { repo.devices.collect { populate() } }
        val modeJob = lifecycleScope.launch { repo.playerMode.collect { refreshModeButtons(it) } }

        b.tvModeDlna.setOnClickListener { repo.setPlayerMode("DLNA"); toast("Switched to LG Media Player") }
        b.tvModeKodi.setOnClickListener { repo.setPlayerMode("KODI"); toast("Switched to Kodi Mode") }
        b.tvTestKodiBtn.setOnClickListener { repo.testKodiConnection { _, msg -> toast(msg, long = true) } }
        b.tvLaunchKodiBtn.setOnClickListener { repo.launchKodiOnTv { toast(it, long = true) } }
        b.tvScanBtn.setOnClickListener { repo.scanTvs() }
        b.tvManualIpBtn.setOnClickListener { dlg.dismiss(); showManualIpDialog() }
        dlg.setOnDismissListener { devJob.cancel(); modeJob.cancel() }
        dlg.show()
    }

    private fun showManualIpDialog() = showInputDialog(
        "Connect by TV IP",
        "e.g. 10.200.200.16",
        repo.settings.lastTvIp ?: "",
        positiveLabel = "Connect",
    ) { repo.connectByIp(it) }

    private fun showKodiConnectionDialog() {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)) }
        val portEt = makeStyledEditText("JSON-RPC HTTP Port (default 8080)", repo.settings.kodiPort.toString()).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val userEt = makeStyledEditText("Kodi Username (default kodi)", repo.settings.kodiUser)
        val passEt = makeStyledEditText("Kodi Password (optional)", repo.settings.kodiPass).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        listOf("Kodi Web Server Port" to portEt, "Username" to userEt, "Password" to passEt).forEach { (lbl, et) ->
            container.addView(dialogFieldLabel(lbl)); container.addView(et)
        }
        fun saveKodi() = patchSettings {
            kodiPort = portEt.text.toString().toIntOrNull() ?: 8080
            kodiUser = userEt.text.toString().trim()
            kodiPass = passEt.text.toString()
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Kodi JSON-RPC Settings")
            .setView(container)
            .setPositiveButton("Save") { _, _ -> saveKodi() }
            .setNeutralButton("Test Kodi") { _, _ -> saveKodi(); repo.testKodiConnection { _, msg -> toast(msg, long = true) } }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDevTokenDialog() = showInputDialog(
        "LG Developer Mode Token",
        "Session token or renew.sh text",
        repo.settings.devModeToken,
        "Paste your LG session token or full webOS Dev Manager renew.sh script.",
    ) { raw -> patchSettings { devModeToken = raw }; probeDevSessionStatusIfNeeded() }

    private fun showChoiceDialog(title: String, labels: Array<String>, checkedIdx: Int, onPick: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(labels, checkedIdx) { dlg, which -> dlg.dismiss(); onPick(which) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showPresetOrCustomDialog(
        title: String,
        labels: Array<String>,
        curIdx: Int,
        customTitle: String,
        customSubtitle: String,
        customInitial: String,
        decimal: Boolean,
        onPreset: (Int) -> Unit,
        onCustom: (String) -> Unit,
    ) {
        val lastIdx = labels.lastIndex
        showChoiceDialog(title, labels, curIdx) { which ->
            if (which < lastIdx) onPreset(which)
            else {
                val type = InputType.TYPE_CLASS_NUMBER or if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0
                showInputDialog(customTitle, "", customInitial, customSubtitle, type) { onCustom(it) }
            }
        }
    }

    private fun showInputDialog(
        title: String,
        hint: String,
        initial: String,
        message: String? = null,
        inputType: Int = InputType.TYPE_CLASS_TEXT,
        positiveLabel: String = "Save",
        onSubmit: (String) -> Unit,
    ) {
        val container = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)) }
        if (!message.isNullOrBlank()) container.addView(mutedHint(message, 0, 0, dp(10)))
        val input = makeStyledEditText(hint, initial).apply { this.inputType = inputType; setSelection(text.length) }
        container.addView(input)
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(positiveLabel) { _, _ -> onSubmit(input.text.toString().trim()) }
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
            (getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)?.setPrimaryClip(ClipData.newPlainText("LG Cast Logs", text))
            toast("Copied ${repo.logs.value.size} log lines")
        }
        dlg.show()
    }

    private fun showUrlDialog(editEp: Episode? = null) {
        val v = layoutInflater.inflate(R.layout.dialog_url, null)
        val urlEt = v.findViewById<EditText>(R.id.dlg_url)
        val titleEt = v.findViewById<EditText>(R.id.dlg_title)
        if (editEp != null) { urlEt.setText(editEp.url); titleEt.setText(editEp.title) }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(if (editEp == null) "Cast Network Stream" else "Edit Item")
            .setView(v)
            .setNegativeButton("Cancel", null)
        if (editEp == null) {
            builder.setPositiveButton("Cast Now") { _, _ ->
                val url = urlEt.text.toString().trim()
                if (url.isNotEmpty()) repo.addNetworkUrl(url, titleEt.text.toString(), playNow = true)
            }
            builder.setNeutralButton("Add to Queue") { _, _ ->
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
                    repo.updateTabEpisodes(tab.plId, tab.episodes.map {
                        if (it.index == editEp.index) it.copy(title = newTitle, url = newUrl, ext = ext, mimeType = mime) else it
                    })
                }
            }
        }
        builder.show()
    }

    private fun showJumpDialog() = showInputDialog(
        "Jump to Timestamp",
        "05:30 or 1:12:00 or seconds",
        MediaUtils.formatHms(repo.playback.value.relSec),
        positiveLabel = "Seek",
    ) { raw ->
        val hms = MediaUtils.parseSeekTarget(raw)
        if (hms == null) toast("Invalid timestamp format") else repo.seekToSeconds(MediaUtils.parseHms(hms))
    }

    private fun showRenamePlaylistDialog(tab: PlaylistTab) = showInputDialog(
        "Rename Playlist",
        "Playlist name",
        tab.title,
    ) { repo.renamePlaylist(tab.plId, it) }

    // ------------------------------------------------------------------ Menus & M3U Ops
    private fun showEpisodeMenu(ep: Episode, anchor: View) {
        val tab = repo.getViewTab()
        val list = tab.episodes.toMutableList()
        val idx = ep.index - 1
        val savedSec = repo.getSavedPosition(ep.url)
        val items = mutableListOf<Pair<String, () -> Unit>>(
            (if (savedSec >= 10) "Resume (${MediaUtils.formatHms(savedSec)})" else "Play on TV") to { repo.playEpisode(tab.plId, ep.index) },
        )
        if (savedSec >= 10) items += "Play from Beginning (00:00)" to { repo.playEpisode(tab.plId, ep.index, fromStart = true) }
        fun swapAndSave(otherIdx: Int) {
            val tmp = list[otherIdx]; list[otherIdx] = list[idx]; list[idx] = tmp
            repo.updateTabEpisodes(tab.plId, list)
        }
        items += listOf(
            "Move Up" to { if (idx > 0) swapAndSave(idx - 1) },
            "Move Down" to { if (idx < list.lastIndex) swapAndSave(idx + 1) },
            "Edit Title / URL" to { showUrlDialog(editEp = ep) },
            "Remove" to { list.removeAt(idx); repo.updateTabEpisodes(tab.plId, list) },
        )
        showPopupMenu(anchor, items)
    }

    private fun showPlaylistMenu(tab: PlaylistTab, anchor: View) {
        showPopupMenu(
            anchor,
            listOf(
                "Rename..." to { showRenamePlaylistDialog(tab) },
                "Save as .m3u..." to ::triggerSaveM3u,
                "Append .m3u..." to { pendingAppendM3u = true; openM3uLauncher.launch(arrayOf("*/*")) },
                "Clear Items" to { repo.clearActivePlaylist() },
                "Close Playlist" to { repo.closePlaylist(tab.plId) },
            ),
        ) { repo.setViewPlaylist(tab.plId) }
    }

    private fun loadM3uUri(uri: Uri, append: Boolean) {
        try {
            val eps = contentResolver.openInputStream(uri)?.use { MediaUtils.parseM3u(it) } ?: emptyList()
            if (eps.isEmpty()) return toast("No playable items found in M3U")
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
            toast("Error reading M3U: ${e.message}", long = true)
        }
    }

    private fun triggerSaveM3u() {
        val tab = repo.getViewTab()
        if (tab.episodes.isEmpty()) return toast("Add at least one item before saving")
        saveM3uLauncher.launch("${tab.title}.m3u")
    }

    private fun saveActiveM3uToUri(uri: Uri) {
        try {
            val tab = repo.getViewTab()
            val text = MediaUtils.formatM3u(tab.episodes)
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val name = MediaUtils.queryDisplayName(this, uri)?.substringBeforeLast('.') ?: tab.title
            repo.updateTabEpisodes(tab.plId, tab.episodes, newTitle = name, uriString = uri.toString())
            toast("Saved $name.m3u")
        } catch (e: Exception) {
            toast("Save failed: ${e.message}", long = true)
        }
    }

    // ------------------------------------------------------------------ Helpers & Adapters
    private fun showPopupMenu(anchor: View, items: List<Pair<String, () -> Unit>>, beforeAction: (() -> Unit)? = null) {
        val popup = PopupMenu(this, anchor)
        items.forEachIndexed { idx, (label, _) -> popup.menu.add(0, idx, idx, label) }
        popup.setOnMenuItemClickListener { item ->
            beforeAction?.invoke()
            items.getOrNull(item.itemId)?.second?.invoke()
            true
        }
        popup.show()
    }

    private fun mutedHint(msg: String, leftPx: Int, topPx: Int, bottomPx: Int): TextView =
        TextView(this).apply {
            text = msg
            setTextColor(getColor(R.color.fg_muted))
            textSize = 13f
            setPadding(leftPx, topPx, leftPx, bottomPx)
        }

    private fun toast(msg: String, long: Boolean = false) = runOnUiThread {
        Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }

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

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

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

        class VH(val b: ItemEpisodeBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemEpisodeBinding.inflate(android.view.LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val ep = items[pos]
            val active = (ep.index - 1 == playingIdx)
            val ctx = h.b.root.context
            h.b.epNum.text = if (active) "▶" else ep.index.toString()
            h.b.epNum.setTextColor(ctx.getColor(if (active) R.color.playing_text else R.color.fg_muted))
            h.b.epNum.setBackgroundColor(ctx.getColor(if (active) R.color.accent_crimson_container else R.color.bg_surface))
            h.b.epTitle.text = ep.title
            h.b.epTitle.setTextColor(ctx.getColor(if (active) R.color.playing_text else R.color.fg_primary))
            val src = when {
                ep.url.startsWith("gdrive://", true) -> "Google Drive"
                ep.isLocal -> "Local"
                else -> "Stream"
            }
            val fmt = ep.ext.removePrefix(".").uppercase().ifEmpty { "MKV" }
            val savedSec = getSavedSec(ep.url)
            val resumeTxt = if (savedSec >= 10) " • Resume ${MediaUtils.formatHms(savedSec)}" else ""
            h.b.epMeta.text = "$src • $fmt$resumeTxt"
            h.b.itemCard.setCardBackgroundColor(ctx.getColor(if (active) R.color.playing_row else R.color.bg_card))
            h.b.itemCard.strokeColor = ctx.getColor(if (active) R.color.accent_crimson else R.color.border_subtle)
            h.b.itemCard.strokeWidth = if (active) 2 else 1
            h.b.root.setOnClickListener { onPlay(ep) }
            h.b.epMore.setOnClickListener { onMore(ep, it) }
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
            items = list; viewId = vId; playId = pId; playState = state
            notifyDataSetChanged()
        }

        class VH(val b: ItemPlaylistBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemPlaylistBinding.inflate(android.view.LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val tab = items[pos]
            val ctx = h.b.root.context
            val isViewing = tab.plId == viewId
            val isPlaying = tab.plId == playId && playState in listOf("PLAYING", "PAUSED_PLAYBACK", "LG_TRANSITIONING", "TRANSITIONING")
            h.b.plName.text = if (isPlaying) "▶  ${tab.title}" else tab.title
            val badge = when {
                isPlaying -> "Playing on TV"
                isViewing -> "Active queue"
                else -> "Tap to select"
            }
            h.b.plCount.text = "${tab.episodes.size} items • $badge"
            h.b.plCard.setCardBackgroundColor(ctx.getColor(if (isViewing) R.color.bg_card_elevated else R.color.bg_surface))
            h.b.plCard.strokeWidth = if (isViewing) 3 else 1
            h.b.plCard.strokeColor = ctx.getColor(if (isViewing) R.color.accent_crimson else R.color.border_subtle)
            h.b.root.setOnClickListener { onSelect(tab) }
            h.b.plMore.setOnClickListener { onMore(tab, it) }
        }
    }

    private class DriveEntryAdapter(
        private val onClick: (DriveItem) -> Unit,
        private val onMore: (DriveItem, View) -> Unit,
    ) : RecyclerView.Adapter<DriveEntryAdapter.VH>() {
        private var items: List<DriveItem> = emptyList()

        fun submit(list: List<DriveItem>) {
            items = list
            notifyDataSetChanged()
        }

        class VH(val b: ItemDriveEntryBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(ItemDriveEntryBinding.inflate(android.view.LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val item = items[pos]
            val ctx = h.b.root.context
            h.b.drTitle.text = item.name
            val sizeTxt = item.size?.let {
                if (it >= 1024L * 1024L * 1024L) String.format(Locale.US, "%.2f GB", it / (1024.0 * 1024.0 * 1024.0))
                else String.format(Locale.US, "%.1f MB", it / (1024.0 * 1024.0))
            }
            h.b.drSub.text = when {
                item.isSharedDrive -> "Shared Drive"
                item.isDir -> "Folder"
                else -> sizeTxt ?: "Video"
            }
            h.b.drIcon.setImageResource(
                when {
                    item.isSharedDrive -> R.drawable.ic_cloud
                    item.isDir -> R.drawable.ic_folder
                    else -> R.drawable.ic_play
                },
            )
            val tint = getIconTint(ctx, item.isDir)
            h.b.drIcon.imageTintList = ColorStateList.valueOf(tint)
            h.b.drIconBox.setCardBackgroundColor(ctx.getColor(if (item.isDir) R.color.accent_cyan_container else R.color.accent_crimson_container))
            h.b.root.setOnClickListener { onClick(item) }
            h.b.drMore.setOnClickListener { onMore(item, it) }
        }

        private fun getIconTint(ctx: Context, isDir: Boolean): Int =
            ctx.getColor(if (isDir) R.color.accent_cyan else R.color.playing_text)
    }
}
