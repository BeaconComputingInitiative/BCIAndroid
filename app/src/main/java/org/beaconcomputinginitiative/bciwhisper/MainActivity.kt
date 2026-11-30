/*
 * BEACON COMPUTING INITIATIVE
 * BCIAndroid Main Interface
 * Developer Seal: CJB-DEV-2026
 * Integrity: SHA-256 emitted by Android CI for each committed revision.
 */

package org.beaconcomputinginitiative.bciwhisper

import android.Manifest
import android.app.Activity
import android.content.*
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.*
import org.beaconcomputinginitiative.bciwhisper.audio.AudioMonitorService
import org.beaconcomputinginitiative.bciwhisper.audio.ReconstructionMasteringEngine
import org.beaconcomputinginitiative.bciwhisper.broadcast.BroadcastConfig
import org.beaconcomputinginitiative.bciwhisper.broadcast.BroadcastPublisher
import org.beaconcomputinginitiative.bciwhisper.broadcast.PublisherCredentialStore
import org.beaconcomputinginitiative.bciwhisper.transcription.TranscriptionEngine
import org.beaconcomputinginitiative.bciwhisper.ui.Spectrum3DView
import java.util.Locale

class MainActivity : Activity() {
    private enum class Screen {
        MONITOR,
        RECORDINGS,
        TRANSCRIPTS,
        MASTERING
    }

    private enum class FontRole {
        BRAND,
        UI,
        DATA
    }

    private val bg = Color.rgb(8, 10, 12)
    private val panel = Color.rgb(17, 23, 27)
    private val cyan = Color.rgb(0, 216, 230)
    private val maroon = Color.rgb(122, 23, 51)
    private val primaryText = Color.rgb(232, 241, 243)
    private val muted = Color.rgb(141, 160, 166)

    private val prefs by lazy {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
    }

    private val brandTypeface by lazy {
        runCatching {
            resources.getFont(R.font.oxanium_semibold)
        }.getOrElse {
            Typeface.create("sans-serif", Typeface.BOLD)
        }
    }

    private val uiTypeface by lazy {
        runCatching {
            resources.getFont(R.font.rajdhani_medium)
        }.getOrElse {
            Typeface.create("sans-serif-condensed", Typeface.NORMAL)
        }
    }

    private val dataTypeface by lazy {
        runCatching {
            resources.getFont(R.font.jetbrains_mono_regular)
        }.getOrElse {
            Typeface.MONOSPACE
        }
    }

    private var audioService: AudioMonitorService? = null
    private var bound = false
    private val handler = Handler(Looper.getMainLooper())

    private var lastNetworkRefreshMs = 0L
    private var cachedNetworkSummary = "NETWORK • OFFLINE"
    private var cachedNetworkAvailable = false

    private lateinit var content: FrameLayout
    private lateinit var monitorTab: Button
    private lateinit var recordingsTab: Button
    private lateinit var transcriptsTab: Button
    private lateinit var masteringTab: Button

    private var stateText: TextView? = null
    private var permissionText: TextView? = null
    private var levelText: TextView? = null
    private var baselineText: TextView? = null
    private var baselineBar: ProgressBar? = null
    private var levelBar: ProgressBar? = null
    private var detectionText: TextView? = null
    private var spectrumView: Spectrum3DView? = null
    private var startButton: Button? = null
    private var stopButton: Button? = null
    private var phoneSourceButton: Button? = null
    private var bluetoothSourceButton: Button? = null
    private var sourceStatusText: TextView? = null
    private var pendingBluetoothSelection = false

    private var networkText: TextView? = null
    private var credentialStatusText: TextView? = null
    private var tokenEdit: EditText? = null
    private var broadcastStatusText: TextView? = null
    private var goLiveButton: Button? = null
    private var stopLiveButton: Button? = null
    private var openPlayerButton: Button? = null
    private var forgetPublisherButton: Button? = null

    private val transcriptionEngine by lazy { TranscriptionEngine(this) }
    private val masteringEngine by lazy { ReconstructionMasteringEngine() }
    private val publisherCredentials by lazy {
        PublisherCredentialStore(this)
    }

    private var publisherCredentialConfigured = false
    @Volatile private var transcriptionBusy = false
    @Volatile private var masteringBusy = false

    @Volatile
    private var heavyComputeOwner: String? = null

    @Volatile
    private var transcriptionPreloadStarted =
        false

