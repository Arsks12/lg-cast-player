package com.lgcast.player

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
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
import com.lgcast.player.databinding.SheetFullPlayerBinding
import com.lgcast.player.databinding.SheetTvPickerBinding
import com.lgcast.player.databinding.SheetTvRemoteBinding
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: CastRepository

    private lateinit var episodeAdapter: EpisodeAdapter
    private lateinit var playlistAdapter: PlaylistAdapter

    private var pendingAppendM3u = false
    private var pendingPlayLocal = false
    private var isSeeking = false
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
        setSupportActionBar(binding.toolbar)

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
        setupListeners()
        observeFlows()

        repo.scanTvs()
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(exitReceiver) }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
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
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            if (force) {
                Toast.makeText(this, "Keep Alive active: Battery usage is already Unrestricted", Toast.LENGTH_SHORT).show()
            }
            return
        }
        val prefs = getSharedPreferences("lg_cast_prefs", Context.MODE_PRIVATE)
        if (!force && prefs.getBoolean("battery_prompt_asked", false)) return
        prefs.edit().putBoolean("battery_prompt_asked", true).apply()

        MaterialAlertDialogBuilder(this)
            .setTitle("Keep Alive in Background")
            .setMessage(
                "To keep streaming and DLNA server alive like Termux when screen is off or closed from Recents " +
                    "(stopping only when you tap 'Stop & Exit' in the notification), allow Unrestricted battery usage.",
            )
            .setPositiveButton("Allow Unrestricted") { _, _ ->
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
            .setNegativeButton("Later", null)
            .show()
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
        binding.recyclerEpisodes.layoutManager = LinearLayoutManager(this)
        binding.recyclerEpisodes.adapter = episodeAdapter

        playlistAdapter = PlaylistAdapter(
            onSelect = { tab ->
                repo.setViewPlaylist(tab.plId)
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            },
            onMore = { tab, anchor -> showPlaylistMenu(tab, anchor) },
        )
        binding.drawerPlaylists.layoutManager = LinearLayoutManager(this)
        binding.drawerPlaylists.adapter = playlistAdapter
    }

    private fun setupListeners() {
        binding.toolbar.setNavigationOnClickListener {
            binding.drawerLayout.openDrawer(GravityCompat.START)
        }
        binding.searchInput.doAfterTextChanged {
            refreshDisplayedEpisodes()
        }
        binding.btnAddUrl.setOnClickListener { showUrlDialog() }
        binding.btnAddFile.setOnClickListener {
            pendingPlayLocal = true
            openVideosLauncher.launch(arrayOf("video/*", "*/*"))
        }
        binding.btnOpenM3u.setOnClickListener {
            pendingAppendM3u = false
            openM3uLauncher.launch(arrayOf("*/*"))
        }
        binding.btnTvChip.setOnClickListener { showTvPickerSheet() }

        binding.drawerNewPl.setOnClickListener { repo.createNewPlaylist() }
        binding.drawerOpenM3u.setOnClickListener {
            pendingAppendM3u = false
            openM3uLauncher.launch(arrayOf("*/*"))
        }

        binding.miniPlayPause.setOnClickListener { repo.togglePlayPause() }
        binding.miniNext.setOnClickListener { repo.nextEpisode() }
        binding.miniPlayerCard.setOnClickListener { showFullPlayerSheet() }
    }

    private fun observeFlows() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    combine(repo.playlists, repo.viewPlId, repo.playingPlId, repo.playback) { tabs, viewId, playId, snap ->
                        Quad(tabs, viewId, playId, snap)
                    }.collect { (tabs, viewId, playId, snap) ->
                        val activeTab = tabs.firstOrNull { it.plId == viewId } ?: tabs.first()
                        binding.toolbar.title = activeTab.title
                        val cnt = activeTab.episodes.size
                        binding.toolbar.subtitle = "$cnt ${if (cnt == 1) "item" else "items"}"

                        binding.drawerPlsHdr.text = "PLAYLISTS (${tabs.size})"
                        playlistAdapter.submit(tabs, viewId, playId, snap.state)
                        refreshDisplayedEpisodes()
                        updateMiniAndFullPlayer(tabs, playId, snap)
                    }
                }
                launch {
                    repo.selectedDevice.collect { dev ->
                        binding.btnTvChip.text = dev?.friendlyName?.removePrefix("[LG] webOS TV ") ?: "Select TV"
                    }
                }
                launch {
                    repo.serverAddress.collect { addr ->
                        binding.drawerServerLbl.text = "DLNA Server: $addr • LG-Cast"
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
        val q = binding.searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
        val filtered = if (q.isEmpty()) tab.episodes else tab.episodes.filter { it.title.lowercase().contains(q) }
        val snap = repo.playback.value
        val isHere = repo.playingPlId.value == tab.plId
        episodeAdapter.submit(filtered, if (isHere) snap.currentIdx else -1)
        binding.emptyHint.visibility = if (tab.episodes.isEmpty()) View.VISIBLE else View.GONE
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
            binding.miniSub.text = "Tap any episode or open a URL/file"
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
                val sizeTxt = if (cachedSize != null) String.format(" • %.1f MB", cachedSize / (1024.0 * 1024.0)) else ""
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

    // ------------------------------------------------------------------ Menu
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.top_menu, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.action_tv -> { showTvPickerSheet(); true }
            R.id.action_save_m3u -> { triggerSaveM3u(); true }
            R.id.action_append_m3u -> {
                pendingAppendM3u = true
                openM3uLauncher.launch(arrayOf("*/*"))
                true
            }
            R.id.action_recent -> { showRecentDialog(); true }
            R.id.action_settings -> { showSettingsDialog(); true }
            R.id.action_battery -> { maybePromptBatteryOptimization(force = true); true }
            R.id.action_logs -> { showLogsDialog(); true }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // ------------------------------------------------------------------ Bottom Sheets & Dialogs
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

        if (repo.ssapStatus.value.state == SsapState.DISCONNECTED) {
            repo.pairOrReconnectSsap()
        }

        val statusJob = lifecycleScope.launch {
            repo.ssapStatus.collect { st ->
                b.trStatus.text = st.message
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
                b.trCcToggle.text = if (on) "DLNA CC: ON" else "DLNA CC: OFF"
            }
        }

        b.trPairBtn.setOnClickListener {
            val force = repo.ssapStatus.value.state == SsapState.PAIRED
            repo.pairOrReconnectSsap(forceRepair = force)
        }
        b.trCcToggle.setOnClickListener { repo.setSubtitles(!repo.subsOn.value) }
        b.trOpenBar.setOnClickListener { repo.sendTvButton("DOWN") }
        b.trCcKey.setOnClickListener { repo.sendTvButton("CC") }
        b.trAudioKey.setOnClickListener { repo.sendTvButton("SAP") }
        b.trInfoKey.setOnClickListener { repo.sendTvButton("INFO") }
        b.trMenuKey.setOnClickListener { repo.sendTvButton("MENU") }

        fun applyCapSize(sz: String) {
            repo.setSystemCaptionSize(sz) { msg ->
                runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
            }
        }
        b.trSizeSmall.setOnClickListener { applyCapSize("small") }
        b.trSizeStd.setOnClickListener { applyCapSize("standard") }
        b.trSizeLarge.setOnClickListener { applyCapSize("large") }

        b.trUp.setOnClickListener { repo.sendTvButton("UP") }
        b.trDown.setOnClickListener { repo.sendTvButton("DOWN") }
        b.trLeft.setOnClickListener { repo.sendTvButton("LEFT") }
        b.trRight.setOnClickListener { repo.sendTvButton("RIGHT") }
        b.trOk.setOnClickListener { repo.sendTvButton("ENTER") }
        b.trBack.setOnClickListener { repo.sendTvButton("BACK") }
        b.trExit.setOnClickListener { repo.sendTvButton("EXIT") }

        dlg.setOnDismissListener {
            statusJob.cancel()
            subJob.cancel()
        }
        dlg.show()
    }

    private fun showTvPickerSheet() {
        val dlg = BottomSheetDialog(this)
        val b = SheetTvPickerBinding.inflate(layoutInflater)
        dlg.setContentView(b.root)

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
                        val selected = repo.selectedDevice.value?.avTransportUrl == dev.avTransportUrl
                        text = if (selected) "✓  ${dev.friendlyName} (${dev.ip})" else "${dev.friendlyName} (${dev.ip})"
                        setBackgroundColor(getColor(if (selected) R.color.playing_row else R.color.bg_card))
                        setTextColor(getColor(R.color.fg_primary))
                        setOnClickListener {
                            repo.selectDevice(dev)
                            dlg.dismiss()
                        }
                    }
                    b.tvListContainer.addView(btn)
                }
            }
        }

        populate()
        val job = lifecycleScope.launch {
            repo.devices.collect { populate() }
        }
        b.tvScanBtn.setOnClickListener { repo.scanTvs() }
        b.tvManualIpBtn.setOnClickListener {
            dlg.dismiss()
            showManualIpDialog()
        }
        dlg.setOnDismissListener { job.cancel() }
        dlg.show()
    }

    private fun showManualIpDialog() {
        val input = EditText(this).apply {
            hint = "e.g. 10.200.200.16"
            setText(repo.settings.lastTvIp ?: "")
            setTextColor(getColor(R.color.fg_primary))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Connect by TV IP")
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                repo.connectByIp(input.text.toString())
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        val input = EditText(this).apply {
            hint = "05:30 or 1:12:00 or seconds"
            setText(MediaUtils.formatHms(repo.playback.value.relSec))
            setTextColor(getColor(R.color.fg_primary))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Jump to Timestamp")
            .setView(input)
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

    private fun showSettingsDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val connEt = v.findViewById<EditText>(R.id.set_conns)
        val chunkEt = v.findViewById<EditText>(R.id.set_chunk)
        val autoSw = v.findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.set_autoplay)
        connEt.setText(repo.settings.connections.toString())
        chunkEt.setText(repo.settings.chunkMb.toString())
        autoSw.isChecked = repo.settings.autoplay

        MaterialAlertDialogBuilder(this)
            .setTitle("Streaming & Playback Settings")
            .setView(v)
            .setPositiveButton("Apply") { _, _ ->
                val conns = connEt.text.toString().toIntOrNull() ?: 6
                val chunk = chunkEt.text.toString().toFloatOrNull() ?: 2.0f
                repo.updateSettings(conns, chunk, autoSw.isChecked)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showRecentDialog() {
        val recents = repo.settings.recentPlaylists
        if (recents.isEmpty()) {
            Toast.makeText(this, "No recent playlists yet", Toast.LENGTH_SHORT).show()
            return
        }
        val names = recents.map { it.title }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Recent Playlists")
            .setItems(names) { _, which ->
                val uri = Uri.parse(recents[which].uri)
                loadM3uUri(uri, append = false)
            }
            .show()
    }

    private fun showLogsDialog() {
        val text = repo.logs.value.joinToString("\n").ifEmpty { "No logs yet." }
        MaterialAlertDialogBuilder(this)
            .setTitle("Activity Log")
            .setMessage(text)
            .setPositiveButton("Close", null)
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
                1 -> {
                    val input = EditText(this).apply { setText(tab.title) }
                    MaterialAlertDialogBuilder(this)
                        .setTitle("Rename Playlist")
                        .setView(input)
                        .setPositiveButton("Save") { _, _ -> repo.renamePlaylist(tab.plId, input.text.toString()) }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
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
            h.title.text = ep.title
            h.title.setTextColor(ctx.getColor(if (active) R.color.playing_text else R.color.fg_primary))
            val src = if (ep.isLocal) "Local" else "Stream"
            val fmt = ep.ext.removePrefix(".").uppercase().ifEmpty { "MKV" }
            val savedSec = getSavedSec(ep.url)
            val resumeTxt = if (savedSec >= 10) " • Resume ${MediaUtils.formatHms(savedSec)}" else ""
            h.meta.text = "$src • $fmt$resumeTxt"
            h.card.setCardBackgroundColor(ctx.getColor(if (active) R.color.playing_row else R.color.bg_surface))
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
            h.count.text = "${tab.episodes.size} items"
            h.card.setCardBackgroundColor(ctx.getColor(if (isViewing) R.color.bg_input else R.color.bg_card))
            h.card.strokeWidth = if (isViewing) 2 else 0
            h.card.strokeColor = ctx.getColor(R.color.accent_crimson)
            h.itemView.setOnClickListener { onSelect(tab) }
            h.more.setOnClickListener { onMore(tab, it) }
        }
    }
}