    private var currentScreen = Screen.MONITOR

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(
            name: ComponentName?,
            binder: IBinder?
        ) {
            audioService =
                (binder as? AudioMonitorService.LocalBinder)?.service()
            bound = audioService != null
            renderSnapshot()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bound = false
            audioService = null
            renderSnapshot()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            renderSnapshot()
            handler.postDelayed(
                this,
                UI_POLL_MS
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = bg
        window.navigationBarColor = bg

        publisherCredentialConfigured =
            publisherCredentials.isConfigured()

        setContentView(buildShell())
        showScreen(Screen.MONITOR)
        maybeRequestMicrophonePermissionOnce()
        if (BuildConfig.DEBUG) offerUsbPublisherProvisioning()
    }

    /**
     * Debug-only USB provisioning. No intent extras, exported receiver or
     * shared-storage key file. Authorized ADB run-as writes the private file.
     * Import if and only if the operator approves a valid staged credential.
     */
    private fun offerUsbPublisherProvisioning() {
        if (!BuildConfig.DEBUG) return
        val staged = java.io.File(noBackupFilesDir, "bci-publisher-import.once")
        if (!staged.exists()) return
        val token = try {
            if (!staged.isFile || staged.length() !in 1L..4096L) null
            else staged.inputStream().use { input ->
                val buffer = ByteArray(4097)
                var offset = 0
                while (offset < buffer.size) {
                    val count = input.read(buffer, offset, buffer.size - offset)
                    if (count < 0) break
                    offset += count
                }
                val value = if (offset <= 4096) String(buffer, 0, offset, Charsets.UTF_8).trim() else ""
                buffer.fill(0)
                value.takeIf { it.isNotEmpty() && it.all { ch -> ch.code in 33..126 } }
            }
        } catch (_: Exception) {
            null
        }
        // Never retain a plaintext staging file while waiting for approval.
        if (!staged.delete() || token == null) {
            Toast.makeText(this, "USB credential import rejected. Retry from your workstation.", Toast.LENGTH_LONG).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("BCI • USB publisher provisioning")
            .setMessage("Import the credential staged by your authorized USB workstation into Android Keystore? This will replace the stored publisher key. Broadcasting will not start.")
            .setPositiveButton("IMPORT KEY") { _, _ ->
                val saved = runCatching {
                    publisherCredentials.save(token)
                    publisherCredentials.read() == token
                }.getOrDefault(false)
                publisherCredentialConfigured = publisherCredentials.isConfigured()
                tokenEdit?.text?.clear()
                renderPublisherCredentialState()
                renderSnapshot()
                Toast.makeText(this, if (saved) "Publisher key secured by Android Keystore." else "Publisher key import failed.", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("CANCEL", null)
            .setCancelable(false)
            .show()
    }

    override fun onStart() {
        super.onStart()
        bindAudioService()
        handler.post(poll)
    }

    override fun onResume() {
        super.onResume()

        if (
            currentScreen ==
            Screen.MONITOR
        ) {
            spectrumView
                ?.onResume()
        }

        publisherCredentialConfigured =
            publisherCredentials.isConfigured()
        renderSnapshot()
    }

    override fun onPause() {
        stopLocalLocation()
        localLocationText?.text = "Location not requested • local only"
        spectrumView
            ?.onPause()

        super.onPause()
    }

    override fun onStop() {
        handler.removeCallbacks(poll)

        if (bound) {
            unbindService(connection)
            bound = false
        }

        audioService = null
        super.onStop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(
            requestCode,
            permissions,
            grantResults
        )

        if (requestCode == REQUEST_LOCAL_LOCATION) {
            localLocationText?.text = if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                "Permission granted • tap GET LOCATION to request a fix"
            } else {
                "Location permission denied • broadcasting unaffected"
            }
            return
        }

        if (requestCode == REQUEST_MICROPHONE) {
            renderSnapshot()

            if (!hasMicrophonePermission()) {
                Toast.makeText(
                    this,
                    "Microphone access was not enabled. " +
                        "BCIWhisper will not ask again automatically.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        if (requestCode == REQUEST_BLUETOOTH_CONNECT) {
            if (hasBluetoothPermission() && pendingBluetoothSelection) {
                selectInputSource(AudioMonitorService.INPUT_SOURCE_BLUETOOTH)
            } else if (!hasBluetoothPermission()) {
                Toast.makeText(
                    this,
                    "Nearby devices access was not enabled. BCIWhisper will not ask again automatically.",
                    Toast.LENGTH_LONG
                ).show()
            }
            pendingBluetoothSelection = false
            renderInputSourceControls()
        }
    }

    private fun preloadTranscriptionEngine() {
        synchronized(
            this
        ) {
            if (
                transcriptionPreloadStarted
            ) {
                return
            }

            transcriptionPreloadStarted =
                true
        }

        Thread({
            runCatching {
                Process.setThreadPriority(
                    Process.THREAD_PRIORITY_BACKGROUND
                )
            }

            runCatching {
                transcriptionEngine.preload()
            }
        }, "BCI-WhisperWarmup").apply {
            priority =
                Thread.MIN_PRIORITY
        }.start()
    }

    private fun hasBluetoothPermission(): Boolean =
        Build.VERSION.SDK_INT < 31 ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestBluetoothSource() {
        if (Build.VERSION.SDK_INT < 31 || hasBluetoothPermission()) {
            selectInputSource(AudioMonitorService.INPUT_SOURCE_BLUETOOTH)
            return
        }

        if (prefs.getBoolean(KEY_BLUETOOTH_PROMPTED, false)) {
            Toast.makeText(
                this,
                "Enable Nearby devices for BCIWhisper in App permissions.",
                Toast.LENGTH_LONG
            ).show()
            openAppPermissionSettings()
            return
        }

        pendingBluetoothSelection = true
        prefs.edit().putBoolean(KEY_BLUETOOTH_PROMPTED, true).apply()
        requestPermissions(
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
            REQUEST_BLUETOOTH_CONNECT
        )
    }

    private fun selectedInputSource(): String =
        prefs.getString(KEY_INPUT_SOURCE, AudioMonitorService.INPUT_SOURCE_PHONE)
            ?.takeIf {
                it == AudioMonitorService.INPUT_SOURCE_PHONE ||
                    it == AudioMonitorService.INPUT_SOURCE_BLUETOOTH
            }
            ?: AudioMonitorService.INPUT_SOURCE_PHONE

    private fun selectInputSource(source: String) {
        if (audioService?.snapshot()?.running == true) {
            Toast.makeText(
                this,
                "Stop monitoring before changing the microphone source.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        prefs.edit().putString(KEY_INPUT_SOURCE, source).apply()
        renderInputSourceControls()
    }

    private fun renderInputSourceControls(
        runningOverride: Boolean? = null
    ) {
        val selected = selectedInputSource()
        val running =
            runningOverride
                ?: (audioService?.snapshot()?.running == true)

        updateEnabled(
            phoneSourceButton,
            !running &&
                selected !=
                AudioMonitorService.INPUT_SOURCE_PHONE
        )

        updateEnabled(
            bluetoothSourceButton,
            !running &&
                selected !=
                AudioMonitorService.INPUT_SOURCE_BLUETOOTH
        )

        updateText(
            sourceStatusText,
            when (selected) {
                AudioMonitorService.INPUT_SOURCE_BLUETOOTH ->
                    if (hasBluetoothPermission()) {
                        "BLUETOOTH HEADSET MIC selected"
                    } else {
                        "BLUETOOTH selected • Nearby devices permission required"
                    }

                else ->
                    "PHONE MICROPHONE selected"
            }
        )
    }

    private fun hasMicrophonePermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun maybeRequestMicrophonePermissionOnce() {
        if (hasMicrophonePermission()) return

        val alreadyPrompted =
            prefs.getBoolean(KEY_MICROPHONE_PROMPTED, false)

        if (alreadyPrompted) return

        prefs.edit()
            .putBoolean(KEY_MICROPHONE_PROMPTED, true)
            .apply()

        requestPermissions(
            arrayOf(Manifest.permission.RECORD_AUDIO),
            REQUEST_MICROPHONE
        )
    }

    private fun openAppPermissionSettings() {
        startActivity(
            Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")
            )
        )
    }

    private fun bindAudioService() {
        if (!bound) {
            bindService(
                Intent(this, AudioMonitorService::class.java),
                connection,
                BIND_AUTO_CREATE
            )
        }
    }

    private fun startMonitor() {
        if (!hasMicrophonePermission()) {
            Toast.makeText(
                this,
                "Microphone permission is required. " +
                    "Enable it in App permissions.",
                Toast.LENGTH_LONG
            ).show()

            openAppPermissionSettings()
            return
        }

        startForegroundService(
            Intent(this, AudioMonitorService::class.java)
                .setAction(AudioMonitorService.ACTION_START)
                .putExtra(
                    AudioMonitorService.EXTRA_INPUT_SOURCE,
                    selectedInputSource()
                )
        )

        bindAudioService()
    }

    private fun stopMonitor() {
        startService(
            Intent(this, AudioMonitorService::class.java)
                .setAction(AudioMonitorService.ACTION_STOP)
        )
    }

    private fun goLive() {
        if (!hasMicrophonePermission()) {
            openAppPermissionSettings()
            return
        }

        if (!isNetworkAvailable()) {
            Toast.makeText(
                this,
                "No active network connection.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        val enteredCredential =
            tokenEdit
                ?.text
                ?.toString()
                ?.trim()
                .orEmpty()

        if (enteredCredential.isNotBlank()) {
            val stored =
                runCatching {
                    publisherCredentials.save(
                        enteredCredential
                    )
                }

            if (stored.isFailure) {
                Toast.makeText(
                    this,
                    "Unable to secure the publisher key.",
                    Toast.LENGTH_LONG
                ).show()
                return
            }

            publisherCredentialConfigured = true
            tokenEdit?.text?.clear()
        }

        if (!publisherCredentialConfigured) {
            Toast.makeText(
                this,
                "Enter the BCI publisher key once. Android Keystore will protect it on this device.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        startForegroundService(
            Intent(
                this,
                AudioMonitorService::class.java
            )
                .setAction(
                    AudioMonitorService.ACTION_GO_LIVE
                )
                .putExtra(
                    AudioMonitorService.EXTRA_INPUT_SOURCE,
                    selectedInputSource()
                )
        )

        bindAudioService()
        renderPublisherCredentialState()
    }

    private fun openLivePlayer() {
        startActivity(
            Intent(
                Intent.ACTION_VIEW,
                Uri.parse(
                    BroadcastConfig.PUBLIC_PLAYER_URL
                )
            )
        )
    }

    private fun forgetPublisherCredential() {
        stopLive()
        publisherCredentials.clear()
        publisherCredentialConfigured = false
        tokenEdit?.text?.clear()
        renderPublisherCredentialState()

        Toast.makeText(
            this,
            "BCI publisher key removed from this device.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun hasPublisherCredentialForLive(): Boolean =
        publisherCredentialConfigured ||
            !tokenEdit
                ?.text
                ?.toString()
                ?.trim()
                .isNullOrEmpty()

    private fun renderPublisherCredentialState() {
        credentialStatusText?.text =
            if (publisherCredentialConfigured) {
                "PUBLISHER KEY • secured by Android Keystore"
            } else {
                "PUBLISHER KEY • not configured"
            }

        tokenEdit?.hint =
            if (publisherCredentialConfigured) {
                "Leave blank to use the stored key"
            } else {
                "Enter publisher key once"
            }

        forgetPublisherButton?.isEnabled =
            publisherCredentialConfigured
    }

    private fun stopLive() {
        startService(
            Intent(this, AudioMonitorService::class.java)
                .setAction(AudioMonitorService.ACTION_STOP_LIVE)
        )
    }

    private fun buildShell(): LinearLayout {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(20),
                dp(16),
                dp(20),
                dp(12)
            )
            setBackgroundColor(bg)
        }

        header.addView(
            TextView(this).apply {
                text = "BCIWhisper"
                textSize = 28f
                setTextColor(cyan)
                typeface = brandTypeface
            }
        )

        header.addView(
            TextView(this).apply {
                text = "BEACON COMPUTING INITIATIVE"
                textSize = 11f
                setTextColor(primaryText)
                typeface = brandTypeface
                letterSpacing = 0.05f
            }
        )

        header.addView(
            TextView(this).apply {
                text = "ANDROID • v6.0 • ALPHA 20"
                textSize = 10f
                setTextColor(muted)
                typeface = uiTypeface
                setPadding(0, dp(2), 0, 0)
            }
        )

        root.addView(header)

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), 0, dp(12), dp(10))
            setBackgroundColor(bg)
        }

        monitorTab = tabButton("MONITOR", Screen.MONITOR)
        recordingsTab =
            tabButton("RECORDINGS", Screen.RECORDINGS)
        transcriptsTab =
            tabButton("TRANSCRIPTS", Screen.TRANSCRIPTS)
        masteringTab =
            tabButton("MASTERING", Screen.MASTERING)

        listOf(
            monitorTab,
            recordingsTab,
            transcriptsTab,
            masteringTab
        ).forEach {
            tabs.addView(
                it,
                LinearLayout.LayoutParams(
                    0,
                    dp(44),
                    1f
                ).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
            )
        }

        root.addView(tabs)

        content = FrameLayout(this).apply {
            setBackgroundColor(bg)
        }

        root.addView(
            content,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        )

        return root
    }

    private fun tabButton(
        label: String,
        screen: Screen
    ) = Button(this).apply {
        text = label
        textSize = 9.5f
        isAllCaps = false
        setTextColor(primaryText)
        typeface = uiTypeface
        setBackgroundColor(panel)
        setPadding(dp(2), 0, dp(2), 0)
        setOnClickListener {
            showScreen(screen)
        }
    }

    private fun showScreen(screen: Screen) {
        currentScreen = screen
        content.removeAllViews()

        if (
            screen !=
            Screen.MONITOR
        ) {
            spectrumView =
                null
        }

        listOf(
            monitorTab to Screen.MONITOR,
            recordingsTab to Screen.RECORDINGS,
            transcriptsTab to Screen.TRANSCRIPTS,
            masteringTab to Screen.MASTERING
        ).forEach { (button, target) ->
            button.setTextColor(
                if (target == screen) cyan else muted
            )
            button.setBackgroundColor(
                if (target == screen) {
                    Color.rgb(22, 42, 48)
                } else {
                    panel
                }
            )
        }

        val view = when (screen) {
            Screen.MONITOR ->
                buildMonitorScreen()

            Screen.RECORDINGS ->
                buildRecordingsScreen()

            Screen.TRANSCRIPTS ->
                buildTranscriptsScreen()

            Screen.MASTERING ->
                buildMasteringScreen()
        }

        content.addView(
            view,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        renderSnapshot()
    }

    private var localLocationText: TextView? = null
    private var localLocationListener: LocationListener? = null
    private val localLocationHandler = Handler(Looper.getMainLooper())
    private val localLocationTimeout = Runnable {
        stopLocalLocation()
        localLocationText?.text = "Location unavailable • no fix within 15 seconds"
    }

    private fun stopLocalLocation() {
        localLocationHandler.removeCallbacks(localLocationTimeout)
        val listener = localLocationListener
        localLocationListener = null
        if (listener != null) {
            runCatching {
                (getSystemService(LOCATION_SERVICE) as LocationManager).removeUpdates(listener)
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun requestLocalLocation() {
        stopLocalLocation()
        // Request if and only if the foreground operator taps the control.
        // Coarse permission only; never publish, persist or attach to captions.
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION), REQUEST_LOCAL_LOCATION)
            return
        }
        val manager = getSystemService(LOCATION_SERVICE) as LocationManager
        val provider = LocationManager.NETWORK_PROVIDER
        if (!runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)) {
            localLocationText?.text = "Approximate location provider unavailable • check Android location settings"
            return
        }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (localLocationListener !== this) return
                stopLocalLocation()
                localLocationText?.text = String.format(
                    Locale.US,
                    "Approximate location • %.2f°, %.2f° • accuracy ~%.0f m • local only",
                    location.latitude, location.longitude, location.accuracy
                )
            }
            override fun onProviderDisabled(provider: String) {
                if (localLocationListener !== this) return
                stopLocalLocation()
                localLocationText?.text = "Location provider disabled"
            }
            override fun onProviderEnabled(provider: String) {}
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        localLocationListener = listener
        localLocationText?.text = "Requesting approximate location • local only"
        try {
            manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
            localLocationHandler.postDelayed(localLocationTimeout, 15_000L)
        } catch (_: Exception) {
            stopLocalLocation()
            localLocationText?.text = "Location request unavailable"
        }
    }

    private fun buildMonitorScreen(): ScrollView {
        stopLocalLocation()
        localLocationText = null
        stateText = null
        permissionText = null
        levelText = null
        baselineText = null
        baselineBar = null
        levelBar = null
        detectionText = null
        phoneSourceButton = null
        bluetoothSourceButton = null
        sourceStatusText = null
        startButton = null
        stopButton = null
        networkText = null
        credentialStatusText = null
        tokenEdit = null
        broadcastStatusText = null
        goLiveButton = null
        stopLiveButton = null
        openPlayerButton = null
        forgetPublisherButton = null

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(bg)
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(18),
                dp(8),
                dp(18),
                dp(30)
            )
        }

        body.addView(sectionLabel("MICROPHONE"))

        val statusCard = card()

        stateText = textView(
            "Boundary stopped",
            16f,
            primaryText,
            role = FontRole.UI,
            bold = true
        )
        statusCard.addView(stateText)

        permissionText = textView(
            "Microphone access is used only for local audio " +
                "analysis while monitoring is active.",
            12f,
            muted
        ).apply {
            setPadding(0, dp(8), 0, 0)
        }
        statusCard.addView(permissionText)

        body.addView(statusCard)

        body.addView(
            sectionLabel("AUDIO SOURCE").apply {
                setPadding(0, dp(20), 0, dp(8))
            }
        )

        val sourceCard = card()
        sourceStatusText = textView(
            "PHONE MICROPHONE selected",
            13f,
            primaryText,
            role = FontRole.DATA
        )
        sourceCard.addView(sourceStatusText)
        sourceCard.addView(
            textView(
                "Bluetooth source uses the microphone in a paired headset or earbuds through the HFP/SCO communication path. No Bluetooth scanning or location access is used.",
                11f,
                muted
            ).apply { setPadding(0, dp(8), 0, 0) }
        )

        val sourceControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }

        phoneSourceButton = Button(this).apply {
            text = "PHONE MIC"
            typeface = uiTypeface
            setTextColor(primaryText)
            setBackgroundColor(panel)
            setOnClickListener {
                selectInputSource(AudioMonitorService.INPUT_SOURCE_PHONE)
            }
        }

        bluetoothSourceButton = Button(this).apply {
            text = "BLUETOOTH MIC"
            typeface = uiTypeface
            setTextColor(primaryText)
            setBackgroundColor(maroon)
            setOnClickListener { requestBluetoothSource() }
        }

        sourceControls.addView(
            phoneSourceButton,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(0, 0, dp(6), 0)
            }
        )
        sourceControls.addView(
            bluetoothSourceButton,
            LinearLayout.LayoutParams(0, dp(48), 1f).apply {
                setMargins(dp(6), 0, 0, 0)
            }
        )
        sourceCard.addView(sourceControls)
        body.addView(sourceCard)
        renderInputSourceControls()

        body.addView(
            sectionLabel("LIVE LEVEL").apply {
                setPadding(0, dp(20), 0, dp(8))
            }
        )

        val signalCard = card()

        levelText = textView(
            "RMS -120.0 dBFS   •   PEAK -120.0 dBFS",
            15f,
            primaryText,
            role = FontRole.DATA
        )
        signalCard.addView(levelText)

        levelBar = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 600
            progress = 0
        }

        signalCard.addView(
            levelBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(18)
            ).apply {
                setMargins(0, dp(10), 0, 0)
            }
        )

        body.addView(signalCard)

        body.addView(
            sectionLabel("3D SPECTRUM").apply {
                setPadding(0, dp(20), 0, dp(8))
            }
        )

        val spectrumCard = card().apply {
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }

        spectrumView = Spectrum3DView(this).apply {
            minimumHeight = dp(250)
        }

        spectrumCard.addView(
            spectrumView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(280)
            )
        )

        body.addView(spectrumCard)

        body.addView(
            textView(
                "Perspective waterfall • adaptive lock band • smoothed 40-band spectrum",
                10f,
                muted,
                role = FontRole.DATA
            ).apply {
                setPadding(dp(4), dp(6), 0, 0)
            }
        )

        body.addView(
            sectionLabel("ROOM BASELINE").apply {
                setPadding(0, dp(20), 0, dp(8))
            }
        )

        val baselineCard = card()

        baselineText = textView(
            "Baseline 0.0 / 60.0 s",
            15f,
            primaryText,
            role = FontRole.DATA
        )
        baselineCard.addView(baselineText)

        baselineBar = ProgressBar(
            this,
            null,
            android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 600
            progress = 0
        }

        baselineCard.addView(
            baselineBar,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(18)
            ).apply {
                setMargins(0, dp(10), 0, dp(8))
            }
        )

        baselineCard.addView(
            textView(
                "The 60-second baseline runs without blocking " +
                    "the interface. Level is reported in dBFS (digital full-scale), " +
                    "not acoustic dB SPL unless the specific microphone is calibrated.",
                12f,
                muted
            )
        )

        body.addView(baselineCard)

        body.addView(
            sectionLabel("DETECTION").apply {
                setPadding(0, dp(20), 0, dp(8))
            }
        )

        val detectionCard = card()
        detectionText = textView(
            "Waiting for baseline…",
            13f,
            primaryText,
            role = FontRole.DATA
        )
        detectionCard.addView(detectionText)
        detectionCard.addView(
            textView(
                "Two consecutive threshold crossings acquire the event. " +
                    "Once recording starts, the 5-second release grace follows " +
                    "signal continuity. Only events with at least 15 seconds " +
                    "of confirmed signal are retained.",
                11f,
                muted
            ).apply {
                setPadding(0, dp(8), 0, 0)
            }
        )
        body.addView(detectionCard)

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(
                0,
                dp(22),
                0,
                dp(6)
            )
        }

        startButton = Button(this).apply {
            text = "START MONITOR"
            setTextColor(Color.WHITE)
            typeface = uiTypeface
            setBackgroundColor(maroon)
            setOnClickListener {
                startMonitor()
            }
        }

        stopButton = Button(this).apply {
            text = "STOP"
            setTextColor(primaryText)
            typeface = uiTypeface
            setBackgroundColor(panel)
            isEnabled = false
            setOnClickListener {
                stopMonitor()
            }
        }

        controls.addView(
            startButton,
            LinearLayout.LayoutParams(
                0,
                dp(52),
                2f
            ).apply {
                setMargins(0, 0, dp(6), 0)
            }
        )

        controls.addView(
            stopButton,
            LinearLayout.LayoutParams(
                0,
                dp(52),
                1f
            ).apply {
                setMargins(dp(6), 0, 0, 0)
            }
        )

        body.addView(controls)

        body.addView(
            sectionLabel("BROADCAST").apply {
                setPadding(0, dp(22), 0, dp(8))
            }
        )

        val broadcastCard = card()

        networkText = textView(
            networkSummary(),
            12f,
            muted
        )
        broadcastCard.addView(networkText)

        localLocationText = textView("Location not requested • local only", 12f, muted)
        broadcastCard.addView(localLocationText)
        broadcastCard.addView(Button(this).apply {
            text = "GET APPROXIMATE LOCATION"
            setTextColor(primaryText)
            typeface = uiTypeface
            setBackgroundColor(panel)
            setOnClickListener { requestLocalLocation() }
        })

        broadcastStatusText = textView(
            "OFFLINE",
            14f,
            primaryText,
            role = FontRole.DATA
        ).apply {
            setPadding(0, dp(8), 0, dp(10))
        }
        broadcastCard.addView(broadcastStatusText)

        broadcastCard.addView(
            textView(
                "BCI LIVE PLAYER",
                11f,
                maroon,
                role = FontRole.BRAND
            )
        )

        broadcastCard.addView(
            textView(
                BroadcastConfig.PUBLIC_PLAYER_URL,
                12f,
                cyan,
                role = FontRole.DATA
            ).apply {
                setPadding(0, dp(4), 0, dp(8))
            }
        )

        broadcastCard.addView(
            textView(
                "Public player receives live MP3 audio plus rolling whisper.cpp captions. " +
                    "Caption processing is isolated from the Oboe capture callback.",
                11f,
                muted
            ).apply {
                setPadding(0, 0, 0, dp(8))
            }
        )

        openPlayerButton = Button(this).apply {
            text = "OPEN PUBLIC PLAYER"
            setTextColor(primaryText)
            typeface = uiTypeface
            setBackgroundColor(panel)
            setOnClickListener {
                openLivePlayer()
            }
        }
        broadcastCard.addView(openPlayerButton)

        broadcastCard.addView(
            textView(
                "PUBLISH ENDPOINT",
                11f,
                maroon,
                role = FontRole.BRAND
            ).apply {
                setPadding(0, dp(12), 0, 0)
            }
        )

        broadcastCard.addView(
            textView(
                BroadcastConfig.PUBLISH_URL,
                10f,
                muted,
                role = FontRole.DATA
            )
        )

        credentialStatusText = textView(
            "",
            11f,
            muted,
            role = FontRole.DATA
        ).apply {
            setPadding(0, dp(12), 0, 0)
        }
        broadcastCard.addView(
            credentialStatusText
        )

        tokenEdit = EditText(this).apply {
            setHintTextColor(muted)
            setTextColor(primaryText)
            typeface = dataTypeface
            setSingleLine(true)
            inputType =
                InputType.TYPE_CLASS_TEXT or
                    InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(
                dp(8),
                dp(8),
                dp(8),
                dp(8)
            )
        }
        broadcastCard.addView(tokenEdit)

        forgetPublisherButton = Button(this).apply {
            text = "FORGET PUBLISHER KEY"
            setTextColor(primaryText)
            typeface = uiTypeface
            setBackgroundColor(panel)
            isEnabled = false
            setOnClickListener {
                forgetPublisherCredential()
            }
        }
        broadcastCard.addView(
            forgetPublisherButton
        )

        renderPublisherCredentialState()

        val broadcastControls =
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(14), 0, 0)
            }

        goLiveButton = Button(this).apply {
            text = "GO LIVE"
            setTextColor(Color.WHITE)
            typeface = uiTypeface
            setBackgroundColor(maroon)
            setOnClickListener {
                goLive()
            }
        }

        stopLiveButton = Button(this).apply {
            text = "STOP LIVE"
            setTextColor(primaryText)
            typeface = uiTypeface
            setBackgroundColor(panel)
            isEnabled = false
            setOnClickListener {
                stopLive()
            }
        }

        broadcastControls.addView(
            goLiveButton,
            LinearLayout.LayoutParams(
                0,
                dp(50),
                1f
            ).apply {
                setMargins(0, 0, dp(6), 0)
            }
        )

        broadcastControls.addView(
            stopLiveButton,
            LinearLayout.LayoutParams(
                0,
                dp(50),
                1f
            ).apply {
                setMargins(dp(6), 0, 0, 0)
            }
        )

        broadcastCard.addView(broadcastControls)

        broadcastCard.addView(
            textView(
                "Mobile data works because the phone publishes " +
                    "outbound to a public WSS gateway. No inbound " +
                    "port or carrier port-forwarding is required. " +
                    "The current mobile uplink is PCM16 mono at " +
                    "about 0.71 Mbit/s before gateway MP3 transcode.",
                11f,
                muted
            ).apply {
                setPadding(0, dp(12), 0, 0)
            }
        )

        body.addView(broadcastCard)

        body.addView(
            sectionLabel("ANDROID PORT STATUS").apply {
                setPadding(0, dp(22), 0, dp(8))
            }
        )

        val portCard = card()

        portCard.addView(
            textView(
                "✓ Oboe native low-latency microphone boundary\n" +
                    "✓ OpenGL ES GPU spectrum/waterfall renderer\n" +
                    "✓ Built-in mic capability probe + preferred-device routing\n" +
                    "✓ Bluetooth communication-device routing\n" +
                    "✓ Low-signal detector tuned to 4 dB RMS SNR / 3 dB spectral excess\n" +
                    "✓ AGC / noise suppression / echo-cancel disable attempts for measurement integrity\n" +
                    "✓ Foreground microphone service\n" +
                    "✓ One-time microphone permission request\n" +
                    "✓ Secure outbound WSS broadcast publisher\n" +
                    "✓ Cellular/Wi-Fi network awareness\n" +
                    "✓ 44.1 kHz mono PCM16 capture\n" +
                    "✓ Bounded 15-second circular ring\n" +
                    "✓ Live RMS / peak telemetry\n" +
                    "✓ 60-second baseline clock\n" +
                    "✓ Baseline-relative detector and lock lifecycle\n" +
                    "✓ 5-second release grace\n" +
                    "✓ 15-second retained-event rule\n" +
                    "✓ Raw + isolated WAV event recording\n" +
                    "✓ App-private recording library\n" +
                    "✓ Adaptive spectral lock with locked-band continuity\n" +
                    "✓ Voice-aware isolated recording with hum rejection + clarity guards\n" +
                    "✓ Non-destructive activity timeline for dead-air intelligence\n" +
                    "✓ Dead-air-aware local transcription planning\n" +
                    "✓ Neutral local speaker-turn labeling\n" +
                    "✓ Exclusive compute mode when real-time capture is idle\n" +
                    "○ Full desktop reconstruction parity still being validated",
                13f,
                primaryText
            )
        )

        body.addView(portCard)

        body.addView(
            textView(
                "Observe accurately. Preserve faithfully. " +
                    "Analyze transparently. Communicate securely. " +
                    "Act deliberately.",
                11f,
                muted
            ).apply {
                setPadding(0, dp(28), 0, 0)
            }
        )

        body.addView(
            textView(
                "CJB-DEV-2026",
                10f,
                maroon,
                role = FontRole.DATA
            ).apply {
                setPadding(0, dp(8), 0, 0)
            }
        )

        scroll.addView(body)
        return scroll
    }

    private fun buildRecordingsScreen(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(30))
        }

        body.addView(sectionLabel("RECORDINGS"))

        val entries = audioService?.recordings().orEmpty()

        val summary = card()
        summary.addView(
            textView(
                if (entries.isEmpty()) {
                    "No retained recordings yet."
                } else {
                    "${entries.size} retained event(s)"
                },
                16f,
                primaryText,
                bold = true
            )
        )
        summary.addView(
            textView(
                "Events shorter than 15 seconds of confirmed signal are " +
                    "discarded automatically. Saved events preserve both raw " +
                    "capture and a non-destructive mobile isolated derivative.",
                11f,
                muted
            ).apply {
                setPadding(0, dp(8), 0, 0)
            }
        )

        val refresh = Button(this).apply {
            text = "REFRESH"
            typeface = uiTypeface
            setTextColor(primaryText)
            setBackgroundColor(panel)
            setOnClickListener {
                showScreen(Screen.RECORDINGS)
            }
        }
        summary.addView(
            refresh,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(46)
            ).apply {
                setMargins(0, dp(12), 0, 0)
            }
        )
        body.addView(summary)

        entries.forEach { entry ->
            val eventCard = card().apply {
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }

            eventCard.addView(
                textView(
                    entry.baseName,
                    13f,
                    cyan,
                    role = FontRole.DATA
                )
            )

            val mb = entry.totalBytes / (1024.0 * 1024.0)
            eventCard.addView(
                textView(
                    String.format(
                        Locale.US,
                        "RAW %s  •  ISOLATED %s  •  %.2f MB",
                        if (entry.rawFile != null) "✓" else "—",
                        if (entry.isolatedFile != null) "✓" else "—",
                        mb
                    ),
                    11f,
                    muted,
                    role = FontRole.DATA
                ).apply {
                    setPadding(0, dp(6), 0, 0)
                }
            )

            entry.isolatedFile?.let { isolated ->
                val master = Button(this).apply {
                    text = "RECONSTRUCT + MASTER"
                    typeface = uiTypeface
                    setTextColor(primaryText)
                    setBackgroundColor(panel)
                    isEnabled = !masteringBusy
                    setOnClickListener {
                        startMastering(isolated)
                    }
                }
                eventCard.addView(
                    master,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(46)
                    ).apply {
                        setMargins(0, dp(12), 0, 0)
                    }
                )

                val transcribe = Button(this).apply {
                    text = "TRANSCRIBE ISOLATED"
                    typeface = uiTypeface
                    setTextColor(Color.WHITE)
                    setBackgroundColor(maroon)
                    isEnabled = !transcriptionBusy
                    setOnClickListener {
                        startTranscription(isolated)
                    }
                }
                eventCard.addView(
                    transcribe,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(46)
                    ).apply {
                        setMargins(0, dp(12), 0, 0)
                    }
                )
            }

            body.addView(
                eventCard,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(10), 0, 0)
                }
            )
        }

        scroll.addView(body)
        return scroll
    }

    private fun startMastering(source: java.io.File) {
        if (masteringBusy) return

        if (!acquireHeavyCompute("mastering")) {
            Toast.makeText(
                this,
                "Finish the current mastering/transcription job first. Monitoring continues independently.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        masteringBusy = true

        Toast.makeText(
            this,
            "Reconstructing and mastering locally…",
            Toast.LENGTH_SHORT
        ).show()

        Thread({
            val result = runCatching {
                masteringEngine.process(source)
            }

            runOnUiThread {
                masteringBusy = false
                releaseHeavyCompute(
                    "mastering"
                )

                result.onSuccess {
                    Toast.makeText(
                        this,
                        String.format(
                            Locale.US,
                            "Mastered • RMS %.1f dBFS • peak %.1f dBFS",
                            it.outputRmsDbfs,
                            it.outputPeakDbfs
                        ),
                        Toast.LENGTH_LONG
                    ).show()

                    showScreen(Screen.MASTERING)
                }.onFailure {
                    Toast.makeText(
                        this,
                        "Mastering failed: ${it.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, "BCI-MobileMastering").apply {
            priority =
                Thread.MIN_PRIORITY
        }.start()
    }

    private fun buildMasteringScreen(): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(30))
        }

        body.addView(sectionLabel("MASTERING"))

        val directory =
            audioService?.recordings()
                ?.firstOrNull()
                ?.rawFile
                ?.parentFile

        val mastered =
            directory
                ?.listFiles { file ->
                    file.isFile &&
                        file.name.endsWith("_mastered.wav")
                }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()

        val summary = card()
        summary.addView(
            textView(
                if (masteringBusy) {
                    "Reconstruction / mastering is running…"
                } else if (mastered.isEmpty()) {
                    "No mastered derivatives yet."
                } else {
                    "${mastered.size} mastered derivative(s)"
                },
                16f,
                primaryText,
                bold = true
            )
        )

        summary.addView(
            textView(
                "Mobile reconstruction uses 2048-point STFT/Wiener suppression " +
                    "with harmonic protection. Mastering applies conservative " +
                    "clarity EQ, gain control, and a -1 dBFS ceiling. Original " +
                    "raw and isolated recordings are never overwritten.",
                11f,
                muted
            ).apply {
                setPadding(0, dp(8), 0, 0)
            }
        )

        summary.addView(
            textView(
                "The desktop -14 LUFS / true-peak target is not claimed here yet. " +
                    "Alpha 6 uses deterministic RMS normalization as a mobile " +
                    "pre-release stage until EBU R128 and oversampled true-peak " +
                    "validation are completed.",
                11f,
                maroon
            ).apply {
                setPadding(0, dp(10), 0, 0)
            }
        )

        body.addView(summary)

        mastered.forEach { file ->
            val c = card()
            c.addView(
                textView(
                    file.name,
                    12f,
                    cyan,
                    role = FontRole.DATA
                )
            )
            c.addView(
                textView(
                    String.format(
                        Locale.US,
                        "%.2f MB",
                        file.length() / (1024.0 * 1024.0)
                    ),
                    11f,
                    muted,
                    role = FontRole.DATA
                ).apply {
                    setPadding(0, dp(6), 0, 0)
                }
            )
            body.addView(
                c,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(10), 0, 0)
                }
            )
        }

        scroll.addView(body)
        return scroll
    }

    private fun startTranscription(source: java.io.File) {
        if (transcriptionBusy) return

        if (!acquireHeavyCompute("transcription")) {
            Toast.makeText(
                this,
                "Finish the current mastering/transcription job first. Monitoring continues independently.",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        transcriptionBusy = true

        val snapshot =
            audioService?.snapshot()

        val resourceMode =
            when {
                snapshot?.recordingActive == true ||
                    snapshot?.broadcastState ==
                    BroadcastPublisher.State.LIVE ->
                    TranscriptionEngine.ResourceMode.CAPTURE_CRITICAL

                snapshot?.running == true ->
                    TranscriptionEngine.ResourceMode.MONITORING

                else ->
                    TranscriptionEngine.ResourceMode.EXCLUSIVE
            }

        spectrumView?.setSuspended(
            true
        )

        Toast.makeText(
            this,
            when (resourceMode) {
                TranscriptionEngine.ResourceMode.CAPTURE_CRITICAL ->
                    "Transcribing in capture-safe mode…"

                TranscriptionEngine.ResourceMode.MONITORING ->
                    "Transcribing with monitoring headroom…"

                TranscriptionEngine.ResourceMode.EXCLUSIVE ->
                    "Transcribing in exclusive compute mode…"
            },
            Toast.LENGTH_SHORT
        ).show()

        Thread({
            val result =
                runCatching {
                    transcriptionEngine.transcribe(
                        source,
                        resourceMode
                    )
                }

            runOnUiThread {
                transcriptionBusy = false
                spectrumView?.setSuspended(
                    false
                )
                releaseHeavyCompute(
                    "transcription"
                )

                result.onSuccess {
                    val message =
                        if (!it.speechDetected) {
                            String.format(
                                Locale.US,
                                "No intelligible speech detected • %.1fs dead air skipped",
                                it.deadAirSkippedSeconds
                            )
                        } else {
                            String.format(
                                Locale.US,
                                "Transcript saved: %s • %.2fs total / %.2fs decode • %d thread(s) • %.1fs dead air skipped • %s reconstruction • %d speaker label(s)",
                                it.transcript.name,
                                it.totalMs / 1000.0,
                                it.decodeMs / 1000.0,
                                it.threadsUsed,
                                it.deadAirSkippedSeconds,
                                if (it.reconstructionApplied) "full" else "fast-path",
                                it.speakerCount
                            )
                        }

                    Toast.makeText(
                        this,
                        message,
                        Toast.LENGTH_LONG
                    ).show()

                    showScreen(
                        Screen.TRANSCRIPTS
                    )
                }.onFailure {
                    Toast.makeText(
                        this,
                        "Transcription failed: ${it.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }, "BCI-WhisperCpp").apply {
            priority =
                if (
                    resourceMode ==
                    TranscriptionEngine.ResourceMode.EXCLUSIVE
                ) {
                    Thread.NORM_PRIORITY
                } else {
                    Thread.MIN_PRIORITY
                }
        }.start()
    }

    private fun buildTranscriptsScreen(): ScrollView {
        preloadTranscriptionEngine()

        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(30))
        }

        body.addView(sectionLabel("TRANSCRIPTS"))

        val files = transcriptionEngine.transcripts()
        val summary = card()
        summary.addView(
            textView(
                if (transcriptionBusy) {
                    "whisper.cpp is transcribing locally…"
                } else if (files.isEmpty()) {
                    "No transcripts yet."
                } else {
                    "${files.size} transcript(s)"
                },
                16f,
                primaryText,
                bold = true
            )
        )
        summary.addView(
            textView(
                "Offline transcription uses whisper.cpp with the bundled tiny.en model. " +
                    "Recorder activity metadata and fallback energy analysis remove long dead-air " +
                    "regions only from the inference copy; the preserved WAV remains untouched. " +
                    "Transcription runs below the real-time audio path, reserves CPU headroom while " +
                    "monitoring, drops to one Whisper thread during recording/live broadcast, and " +
                    "never runs inside the capture thread.",
                11f,
                muted
            ).apply {
                setPadding(0, dp(8), 0, 0)
            }
        )
        body.addView(summary)

        files.forEach { file ->
            val c = card().apply {
                setPadding(dp(14), dp(14), dp(14), dp(14))
            }
            c.addView(
                textView(
                    file.name,
                    12f,
                    cyan,
                    role = FontRole.DATA
                )
            )
            c.addView(
                textView(
                    runCatching { file.readText().trim() }
                        .getOrElse { "Unable to read transcript" }
                        .ifBlank { "(empty transcript)" },
                    14f,
                    primaryText
                ).apply {
                    setPadding(0, dp(8), 0, 0)
                }
            )
            body.addView(
                c,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, dp(10), 0, 0)
                }
            )
        }

        scroll.addView(body)
        return scroll
    }

    private fun buildPendingScreen(
        title: String,
        bodyText: String,
        note: String
    ): ScrollView {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(bg)
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(18),
                dp(14),
                dp(18),
                dp(30)
            )
        }

        body.addView(sectionLabel(title))

        val c = card()

        c.addView(
            textView(
                bodyText,
                16f,
                primaryText
            )
        )

        c.addView(
            textView(
                note,
                12f,
                muted
            ).apply {
                setPadding(0, dp(16), 0, 0)
            }
        )

        body.addView(c)

        body.addView(
            textView(
                "This screen is intentionally present before " +
                    "the subsystem is enabled so the mobile " +
                    "workflow remains stable while functionality " +
                    "is ported behind it.",
                12f,
                muted
            ).apply {
                setPadding(0, dp(20), 0, 0)
            }
        )

        scroll.addView(body)
        return scroll
    }

    private fun card() =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(
                dp(16),
                dp(16),
                dp(16),
                dp(16)
            )
            setBackgroundColor(panel)
        }

    private fun sectionLabel(
        label: String
    ) = TextView(this).apply {
        text = label
        textSize = 12f
        setTextColor(maroon)
        typeface = brandTypeface
        letterSpacing = 0.08f
        setPadding(0, dp(8), 0, dp(8))
    }

    private fun textView(
        value: String,
        size: Float,
        color: Int,
        role: FontRole = FontRole.UI,
        bold: Boolean = false
    ) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)

        typeface = when (role) {
            FontRole.BRAND ->
                brandTypeface

            FontRole.UI ->
                if (bold) {
                    Typeface.create(
                        uiTypeface,
                        Typeface.BOLD
                    )
                } else {
                    uiTypeface
                }

            FontRole.DATA ->
                dataTypeface
        }

        setLineSpacing(0f, 1.12f)
    }

    private fun renderSnapshot() {
        if (currentScreen != Screen.MONITOR) return

        refreshNetworkCacheIfNeeded()

        val hasPermission =
            hasMicrophonePermission()

        val snapshot =
            audioService?.snapshot()

        updateText(
            permissionText,
            if (hasPermission) {
                "Microphone permission enabled • capture occurs " +
                    "only while monitoring is active."
            } else {
                "Microphone permission is off. BCIWhisper will " +
                    "not prompt again automatically; use Start " +
                    "Monitor to open App permissions."
            }
        )

        if (snapshot == null) {
            updateText(
                stateText,
                when {
                    !hasPermission ->
                        "MICROPHONE PERMISSION REQUIRED"

                    bound ->
                        "Microphone boundary ready"

                    else ->
                        "Boundary stopped"
                }
            )

            updateText(
                startButton,
                if (hasPermission) {
                    "START MONITOR"
                } else {
                    "OPEN PERMISSIONS"
                }
            )

            updateEnabled(
                startButton,
                true
            )

            updateEnabled(
                stopButton,
                false
            )

            updateText(
                broadcastStatusText,
                "OFFLINE"
            )

            updateEnabled(
                goLiveButton,
                hasPermission &&
                    cachedNetworkAvailable &&
                    hasPublisherCredentialForLive()
            )

            updateEnabled(
                stopLiveButton,
                false
            )

            spectrumView?.setComputeBusy(
                transcriptionBusy ||
                    masteringBusy
            )

            return
        }

        updateText(
            stateText,
            when {
                snapshot.lastError != null ->
                    "ERROR • ${snapshot.lastError}"

                snapshot.rootErrorCode != null ->
                    "ERROR • " +
                        snapshot.rootErrorCode +
                        " • " +
                        (
                            snapshot.rootErrorMessage
                                ?: "runtime fault"
                        )

                !hasPermission ->
                    "MICROPHONE PERMISSION REQUIRED"

                snapshot.recordingActive ->
                    "SIGNAL LOCKED • RECORDING"

                snapshot.running &&
                    !snapshot.baselineComplete ->
                    "CALIBRATING • ${snapshot.sampleRate} Hz"

                snapshot.running ->
                    "MONITORING • " +
                        snapshot.inputDevice +
                        " • " +
                        snapshot.sampleRate +
                        " Hz"

                else ->
                    "Boundary stopped"
            }
        )

        updateText(
            levelText,
            String.format(
                Locale.US,
                "RMS %.1f dBFS   •   PEAK %.1f dBFS",
                snapshot.rmsDbfs,
                snapshot.peakDbfs
            )
        )

        spectrumView?.setComputeBusy(
            transcriptionBusy ||
                masteringBusy
        )

        spectrumView?.submit(
            snapshot.spectrumBands,
            snapshot.lockLowHz,
            snapshot.lockHighHz,
            snapshot.sampleRate
        )

        updateText(
            detectionText,
            when {
                !snapshot.baselineComplete ->
                    String.format(
                        Locale.US,
                        "BASELINING • %.1f / 60.0 s • room floor %.1f dBFS",
                        snapshot.baselineSeconds,
                        snapshot.noiseFloorDbfs
                    )

                snapshot.recordingActive ->
                    String.format(
                        Locale.US,
                        "SIGNAL LOCKED • %.0f–%.0f Hz • avg %.1f dBFS • peak %.1f dBFS • SNR +%.1f dB • %.1f s",
                        snapshot.lockLowHz,
                        snapshot.lockHighHz,
                        snapshot.lockedSignalDbfs,
                        snapshot.lockedSignalPeakDbfs,
                        snapshot.snrDb,
                        snapshot.lockedSeconds
                    )

                snapshot.signalActive ->
                    String.format(
                        Locale.US,
                        "TRIGGER ACTIVE • SNR %.1f dB • floor %.1f dBFS",
                        snapshot.snrDb,
                        snapshot.noiseFloorDbfs
                    )

                snapshot.lastEventSummary != null ->
                    snapshot.lastEventSummary

                else ->
                    String.format(
                        Locale.US,
                        "MONITORING • SNR %.1f dB • floor %.1f dBFS",
                        snapshot.snrDb,
                        snapshot.noiseFloorDbfs
                    )
            }
        )

        val peakForMeter =
            snapshot.peakDbfs
                .coerceIn(
                    -60.0,
                    0.0
                )

        updateProgress(
            levelBar,
            (
                (peakForMeter + 60.0) *
                    10.0
                )
                .toInt()
                .coerceIn(
                    0,
                    600
                )
        )

        updateText(
            baselineText,
            if (snapshot.baselineComplete) {
                String.format(
                    Locale.US,
                    "Baseline complete • %.1f dBFS room floor • 60.0 s",
                    snapshot.noiseFloorDbfs
                )
            } else {
                String.format(
                    Locale.US,
                    "Baseline %.1f / 60.0 s • %.1f dBFS",
                    snapshot.baselineSeconds,
                    snapshot.noiseFloorDbfs
                )
            }
        )

        updateProgress(
            baselineBar,
            (
                snapshot.baselineSeconds *
                    10.0
                )
                .toInt()
                .coerceIn(
                    0,
                    600
                )
        )

        updateText(
            startButton,
            if (hasPermission) {
                "START MONITOR"
            } else {
                "OPEN PERMISSIONS"
            }
        )

        updateEnabled(
            startButton,
            !snapshot.running
        )

        updateEnabled(
            stopButton,
            snapshot.running
        )

        renderInputSourceControls(
            snapshot.running
        )

        if (snapshot.running) {
            updateText(
                sourceStatusText,
                "ACTIVE • " +
                    snapshot.inputDevice +
                    "\n" +
                    snapshot.inputCapabilities
            )
        }

        val broadcastStatus =
            when (snapshot.broadcastState) {
                BroadcastPublisher.State.LIVE ->
                    if (
                        snapshot.liveTranscriptionError !=
                        null
                    ) {
                        "LIVE AUDIO • CC ERROR • " +
                            snapshot.liveTranscriptionError
                    } else {
                        String.format(
                            Locale.US,
                            "LIVE • %.2f MB • audio drop %d • CC %d / drop %d • decode %d ms • skips %d",
                            snapshot.broadcastBytesSent /
                                (1024.0 * 1024.0),
                            snapshot.broadcastDroppedFrames,
                            snapshot.broadcastTranscriptSegments,
                            snapshot.broadcastDroppedTranscripts,
                            snapshot.liveTranscriptionDecodeMs,
                            snapshot.liveTranscriptionSkippedWindows
                        )
                    }

                BroadcastPublisher.State.CONNECTING ->
                    "CONNECTING"

                BroadcastPublisher.State.RETRYING ->
                    "RECONNECTING • " +
                        (
                            snapshot.broadcastLastError
                                ?: "network transition"
                        )

                BroadcastPublisher.State.ERROR ->
                    "ERROR • " +
                        (
                            snapshot.broadcastLastError
                                ?: "publisher error"
                        )

                BroadcastPublisher.State.OFFLINE ->
                    "OFFLINE"
            }

        updateText(
            broadcastStatusText,
            broadcastStatus
        )

        val liveOrConnecting =
            snapshot.broadcastState !=
                BroadcastPublisher.State.OFFLINE &&
                snapshot.broadcastState !=
                BroadcastPublisher.State.ERROR

        updateEnabled(
            goLiveButton,
            hasPermission &&
                cachedNetworkAvailable &&
                hasPublisherCredentialForLive() &&
                !liveOrConnecting
        )

        updateEnabled(
            stopLiveButton,
            liveOrConnecting
        )
    }

    private fun refreshNetworkCacheIfNeeded(
        force: Boolean = false
    ) {
        val now =
            SystemClock.uptimeMillis()

        if (
            force ||
            now - lastNetworkRefreshMs >=
                NETWORK_REFRESH_MS
        ) {
            lastNetworkRefreshMs = now
            cachedNetworkAvailable =
                isNetworkAvailable()
            cachedNetworkSummary =
                networkSummary()
        }

        updateText(
            networkText,
            cachedNetworkSummary
        )
    }

    private fun updateText(
        view: TextView?,
        value: CharSequence
    ) {
        if (
            view != null &&
            view.text.toString() !=
                value.toString()
        ) {
            view.text = value
        }
    }

    private fun updateEnabled(
        view: android.view.View?,
        enabled: Boolean
    ) {
        if (
            view != null &&
            view.isEnabled != enabled
        ) {
            view.isEnabled = enabled
        }
    }

    private fun updateProgress(
        bar: ProgressBar?,
        value: Int
    ) {
        if (
            bar != null &&
            bar.progress != value
        ) {
            bar.progress = value
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val manager =
            getSystemService(
                ConnectivityManager::class.java
            )

        val network =
            manager.activeNetwork
                ?: return false

        val capabilities =
            manager.getNetworkCapabilities(network)
                ?: return false

        return capabilities.hasCapability(
            NetworkCapabilities.NET_CAPABILITY_INTERNET
        )
    }

    private fun networkSummary(): String {
        val manager =
            getSystemService(
                ConnectivityManager::class.java
            )

        val network =
            manager.activeNetwork
                ?: return "NETWORK • OFFLINE"

        val capabilities =
            manager.getNetworkCapabilities(network)
                ?: return "NETWORK • OFFLINE"

        return when {
            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_CELLULAR
            ) ->
                "CELLULAR • outbound WSS supported • mobile data will be used"

            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_WIFI
            ) ->
                "WI-FI • outbound WSS supported"

            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_ETHERNET
            ) ->
                "ETHERNET • outbound WSS supported"

            capabilities.hasTransport(
                NetworkCapabilities.TRANSPORT_VPN
            ) ->
                "VPN • outbound WSS supported"

            else ->
                "NETWORK • outbound WSS supported"
        }
    }

    @Synchronized
    private fun acquireHeavyCompute(
        owner: String
    ): Boolean {
        if (heavyComputeOwner != null) {
            return false
        }

        heavyComputeOwner = owner
        return true
    }

    @Synchronized
    private fun releaseHeavyCompute(
        owner: String
    ) {
        if (heavyComputeOwner == owner) {
            heavyComputeOwner = null
        }
    }

    private fun dp(value: Int): Int =
        (
            value *
                resources.displayMetrics.density
        ).toInt()

    companion object {
        private const val UI_POLL_MS = 100L
        private const val NETWORK_REFRESH_MS = 1_000L
        private const val REQUEST_MICROPHONE = 100
        private const val REQUEST_BLUETOOTH_CONNECT = 101
        private const val REQUEST_LOCAL_LOCATION = 102
        private const val PREFS_NAME =
            "bciwhisper_permissions"
        private const val KEY_MICROPHONE_PROMPTED =
            "microphone_prompted_once"
        private const val KEY_BLUETOOTH_PROMPTED =
            "bluetooth_connect_prompted_once"
        private const val KEY_INPUT_SOURCE =
            "input_source"
    }
}
