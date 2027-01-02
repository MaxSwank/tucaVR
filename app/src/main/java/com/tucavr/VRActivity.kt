package com.tucavr

import android.app.ActivityManager
import android.app.NativeActivity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.hardware.display.DisplayManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.tucavr.browser.engine.VRBrowserController
import com.tucavr.browser.presentation.VRWebBrowserPresentation
import com.tucavr.chroma.PackedAlphaDetector
import com.tucavr.chroma.PassthroughMaskMode
import com.tucavr.download.toDownloadInternalUri
import com.tucavr.codec.CodecCapabilityManager
import com.tucavr.debug.DebugTelemetryExporter
import com.tucavr.debug.VRLog
import com.tucavr.designsystem.KeyboardBinding
import com.tucavr.environment.CustomEnvironmentInstaller
import com.tucavr.environment.InstallResult
import com.tucavr.filebrowser.NetworkThumbnailGenerator
import com.tucavr.filebrowser.ThumbnailCache
import com.tucavr.history.AppDatabase
import com.tucavr.history.PlaybackHistoryTracker
import com.tucavr.history.historyKey
import com.tucavr.navigation.PlaybackSource
import com.tucavr.network.FisheyeFovPreferenceStore
import com.tucavr.network.Format3DPreferenceStore
import com.tucavr.network.FtpCredentialStore
import com.tucavr.network.LegacyCredentialMigrator
import com.tucavr.network.NetworkPreferenceStore
import com.tucavr.network.ServerCredentialStore
import com.tucavr.network.SftpCredentialStore
import com.tucavr.network.SmbCredentialStore
import com.tucavr.playlist.Playlist
import com.tucavr.playlist.PlaylistItem
import com.tucavr.playlist.PlaylistQueueManager
import com.tucavr.playlist.toPlaybackSource
import com.tucavr.subtitles.SubtitleCanvasRasterizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

class VRActivity : NativeActivity() {
    private var virtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var presentation: VRPresentation? = null
    private var xrSessionFocused = false

    private var controlsVirtualDisplay: android.hardware.display.VirtualDisplay? = null
    private var controlsPresentation: VRControlsPresentation? = null

    private var modalVirtualDisplay: android.hardware.display.VirtualDisplay? = null
    var modalPresentation: VRModalPresentation? = null

    private var browserVirtualDisplay: android.hardware.display.VirtualDisplay? = null
    var browserPresentation: VRWebBrowserPresentation? = null
    var browserController: VRBrowserController? = null

    // ==================== TECLADO NATIVO (ver VRPresentation.buildVoidEditText) ====================
    // `nativeKeyboardProxy` e um EditText REAL, anexado direto na janela
    // desta Activity (`addContentView`, nao numa VirtualDisplay) — e o unico
    // jeito de um EditText deste app receber o IME de verdade (ver
    // raciocinio completo em VRPresentation.kt, secao "TECLADO NATIVO").
    // Apps `com.oculus.vr.mode=vr_only` (ver AndroidManifest.xml) nao
    // compositam Views 2D extras da Activity no headset — so a superficie
    // OpenXR e mostrada — entao este proxy nunca aparece visualmente pro
    // usuario; ele so precisa EXISTIR com foco real de janela pra o Horizon
    // OS (com `oculus.software.overlay_keyboard` declarado no manifest)
    // mostrar o teclado do sistema como overlay 3D. NUNCA validado em
    // headset real (sem hardware disponivel nesta sessao) — o mecanismo em
    // si e o mesmo da amostra oficial
    // sdk/meta-openxr-sdk/Samples/XrSamples/XrOverlayKeyboard/java/.../MainActivity.java
    // (inclusive o delay de 300ms antes de focar, "pra garantir que a view
    // ja esta anexada a janela" — copiado de la, nao um numero arbitrario).
    private lateinit var nativeKeyboardProxy: EditText
    private var keyboardMirrorWatcher: TextWatcher? = null
    private var keyboardMirrorTarget: KeyboardBinding? = null
    private var pendingHideRunnable: Runnable? = null

    // Hook de teste (soak test via adb, ver scripts/soak-test.sh): permite disparar
    // playback sem controller, ex. `adb shell am start -n com.tucavr/.VRActivity
    // -e video_path /sdcard/Movies/test.mp4`. Sem isso o soak test só mediria app
    // ocioso, não reprodução de vídeo de fato (o cenário que a DoD pede medir).
    // Atrasado pós-onResume porque a sessão OpenXR nativa (render loop em C++) é
    // inicializada de forma assíncrona pelo NativeActivity — chamar nativePlayVideo
    // cedo demais arrisca chamar antes da textura/surface estarem prontas.
    private var pendingAutoPlayPath: String? = null
    private var pendingAutoPlayScreenMode: Int = -1
    private var autoPlayDispatched = false
    private val autoPlayHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // Poll do erro de load() que falhou (codec nao suportado, etc.) — ver nativeTakeLastPlaybackError.
    private val playbackErrorPoll =
        object : Runnable {
            override fun run() {
                nativeTakeLastPlaybackError()?.let { rawError ->
                    val displayMsg =
                        if (rawError.contains("video/av01", ignoreCase = true) ||
                            rawError.contains("video/x-vnd.on2.vp9", ignoreCase = true) ||
                            rawError.contains("não possui suporte de hardware", ignoreCase = true) ||
                            rawError.contains("nao possui suporte de hardware", ignoreCase = true)
                        ) {
                            localizedContext().getString(R.string.codec_hw_unsupported_error)
                        } else {
                            rawError
                        }
                    Toast.makeText(this@VRActivity, displayMsg, Toast.LENGTH_LONG).show()
                }
                autoPlayHandler.postDelayed(this, PLAYBACK_ERROR_POLL_MS)
            }
        }

    // T9.1-T9.3: unico dono do historico de reproducao neste processo (mesmo
    // ciclo de vida da Activity). `by lazy` porque so e usado depois que a
    // Activity ja existe (primeiro uso real e dentro de playFile/playUrl/
    // playSmb, chamados via VRPresentation apos onCreate).
    val historyTracker: PlaybackHistoryTracker by lazy { PlaybackHistoryTracker(this) }
    val playlistQueueManager: PlaylistQueueManager by lazy { PlaylistQueueManager() }
    val format3dStore: Format3DPreferenceStore by lazy { Format3DPreferenceStore(this) }
    val fisheyeFovStore: FisheyeFovPreferenceStore by lazy { FisheyeFovPreferenceStore(this) }
    val upscalingStore: UpscalingModeStore by lazy { UpscalingModeStore(this) }
    val thermalMonitor: ThermalMonitor by lazy { ThermalMonitor(this) }
    val screenTransformStore: ScreenTransformStore by lazy { ScreenTransformStore(this) }
    val screenPreferencesStore: ScreenPreferencesStore by lazy { ScreenPreferencesStore(this) }
    val environmentStore: EnvironmentStore by lazy { EnvironmentStore(this) }
    val lutStore: LutStore by lazy { LutStore(this) }
    val languageStore: LanguagePreferenceStore by lazy { LanguagePreferenceStore(this) }
    val networkPreferenceStore: NetworkPreferenceStore by lazy { NetworkPreferenceStore(this) }
    val browserSearchEngineStore: com.tucavr.browser.domain.BrowserSearchEngineStore by lazy {
        com.tucavr.browser.domain.BrowserSearchEngineStore(this)
    }

    fun applySavedScreenTransform(environmentId: String = environmentStore.getActiveEnvironment()) {
        val t = screenTransformStore.get(environmentId)
        if (t.isCustomized) {
            nativeSetScreenTransform(t.posX, t.posY, t.posZ, t.scaleX, t.scaleY)
        }
    }

    // Último `quality_reason` visto em updateDebugHud (chamado ~10x/s pelo C++ via JNI) — usado
    // para disparar o Toast de sobrecarga não-térmica só na transição de entrada em
    // GpuOverload/FramePacingLag, não a cada poll (ver updateDebugHud/maybeWarnQualityOverload).
    var lastQualityReasonSeen: String = "NONE"

    private val thermalCallback: (ThermalMonitor.ThermalState) -> Unit = { state ->
        onThermalStateChanged(state)
    }

    private fun onThermalStateChanged(state: ThermalMonitor.ThermalState) {
        nativeSetThermalLevel(state.level.rawLevel)
        controlsPresentation?.onThermalStateChanged(state)

        if (state.actions.contains(ThermalMonitor.ThermalAction.SIMPLIFY_ENVIRONMENT) &&
            state.level >= ThermalMonitor.ThermalLevel.SEVERE
        ) {
            // Em estresse térmico SEVERE, força temporariamente modo OFF para resfriamento da GPU
            nativeSetUpscalingMode(UpscalingModeStore.Mode.OFF.id)
        } else if (state.level <= ThermalMonitor.ThermalLevel.MODERATE) {
            // Restaura o modo preferido quando a temperatura normaliza
            nativeSetUpscalingMode(upscalingStore.get().id)
        }

        // T4.5 / Seção 11: Degradação automática do áudio espacial por nível térmico.
        // MODERATE e acima → SimpleDownmix (modo 2) para reduzir carga de DSP.
        // NORMAL → restaura o modo persistido pelo usuário.
        if (state.level >= ThermalMonitor.ThermalLevel.MODERATE) {
            nativeSetSpatialAudioMode(2) // SimpleDownmix — baixo custo
        } else if (state.level == ThermalMonitor.ThermalLevel.NORMAL) {
            nativeSetSpatialAudioMode(FeatureFlags.getSpatialAudioMode(this))
        }

        if (state.actions.contains(ThermalMonitor.ThermalAction.PAUSE_PLAYBACK)) {
            // T14.1/T14.2: Em nível crítico/shutdown, pausa a reprodução imediatamente para resfriamento
            nativeTogglePlayPause()
            Toast.makeText(this, localizedContext().getString(R.string.thermal_critical_pause), Toast.LENGTH_LONG).show()
        } else if (state.actions.contains(ThermalMonitor.ThermalAction.WARN_USER) && state.level == ThermalMonitor.ThermalLevel.SEVERE) {
            Toast.makeText(this, localizedContext().getString(R.string.thermal_warning_reducing_quality), Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * R-09 (PHASE-0.4-08-VERIFICACAO-PROFUNDA.md): avisa o usuário quando o `QualityController`
     * degrada por sobrecarga de GPU ou frame pacing — motivos não-térmicos que, ao contrário de
     * [onThermalStateChanged], não tinham nenhum feedback fora do HUD de debug. Dispara só na
     * transição de ENTRADA em cada motivo (não a cada chamada de `updateDebugHud`, ~10x/s),
     * comparando contra [lastQualityReasonSeen].
     */
    private fun maybeWarnQualityOverload(qualityReason: String) {
        if (qualityReason != lastQualityReasonSeen) {
            val messageRes =
                when (qualityReason) {
                    "GpuOverload" -> R.string.quality_warning_gpu_overload
                    "FramePacingLag" -> R.string.quality_warning_frame_pacing_lag
                    else -> null
                }
            if (messageRes != null) {
                Toast.makeText(this, localizedContext().getString(messageRes), Toast.LENGTH_SHORT).show()
            }
            lastQualityReasonSeen = qualityReason
        }
    }

    // Fonte da reproducao atual (T-seek-ux) — setado nos 5 entry points de
    // playback abaixo. `PlaybackHistoryTracker.getCurrent()` ja guarda algo
    // parecido, mas ja convertido pro registro achatado do Room (perde
    // host/credenciais); isto aqui e o `PlaybackSource` original, usado
    // pra saber SE/COMO gerar a trilha de thumbnails de preview de arrasto
    // (so SMB/SFTP tem isso, ver NetworkThumbnailGenerator.getScrubStrip).
    var currentPlaybackSource: PlaybackSource? = null
        private set

    @Volatile
    var currentMediaMetadata: com.tucavr.filebrowser.MediaMetadata? = null
        private set

    @Volatile
    var isDebugStatsEnabled: Boolean = false
        private set

    var lastMediaProgressCurrent: Float = 0f
        private set
    var lastMediaProgressTotal: Float = 0f
        private set
    var lastKnownMediaIsLoading: Boolean = false
        private set
    var lastKnownMediaIsPlaying: Boolean = false
        private set

    fun setDebugStatsEnabled(enabled: Boolean) {
        isDebugStatsEnabled = enabled
        refreshNativeDebugStatsStream()
        controlsPresentation?.onDebugStatsFlagChanged(enabled)
    }

    fun refreshNativeDebugStatsStream() {
        nativeSetDebugStatsEnabled(
            DebugTelemetryExporter.shouldStreamNativeStats(
                panelEnabled = isDebugStatsEnabled,
                exportEnabled = FeatureFlags.isEnabled(this, FeatureFlags.Flag.DEBUG_STATS_EXPORT),
            ),
        )
    }

    @Volatile
    var currentAudioTrackOrdinal: Int = 0

    private fun updateCurrentPlaybackSource(source: PlaybackSource?) {
        currentPlaybackSource = source
        currentMediaMetadata = null
        currentAudioTrackOrdinal = 0
        lastKnownMediaIsLoading = false
        lastKnownMediaIsPlaying = source != null
        if (source != null) {
            CoroutineScope(Dispatchers.IO).launch {
                currentMediaMetadata = com.tucavr.filebrowser.MediaMetadataReader.readCached(this@VRActivity, source)
            }
        }
        runOnUiThread {
            presentation?.updateMediaState(false, source != null)
        }
    }

    private val subtitleRasterizer =
        SubtitleCanvasRasterizer { seq, rgba, width, height ->
            nativeUpdateTextSubtitleBitmap(seq, rgba, width, height)
        }

    // #171: Notifica o motor nativo quando novos dispositivos de saída de áudio
    // (fones Bluetooth, etc.) são conectados no meio da reprodução.
    // Debounce de 500ms para evitar disparos repetidos quando o Android reporta
    // múltiplos perfis (ex.: A2DP e LE Audio) do mesmo dispositivo.
    private var lastAudioReopenRequestTimeMs = 0L

    private val audioDeviceCallback =
        object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                super.onAudioDevicesAdded(addedDevices)
                if (addedDevices?.any { it.isSink } == true) {
                    val now = android.os.SystemClock.uptimeMillis()
                    if (now - lastAudioReopenRequestTimeMs >= 500L) {
                        lastAudioReopenRequestTimeMs = now
                        nativeRequestAudioReopen()
                    }
                }
            }
        }

    // Ferramenta de debug (ver docs/DEBUGGING.md): troca o ScreenMode de um
    // video JA tocando sem precisar reiniciar o app/relançar o intent, ex.
    // `adb shell am broadcast -a com.tucavr.debug.SET_SCREEN_MODE --ei screen_mode 6`
    // (6 = Sphere180, ver a ordem do enum ScreenMode em vr_player_app.cpp/
    // vr_player_app_vulkan.cpp). So registrado se o app estiver debuggable
    // (`FLAG_DEBUGGABLE` — verdadeiro pro build `debug` do Gradle por
    // padrao) — nunca ativo num APK de release.
    private var debugReceiver: BroadcastReceiver? = null

    // Fonte unica pra "isto e um build debug" — usado tanto pro receiver
    // acima quanto pro HUD de debug (ver updateDebugHud/VRControlsPresentation).
    val isDebuggable: Boolean by lazy {
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private fun registerDebugReceiverIfDebuggable() {
        if (!isDebuggable) return

        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    context: Context,
                    intent: Intent,
                ) {
                    when (intent.action) {
                        ACTION_DEBUG_SET_SCREEN_MODE -> {
                            val mode = intent.getIntExtra(EXTRA_SCREEN_MODE, -1)
                            if (mode >= 0) nativeSetScreenMode(mode)
                        }
                        ACTION_DEBUG_CYCLE_SCREEN_MODE -> nativeCycle3DMode()
                        ACTION_DEBUG_SET_THERMAL_STATUS -> {
                            val status = intent.getIntExtra(EXTRA_THERMAL_STATUS, -1)
                            if (status >= 0) thermalMonitor.simulateThermalStatus(status)
                        }
                        ACTION_DEBUG_SET_ENVIRONMENT -> {
                            val envId = intent.getStringExtra(EXTRA_ENVIRONMENT_ID)
                            if (!envId.isNullOrBlank()) {
                                setVirtualEnvironment(envId)
                            }
                        }
                        ACTION_DEBUG_CAPTURE_FRAME -> {
                            val path = intent.getStringExtra(EXTRA_CAPTURE_PATH) ?: "/sdcard/vr-frame-capture.ppm"
                            nativeRequestFrameCapture(path)
                        }
                        ACTION_DEBUG_SET_CAMERA_OFFSET -> {
                            val yaw = intent.getFloatExtra("yaw", 0.0f)
                            val pitch = intent.getFloatExtra("pitch", 0.0f)
                            val x = intent.getFloatExtra("x", 0.0f)
                            val y = intent.getFloatExtra("y", 0.0f)
                            val z = intent.getFloatExtra("z", 0.0f)
                            nativeSetDebugCameraOffset(yaw, pitch, x, y, z)
                        }
                        // Dispara playback SFTP direto via adb, sem navegar a UI nem
                        // colocar o headset na cabeca — mesmo espirito do EXTRA_AUTO_PLAY_PATH
                        // (ver DEBUGGING.md secao 2 / scripts/soak-test.sh), mas para uma fonte
                        // de rede em vez de arquivo local, ja que EXTRA_AUTO_PLAY_PATH so chama
                        // playFile() (PlaybackSource.LocalFile). Util pra reproduzir sozinho um
                        // cenario de stall de rede de forma automatizada/repetivel.
                        ACTION_DEBUG_PLAY_SFTP -> {
                            val host = intent.getStringExtra(EXTRA_SFTP_HOST)
                            val path = intent.getStringExtra(EXTRA_SFTP_PATH)
                            if (!host.isNullOrBlank() && !path.isNullOrBlank()) {
                                val port = intent.getIntExtra(EXTRA_SFTP_PORT, 22)
                                val fp =
                                    intent.getStringExtra("extra_sftp_fingerprint")
                                        ?: nativeSftpProbeHostKey(host, port).takeIf { !it.startsWith("ERROR:") }
                                val server =
                                    com.tucavr.network.SftpServer(
                                        id = "debug-broadcast",
                                        name = "debug-broadcast",
                                        host = host,
                                        port = port,
                                        username = intent.getStringExtra(EXTRA_SFTP_USER) ?: "",
                                        password = intent.getStringExtra(EXTRA_SFTP_PASSWORD) ?: "",
                                        privateKey = null,
                                        hostKeyFingerprint = fp,
                                    )
                                playSftp(server, path)
                            }
                        }
                        // Generates the scrub strip of the current network source, as a seekbar
                        // drag does, and logs how long it took: measures the strip from adb without
                        // anyone holding the seekbar in the headset.
                        ACTION_DEBUG_GENERATE_SCRUB_STRIP -> {
                            val source = currentPlaybackSource
                            CoroutineScope(Dispatchers.IO).launch {
                                val startedAt = SystemClock.elapsedRealtime()
                                val strip =
                                    source?.let { NetworkThumbnailGenerator.getScrubStrip(this@VRActivity, this@VRActivity, it) }
                                val elapsedMs = SystemClock.elapsedRealtime() - startedAt
                                VRLog.i("debug scrub strip: ok=${strip != null} ms=$elapsedMs")
                            }
                        }
                    }
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(ACTION_DEBUG_SET_SCREEN_MODE)
                addAction(ACTION_DEBUG_CYCLE_SCREEN_MODE)
                addAction(ACTION_DEBUG_SET_THERMAL_STATUS)
                addAction(ACTION_DEBUG_SET_ENVIRONMENT)
                addAction(ACTION_DEBUG_CAPTURE_FRAME)
                addAction(ACTION_DEBUG_SET_CAMERA_OFFSET)
                addAction(ACTION_DEBUG_PLAY_SFTP)
                addAction(ACTION_DEBUG_GENERATE_SCRUB_STRIP)
            }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
        debugReceiver = receiver
    }

    /**
     * Carimba nome + icone + cor na `ActivityManager.TaskDescription` da task.
     *
     * Por que isso existe: o app roda como `vr_only` / [NativeActivity], sem
     * nenhuma janela 2D. As superficies do sistema que listam apps em execucao
     * (recents do Android, e por tabela os paineis do Horizon OS montados em
     * cima dela) leem o rotulo da *task*, nao o `android:label` do pacote —
     * e sem TaskDescription a task de um app sem janela 2D pode acabar
     * renderizada sem nome nenhum ao sair do app. Setar isso explicitamente
     * remove a dependencia de qualquer fallback implicito.
     *
     * O icone so pode ser passado como resource id a partir da API 28 e via
     * `Builder` a partir da 33; abaixo disso resta o construtor so-com-rotulo,
     * que ainda garante a parte que importa aqui (o nome).
     */
    private fun applyTaskDescription() {
        val label = localizedContext().getString(R.string.app_name)
        // setPrimaryColor exige cor 100% opaca — colorBackground e #121212 (alpha FF).
        val primaryColor = com.tucavr.designsystem.VoidTheme.colorBackground
        val description =
            when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                    ActivityManager.TaskDescription.Builder()
                        .setLabel(label)
                        .setIcon(R.mipmap.ic_launcher)
                        .setPrimaryColor(primaryColor)
                        .build()

                Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ->
                    @Suppress("DEPRECATION")
                    ActivityManager.TaskDescription(label, R.mipmap.ic_launcher, primaryColor)

                else ->
                    @Suppress("DEPRECATION")
                    ActivityManager.TaskDescription(label)
            }
        setTaskDescription(description)
    }

    private var startupSystemLocale: java.util.Locale = java.util.Locale.getDefault()

    override fun attachBaseContext(newBase: Context) {
        val locales = newBase.resources.configuration.locales
        startupSystemLocale = if (!locales.isEmpty) locales[0] else java.util.Locale.getDefault()
        val store = LanguagePreferenceStore(newBase)
        java.util.Locale.setDefault(store.resolveLocale(startupSystemLocale))
        super.attachBaseContext(store.createLocalizedContext(newBase, systemLocale = startupSystemLocale))
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val previousLocale = languageStore.resolveLocale(startupSystemLocale)
        if (!newConfig.locales.isEmpty) startupSystemLocale = newConfig.locales[0]
        applyLanguagePreference()
        // configChanges also routes density, orientation and uiMode changes here; only a new UI
        // language, which under AUTO follows the system locale, is worth rebuilding the panels for.
        if (languageStore.resolveLocale(startupSystemLocale) == previousLocale) return
        nativeSetPreferredSubtitleLanguage(languageStore.toSubtitleLanguageTag(startupSystemLocale))
        rebuildPresentations(
            destination = presentation?.currentDestination ?: com.tucavr.navigation.Destination.Home,
            settingsCategory = presentation?.currentSettingsCategory ?: com.tucavr.screens.SettingsScreen.Category.VIDEO,
        )
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        ThumbnailCache.onTrimMemory(level)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.tucavr.designsystem.VoidTheme.init(this)

        applyTaskDescription()

        // Restore persisted global Volume, Random, and Grid states on app launch
        isRandomSkipEnabled = globalVolumePrefs.getBoolean("global_random_skip", false)
        globalVolumePrefs.getStringSet("random_played_keys", null)?.let { savedPlayed ->
            randomSkipDeck.importPlayedKeys(savedPlayed)
        }
        gridConfig =
            com.tucavr.grid.GridConfig(
                rows = globalVolumePrefs.getInt("grid_rows", com.tucavr.grid.GridConfig.DEFAULT_ROWS),
                cols = globalVolumePrefs.getInt("grid_cols", com.tucavr.grid.GridConfig.DEFAULT_COLS),
                randomStartEnabled = globalVolumePrefs.getBoolean("grid_random_start", true),
                randomSwapEnabled = globalVolumePrefs.getBoolean("grid_random_swap", false),
                swapDelaySec =
                    globalVolumePrefs.getInt(
                        "grid_swap_delay",
                        com.tucavr.grid.GridConfig.DEFAULT_SWAP_DELAY_SEC,
                    ),
            ).normalized()
        playlistQueueManager.setPlaybackMode(
            if (isRandomSkipEnabled) {
                com.tucavr.playlist.PlaybackMode.SHUFFLE
            } else {
                com.tucavr.playlist.PlaybackMode.NORMAL
            },
        )
        runCatching { nativeSetVolume(getGlobalVolume()) }

        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
            ?.registerAudioDeviceCallback(audioDeviceCallback, null)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                val uri = Uri.fromParts("package", packageName, null)
                intent.data = uri
                startActivity(intent)
            }
        } else {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE), 100)
            }
        }

        pendingAutoPlayPath = intent?.getStringExtra(EXTRA_AUTO_PLAY_PATH)
        pendingAutoPlayScreenMode = intent?.getIntExtra(EXTRA_SCREEN_MODE, -1) ?: -1

        // T11.1: Migra credenciais legadas para o Room / ServerCredentialStore se necessario
        CoroutineScope(Dispatchers.IO).launch {
            LegacyCredentialMigrator(
                this@VRActivity,
                AppDatabase.getInstance(this@VRActivity).savedServerDao(),
                ServerCredentialStore.getInstance(this@VRActivity),
            ).migrateIfNeeded()
        }

        playlistQueueManager.onPlayItemRequested = { item ->
            playPlaylistItem(item)
        }

        // Ver bloco de comentario acima de `nativeKeyboardProxy`.
        nativeKeyboardProxy = EditText(this)
        addContentView(
            nativeKeyboardProxy,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        // KEYBOARD_ACTIVE (ver rust/bridge/src/lib.rs): em vez de uma flag
        // manual setada "na mao" em showNativeKeyboardFor/hideNativeKeyboard
        // (primeira versao desta correcao — fragil, porque o teclado pode
        // fechar por um caminho que NAO passa por `hideNativeKeyboard`, ex.
        // o usuario aperta o botao de fechar do proprio teclado nativo, e a
        // flag ficaria presa em "ativo" pra sempre), usa a visibilidade REAL
        // do IME que o proprio Android/sistema reporta via
        // `WindowInsetsCompat.Type.ime()`. Isso e disparado toda vez que a
        // visibilidade do IME muda de verdade, seja por que caminho for —
        // fonte da verdade unica, nunca dessincroniza.
        ViewCompat.setOnApplyWindowInsetsListener(window.decorView) { _, insets ->
            nativeSetKeyboardActive(insets.isVisible(WindowInsetsCompat.Type.ime()))
            insets
        }

        registerDebugReceiverIfDebuggable()
        EnvironmentRegistry.loadFromAssets(assets)
        try {
            nativeSetCustomEnvironmentsDir(customEnvironmentInstaller.environmentsRoot.absolutePath)
        } catch (_: UnsatisfiedLinkError) {
            // The frozen GLES back-end does not implement custom environments.
        }
        CoroutineScope(Dispatchers.IO).launch { customEnvironmentInstaller.registerInstalled() }

        // "Buffer estilo YouTube" (ver media_logic::buffer_gate no lado
        // Rust): reporta a RAM total do aparelho uma vez no startup, pra o
        // teto do buffer profundo pausado escalar pelo dispositivo real em
        // vez de um número fixo cravado pro Quest 3 — um eventual aparelho
        // com menos RAM recebe um teto proporcionalmente menor, um com mais
        // RAM fica limitado pelo teto máximo do buffer_gate (mais RAM não
        // significa "guarde dezenas de segundos de vídeo", o compositor VR
        // também disputa essa memória).
        val memoryInfo = ActivityManager.MemoryInfo()
        (getSystemService(ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memoryInfo)
        nativeSetDeviceTotalMemoryBytes(memoryInfo.totalMem)
        // MediaCodecList is read off the main thread; until the list arrives, the native side
        // creates decoders by MIME type.
        CoroutineScope(Dispatchers.IO).launch {
            nativeSetVideoDecoders(CodecCapabilityManager.nativeDecoderList())
        }

        // Set before the first XR frame so the environment never shows behind the intro; VRPresentation clears it.
        nativeSetIntroActive(!IntroSequenceController.hasCompletedIntroOnce)

        applyPersistedSettingsToNative()

        // F8: ANR e crash nativo (inclusive o abort do ART no teardown Vulkan)
        // não deixam rastro no handler de exceções da JVM abaixo — ApplicationExitInfo
        // é a única fonte pra essas duas classes de morte do processo. Custo: uma leitura no arranque, zero em runtime.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            com.tucavr.debug.ApplicationExitInfoReporter.checkAndReport(this)
        }

        // N6: Captura de crashes não tratados para arquivo de diagnóstico com session ID
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            val sid = currentSessionId ?: "--------"
            VRLog.e("Crash nao capturado na thread ${thread.name} (sessao $sid)", throwable)
            try {
                val debugDir = getExternalFilesDir("debug")
                if (debugDir != null) {
                    if (!debugDir.exists()) debugDir.mkdirs()
                    val timeStr = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                    val crashFile = File(debugDir, "crash-$sid-$timeStr.txt")
                    java.io.PrintWriter(java.io.FileWriter(crashFile)).use { writer ->
                        writer.println("Session ID: $sid")
                        writer.println("Timestamp: ${System.currentTimeMillis()}")
                        writer.println("Thread: ${thread.name} (ID: ${thread.id})")
                        // D-03: NUNCA interpolar currentPlaybackSource diretamente — o
                        // toString() sintetizado da data class de servidor (Smb/Ftp/Sftp/etc.)
                        // inclui o campo `password` em claro, e este arquivo sai do device via scripts/collect-debug.sh.
                        val (sourceType, sourceRedacted) =
                            com.tucavr.debug.DebugTelemetryExporter
                                .extractSourceInfo(currentPlaybackSource)
                        writer.println("Current Source: $sourceType $sourceRedacted")
                        writer.println("StackTrace:")
                        throwable.printStackTrace(writer)
                    }
                }
            } catch (_: Exception) {
            }
            previousHandler?.uncaughtException(thread, throwable)
        }

        // Handled in applyPersistedSettingsToNative()
    }

    private fun applyPersistedSettingsToNative() {
        nativeSetFoveationMode(FeatureFlags.getFoveatedRenderingMode(this))
        nativeSetPauseOnExit(FeatureFlags.isEnabled(this, FeatureFlags.Flag.PAUSE_ON_EXIT))
        nativeSetAmbientMode(FeatureFlags.isEnabled(this, FeatureFlags.Flag.AMBIENT_MODE))

        nativeSetEnvironmentBrightness(FeatureFlags.getEnvironmentBrightness(this))
        nativeSetScreenGlowIntensity(FeatureFlags.getScreenGlowIntensityFloat(this))
        nativeSetColorTemperature(FeatureFlags.getColorTemperature(this))
        nativeSetHdrLuminance(HdrLuminanceStore(this).get())
        nativeSetNightMode(FeatureFlags.isNightModeEnabled(this))

        nativeSetPassthroughEnabled(FeatureFlags.isEnabled(this, FeatureFlags.Flag.PASSTHROUGH))
        nativeSetPassthroughStyle(
            FeatureFlags.getPassthroughOpacity(this),
            FeatureFlags.getPassthroughEdgeRendering(this),
        )
        val initialMaskMode = FeatureFlags.getPassthroughMaskMode(this)
        val safeInitialMode =
            if (initialMaskMode == PassthroughMaskMode.PACKED_ALPHA.id) {
                PassthroughMaskMode.OFF.id
            } else {
                initialMaskMode
            }
        nativeSetChromaKeyMode(safeInitialMode)
        if (safeInitialMode == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeyColor(FeatureFlags.getChromaKeyColor(this))
            nativeSetChromaKeySimilarity(FeatureFlags.getChromaKeySimilarity(this))
            nativeSetChromaKeySmoothness(FeatureFlags.getChromaKeySmoothness(this))
            nativeSetChromaKeyMinSaturation(FeatureFlags.getChromaKeyMinSaturation(this))
            nativeSetChromaKeyLumaWeight(FeatureFlags.getChromaKeyLumaWeight(this))
            nativeSetChromaKeyDespill(FeatureFlags.getChromaKeyDespill(this))
        }

        nativeSetSpatialAudioMode(FeatureFlags.getSpatialAudioMode(this))
        nativeSetSpatialAudioHeadTracking(FeatureFlags.isEnabled(this, FeatureFlags.Flag.SPATIAL_HEAD_TRACKING))
        nativeSetAudioScreenLocked(FeatureFlags.isEnabled(this, FeatureFlags.Flag.SPATIAL_SCREEN_LOCKED))

        nativeSetHandTrackingEnabled(FeatureFlags.isEnabled(this, FeatureFlags.Flag.HAND_TRACKING))
        nativeSetDominantHand(FeatureFlags.getDominantHandMode(this).id)
        nativeSetSeekStepSeconds(FeatureFlags.getSeekStepSeconds(this))

        isDebugStatsEnabled = FeatureFlags.isEnabled(this, FeatureFlags.Flag.DEBUG_STATS_PANEL)
        refreshNativeDebugStatsStream()

        val fovDeg = FeatureFlags.getUiPanelFov(this)
        val distanceM = FeatureFlags.getUiPanelDistance(this)
        nativeSetUiPanelGeometry(distanceM, fovDeg)
        nativeSetByButtonAsBack(FeatureFlags.isEnabled(this, FeatureFlags.Flag.BY_BUTTON_AS_BACK))
        nativeSetHoverHapticsEnabled(FeatureFlags.isEnabled(this, FeatureFlags.Flag.HOVER_HAPTICS))
        nativeSetDirectVideoLayerEnabled(FeatureFlags.isEnabled(this, FeatureFlags.Flag.DIRECT_VIDEO_LAYER))
        if (lutStore.hasActiveLut()) {
            lutStore.getActiveLutBytes()?.let { bytes ->
                nativeLoadVideoLut(bytes)
            }
        } else {
            nativeClearVideoLut()
        }

        nativeSetUpscalingMode(upscalingStore.get().id)
        nativeSetMatchContentFrameRate(FeatureFlags.isEnabled(this, FeatureFlags.Flag.MATCH_CONTENT_FRAME_RATE))
        nativeSetNetworkConnectTimeoutSecs(networkPreferenceStore.getConnectTimeoutSeconds())
        nativeSetPreferredSubtitleLanguage(languageStore.toSubtitleLanguageTag(startupSystemLocale))
        applyScreenPreferencesToNative()
    }

    private fun applyScreenPreferencesToNative() {
        val curvature = screenPreferencesStore.getCurvature()
        nativeSetScreenCurvature(curvature.value)
        // The browser panel is left flat: its toolbar always starts showing flat geometry, so curving it here
        // would make the first press of its geometry toggle do nothing.
        val aspect = screenPreferencesStore.getAspect()
        nativeSetScreenAspect(aspect.width, aspect.height)
        nativeSetBedMode(screenPreferencesStore.isBedMode())
    }

    // The Activity's own resources keep the language it was launched in, so its string lookups go
    // through this context, rebuilt after a language switch.
    @Volatile
    private var localizedContextCache: Context? = null

    private fun localizedContext(): Context =
        localizedContextCache
            ?: languageStore.createLocalizedContext(
                this,
                systemLocale = startupSystemLocale,
                forceOverride = true,
            ).also { localizedContextCache = it }

    private fun applyLanguagePreference() {
        localizedContextCache = null
        java.util.Locale.setDefault(languageStore.resolveLocale(startupSystemLocale))
    }

    /**
     * Switches the active UI and subtitle language live by rebuilding the VirtualDisplay Presentations
     * without recreating the NativeActivity / OpenXR session.
     */
    fun setAppLanguage(language: LanguagePreferenceStore.AppLanguage) {
        languageStore.set(language)
        applyLanguagePreference()
        nativeSetPreferredSubtitleLanguage(languageStore.toSubtitleLanguageTag(startupSystemLocale))
        runOnUiThread {
            rebuildPresentations(com.tucavr.navigation.Destination.Settings, com.tucavr.screens.SettingsScreen.Category.LANGUAGE)
        }
    }

    /**
     * Restores all configurable settings to factory defaults while keeping saved servers, credentials,
     * playback history, playlists, and downloads untouched.
     */
    fun restoreAllSettingsDefaults() {
        SettingsResetter.resetAll(this)
        applyLanguagePreference()
        modalStatsCoordinator.resetAll()
        nativeSetFullStatsActive(modalStatsCoordinator.isFullStatsActive)
        nativeSetModalDocked(modalStatsCoordinator.isModalDocked, modalStatsCoordinator.dockedAzimuthDeg)
        nativeHideModalPanel()
        presentation?.hideFullDebugStats()
        ambientAudioManager.stopAmbient()
        nativeSetEnvironment(EnvironmentStore.DEFAULT_ENV)
        nativeResetScreenPosition()
        applyPersistedSettingsToNative()
        runOnUiThread {
            rebuildPresentations(com.tucavr.navigation.Destination.Settings, com.tucavr.screens.SettingsScreen.Category.ABOUT)
        }
    }

    private fun rebuildPresentations(
        destination: com.tucavr.navigation.Destination,
        settingsCategory: com.tucavr.screens.SettingsScreen.Category,
    ) {
        val controlsSnapshot = controlsPresentation?.snapshotUiState()

        virtualDisplay?.display?.let { display ->
            try {
                presentation?.dismiss()
            } catch (_: Exception) {
            }
            presentation =
                VRPresentation(
                    display = display,
                    activity = this,
                    initialDestination = destination,
                    initialSettingsCategory = settingsCategory,
                ).also { p ->
                    p.show()
                    if (xrSessionFocused) p.onXrSessionFocused()
                    if (currentPlaybackSource != null) {
                        p.updateMediaState(lastKnownMediaIsLoading, lastKnownMediaIsPlaying)
                    }
                    if (modalStatsCoordinator.isFullStatsActive) p.showFullDebugStats()
                }
        }

        controlsVirtualDisplay?.display?.let { display ->
            try {
                controlsPresentation?.dismiss()
            } catch (_: Exception) {
            }
            controlsPresentation =
                VRControlsPresentation(display, this) {
                    nativeTogglePlayPause()
                }.also { cp ->
                    cp.show()
                    cp.updatePassthroughState(FeatureFlags.isEnabled(this, FeatureFlags.Flag.PASSTHROUGH))
                    cp.onDebugStatsFlagChanged(isDebugStatsEnabled)
                    if (currentPlaybackSource != null && controlsSnapshot != null) {
                        cp.restoreUiState(controlsSnapshot)
                    }
                }
        }

        modalVirtualDisplay?.display?.let { display ->
            // Presentation.dismiss() does not hide the native modal quad, which would stay up empty
            // and swallow the next outside click. Compact stats keep the quad up instead: native
            // applies a pending show before a pending hide, so hiding and re-showing them below in
            // the same frame would leave the quad hidden.
            if (debugStatsMode != DebugStatsDisplayMode.COMPACT) modalPresentation?.dismissModal()
            try {
                modalPresentation?.dismiss()
            } catch (_: Exception) {
            }
            modalPresentation =
                VRModalPresentation(this, display).also { mp ->
                    mp.show()
                    if (debugStatsMode == DebugStatsDisplayMode.COMPACT) mp.showCompactDebugStats()
                }
        }

        browserPresentation?.refreshLocalization()
    }

    override fun onDestroy() {
        if (isGridModeActive) {
            isGridModeActive = false
            nativeSetGridModeActive(false)
            presentation?.hideGridOverlay()
        }
        subtitleRasterizer.shutdown()
        (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
            ?.unregisterAudioDeviceCallback(audioDeviceCallback)

        // R-02: Para o vídeo e decodificadores/áudio nativos antes do teardown nativo
        stopPlayback()

        DebugTelemetryExporter.onSessionEnded()
        debugEventLogWriter.close()
        debugReceiver?.let { unregisterReceiver(it) }
        debugReceiver = null

        // R-01: Desmontagem ordenada e completa das Presentations e VirtualDisplays
        nativeSetBrowserActive(false)
        try {
            browserPresentation?.dismiss()
        } catch (_: Exception) {
        }
        browserPresentation = null
        browserVirtualDisplay?.release()
        browserVirtualDisplay = null
        browserController = null

        try {
            modalPresentation?.dismiss()
        } catch (_: Exception) {
        }
        modalPresentation = null
        modalVirtualDisplay?.release()
        modalVirtualDisplay = null

        try {
            controlsPresentation?.dismiss()
        } catch (_: Exception) {
        }
        controlsPresentation = null
        controlsVirtualDisplay?.release()
        controlsVirtualDisplay = null

        try {
            presentation?.dismiss()
        } catch (_: Exception) {
        }
        presentation = null
        virtualDisplay?.release()
        virtualDisplay = null

        super.onDestroy()
    }

    /**
     * Chamado por [VRPresentation] quando um [KeyboardBinding] (campo de texto do painel VR)
     * ganha foco. Foca o [nativeKeyboardProxy] para abrir o teclado nativo do Meta Quest,
     * pre-preenchido com o texto atual do [target], herda o `inputType` e `imeOptions`,
     * e liga um [TextWatcher] que espelha as alterações de volta para o [target].
     */
    fun showNativeKeyboardFor(target: KeyboardBinding) {
        // Cancela qualquer fechamento de teclado pendente (evita corrida ao alternar entre campos)
        pendingHideRunnable?.let {
            nativeKeyboardProxy.removeCallbacks(it)
            pendingHideRunnable = null
        }

        keyboardMirrorWatcher?.let { nativeKeyboardProxy.removeTextChangedListener(it) }

        keyboardMirrorTarget = target
        nativeKeyboardProxy.inputType = target.inputType
        nativeKeyboardProxy.imeOptions = target.imeOptions

        val currentText = target.currentText()
        nativeKeyboardProxy.setText(currentText)
        nativeKeyboardProxy.setSelection(nativeKeyboardProxy.text.length)

        nativeKeyboardProxy.setOnEditorActionListener { _, actionId, _ ->
            keyboardMirrorTarget?.onImeAction(actionId)
            true
        }

        val watcher =
            object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) {}

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) {}

                override fun afterTextChanged(s: Editable) {
                    val current = keyboardMirrorTarget ?: return
                    val text = s.toString()
                    if (current.currentText().toString() != text) {
                        val sel = nativeKeyboardProxy.selectionStart.coerceIn(0, text.length)
                        current.onKeyboardText(text, sel)
                    }
                }
            }
        keyboardMirrorWatcher = watcher
        nativeKeyboardProxy.addTextChangedListener(watcher)

        // Delay de 300ms: mesmo valor usado pela amostra oficial (ver
        // comentario na declaracao de `nativeKeyboardProxy`) — sem ele, o
        // `requestFocus()` pode disparar antes da view estar de fato anexada
        // a janela (especialmente na primeira chamada, logo apos onCreate).
        nativeKeyboardProxy.postDelayed({
            nativeKeyboardProxy.requestFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val shown = imm.showSoftInput(nativeKeyboardProxy, InputMethodManager.SHOW_IMPLICIT)
            VRLog.d(
                "showNativeKeyboardFor: shown=$shown " +
                    "proxyDisplay=${nativeKeyboardProxy.display?.displayId} " +
                    "hasFocus=${nativeKeyboardProxy.hasFocus()}",
            )
        }, 300L)
    }

    /**
     * Sincroniza o texto do proxy da Activity quando o campo do painel sofre alteração
     * programática (ex.: colar, limpar, autocorreção).
     */
    fun syncKeyboardText(binding: KeyboardBinding) {
        if (keyboardMirrorTarget === binding) {
            val text = binding.currentText().toString()
            if (nativeKeyboardProxy.text.toString() != text) {
                keyboardMirrorWatcher?.let { nativeKeyboardProxy.removeTextChangedListener(it) }
                nativeKeyboardProxy.setText(text)
                nativeKeyboardProxy.setSelection(text.length)
                keyboardMirrorWatcher?.let { nativeKeyboardProxy.addTextChangedListener(it) }
            }
        }
    }

    /** Contraparte de [showNativeKeyboardFor] — chamado ao perder foco ou trocar de tela. */
    fun hideNativeKeyboard() {
        keyboardMirrorWatcher?.let { nativeKeyboardProxy.removeTextChangedListener(it) }
        keyboardMirrorWatcher = null
        keyboardMirrorTarget = null

        val runnable =
            object : Runnable {
                override fun run() {
                    nativeKeyboardProxy.clearFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(nativeKeyboardProxy.windowToken, 0)
                    if (pendingHideRunnable === this) {
                        pendingHideRunnable = null
                    }
                }
            }
        pendingHideRunnable = runnable
        nativeKeyboardProxy.postDelayed(runnable, 300L)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_AUTO_PLAY_PATH)?.let {
            pendingAutoPlayPath = it
            pendingAutoPlayScreenMode = intent.getIntExtra(EXTRA_SCREEN_MODE, -1)
            autoPlayDispatched = false
        }
        intent.getStringExtra(EXTRA_CAPTURE_PATH)?.let { nativeRequestFrameCapture(it) }
        intent.getStringExtra(EXTRA_ENVIRONMENT_ID)?.let { setVirtualEnvironment(it) }
        if (intent.hasExtra("camera_yaw") || intent.hasExtra("camera_x") || intent.hasExtra("camera_z")) {
            val yaw = intent.getFloatExtra("camera_yaw", 0.0f)
            val pitch = intent.getFloatExtra("camera_pitch", 0.0f)
            val x = intent.getFloatExtra("camera_x", 0.0f)
            val y = intent.getFloatExtra("camera_y", 0.0f)
            val z = intent.getFloatExtra("camera_z", 0.0f)
            nativeSetDebugCameraOffset(yaw, pitch, x, y, z)
        }
    }

    override fun onResume() {
        super.onResume()
        val activeEnv = environmentStore.getActiveEnvironment()
        val isPassthrough =
            PassthroughSyncPolicy.isPassthroughActive(
                activeEnvironmentId = activeEnv,
                isFlagEnabled = FeatureFlags.isEnabled(this, FeatureFlags.Flag.PASSTHROUGH),
            )
        nativeSetEnvironment(PassthroughSyncPolicy.resolveEffectiveEnvironment(activeEnv))
        nativeSetPassthroughEnabled(isPassthrough)
        controlsPresentation?.updatePassthroughState(isPassthrough)
        applySavedScreenTransform(activeEnv)
        presentation?.loadFiles()
        thermalMonitor.startMonitoring(callback = thermalCallback)
        pendingAutoPlayPath?.let { path ->
            if (!autoPlayDispatched) {
                autoPlayDispatched = true
                val mode = pendingAutoPlayScreenMode
                autoPlayHandler.postDelayed({
                    playFile(path)
                    if (mode >= 0) nativeSetScreenMode(mode)
                }, AUTO_PLAY_DELAY_MS)
            }
        }
        autoPlayHandler.post(playbackErrorPoll)
    }

    override fun onPause() {
        super.onPause()
        thermalMonitor.stopMonitoring(thermalCallback)
        autoPlayHandler.removeCallbacks(playbackErrorPoll)
        // R-03: Garante o salvamento do progresso antes da Activity ir a segundo plano
        currentPlaybackSource?.let {
            historyTracker.flushProgress(lastMediaProgressCurrent, lastMediaProgressTotal)
        }
    }

    companion object {
        init {
            System.loadLibrary("vrplayer_native")
        }

        @JvmStatic
        fun onNativeScreenTransformChanged(
            activity: VRActivity,
            envId: String?,
            posX: Float,
            posY: Float,
            posZ: Float,
            scaleX: Float,
            scaleY: Float,
        ) {
            activity.runOnUiThread {
                val targetEnv = envId?.takeIf { it.isNotBlank() } ?: activity.environmentStore.getActiveEnvironment()
                activity.screenTransformStore.save(targetEnv, posX, posY, posZ, scaleX, scaleY)
            }
        }

        @JvmStatic
        fun onNativeScreenTransformReset(
            activity: VRActivity,
            envId: String?,
        ) {
            activity.runOnUiThread {
                val targetEnv = envId?.takeIf { it.isNotBlank() } ?: activity.environmentStore.getActiveEnvironment()
                activity.screenTransformStore.reset(targetEnv)
            }
        }

        @JvmStatic
        fun onNativeSkipTrack(
            activity: VRActivity,
            delta: Int,
        ) {
            activity.runOnUiThread {
                activity.skipTrack(delta)
            }
        }

        @JvmStatic
        fun onGridSeekHovered(
            activity: VRActivity,
            deltaSeconds: Float,
        ) {
            activity.runOnUiThread {
                activity.presentation?.seekHoveredGridTile((deltaSeconds * 1000f).toLong())
            }
        }

        @JvmStatic
        fun onNativeStepSpeed(
            activity: VRActivity,
            delta: Int,
        ) {
            activity.runOnUiThread {
                activity.stepPlaybackSpeed(delta)
            }
        }

        private const val PICK_VIDEO_REQUEST_CODE = 1001
        private const val PICK_ENVIRONMENT_REQUEST_CODE = 1002
        private const val PICK_LUT_REQUEST_CODE = 1003

        // Ver hook de auto-play em onCreate/onNewIntent/onResume.
        const val EXTRA_AUTO_PLAY_PATH = "video_path"
        const val EXTRA_SCREEN_MODE = "screen_mode"
        const val EXTRA_CAPTURE_PATH = "capture_path"

        // Ver registerDebugReceiverIfDebuggable — troca o ScreenMode ou simula status termico
        // de um video ja tocando via adb, sem relançar o intent/autoplay acima.
        const val ACTION_DEBUG_SET_SCREEN_MODE = "com.tucavr.debug.SET_SCREEN_MODE"
        const val ACTION_DEBUG_CYCLE_SCREEN_MODE = "com.tucavr.debug.CYCLE_SCREEN_MODE"
        const val ACTION_DEBUG_SET_THERMAL_STATUS = "com.tucavr.debug.SET_THERMAL_STATUS"
        const val EXTRA_THERMAL_STATUS = "status"
        const val ACTION_DEBUG_SET_ENVIRONMENT = "com.tucavr.debug.SET_ENVIRONMENT"
        const val EXTRA_ENVIRONMENT_ID = "environment_id"
        const val ACTION_DEBUG_CAPTURE_FRAME = "com.tucavr.debug.CAPTURE_FRAME"
        const val ACTION_DEBUG_SET_CAMERA_OFFSET = "com.tucavr.debug.SET_CAMERA_OFFSET"

        // Ver ACTION_DEBUG_PLAY_SFTP em registerDebugReceiverIfDebuggable — playback SFTP
        // automatizado via adb, sem depender do headset estar sendo usado.
        const val ACTION_DEBUG_PLAY_SFTP = "com.tucavr.debug.PLAY_SFTP"
        const val EXTRA_SFTP_HOST = "host"
        const val EXTRA_SFTP_PORT = "port"
        const val EXTRA_SFTP_PATH = "path"
        const val EXTRA_SFTP_USER = "user"
        const val EXTRA_SFTP_PASSWORD = "password"
        const val ACTION_DEBUG_GENERATE_SCRUB_STRIP = "com.tucavr.debug.GENERATE_SCRUB_STRIP"
        private const val AUTO_PLAY_DELAY_MS = 3000L
        private const val PLAYBACK_ERROR_POLL_MS = 1000L

        // Dimensões nominais dos VirtualDisplays de UI e Controles (devem bater com o nativo C++).
        const val UI_DISPLAY_WIDTH = 1920
        const val UI_DISPLAY_HEIGHT = 960
        const val CONTROLS_DISPLAY_WIDTH = 1582
        const val CONTROLS_DISPLAY_HEIGHT = 800
        const val MODAL_DISPLAY_WIDTH = 1024
        const val MODAL_DISPLAY_HEIGHT = 768
        const val BROWSER_DISPLAY_WIDTH = 2560
        const val BROWSER_DISPLAY_HEIGHT = 1440

        @JvmStatic
        fun openFilePicker(activity: VRActivity) {
            activity.runOnUiThread {
                val intent =
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "video/*"
                    }
                activity.startActivityForResult(intent, PICK_VIDEO_REQUEST_CODE)
            }
        }

        @JvmStatic
        fun openEnvironmentFilePicker(activity: VRActivity) {
            activity.runOnUiThread {
                val intent =
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("model/gltf-binary", "application/octet-stream"))
                    }
                activity.startActivityForResult(intent, PICK_ENVIRONMENT_REQUEST_CODE)
            }
        }

        @JvmStatic
        fun openLutFilePicker(activity: VRActivity) {
            activity.runOnUiThread {
                val intent =
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                activity.startActivityForResult(intent, PICK_LUT_REQUEST_CODE)
            }
        }

        @JvmStatic
        fun setupVirtualDisplay(
            activity: VRActivity,
            surface: Surface,
            width: Int,
            height: Int,
        ) {
            activity.runOnUiThread {
                val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                activity.virtualDisplay =
                    displayManager.createVirtualDisplay(
                        "VR_UI_Display",
                        width, height, 160,
                        surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                    )

                activity.virtualDisplay?.display?.let { display ->
                    activity.presentation = VRPresentation(display, activity)
                    activity.presentation?.show()
                    if (activity.xrSessionFocused) activity.presentation?.onXrSessionFocused()
                }
            }
        }

        @JvmStatic
        fun onXrSessionFocused(activity: VRActivity) {
            activity.runOnUiThread {
                activity.xrSessionFocused = true
                activity.presentation?.onXrSessionFocused()
            }
        }

        private var lastDownTime: Long = 0

        @JvmStatic
        fun dispatchVRTouch(
            activity: VRActivity,
            x: Float,
            y: Float,
            action: Int,
        ) {
            activity.runOnUiThread {
                val now = android.os.SystemClock.uptimeMillis()
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    lastDownTime = now
                }

                val downTime = if (lastDownTime == 0L) now else lastDownTime
                val scaledX = (x * UI_DISPLAY_WIDTH.toFloat()).coerceIn(0f, UI_DISPLAY_WIDTH.toFloat())
                val scaledY = (y * UI_DISPLAY_HEIGHT.toFloat()).coerceIn(0f, UI_DISPLAY_HEIGHT.toFloat())
                val event =
                    android.view.MotionEvent.obtain(
                        downTime,
                        now,
                        action,
                        scaledX,
                        scaledY,
                        0,
                    )

                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN

                if (action == android.view.MotionEvent.ACTION_HOVER_MOVE) {
                    activity.presentation?.dispatchGenericMotionEvent(event)
                } else {
                    activity.presentation?.dispatchTouchEvent(event)
                }

                event.recycle()

                if (action == android.view.MotionEvent.ACTION_UP) {
                    lastDownTime = 0L
                }
            }
        }

        @JvmStatic
        fun dispatchVRScroll(
            activity: VRActivity,
            x: Float,
            y: Float,
            scrollDeltaY: Float,
        ) {
            activity.runOnUiThread {
                activity.presentation?.dispatchScroll(x, y, scrollDeltaY)
            }
        }

        @JvmStatic
        fun setupControlsVirtualDisplay(
            activity: VRActivity,
            surface: Surface,
            width: Int,
            height: Int,
        ) {
            activity.runOnUiThread {
                val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                activity.controlsVirtualDisplay =
                    displayManager.createVirtualDisplay(
                        "VR_Controls_Display",
                        width, height, 160,
                        surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                    )

                activity.controlsVirtualDisplay?.display?.let { display ->
                    activity.controlsPresentation =
                        VRControlsPresentation(display, activity) {
                            activity.nativeTogglePlayPause()
                        }
                    activity.controlsPresentation?.show()
                }
            }
        }

        private var lastControlsDownTime: Long = 0

        @JvmStatic
        fun dispatchControlsVRTouch(
            activity: VRActivity,
            x: Float,
            y: Float,
            action: Int,
        ) {
            activity.runOnUiThread {
                val now = android.os.SystemClock.uptimeMillis()
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    lastControlsDownTime = now
                }

                val downTime = if (lastControlsDownTime == 0L) now else lastControlsDownTime
                val event =
                    android.view.MotionEvent.obtain(
                        downTime,
                        now,
                        action,
                        x * CONTROLS_DISPLAY_WIDTH.toFloat(),
                        y * CONTROLS_DISPLAY_HEIGHT.toFloat(),
                        0,
                    )

                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN

                if (action == android.view.MotionEvent.ACTION_HOVER_MOVE) {
                    activity.controlsPresentation?.dispatchGenericMotionEvent(event)
                } else {
                    activity.controlsPresentation?.dispatchTouchEvent(event)
                }

                event.recycle()

                if (action == android.view.MotionEvent.ACTION_UP) {
                    lastControlsDownTime = 0L
                }
            }
        }

        @JvmStatic
        fun setupModalVirtualDisplay(
            activity: VRActivity,
            surface: Surface,
            width: Int,
            height: Int,
        ) {
            activity.runOnUiThread {
                val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                activity.modalVirtualDisplay =
                    displayManager.createVirtualDisplay(
                        "VR_Modal_Display",
                        width, height, 160,
                        surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                    )

                activity.modalVirtualDisplay?.display?.let { display ->
                    activity.modalPresentation = VRModalPresentation(activity, display)
                    activity.modalPresentation?.show()
                }
            }
        }

        private var lastModalDownTime: Long = 0

        @JvmStatic
        fun dispatchModalVRTouch(
            activity: VRActivity,
            x: Float,
            y: Float,
            action: Int,
        ) {
            activity.runOnUiThread {
                val now = android.os.SystemClock.uptimeMillis()
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    lastModalDownTime = now
                }

                val downTime = if (lastModalDownTime == 0L) now else lastModalDownTime
                val event =
                    android.view.MotionEvent.obtain(
                        downTime,
                        now,
                        action,
                        x * MODAL_DISPLAY_WIDTH.toFloat(),
                        y * MODAL_DISPLAY_HEIGHT.toFloat(),
                        0,
                    )

                event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN

                if (action == android.view.MotionEvent.ACTION_HOVER_MOVE) {
                    activity.modalPresentation?.dispatchGenericMotionEvent(event)
                } else {
                    activity.modalPresentation?.dispatchTouchEvent(event)
                }

                event.recycle()

                if (action == android.view.MotionEvent.ACTION_UP) {
                    lastModalDownTime = 0L
                }
            }
        }

        @JvmStatic
        fun dispatchModalVRScroll(
            activity: VRActivity,
            x: Float,
            y: Float,
            scrollDeltaY: Float,
        ) {
            activity.runOnUiThread {
                activity.modalPresentation?.dispatchScroll(x, y, scrollDeltaY)
            }
        }

        @JvmStatic
        fun setupBrowserVirtualDisplay(
            activity: VRActivity,
            surface: Surface,
            width: Int,
            height: Int,
        ) {
            activity.runOnUiThread {
                if (activity.isDestroyed || activity.isFinishing) return@runOnUiThread
                val displayManager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
                val dpi = VRBrowserController.DEFAULT_DPI
                activity.browserVirtualDisplay =
                    displayManager.createVirtualDisplay(
                        "VR_Browser_Display",
                        width, height, dpi,
                        surface,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
                    )

                activity.browserVirtualDisplay?.display?.let { display ->
                    // Isolate WebView onto the VirtualDisplay's own DisplayContext so Chromium
                    // never mutates VRActivity's displayId (which would break InputMethodManager
                    // for nativeKeyboardProxy on display 0 with b/117267690).
                    val browserContext = activity.createDisplayContext(display)
                    val controller = VRBrowserController(browserContext, width, height, dpi)
                    activity.browserController = controller
                    activity.browserPresentation =
                        VRWebBrowserPresentation(
                            context = activity,
                            display = display,
                            browserController = controller,
                        )
                    activity.browserPresentation?.show()
                }
            }
        }

        private var lastBrowserDownTime: Long = 0

        @JvmStatic
        fun dispatchBrowserTouch(
            activity: VRActivity,
            normX: Float,
            normY: Float,
            action: Int,
        ) {
            activity.runOnUiThread {
                val now = android.os.SystemClock.uptimeMillis()
                if (action == android.view.MotionEvent.ACTION_DOWN) {
                    lastBrowserDownTime = now
                }

                val downTime = if (lastBrowserDownTime == 0L) now else lastBrowserDownTime
                val event =
                    MotionEvent.obtain(
                        downTime,
                        now,
                        action,
                        normX * BROWSER_DISPLAY_WIDTH.toFloat(),
                        normY * BROWSER_DISPLAY_HEIGHT.toFloat(),
                        0,
                    )

                event.source = InputDevice.SOURCE_TOUCHSCREEN

                if (action == android.view.MotionEvent.ACTION_HOVER_MOVE) {
                    activity.browserPresentation?.dispatchGenericMotionEvent(event)
                } else {
                    activity.browserPresentation?.dispatchTouchEvent(event)
                }

                event.recycle()

                if (action == MotionEvent.ACTION_UP) {
                    lastBrowserDownTime = 0L
                }
            }
        }

        @JvmStatic
        fun dispatchBrowserScroll(
            activity: VRActivity,
            normX: Float,
            normY: Float,
            scrollDeltaY: Float,
        ) {
            activity.runOnUiThread {
                activity.browserPresentation?.dispatchScroll(normX, normY, scrollDeltaY)
            }
        }

        @JvmStatic
        fun dismissModalFromNative(activity: VRActivity) {
            activity.runOnUiThread {
                activity.onModalDismissedFromNative()
                activity.modalPresentation?.dismissModal()
            }
        }

        @JvmStatic
        fun dismissFullStatsFromNative(activity: VRActivity) {
            activity.runOnUiThread { activity.dismissFullStats() }
        }

        @JvmStatic
        fun handleBackFromNative(activity: VRActivity): Boolean {
            val latch = java.util.concurrent.CountDownLatch(1)
            var handled = false
            activity.runOnUiThread {
                try {
                    if (activity.controlsPresentation?.hasOpenPopup() == true) {
                        handled = activity.controlsPresentation?.dismissOpenPopup() ?: false
                    } else if (activity.modalPresentation?.hasActiveModal() == true) {
                        activity.onModalDismissedFromNative()
                        activity.modalPresentation?.dismissModal()
                        handled = true
                    } else {
                        handled = activity.presentation?.handleBack() ?: false
                    }
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(100, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            return handled
        }

        @JvmStatic
        fun updateMediaProgress(
            activity: VRActivity,
            currentSec: Float,
            totalSec: Float,
        ) {
            activity.runOnUiThread {
                activity.lastMediaProgressCurrent = currentSec
                activity.lastMediaProgressTotal = totalSec
                activity.controlsPresentation?.updateProgress(currentSec, totalSec)
                activity.presentation?.updatePlaybackProgress(currentSec, totalSec)
                // T9.2: mesmo hook que ja existia para a UI de controles —
                // chamado pelo C++ via JNI ~10x/segundo (ver
                // native/src/vr_player_app.cpp, `frameCount % 6 == 0` a
                // 60fps). O throttle de ~10s vive dentro do proprio
                // PlaybackHistoryTracker (PlaybackProgressThrottle) — aqui
                // so repassamos toda chamada, sem decidir throttle nesta
                // camada. Rodar dentro do mesmo runOnUiThread (em vez de
                // direto na thread JNI) mantem a mutacao do estado interno
                // do tracker (throttle/`current`) single-threaded, evitando
                // uma corrida de dados sem precisar de sincronizacao extra.
                activity.historyTracker.onProgress(currentSec, totalSec)
                activity.playlistQueueManager.onPlaybackProgress(currentSec, totalSec)
                activity.onVideoProfileProgress(currentSec, totalSec)
            }
        }

        @JvmStatic
        fun requestSubtitleRasterize(
            activity: VRActivity,
            seq: Long,
            utf8Text: ByteArray,
            alignment: Int,
            playResY: Float,
            packedSpans: IntArray?,
        ) {
            val text = String(utf8Text, Charsets.UTF_8)
            activity.subtitleRasterizer.requestRasterize(seq, text, alignment, playResY, packedSpans)
        }

        /**
         * "Buffer estilo YouTube" (ver media_logic::buffer_gate no lado
         * Rust): segundos de video ja bufferizados a frente do ponteiro de
         * reproducao, chamado na mesma cadencia de updateMediaProgress
         * (~10x/s). Alimenta a barra cinza (secondaryProgress) do SeekBar em
         * VRControlsPresentation — mesmo indicador que o YouTube usa.
         */
        @JvmStatic
        fun updateBufferedProgress(
            activity: VRActivity,
            bufferedAheadSec: Float,
        ) {
            activity.runOnUiThread {
                activity.controlsPresentation?.updateBufferedProgress(bufferedAheadSec)
            }
        }

        /**
         * Feedback de loading/play-pause — mesmo padrao/cadencia de
         * updateMediaProgress (chamado ~10x/s pelo C++ via JNI), mas SEM o
         * gate de `total > 0`: precisa dar sinal ja no primeiro load, antes
         * de qualquer duracao ser conhecida (ver comentario no C++). Estado
         * real da sessao Rust, nao um espelho otimista de cliques no
         * Kotlin — reage tambem a play/pause disparado pelo botao do
         * controle VR (ver toggle_video_state em vr_player_app.cpp).
         */
        @JvmStatic
        fun updateMediaState(
            activity: VRActivity,
            isLoading: Boolean,
            isPlaying: Boolean,
        ) {
            activity.lastKnownMediaIsLoading = isLoading
            activity.lastKnownMediaIsPlaying = isPlaying
            activity.runOnUiThread {
                activity.controlsPresentation?.updateMediaState(isLoading, isPlaying)
                activity.presentation?.updateMediaState(isLoading, isPlaying)
            }
        }

        // Estatísticas de debug (ver docs/DEBUGGING.md)
        @JvmStatic
        fun updateDebugHud(
            activity: VRActivity,
            text: String,
        ) {
            val sid = activity.currentSessionId
            if (sid != null) {
                val elapsed =
                    if (activity.sessionStartRealtimeMs > 0L) {
                        (android.os.SystemClock.elapsedRealtime() - activity.sessionStartRealtimeMs) / 1000f
                    } else {
                        0f
                    }
                DebugTelemetryExporter.recordHudSample(
                    context = activity,
                    sessionId = sid,
                    hudText = text,
                    source = activity.currentPlaybackSource,
                    elapsedSeconds = elapsed,
                )
            }

            val parsedStats = com.tucavr.debug.DebugStatsParser.parse(text)
            if (parsedStats != null) {
                if (sid != null) {
                    activity.debugEventLogWriter.recordSample(sid, parsedStats, System.currentTimeMillis())
                }
                activity.runOnUiThread {
                    activity.controlsPresentation?.updateQualityBadge(parsedStats.qualityLevel, parsedStats.qualityReason)
                    activity.maybeWarnQualityOverload(parsedStats.qualityReason)
                }
            }

            if (!activity.isDebugStatsEnabled) return
            activity.runOnUiThread {
                activity.modalPresentation?.updateDebugStats(text)
                activity.presentation?.updateFullDebugStats(text)
                activity.statsTelemetryListeners.forEach { it(text) }
            }
        }
    }

    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?,
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_VIDEO_REQUEST_CODE && resultCode == RESULT_OK) {
            data?.data?.let { uri ->
                processVideoUri(uri)
            }
        } else if (requestCode == PICK_ENVIRONMENT_REQUEST_CODE && resultCode == RESULT_OK) {
            data?.data?.let { uri -> importEnvironment(uri) }
        } else if (requestCode == PICK_LUT_REQUEST_CODE && resultCode == RESULT_OK) {
            data?.data?.let { uri -> loadLutFromUri(uri) }
        }
    }

    val customEnvironmentInstaller: CustomEnvironmentInstaller by lazy {
        CustomEnvironmentInstaller(
            environmentsRoot = File(filesDir, "environments"),
            dao = AppDatabase.getInstance(this).customEnvironmentDao(),
            validate = ::nativeValidateEnvironmentFile,
            transcodeTextures = ::nativeTranscodeEnvironmentTextures,
        )
    }

    private fun importEnvironment(uri: Uri) {
        CoroutineScope(Dispatchers.IO).launch {
            val result =
                try {
                    val name = displayNameOf(uri)?.substringBeforeLast('.') ?: ""
                    contentResolver.openInputStream(uri)?.let { customEnvironmentInstaller.install(name, it) }
                        ?: InstallResult.Failed
                } catch (e: IOException) {
                    InstallResult.Failed
                } catch (e: SecurityException) {
                    InstallResult.Failed
                }
            val messageRes =
                when (result) {
                    is InstallResult.Installed -> R.string.env_import_success
                    is InstallResult.Rejected -> resources.getIdentifier(result.messageKey, "string", packageName)
                    InstallResult.Failed -> R.string.env_import_failed
                }
            withContext(Dispatchers.Main) {
                val text = localizedContext().getString(messageRes.takeIf { it != 0 } ?: R.string.env_import_failed)
                Toast.makeText(this@VRActivity, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun displayNameOf(uri: Uri): String? =
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }

    @Volatile
    var currentSessionId: String? = null
        private set

    @Volatile
    private var sessionStartRealtimeMs: Long = 0L

    // F6: log de eventos por sessão — ver com.tucavr.debug.DebugEventLog.
    private val debugEventLogWriter by lazy { com.tucavr.debug.DebugEventLogWriter(this) }

    // Set while the playlist queue starts an item. With the browser or Full Stats up, Home and the
    // controls are hidden, so the queue only gets there by advancing on its own (#298).
    private var queueDrivenStart = false

    // Set while playback is launched from the in-app browser (#115) so startSession preserves the
    // suspended browser page and stopPlayback returns directly to it instead of Home.
    private var browserDrivenStart = false
    private var returnToBrowserOnPlaybackExit = false

    private fun startSession(source: PlaybackSource) {
        val sessionId = java.util.UUID.randomUUID().toString().replace("-", "").take(8)
        currentSessionId = sessionId
        sessionStartRealtimeMs = android.os.SystemClock.elapsedRealtime()
        VRLog.activeSessionId = sessionId
        val (sourceType, sourceRedacted) = com.tucavr.debug.DebugTelemetryExporter.extractSourceInfo(source)
        VRLog.i("Starting playback session $sessionId for $sourceType $sourceRedacted")
        nativeSetSessionId(sessionId)
        ambientAudioManager.setDucked(true)
        // The browser and Full Stats would otherwise stay up over the video. A playlist advancing
        // on its own leaves them alone: the user is reading the page or watching the stats (#298).
        if (!queueDrivenStart && !browserDrivenStart) {
            if (playlistQueueManager.currentPlaylist != null) {
                playlistQueueManager.clearQueue()
            }
            returnToBrowserOnPlaybackExit = false
            closeBrowserSession()
            runOnUiThread {
                dismissFullStats()
                controlsPresentation?.dismissOpenPopup()
                modalPresentation?.dismiss()
            }
        } else if (browserDrivenStart) {
            if (playlistQueueManager.currentPlaylist != null) {
                playlistQueueManager.clearQueue()
            }
            runOnUiThread { dismissFullStats() }
        }
        // T7.6: informa o idioma ativo para a auto-selecao de faixa de
        // legenda embutida (aplicada no proximo load nativo, se o usuario nao
        // tiver escolhido uma faixa manualmente).
        nativeSetPreferredSubtitleLanguage(languageStore.toSubtitleLanguageTag(startupSystemLocale))
    }

    // T9.1-T9.3: os 3 entry points de playback (playFile/playUrl/playSmb) sao
    // exatamente onde path/titulo/fonte estao disponiveis para popular o
    // historico — chamam `historyTracker.startTracking` ANTES de iniciar a
    // reproducao nativa. `resumeAtMs` (T9.3, opcional, do prompt "Retomar de
    // XX:XX?" — ver VRPresentation.renderResumePrompt) vai direto como
    // posicao inicial pro load nativo (rust/core/src/playback.rs::load_at ja
    // faz seek + pre-roll durante a ABERTURA), em vez do antigo padrao de
    // carregar do zero e soh depois agendar um segundo nativeSeekVideo com
    // delay fixo — isso fazia DOIS carregamentos completos por resume (mais
    // lento) e, se o usuario trocasse de video antes do delay expirar, o
    // seek atrasado disparava contra a sessao NOVA (ja de outro video).

    private fun applyFormat3dOverride(source: PlaybackSource) {
        val profileFormat = activeVideoScreenFormat
        if (profileFormat != null) {
            nativeSetScreenModeOverride(profileFormat)
            nativeSetScreenMode(profileFormat)
        } else {
            val cached = format3dStore.get(source.historyKey())
            nativeSetScreenModeOverride(cached ?: -1)
        }
        nativeSetSpeed(activeVideoPlaybackSpeed)
        controlsPresentation?.syncPlaybackSpeed(activeVideoPlaybackSpeed)
        nativeSetVolume(getGlobalVolume())
        controlsPresentation?.syncVolume(getGlobalVolume())
        controlsPresentation?.syncRandomSkipState(isRandomSkipEnabled)
        nativeSetColorAdjustments(
            activeVideoBrightness,
            activeVideoContrast,
            activeVideoSaturation,
            activeVideoShadows,
            activeVideoTintHue,
            activeVideoTintStrength,
        )
        controlsPresentation?.syncColorAdjustments(
            activeVideoBrightness,
            activeVideoContrast,
            activeVideoSaturation,
            activeVideoShadows,
            activeVideoTintHue,
            activeVideoTintStrength,
        )
        val fov = fisheyeFovStore.get(source.historyKey())
        nativeSetFisheyeFov(fov)
        applyPassthroughMaskForSource(source)
    }

    private fun applyPassthroughMaskForSource(source: PlaybackSource) {
        val title = resolveSourceTitle(source)
        val savedOverride = activeVideoPassthroughMaskMode
        val isPackedAlpha = PackedAlphaDetector.isPackedAlpha(title)
        val isPassthroughNamed = title.contains("passthrough", ignoreCase = true)

        // Passthrough is strictly per-video: use the video's saved profile setting if present,
        // otherwise auto-enable only for _alpha / Passthrough-named videos and keep OFF for normal videos.
        val effectivePassthrough =
            activeVideoPassthroughEnabled ?: (isPackedAlpha || isPassthroughNamed)
        activeVideoEffectivePassthrough = effectivePassthrough
        nativeSetPassthroughEnabled(effectivePassthrough)
        runOnUiThread {
            controlsPresentation?.updatePassthroughState(effectivePassthrough)
        }

        val effectiveMode =
            when {
                savedOverride != null -> savedOverride
                isPackedAlpha -> PassthroughMaskMode.PACKED_ALPHA.id
                isPassthroughNamed -> PassthroughMaskMode.CHROMA_KEY.id
                else -> PassthroughMaskMode.OFF.id
            }
        applyPassthroughMaskModeNative(effectiveMode)
        syncPassthroughMaskToggleUi(effectiveMode, title)
        // If this video is using Chroma Key (e.g. a blue-screen or green-screen Passthrough video)
        // and does not yet have a saved per-video chroma color, automatically sample the frame to
        // detect the exact screen color (e.g. #2C5793 steel blue or #00FF00 green).
        if (effectiveMode == PassthroughMaskMode.CHROMA_KEY.id && activeVideoChromaKeyColor == null) {
            autoDetectAndApplyChromaForCurrentVideo(activeVideoProfileKey)
        }
    }

    private fun applyPassthroughMaskModeNative(mode: Int) {
        nativeSetChromaKeyMode(mode)
        when (mode) {
            PassthroughMaskMode.PACKED_ALPHA.id -> {
                nativeSetChromaKeySimilarity(FeatureFlags.getPackedAlphaOpacityMultiplier(this))
                nativeSetChromaKeySmoothness(FeatureFlags.getPackedAlphaCutoff(this))
                nativeSetChromaKeyColor(FeatureFlags.getPackedAlphaChoke(this))
                nativeSetPackedAlphaFalloff(FeatureFlags.getPackedAlphaFalloff(this))
            }
            PassthroughMaskMode.CHROMA_KEY.id -> {
                nativeSetChromaKeyColor(getEffectiveChromaKeyColor())
                nativeSetChromaKeySimilarity(getEffectiveChromaKeySimilarity())
                nativeSetChromaKeySmoothness(getEffectiveChromaKeySmoothness())
                nativeSetChromaKeyMinSaturation(getEffectiveChromaKeyMinSaturation())
                nativeSetChromaKeyLumaWeight(getEffectiveChromaKeyLumaWeight())
                nativeSetChromaKeyDespill(getEffectiveChromaKeyDespill())
            }
        }
    }

    private fun autoDetectAndApplyChromaForCurrentVideo(expectedProfileKey: String?) {
        detectCurrentVideoChromaKey { detected ->
            if (detected == null || detected.confidence < 0.25f) return@detectCurrentVideoChromaKey
            if (expectedProfileKey != null && activeVideoProfileKey != expectedProfileKey) return@detectCurrentVideoChromaKey
            if (nativeGetChromaKeyMode() != PassthroughMaskMode.CHROMA_KEY.id) return@detectCurrentVideoChromaKey

            val color = detected.colorRgb and 0x00FFFFFF
            val sim = detected.suggestedSimilarity.coerceIn(0.15f, 0.65f)
            activeVideoChromaKeyColor = color
            activeVideoChromaKeySimilarity = sim
            nativeSetChromaKeyColor(color)
            nativeSetChromaKeySimilarity(sim)
            nativeSetChromaKeySmoothness(getEffectiveChromaKeySmoothness())
            nativeSetChromaKeyMinSaturation(getEffectiveChromaKeyMinSaturation())
            nativeSetChromaKeyLumaWeight(getEffectiveChromaKeyLumaWeight())
            nativeSetChromaKeyDespill(getEffectiveChromaKeyDespill())
            android.util.Log.i(
                "VRActivity",
                "Auto-detected chroma color=#%06X sim=%.2f conf=%.2f for '%s'".format(
                    color,
                    sim,
                    detected.confidence,
                    activeVideoProfileTitle,
                ),
            )
            val key = activeVideoProfileKey ?: return@detectCurrentVideoChromaKey
            videoProfileStore.updatePassthroughMaskMode(
                videoKey = key,
                title = activeVideoProfileTitle,
                passthroughMaskMode = PassthroughMaskMode.CHROMA_KEY.id,
                chromaKeyColor = color,
                chromaKeySimilarity = sim,
            )
        }
    }

    private fun shouldShowPassthroughMaskToggle(
        effectiveMode: Int,
        title: String,
    ): Boolean = true

    private fun syncPassthroughMaskToggleUi(
        effectiveMode: Int = nativeGetChromaKeyMode(),
        title: String = activeVideoProfileTitle,
    ) {
        val displayedMode = if (isEffectivePassthroughEnabled()) effectiveMode else PassthroughMaskMode.OFF.id
        controlsPresentation?.syncPassthroughMaskMode(
            mode = displayedMode,
            visible = shouldShowPassthroughMaskToggle(displayedMode, title),
        )
    }

    fun onVideoPassthroughMaskModeChanged(mode: Int) {
        val clamped = mode.coerceIn(0, 2)
        activeVideoPassthroughMaskMode = clamped
        if (clamped != PassthroughMaskMode.OFF.id && !isEffectivePassthroughEnabled()) {
            activeVideoPassthroughEnabled = true
            activeVideoEffectivePassthrough = true
            nativeSetPassthroughEnabled(true)
            runOnUiThread {
                controlsPresentation?.updatePassthroughState(true)
            }
        }
        applyPassthroughMaskModeNative(clamped)
        syncPassthroughMaskToggleUi(clamped)
        persistActiveVideoChromaProfile()
    }

    fun getEffectiveChromaKeyColor(): Int = activeVideoChromaKeyColor ?: FeatureFlags.getChromaKeyColor(this)

    fun getEffectiveChromaKeySimilarity(): Float = activeVideoChromaKeySimilarity ?: FeatureFlags.getChromaKeySimilarity(this)

    fun getEffectiveChromaKeySmoothness(): Float = activeVideoChromaKeySmoothness ?: FeatureFlags.getChromaKeySmoothness(this)

    fun getEffectiveChromaKeyMinSaturation(): Float =
        activeVideoChromaKeyMinSaturation ?: FeatureFlags.getChromaKeyMinSaturation(this)

    fun getEffectiveChromaKeyLumaWeight(): Float = activeVideoChromaKeyLumaWeight ?: FeatureFlags.getChromaKeyLumaWeight(this)

    fun getEffectiveChromaKeyDespill(): Float = activeVideoChromaKeyDespill ?: FeatureFlags.getChromaKeyDespill(this)

    fun onVideoChromaColorChanged(color: Int) {
        val masked = color and 0x00FFFFFF
        activeVideoChromaKeyColor = masked
        FeatureFlags.setChromaKeyColor(this, masked)
        if (nativeGetChromaKeyMode() == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeyColor(masked)
        }
        persistActiveVideoChromaProfile()
    }

    fun onVideoChromaSimilarityChanged(similarity: Float) {
        val clamped = similarity.coerceIn(0.01f, 1.0f)
        activeVideoChromaKeySimilarity = clamped
        FeatureFlags.setChromaKeySimilarity(this, clamped)
        if (nativeGetChromaKeyMode() == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeySimilarity(clamped)
        }
        persistActiveVideoChromaProfile()
    }

    fun onVideoChromaSmoothnessChanged(smoothness: Float) {
        val clamped = smoothness.coerceIn(0.001f, 0.5f)
        activeVideoChromaKeySmoothness = clamped
        FeatureFlags.setChromaKeySmoothness(this, clamped)
        if (nativeGetChromaKeyMode() == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeySmoothness(clamped)
        }
        persistActiveVideoChromaProfile()
    }

    fun onVideoChromaMinSaturationChanged(minSat: Float) {
        val clamped = minSat.coerceIn(0.0f, 1.0f)
        activeVideoChromaKeyMinSaturation = clamped
        FeatureFlags.setChromaKeyMinSaturation(this, clamped)
        if (nativeGetChromaKeyMode() == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeyMinSaturation(clamped)
        }
        persistActiveVideoChromaProfile()
    }

    fun onVideoChromaLumaWeightChanged(lumaWeight: Float) {
        val clamped = lumaWeight.coerceIn(0.0f, 1.0f)
        activeVideoChromaKeyLumaWeight = clamped
        FeatureFlags.setChromaKeyLumaWeight(this, clamped)
        if (nativeGetChromaKeyMode() == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeyLumaWeight(clamped)
        }
        persistActiveVideoChromaProfile()
    }

    fun onVideoChromaDespillChanged(despill: Float) {
        val clamped = despill.coerceIn(0.0f, 1.0f)
        activeVideoChromaKeyDespill = clamped
        FeatureFlags.setChromaKeyDespill(this, clamped)
        if (nativeGetChromaKeyMode() == PassthroughMaskMode.CHROMA_KEY.id) {
            nativeSetChromaKeyDespill(clamped)
        }
        persistActiveVideoChromaProfile()
    }

    private fun persistActiveVideoChromaProfile() {
        val key = activeVideoProfileKey ?: return
        videoProfileStore.updatePassthroughMaskMode(
            videoKey = key,
            title = activeVideoProfileTitle,
            passthroughMaskMode = activeVideoPassthroughMaskMode,
            passthroughEnabled = activeVideoPassthroughEnabled,
            chromaKeyColor = activeVideoChromaKeyColor,
            chromaKeySimilarity = activeVideoChromaKeySimilarity,
            chromaKeySmoothness = activeVideoChromaKeySmoothness,
            chromaKeyMinSaturation = activeVideoChromaKeyMinSaturation,
            chromaKeyLumaWeight = activeVideoChromaKeyLumaWeight,
            chromaKeyDespill = activeVideoChromaKeyDespill,
        )
    }

    fun toggleChromaPackedAlphaMode(): Int {
        val ptOn = isEffectivePassthroughEnabled()
        val currentMode = if (ptOn) nativeGetChromaKeyMode() else PassthroughMaskMode.OFF.id
        val nextMode =
            when (currentMode) {
                PassthroughMaskMode.OFF.id -> PassthroughMaskMode.PACKED_ALPHA.id
                PassthroughMaskMode.PACKED_ALPHA.id -> PassthroughMaskMode.CHROMA_KEY.id
                else -> PassthroughMaskMode.OFF.id
            }
        if (nextMode == PassthroughMaskMode.OFF.id) {
            activeVideoPassthroughEnabled = false
            activeVideoEffectivePassthrough = false
            nativeSetPassthroughEnabled(false)
            runOnUiThread {
                controlsPresentation?.updatePassthroughState(false)
            }
        }
        onVideoPassthroughMaskModeChanged(nextMode)
        if (nextMode == PassthroughMaskMode.CHROMA_KEY.id && activeVideoChromaKeyColor == null) {
            autoDetectAndApplyChromaForCurrentVideo(activeVideoProfileKey)
        }
        return nextMode
    }

    fun isCurrentVideoPackedAlpha(): Boolean =
        currentPlaybackSource?.let { src ->
            PackedAlphaDetector.isPackedAlpha(resolveSourceTitle(src))
        } ?: false

    internal fun resolveSourceTitle(src: PlaybackSource): String =
        when (src) {
            is PlaybackSource.LocalFile -> File(src.path).name
            is PlaybackSource.Http -> src.url
            is PlaybackSource.Smb -> src.path.substringAfterLast("/")
            is PlaybackSource.Ftp -> src.path.substringAfterLast("/")
            is PlaybackSource.Sftp -> src.path.substringAfterLast("/")
            is PlaybackSource.Nfs -> src.path.substringAfterLast("/")
            is PlaybackSource.Dlna -> src.title
            is PlaybackSource.Webdav -> src.path.substringAfterLast("/")
        }

    private val videoProfileStore by lazy { com.tucavr.history.VideoProfileStore(this) }
    val colorPresetStore by lazy { com.tucavr.history.ColorPresetStore(this) }
    private val globalVolumePrefs by lazy { getSharedPreferences("tucavr_global_prefs", MODE_PRIVATE) }

    fun getGlobalVolume(): Float = globalVolumePrefs.getFloat("global_volume", 1.0f).coerceIn(0.0f, 1.0f)

    fun setGlobalVolume(volume: Float) {
        val clamped = if (volume.isFinite()) volume.coerceIn(0.0f, 1.0f) else 1.0f
        globalVolumePrefs.edit().putFloat("global_volume", clamped).apply()
        nativeSetVolume(clamped)
    }
    private var activeVideoProfileKey: String? = null
    private var activeVideoProfileTitle: String = ""
    private var activeVideoScreenFormat: Int? = null
    private var activeVideoPlaybackSpeed: Float = 1.0f
    var activeVideoBrightness: Float = 0.0f
        private set
    var activeVideoContrast: Float = 1.0f
        private set
    var activeVideoSaturation: Float = 1.0f
        private set
    var activeVideoShadows: Float = 0.0f
        private set
    var activeVideoTintHue: Float = 0.0f
        private set
    var activeVideoTintStrength: Float = 0.0f
        private set
    private var activeVideoHasCustomColor: Boolean = false
    private var activeVideoPassthroughEnabled: Boolean? = null
    private var activeVideoEffectivePassthrough: Boolean = false
    var activeVideoPassthroughMaskMode: Int? = null
        private set

    fun isEffectivePassthroughEnabled(): Boolean =
        if (activeVideoProfileKey != null) {
            activeVideoEffectivePassthrough
        } else {
            FeatureFlags.isEnabled(this, FeatureFlags.Flag.PASSTHROUGH)
        }
    private var activeVideoChromaKeyColor: Int? = null
    private var activeVideoChromaKeySimilarity: Float? = null
    private var activeVideoChromaKeySmoothness: Float? = null
    private var activeVideoChromaKeyMinSaturation: Float? = null
    private var activeVideoChromaKeyLumaWeight: Float? = null
    private var activeVideoChromaKeyDespill: Float? = null
    private var lastProfileSaveAtMs: Long = 0L

    fun previewOriginalColors(showOriginal: Boolean) {
        if (showOriginal) {
            nativeSetColorAdjustments(0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f)
        } else {
            nativeSetColorAdjustments(
                activeVideoBrightness,
                activeVideoContrast,
                activeVideoSaturation,
                activeVideoShadows,
                activeVideoTintHue,
                activeVideoTintStrength,
            )
        }
    }

    fun openDefaultColorModal() {
        runOnUiThread {
            prepareCenteredModal()
            modalPresentation?.showDefaultColorModal()
        }
    }

    fun onDefaultColorEnabledChanged(enabled: Boolean) {
        if (activeVideoProfileKey == null || activeVideoHasCustomColor) return
        val c =
            if (enabled) {
                FeatureFlags.getDefaultColorSettings(this)
            } else {
                FeatureFlags.DefaultColorSettings()
            }
        applyActiveColorWithoutMarkingCustom(
            c.brightness,
            c.contrast,
            c.saturation,
            c.shadows,
            c.tintHue,
            c.tintStrength,
        )
    }

    fun onDefaultColorSettingsChanged(
        brightness: Float,
        contrast: Float,
        saturation: Float,
        shadows: Float,
        tintHue: Float,
        tintStrength: Float,
    ) {
        if (activeVideoProfileKey == null || activeVideoHasCustomColor) return
        if (!FeatureFlags.isDefaultColorEnabled(this)) return
        applyActiveColorWithoutMarkingCustom(
            brightness,
            contrast,
            saturation,
            shadows,
            tintHue,
            tintStrength,
        )
    }

    private fun applyActiveColorWithoutMarkingCustom(
        brightness: Float,
        contrast: Float,
        saturation: Float,
        shadows: Float,
        tintHue: Float,
        tintStrength: Float,
    ) {
        activeVideoBrightness = if (brightness.isFinite()) brightness.coerceIn(-0.5f, 0.5f) else 0.0f
        activeVideoContrast = if (contrast.isFinite()) contrast.coerceIn(0.5f, 1.5f) else 1.0f
        activeVideoSaturation = if (saturation.isFinite()) saturation.coerceIn(0.0f, 2.0f) else 1.0f
        activeVideoShadows = if (shadows.isFinite()) shadows.coerceIn(-0.5f, 0.5f) else 0.0f
        activeVideoTintHue = if (tintHue.isFinite()) ((tintHue % 360f) + 360f) % 360f else 0.0f
        activeVideoTintStrength = if (tintStrength.isFinite()) tintStrength.coerceIn(0.0f, 1.0f) else 0.0f
        nativeSetColorAdjustments(
            activeVideoBrightness,
            activeVideoContrast,
            activeVideoSaturation,
            activeVideoShadows,
            activeVideoTintHue,
            activeVideoTintStrength,
        )
        controlsPresentation?.syncColorAdjustments(
            activeVideoBrightness,
            activeVideoContrast,
            activeVideoSaturation,
            activeVideoShadows,
            activeVideoTintHue,
            activeVideoTintStrength,
        )
    }

    fun onVideoColorAdjustmentsChanged(
        brightness: Float,
        contrast: Float,
        saturation: Float,
        shadows: Float,
        tintHue: Float,
        tintStrength: Float,
    ) {
        activeVideoHasCustomColor = true
        activeVideoBrightness = if (brightness.isFinite()) brightness.coerceIn(-0.5f, 0.5f) else 0.0f
        activeVideoContrast = if (contrast.isFinite()) contrast.coerceIn(0.5f, 1.5f) else 1.0f
        activeVideoSaturation = if (saturation.isFinite()) saturation.coerceIn(0.0f, 2.0f) else 1.0f
        activeVideoShadows = if (shadows.isFinite()) shadows.coerceIn(-0.5f, 0.5f) else 0.0f
        activeVideoTintHue = if (tintHue.isFinite()) ((tintHue % 360f) + 360f) % 360f else 0.0f
        activeVideoTintStrength = if (tintStrength.isFinite()) tintStrength.coerceIn(0.0f, 1.0f) else 0.0f
        nativeSetColorAdjustments(
            activeVideoBrightness,
            activeVideoContrast,
            activeVideoSaturation,
            activeVideoShadows,
            activeVideoTintHue,
            activeVideoTintStrength,
        )
        val key = activeVideoProfileKey ?: return
        videoProfileStore.updateColorAdjustments(
            videoKey = key,
            title = activeVideoProfileTitle,
            brightness = activeVideoBrightness,
            contrast = activeVideoContrast,
            saturation = activeVideoSaturation,
            shadows = activeVideoShadows,
            colorTintHue = activeVideoTintHue,
            colorTintStrength = activeVideoTintStrength,
        )
    }

    fun onVideoScreenFormatChanged(screenFormat: Int?) {
        activeVideoScreenFormat = screenFormat?.takeIf { it >= 0 }
        val key = activeVideoProfileKey ?: return
        videoProfileStore.updateScreenFormat(key, activeVideoProfileTitle, activeVideoScreenFormat)
    }

    fun onVideoPlaybackSpeedChanged(speed: Float) {
        activeVideoPlaybackSpeed = if (speed.isFinite() && speed in 0.25f..4.0f) speed else 1.0f
        val key = activeVideoProfileKey ?: return
        videoProfileStore.updatePlaybackSpeed(key, activeVideoProfileTitle, activeVideoPlaybackSpeed)
    }

    fun stepPlaybackSpeed(delta: Int) {
        if (delta == 0) return
        val presets = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val currentIdx =
            presets.indices.minByOrNull { kotlin.math.abs(presets[it] - activeVideoPlaybackSpeed) }
                ?: presets.indexOf(1.0f)
        val nextIdx = (currentIdx + delta).coerceIn(0, presets.lastIndex)
        val newSpeed = presets[nextIdx]
        nativeSetSpeed(newSpeed)
        onVideoPlaybackSpeedChanged(newSpeed)
        controlsPresentation?.syncPlaybackSpeed(newSpeed)
        modalPresentation?.showSpeedBadge(newSpeed)
    }

    private fun onVideoProfileProgress(
        currentSec: Float,
        totalSec: Float,
    ) {
        val key = activeVideoProfileKey ?: return
        if (currentSec <= 0.5f) return
        val now = System.currentTimeMillis()
        if (now - lastProfileSaveAtMs >= 3_000L) {
            lastProfileSaveAtMs = now
            videoProfileStore.save(
                videoKey = key,
                title = activeVideoProfileTitle,
                lastPlayedMs = (currentSec * 1000f).toLong(),
                durationMs = (totalSec * 1000f).toLong(),
                screenFormat = activeVideoScreenFormat,
                playbackSpeed = activeVideoPlaybackSpeed,
                brightness = activeVideoBrightness,
                contrast = activeVideoContrast,
                saturation = activeVideoSaturation,
                shadows = activeVideoShadows,
                colorTintHue = activeVideoTintHue,
                colorTintStrength = activeVideoTintStrength,
                hasCustomColor = activeVideoHasCustomColor,
                passthroughEnabled = activeVideoPassthroughEnabled,
                passthroughMaskMode = activeVideoPassthroughMaskMode,
                chromaKeyColor = activeVideoChromaKeyColor,
                chromaKeySimilarity = activeVideoChromaKeySimilarity,
                chromaKeySmoothness = activeVideoChromaKeySmoothness,
                chromaKeyMinSaturation = activeVideoChromaKeyMinSaturation,
                chromaKeyLumaWeight = activeVideoChromaKeyLumaWeight,
                chromaKeyDespill = activeVideoChromaKeyDespill,
                updatedAtMs = now,
            )
        }
    }

    private fun flushActiveVideoProfile() {
        val key = activeVideoProfileKey ?: return
        if (lastMediaProgressCurrent <= 0.5f) return
        val now = System.currentTimeMillis()
        lastProfileSaveAtMs = now
        videoProfileStore.save(
            videoKey = key,
            title = activeVideoProfileTitle,
            lastPlayedMs = (lastMediaProgressCurrent * 1000f).toLong(),
            durationMs = (lastMediaProgressTotal * 1000f).toLong(),
            screenFormat = activeVideoScreenFormat,
            playbackSpeed = activeVideoPlaybackSpeed,
            brightness = activeVideoBrightness,
            contrast = activeVideoContrast,
            saturation = activeVideoSaturation,
            shadows = activeVideoShadows,
            colorTintHue = activeVideoTintHue,
            colorTintStrength = activeVideoTintStrength,
            hasCustomColor = activeVideoHasCustomColor,
            passthroughEnabled = activeVideoPassthroughEnabled,
            passthroughMaskMode = activeVideoPassthroughMaskMode,
            chromaKeyColor = activeVideoChromaKeyColor,
            chromaKeySimilarity = activeVideoChromaKeySimilarity,
            chromaKeySmoothness = activeVideoChromaKeySmoothness,
            chromaKeyMinSaturation = activeVideoChromaKeyMinSaturation,
            chromaKeyLumaWeight = activeVideoChromaKeyLumaWeight,
            chromaKeyDespill = activeVideoChromaKeyDespill,
            updatedAtMs = now,
        )
    }

    private fun prepareVideoProfileForPlayback(
        videoKey: String,
        title: String,
        explicitResumeAtMs: Long?,
    ): Long {
        flushActiveVideoProfile()
        val existingProfile = videoProfileStore.load(videoKey)
        val resolvedResumeMs =
            if (explicitResumeAtMs != null && explicitResumeAtMs > 0L) {
                explicitResumeAtMs
            } else {
                videoProfileStore.resolveResumeMs(videoKey) ?: 0L
            }
        activeVideoProfileKey = videoKey
        activeVideoProfileTitle = title
        activeVideoScreenFormat = existingProfile?.screenFormat
        activeVideoPlaybackSpeed = existingProfile?.playbackSpeed ?: 1.0f
        if (existingProfile?.hasCustomColor == true) {
            activeVideoHasCustomColor = true
            activeVideoBrightness = existingProfile.brightness
            activeVideoContrast = existingProfile.contrast
            activeVideoSaturation = existingProfile.saturation
            activeVideoShadows = existingProfile.shadows
            activeVideoTintHue = existingProfile.colorTintHue
            activeVideoTintStrength = existingProfile.colorTintStrength
        } else if (FeatureFlags.isDefaultColorEnabled(this)) {
            val defaultColor = FeatureFlags.getDefaultColorSettings(this)
            activeVideoHasCustomColor = false
            activeVideoBrightness = defaultColor.brightness
            activeVideoContrast = defaultColor.contrast
            activeVideoSaturation = defaultColor.saturation
            activeVideoShadows = defaultColor.shadows
            activeVideoTintHue = defaultColor.tintHue
            activeVideoTintStrength = defaultColor.tintStrength
        } else {
            activeVideoHasCustomColor = false
            activeVideoBrightness = 0.0f
            activeVideoContrast = 1.0f
            activeVideoSaturation = 1.0f
            activeVideoShadows = 0.0f
            activeVideoTintHue = 0.0f
            activeVideoTintStrength = 0.0f
        }
        activeVideoPassthroughEnabled = existingProfile?.passthroughEnabled
        activeVideoPassthroughMaskMode = existingProfile?.passthroughMaskMode
        activeVideoChromaKeyColor = existingProfile?.chromaKeyColor
        activeVideoChromaKeySimilarity = existingProfile?.chromaKeySimilarity
        activeVideoChromaKeySmoothness = existingProfile?.chromaKeySmoothness
        activeVideoChromaKeyMinSaturation = existingProfile?.chromaKeyMinSaturation
        activeVideoChromaKeyLumaWeight = existingProfile?.chromaKeyLumaWeight
        activeVideoChromaKeyDespill = existingProfile?.chromaKeyDespill
        lastMediaProgressCurrent = resolvedResumeMs / 1000f
        lastMediaProgressTotal = 0f
        lastProfileSaveAtMs = System.currentTimeMillis()
        android.util.Log.i(
            "VRActivity",
            "VideoProfile load key='$videoKey' resumeMs=$resolvedResumeMs format=$activeVideoScreenFormat speed=$activeVideoPlaybackSpeed",
        )
        return resolvedResumeMs
    }

    private var folderSkipActions: List<() -> Unit> = emptyList()
    private var folderPlaybackSources: List<PlaybackSource> = emptyList()
    private var folderSkipIndex: Int = -1
    private val randomSkipDeck = com.tucavr.playlist.RandomSkipDeck()
    var isRandomSkipEnabled: Boolean = false
        private set

    var isGridModeActive: Boolean = false
        private set
    var gridConfig: com.tucavr.grid.GridConfig = com.tucavr.grid.GridConfig()
        private set
    private var gridResumeAction: (() -> Unit)? = null

    fun enterGridMode() {
        val sources =
            when {
                folderPlaybackSources.isNotEmpty() -> folderPlaybackSources
                currentPlaybackSource != null -> listOf(currentPlaybackSource!!)
                else -> emptyList()
            }
        if (sources.isEmpty()) return

        onVideoProfileProgress(lastMediaProgressCurrent, lastMediaProgressTotal)
        gridResumeAction =
            folderSkipActions.getOrNull(folderSkipIndex)
                ?: currentPlaybackSource?.let { src -> { resumePlaybackSourceAfterGrid(src) } }

        // Stop the active single-video Rust/MediaCodec decoder and flush in-memory caches so the
        // Quest 3 has maximum DMA and heap headroom for simultaneous grid tiles.
        nativeStopVideo()
        com.tucavr.filebrowser.ThumbnailCache.onTrimMemory(
            android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
        )
        browserPresentation?.suspendForPlayback()
        System.gc()
        isGridModeActive = true
        nativeSetUiPanelGeometry(FeatureFlags.getUiPanelDistance(this), 100f)
        nativeSetGridModeActive(true)
        controlsPresentation?.syncGridModeState(true)
        presentation?.showGridOverlay(sources, gridConfig)
    }

    fun updateGridConfig(newConfig: com.tucavr.grid.GridConfig) {
        gridConfig = newConfig.normalized()
        globalVolumePrefs
            .edit()
            .putInt("grid_rows", gridConfig.rows)
            .putInt("grid_cols", gridConfig.cols)
            .putBoolean("grid_random_start", gridConfig.randomStartEnabled)
            .putBoolean("grid_random_swap", gridConfig.randomSwapEnabled)
            .putInt("grid_swap_delay", gridConfig.swapDelaySec)
            .apply()
        if (isGridModeActive) {
            presentation?.updateGridConfig(gridConfig)
        }
    }

    fun onGridScaleChanged(scale: Float) {
        gridConfig = gridConfig.copy(gridScale = scale).normalized()
    }

    fun exitGridMode() {
        if (!isGridModeActive) return
        isGridModeActive = false
        presentation?.hideGridOverlay()
        nativeSetGridModeActive(false)
        nativeSetUiPanelGeometry(FeatureFlags.getUiPanelDistance(this), FeatureFlags.getUiPanelFov(this))
        controlsPresentation?.syncGridModeState(false)
        val resume = gridResumeAction
        gridResumeAction = null
        resume?.invoke()
    }

    private fun resumePlaybackSourceAfterGrid(source: PlaybackSource) {
        when (source) {
            is PlaybackSource.LocalFile -> {
                if (com.tucavr.filebrowser.UsbOtgManager.isUsbPath(source.path)) {
                    CoroutineScope(Dispatchers.Main).launch {
                        val streamUrl = com.tucavr.filebrowser.UsbOtgManager.openStreamUrl(this@VRActivity, source.path) ?: return@launch
                        playUrl(streamUrl, profileKey = source.path, title = source.path.substringAfterLast('/'))
                        requestUiPanelHidden()
                    }
                } else {
                    playFile(source.path, source.sizeBytes)
                }
            }
            is PlaybackSource.Smb -> playSmb(source.server, source.path, source.sizeBytes)
            is PlaybackSource.Ftp -> playFtp(source.server, source.path, source.sizeBytes)
            is PlaybackSource.Sftp -> playSftp(source.server, source.path, source.sizeBytes)
            is PlaybackSource.Nfs -> playNfs(source.server, source.path, source.sizeBytes)
            is PlaybackSource.Webdav -> playWebdav(source.server, source.path, source.sizeBytes)
            is PlaybackSource.Dlna -> playDlna(source.server, source.title, source.url, source.sizeBytes)
            is PlaybackSource.Http -> playUrl(source.url)
        }
    }

    fun toggleRandomSkip(): Boolean {
        isRandomSkipEnabled = !isRandomSkipEnabled
        globalVolumePrefs.edit().putBoolean("global_random_skip", isRandomSkipEnabled).apply()
        if (isRandomSkipEnabled && folderSkipActions.size > 1 && folderSkipIndex in folderSkipActions.indices) {
            randomSkipDeck.reset(folderSkipActions.size, folderSkipIndex)
        }
        if (playlistQueueManager.currentPlaylist != null) {
            playlistQueueManager.setPlaybackMode(
                if (isRandomSkipEnabled) {
                    com.tucavr.playlist.PlaybackMode.SHUFFLE
                } else {
                    com.tucavr.playlist.PlaybackMode.NORMAL
                },
            )
        }
        controlsPresentation?.syncRandomSkipState(isRandomSkipEnabled)
        return isRandomSkipEnabled
    }

    private fun persistRandomPlayedKeys() {
        globalVolumePrefs
            .edit()
            .putStringSet("random_played_keys", randomSkipDeck.exportPlayedKeys())
            .apply()
    }

    private fun canonicalSkipKeyFor(source: PlaybackSource): String =
        when (source) {
            is PlaybackSource.LocalFile -> com.tucavr.history.VideoProfileStore.normalizeKey(source.path)
            is PlaybackSource.Smb -> com.tucavr.history.VideoProfileStore.normalizeKey(source.path)
            is PlaybackSource.Ftp -> com.tucavr.history.VideoProfileStore.normalizeKey(source.path)
            is PlaybackSource.Sftp -> com.tucavr.history.VideoProfileStore.normalizeKey(source.path)
            is PlaybackSource.Nfs -> com.tucavr.history.VideoProfileStore.normalizeKey(source.path)
            is PlaybackSource.Webdav -> com.tucavr.history.VideoProfileStore.normalizeKey(source.path)
            is PlaybackSource.Dlna -> com.tucavr.history.VideoProfileStore.normalizeKey(source.title.ifBlank { source.url })
            is PlaybackSource.Http -> com.tucavr.history.VideoProfileStore.normalizeKey(source.url)
        }

    fun setFolderSkipQueue(
        playActions: List<() -> Unit>,
        currentIndex: Int,
        sources: List<PlaybackSource> = emptyList(),
    ) {
        folderSkipActions = playActions
        folderPlaybackSources = sources
        folderSkipIndex = currentIndex
        randomSkipDeck.reset(playActions.size, currentIndex)
        sources.getOrNull(currentIndex)?.let { src ->
            randomSkipDeck.markPlayed(canonicalSkipKeyFor(src))
            persistRandomPlayedKeys()
        }
    }

    private fun resolveNextSkipIndex(
        currentIndex: Int,
        totalCount: Int,
        delta: Int,
        keys: List<String> = emptyList(),
    ): Int {
        if (totalCount <= 1) return 0
        return if (isRandomSkipEnabled) {
            val next =
                if (keys.size == totalCount) {
                    randomSkipDeck.nextIndexForKeys(keys, currentIndex)
                } else {
                    randomSkipDeck.nextIndex(currentIndex, totalCount)
                }
            persistRandomPlayedKeys()
            next
        } else {
            (currentIndex + delta).mod(totalCount)
        }
    }

    private fun sourceMatchesCurrent(candidate: PlaybackSource): Boolean {
        val current = currentPlaybackSource
        val activeKey = activeVideoProfileKey
        if (current != null && candidate == current) return true
        // USB videos store `PlaybackSource.LocalFile("usb://...")` in `folderPlaybackSources`
        // while `currentPlaybackSource` is `PlaybackSource.Http("http://127.0.0.1:...")`
        // and `activeVideoProfileKey` holds the `"usb://..."` path.
        if (candidate is PlaybackSource.LocalFile && !activeKey.isNullOrBlank() && candidate.path == activeKey) {
            return true
        }
        if (current != null && candidate.historyKey() == current.historyKey()) return true
        // Fallback: match by canonical filename key (handles URL-encoding differences or USB loopback URLs)
        val candCanonical = canonicalSkipKeyFor(candidate)
        if (!activeKey.isNullOrBlank() &&
            candCanonical == com.tucavr.history.VideoProfileStore.normalizeKey(activeKey)
        ) {
            return true
        }
        if (current != null && candCanonical == canonicalSkipKeyFor(current)) return true
        return false
    }

    private fun syncFolderSkipIndexToCurrent(): Boolean {
        if (folderSkipActions.isEmpty()) return false
        if (folderPlaybackSources.size == folderSkipActions.size) {
            val actualIdx = folderPlaybackSources.indexOfFirst { sourceMatchesCurrent(it) }
            if (actualIdx >= 0) {
                if (actualIdx != folderSkipIndex) {
                    android.util.Log.i(
                        "VRActivity",
                        "skipTrack: resynced stale folderSkipIndex $folderSkipIndex -> $actualIdx",
                    )
                    folderSkipIndex = actualIdx
                }
                return true
            }
            // The active video is not part of the cached folder queue (e.g. launched from Home/Continue Watching).
            // Clear the stale queue so skipTrack falls through to live sibling lookup for the active video.
            android.util.Log.i(
                "VRActivity",
                "skipTrack: clearing stale folderSkipQueue (size=${folderSkipActions.size}) for currentSource=$currentPlaybackSource",
            )
            folderSkipActions = emptyList()
            folderPlaybackSources = emptyList()
            folderSkipIndex = -1
            return false
        }
        return folderSkipIndex in folderSkipActions.indices
    }

    fun skipTrack(delta: Int) {
        if (delta == 0) return
        flushActiveVideoProfile()
        runOnUiThread {
            controlsPresentation?.dismissOpenPopup()
            modalPresentation?.dismiss()
        }
        requestUiPanelHidden()
        android.util.Log.i(
            "VRActivity",
            "skipTrack(delta=$delta) playlist=${playlistQueueManager.currentPlaylist != null} " +
                "folderQueueSize=${folderSkipActions.size} idx=$folderSkipIndex random=$isRandomSkipEnabled",
        )
        if (playlistQueueManager.currentPlaylist != null) {
            if (delta > 0) {
                playlistQueueManager.playNext()
            } else {
                playlistQueueManager.playPrevious()
            }
            return
        }
        if (syncFolderSkipIndexToCurrent() && folderSkipActions.size > 1 && folderSkipIndex in folderSkipActions.indices) {
            val prevIdx = folderSkipIndex
            val queueKeys =
                if (folderPlaybackSources.size == folderSkipActions.size) {
                    folderPlaybackSources.map { canonicalSkipKeyFor(it) }
                } else {
                    emptyList()
                }
            var nextIdx = resolveNextSkipIndex(prevIdx, folderSkipActions.size, delta, queueKeys)
            // Guard against ever reloading the exact same video (e.g. duplicate entries or stale index).
            if (folderPlaybackSources.size == folderSkipActions.size &&
                nextIdx in folderPlaybackSources.indices &&
                sourceMatchesCurrent(folderPlaybackSources[nextIdx])
            ) {
                nextIdx = (nextIdx + if (delta >= 0) 1 else -1).mod(folderSkipActions.size)
            }
            folderSkipIndex = nextIdx
            android.util.Log.i(
                "VRActivity",
                "skipTrack: advancing folder queue $prevIdx -> $nextIdx (target=${folderPlaybackSources.getOrNull(nextIdx)})",
            )
            folderSkipActions[nextIdx].invoke()
            return
        }
        val localSrc = currentPlaybackSource as? PlaybackSource.LocalFile
        if (localSrc != null) {
            val currentFile = File(localSrc.path)
            val siblings =
                currentFile.parentFile
                    ?.listFiles()
                    ?.filter {
                        !it.isDirectory &&
                            com.tucavr.filebrowser.mediaTypeForExtension(it.extension) ==
                            com.tucavr.filebrowser.MediaType.VIDEO
                    }
                    ?.sortedBy { it.name.lowercase() }
                    .orEmpty()
            if (siblings.size <= 1) return
            val idx = siblings.indexOfFirst { it.absolutePath == currentFile.absolutePath }
            if (idx < 0) return
            val nextIdx = resolveNextSkipIndex(idx, siblings.size, delta)
            val target = siblings[nextIdx]
            playFile(target.absolutePath, target.length(), null)
            return
        }

        val smbSrc = currentPlaybackSource as? PlaybackSource.Smb
        if (smbSrc != null) {
            val normalizedPath = smbSrc.path.trimStart('/')
            val parentDir = normalizedPath.substringBeforeLast('/', "")
            val server = smbSrc.server
            Thread {
                val raw =
                    runCatching {
                        nativeSmbListDirectory(
                            server.host,
                            server.port,
                            server.username,
                            server.password,
                            server.domain,
                            server.share,
                            parentDir,
                        )
                    }.getOrNull() ?: return@Thread
                if (raw.startsWith("ERROR:")) return@Thread
                val videos =
                    raw
                        .split("\n")
                        .filter { it.isNotBlank() }
                        .mapNotNull { line ->
                            val parts = line.split("\t")
                            val name = parts.getOrNull(0) ?: return@mapNotNull null
                            val isDir = parts.getOrNull(1) == "1"
                            if (isDir) return@mapNotNull null
                            val ext = name.substringAfterLast('.', "")
                            if (com.tucavr.filebrowser.mediaTypeForExtension(ext) != com.tucavr.filebrowser.MediaType.VIDEO) {
                                return@mapNotNull null
                            }
                            val size = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                            val childPath = if (parentDir.isEmpty()) name else "$parentDir/$name"
                            childPath to size
                        }
                        .sortedBy { it.first.lowercase() }
                if (videos.size <= 1) return@Thread
                val idx = videos.indexOfFirst { it.first.trimStart('/') == normalizedPath }
                if (idx < 0) return@Thread
                val nextIdx = resolveNextSkipIndex(idx, videos.size, delta)
                val sources = videos.map { (vPath, vSize) -> PlaybackSource.Smb(server, vPath, vSize) }
                runOnUiThread {
                    val actions: List<() -> Unit> =
                        videos.map { (vPath, vSize) ->
                            { playSmb(server, vPath, vSize, null) }
                        }
                    setFolderSkipQueue(actions, nextIdx, sources)
                    actions[nextIdx].invoke()
                }
            }.start()
        }
    }

    fun deleteCurrentVideo() {
        val source = currentPlaybackSource ?: return
        val profileKey = activeVideoProfileKey
        val title = activeVideoProfileTitle.ifBlank { resolveSourceTitle(source) }
        val prevQueue = folderSkipActions.toList()
        val prevSources = folderPlaybackSources.toList()
        val deletedIdx = folderSkipIndex
        val hasPlaylist = playlistQueueManager.currentPlaylist != null

        // Keep the Home/Files panel hidden so the transition feels like a normal skip.
        // For SMB, Rust's `smb_delete_file` synchronously stops playback and drops `ConnectionCache`
        // without setting `hasActiveMedia = false`, preventing the Home screen from flashing up.
        if (source !is PlaybackSource.Smb) {
            nativeStopVideo()
        }
        requestUiPanelHidden()

        CoroutineScope(Dispatchers.IO).launch {
            kotlinx.coroutines.delay(150L)
            val result: Result<Unit> =
                when {
                    profileKey?.startsWith("usb://") == true -> {
                        com.tucavr.filebrowser.UsbOtgManager.deleteUsbFile(this@VRActivity, profileKey)
                    }
                    source is PlaybackSource.Smb -> {
                        runCatching {
                            val res =
                                nativeSmbDeleteFile(
                                    source.server.host,
                                    source.server.port,
                                    source.server.username,
                                    source.server.password,
                                    source.server.domain,
                                    source.server.share,
                                    source.path,
                                )
                            if (res != "OK") {
                                throw IOException(res)
                            }
                        }
                    }
                    source is PlaybackSource.LocalFile -> {
                        runCatching {
                            val file = File(source.path)
                            if (!file.exists() || !file.delete()) {
                                throw IOException("Could not delete local file")
                            }
                        }
                    }
                    else -> {
                        Result.failure(
                            UnsupportedOperationException(
                                localizedContext().getString(R.string.player_delete_unsupported),
                            ),
                        )
                    }
                }

            if (result.isSuccess && !profileKey.isNullOrBlank()) {
                runCatching { videoProfileStore.profileFileFor(profileKey).delete() }
            }

            // If we didn't have a pre-populated folderSkipActions queue (e.g. opened from Continue Watching),
            // discover the remaining videos in the same Local / SMB folder on IO thread so we seamlessly
            // play the next video instead of dropping back to the Files screen.
            var fallbackActions: List<() -> Unit>? = null
            var fallbackSources: List<PlaybackSource> = emptyList()
            if (result.isSuccess && !hasPlaylist && !(prevQueue.size > 1 && deletedIdx in prevQueue.indices)) {
                when (source) {
                    is PlaybackSource.LocalFile -> {
                        val siblings =
                            File(source.path)
                                .parentFile
                                ?.listFiles()
                                ?.filter {
                                    !it.isDirectory &&
                                        it.absolutePath != source.path &&
                                        com.tucavr.filebrowser.mediaTypeForExtension(it.extension) ==
                                        com.tucavr.filebrowser.MediaType.VIDEO
                                }
                                ?.sortedBy { it.name.lowercase() }
                                .orEmpty()
                        if (siblings.isNotEmpty()) {
                            fallbackActions = siblings.map { f -> { playFile(f.absolutePath, f.length(), null) } }
                            fallbackSources = siblings.map { f -> PlaybackSource.LocalFile(f.absolutePath, f.length()) }
                        }
                    }
                    is PlaybackSource.Smb -> {
                        val normalizedPath = source.path.trimStart('/')
                        val parentDir = normalizedPath.substringBeforeLast('/', "")
                        val server = source.server
                        val raw =
                            runCatching {
                                nativeSmbListDirectory(
                                    server.host,
                                    server.port,
                                    server.username,
                                    server.password,
                                    server.domain,
                                    server.share,
                                    parentDir,
                                )
                            }.getOrNull()
                        if (raw != null && !raw.startsWith("ERROR:")) {
                            val videos =
                                raw
                                    .split("\n")
                                    .filter { it.isNotBlank() }
                                    .mapNotNull { line ->
                                        val parts = line.split("\t")
                                        val name = parts.getOrNull(0) ?: return@mapNotNull null
                                        if (parts.getOrNull(1) == "1") return@mapNotNull null
                                        val ext = name.substringAfterLast('.', "")
                                        if (com.tucavr.filebrowser.mediaTypeForExtension(ext) != com.tucavr.filebrowser.MediaType.VIDEO) {
                                            return@mapNotNull null
                                        }
                                        val childPath = if (parentDir.isEmpty()) name else "$parentDir/$name"
                                        if (childPath.trimStart('/') == normalizedPath) return@mapNotNull null
                                        val size = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                                        childPath to size
                                    }
                                    .sortedBy { it.first.lowercase() }
                            if (videos.isNotEmpty()) {
                                fallbackActions = videos.map { (vPath, vSize) -> { playSmb(server, vPath, vSize, null) } }
                                fallbackSources = videos.map { (vPath, vSize) -> PlaybackSource.Smb(server, vPath, vSize) }
                            }
                        }
                    }
                    else -> {}
                }
            }

            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    Toast.makeText(
                        this@VRActivity,
                        localizedContext().getString(R.string.player_delete_success, title),
                        Toast.LENGTH_SHORT,
                    ).show()
                    requestUiPanelHidden()
                    when {
                        hasPlaylist -> {
                            playlistQueueManager.playNext()
                        }
                        prevQueue.size > 1 && deletedIdx in prevQueue.indices -> {
                            val updatedQueue = prevQueue.filterIndexed { index, _ -> index != deletedIdx }
                            val updatedSources =
                                if (prevSources.size == prevQueue.size) {
                                    prevSources.filterIndexed { index, _ -> index != deletedIdx }
                                } else {
                                    emptyList()
                                }
                            val nextIdx =
                                if (isRandomSkipEnabled) {
                                    if (updatedSources.size == updatedQueue.size) {
                                        val picked =
                                            randomSkipDeck.nextIndexForKeys(
                                                updatedSources.map { canonicalSkipKeyFor(it) },
                                                -1,
                                            )
                                        persistRandomPlayedKeys()
                                        picked
                                    } else {
                                        randomSkipDeck.reset(updatedQueue.size, -1)
                                        randomSkipDeck.nextIndex(-1, updatedQueue.size)
                                    }
                                } else {
                                    deletedIdx.coerceAtMost(updatedQueue.lastIndex)
                                }
                            setFolderSkipQueue(updatedQueue, nextIdx, updatedSources)
                            updatedQueue[nextIdx].invoke()
                        }
                        !fallbackActions.isNullOrEmpty() -> {
                            val queue = fallbackActions!!
                            val nextIdx =
                                if (isRandomSkipEnabled) {
                                    if (fallbackSources.size == queue.size) {
                                        val picked =
                                            randomSkipDeck.nextIndexForKeys(
                                                fallbackSources.map { canonicalSkipKeyFor(it) },
                                                -1,
                                            )
                                        persistRandomPlayedKeys()
                                        picked
                                    } else {
                                        randomSkipDeck.reset(queue.size, -1)
                                        randomSkipDeck.nextIndex(-1, queue.size)
                                    }
                                } else {
                                    0
                                }
                            setFolderSkipQueue(queue, nextIdx, fallbackSources)
                            queue[nextIdx].invoke()
                        }
                        else -> {
                            stopPlayback()
                        }
                    }
                } else {
                    val reason = result.exceptionOrNull()?.message ?: "Unknown error"
                    android.util.Log.e("VRActivity", "Failed to delete '$title': $reason", result.exceptionOrNull())
                    runCatching {
                        val logDir = java.io.File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS), "tucaVR")
                        logDir.mkdirs()
                        java.io.File(logDir, "smb_delete_debug.log").appendText(
                            "${java.util.Date()} | FAIL | $title | $source | $reason\n",
                        )
                    }
                    Toast.makeText(
                        this@VRActivity,
                        localizedContext().getString(R.string.player_delete_failed, reason),
                        Toast.LENGTH_LONG,
                    ).show()
                    // Keep playback going cleanly instead of dumping the user back to Home.
                    if (source is PlaybackSource.Smb) {
                        playSmb(source.server, source.path, source.sizeBytes)
                    } else {
                        stopPlayback()
                    }
                }
            }
        }
    }

    fun playFile(
        filePath: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val resolvedSize = if (sizeBytes > 0L) sizeBytes else runCatching { File(filePath).length() }.getOrDefault(0L)
        val title = File(filePath).name
        val effectiveResumeMs = prepareVideoProfileForPlayback(filePath, title, resumeAtMs)
        val source = PlaybackSource.LocalFile(filePath, resolvedSize)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)
        nativePlayVideo(filePath, effectiveResumeMs / 1000f)
        requestUiPanelHidden()
    }

    // T7: URL HTTP(S) reusa o mesmo entry point que arquivo local — o
    // Demuxer (Rust) despacha por esquema (ver rust/core/src/demuxer.rs).
    fun playUrl(
        url: String,
        resumeAtMs: Long? = null,
        profileKey: String? = null,
        title: String? = null,
    ) {
        val resolvedTitle = title?.takeIf { it.isNotBlank() } ?: url.substringAfterLast('/')
        val resolvedKey =
            profileKey?.takeIf { it.isNotBlank() }
                ?: title?.takeIf { it.isNotBlank() && it.contains('.') }
                ?: url
        val effectiveResumeMs = prepareVideoProfileForPlayback(resolvedKey, resolvedTitle, resumeAtMs)
        val source = PlaybackSource.Http(url)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = resolvedTitle)
        controlsPresentation?.updateTitle(resolvedTitle)
        applyFormat3dOverride(source)
        nativePlayVideo(url, effectiveResumeMs / 1000f)
        requestUiPanelHidden()
    }

    // T6.4: playback SMB tem entry point JNI dedicado porque as credenciais
    // vao como parametros separados, nunca uma URI unica com senha embutida
    // cruzando a fronteira JNI (ver nota em rust/bridge/src/lib.rs).
    fun playSmb(
        server: com.tucavr.network.SmbServer,
        path: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val title = path.substringAfterLast('/')
        val profileKey = "smb://${server.host}:${server.port}/${server.share}/${path.trimStart('/')}"
        val effectiveResumeMs = prepareVideoProfileForPlayback(profileKey, title, resumeAtMs)
        val source = PlaybackSource.Smb(server, path, sizeBytes)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)
        nativePlaySmb(
            server.host,
            server.port,
            server.share,
            path,
            server.username,
            server.password,
            server.domain,
            effectiveResumeMs / 1000f,
        )
        requestUiPanelHidden()
    }

    // T6.4: mesma logica de playSmb acima, so que sem `share`/`domain` (FTP
    // nao tem esses conceitos).
    fun playFtp(
        server: com.tucavr.network.FtpServer,
        path: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val title = path.substringAfterLast('/')
        val profileKey = "ftp://${server.host}:${server.port}/${path.trimStart('/')}"
        val effectiveResumeMs = prepareVideoProfileForPlayback(profileKey, title, resumeAtMs)
        val source = PlaybackSource.Ftp(server, path, sizeBytes)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)
        nativePlayFtp(server.host, server.port, path, server.username, server.password, effectiveResumeMs / 1000f)
        requestUiPanelHidden()
    }

    // T6.4: mesma logica acima, com `privateKey` (conteudo PEM, ver
    // `com.tucavr.network.SftpServer`) no lugar de `share`/`domain`.
    fun playSftp(
        server: com.tucavr.network.SftpServer,
        path: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val title = path.substringAfterLast('/')
        val profileKey = "sftp://${server.host}:${server.port}/${path.trimStart('/')}"
        val effectiveResumeMs = prepareVideoProfileForPlayback(profileKey, title, resumeAtMs)
        val source = PlaybackSource.Sftp(server, path, sizeBytes)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)
        nativePlaySftp(
            server.host,
            server.port,
            path,
            server.username,
            server.password,
            server.privateKey ?: "",
            server.hostKeyFingerprint ?: "",
            effectiveResumeMs / 1000f,
        )
        requestUiPanelHidden()
    }

    // T5.4: playback NFS
    fun playNfs(
        server: com.tucavr.network.SavedServer,
        path: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val title = path.substringAfterLast('/')
        val profileKey = "nfs://${server.host}:${server.port}/${server.path.trim('/')}/${path.trimStart('/')}"
        val effectiveResumeMs = prepareVideoProfileForPlayback(profileKey, title, resumeAtMs)
        val source = PlaybackSource.Nfs(server, path, sizeBytes)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)
        nativePlayNfs(server.host, server.port, server.path, path, 3, effectiveResumeMs / 1000f)
        requestUiPanelHidden()
    }

    // T7.4: playback DLNA
    fun playDlna(
        server: com.tucavr.network.SavedServer,
        title: String,
        url: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val profileKey = "dlna://${server.id}/$title"
        val effectiveResumeMs = prepareVideoProfileForPlayback(profileKey, title, resumeAtMs)
        val source = PlaybackSource.Dlna(server, title, url, sizeBytes)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)
        nativePlayVideo(url, effectiveResumeMs / 1000f)
        requestUiPanelHidden()
    }

    // T3.2/T3.4: playback WebDAV
    fun playWebdav(
        server: com.tucavr.network.SavedServer,
        path: String,
        sizeBytes: Long = 0L,
        resumeAtMs: Long? = null,
    ) {
        val title = path.substringAfterLast('/')
        val profileKey = "webdav://${server.host}:${server.port}/${path.trimStart('/')}"
        val effectiveResumeMs = prepareVideoProfileForPlayback(profileKey, title, resumeAtMs)
        val source = PlaybackSource.Webdav(server, path, sizeBytes)
        updateCurrentPlaybackSource(source)
        startSession(source)
        historyTracker.startTracking(source, title = title)
        controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
        applyFormat3dOverride(source)

        val password = com.tucavr.network.ServerCredentialStore.getInstance(this).getPassword(server.id)
        var useHttps = false
        var acceptInvalidCerts = false
        if (!server.extraJson.isNullOrEmpty()) {
            try {
                val json = org.json.JSONObject(server.extraJson)
                useHttps = json.optBoolean("useHttps", false)
                acceptInvalidCerts = json.optBoolean("acceptInvalidCerts", false)
            } catch (e: Exception) {
                // Ignora erro de parse, usa defaults
            }
        }

        nativePlayWebdav(
            server.host,
            server.port,
            server.path,
            path,
            server.username,
            password,
            useHttps,
            acceptInvalidCerts,
            effectiveResumeMs / 1000f,
        )
        requestUiPanelHidden()
    }

    private fun processVideoUri(uri: Uri) {
        try {
            val pfd = contentResolver.openFileDescriptor(uri, "r")
            if (pfd != null) {
                val fd = pfd.detachFd()
                val fdPath = "/proc/self/fd/$fd"
                val title = displayNameOf(uri) ?: uri.lastPathSegment ?: "video"
                prepareVideoProfileForPlayback(uri.toString(), title, null)
                val source = PlaybackSource.LocalFile(fdPath, 0L)
                updateCurrentPlaybackSource(source)
                controlsPresentation?.updateTitle(currentPlaybackSource?.let { resolveSourceTitle(it) } ?: "Desconhecido")
                applyFormat3dOverride(source)
                nativePlayVideo(fdPath, 0f)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    /**
     * Encerra a reprodução do vídeo atual: salva a posição no histórico,
     * para o pipeline nativo de áudio/decodificação/renderização, oculta
     * a barra de controles e reabre o painel Home (navegador de arquivos).
     */
    fun stopPlayback() {
        runOnUiThread {
            ambientAudioManager.setDucked(false)
            currentPlaybackSource?.let {
                historyTracker.flushProgress(lastMediaProgressCurrent, lastMediaProgressTotal)
            }
            flushActiveVideoProfile()
            activeVideoProfileKey = null
            activeVideoBrightness = 0.0f
            activeVideoContrast = 1.0f
            activeVideoSaturation = 1.0f
            activeVideoShadows = 0.0f
            activeVideoTintHue = 0.0f
            activeVideoTintStrength = 0.0f
            activeVideoHasCustomColor = false
            activeVideoPassthroughEnabled = null
            activeVideoEffectivePassthrough = false
            activeVideoPassthroughMaskMode = null
            nativeSetPassthroughEnabled(FeatureFlags.isEnabled(this, FeatureFlags.Flag.PASSTHROUGH))
            activeVideoChromaKeyColor = null
            activeVideoChromaKeySimilarity = null
            activeVideoChromaKeySmoothness = null
            activeVideoChromaKeyMinSaturation = null
            activeVideoChromaKeyLumaWeight = null
            activeVideoChromaKeyDespill = null
            nativeSetColorAdjustments(0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f)
            controlsPresentation?.syncColorAdjustments(0.0f, 1.0f, 1.0f, 0.0f, 0.0f, 0.0f)
            historyTracker.stopTracking()
            folderSkipActions = emptyList()
            folderPlaybackSources = emptyList()
            folderSkipIndex = -1
            updateCurrentPlaybackSource(null)
            currentSessionId = null
            sessionStartRealtimeMs = 0L
            VRLog.activeSessionId = null
            DebugTelemetryExporter.onSessionEnded()
            debugEventLogWriter.close()
            lastMediaProgressCurrent = 0f
            lastMediaProgressTotal = 0f
            nativeStopVideo()
            controlsPresentation?.resetPlaybackState()
            val shouldReturnToBrowser = returnToBrowserOnPlaybackExit
            returnToBrowserOnPlaybackExit = false
            // Se a Activity estiver finalizando ou destruída, não tenta recarregar painéis
            if (!isFinishing && !isDestroyed) {
                if (shouldReturnToBrowser) {
                    resumeBrowserSession()
                } else {
                    nativeRequestUiPanelVisible()
                    presentation?.popPlayer()
                    presentation?.loadFiles()
                    presentation?.onPlaybackStopped()
                }
            }
        }
    }

    external fun nativePlayVideo(
        path: String,
        startTimeSec: Float,
    )

    external fun nativeStopVideo()

    external fun nativeSetCustomEnvironmentsDir(dir: String)

    external fun nativeValidateEnvironmentFile(path: String): String

    external fun nativeTranscodeEnvironmentTextures(modelPath: String): Int

    external fun nativeTogglePlayPause()

    external fun nativeSeekVideo(positionSeconds: Float)

    external fun nativeSetVolume(volume: Float)

    external fun nativeSetSpeed(speed: Float)

    external fun nativeCycleAudioTrack()

    external fun nativeRequestAudioReopen()

    // T1.4/T1.5: modo de exibicao 3D (ver ScreenMode em
    // native/src/vr_player_app.cpp e a codificacao em rust/bridge/src/lib.rs)
    // e swap-eyes. Chamadas baratas (so um atomic no lado Rust, sem I/O) —
    // seguro chamar direto da UI thread, sem coroutine/Dispatchers.IO.
    external fun nativeCycle3DMode(): Int

    external fun nativeGet3DMode(): Int

    external fun nativeSetScreenMode(mode: Int)

    external fun nativeSetScreenModeOverride(mode: Int)

    external fun nativeToggleSwapEyes(): Int

    external fun nativeGetSwapEyes(): Boolean

    external fun nativeToggleMonoView(): Boolean

    external fun nativeGetMonoView(): Boolean

    external fun nativeSetFisheyeFov(fov: Int)

    external fun nativeRequestUiPanelVisible()

    external fun nativeRequestUiPanelHidden()

    fun requestUiPanelHidden() {
        nativeRequestUiPanelHidden()
    }

    external fun nativeRequestControlsPanelVisible()

    external fun nativeShowModalPanel()

    external fun nativeHideModalPanel()

    external fun nativeIsModalActive(): Boolean

    external fun nativeSetModalDocked(
        docked: Boolean,
        azimuthDeg: Float,
    )

    external fun nativeSetFullStatsActive(active: Boolean)

    external fun nativeSetGridModeActive(active: Boolean)

    external fun nativeGridProxyRegister(uriBytes: ByteArray): String?

    external fun nativeGridProxyUnregister(url: String)

    external fun nativeGridProxyClearAll()

    external fun nativeSetUiPanelGeometry(
        radius: Float,
        centralAngleDeg: Float,
    )

    external fun nativeSetByButtonAsBack(enabled: Boolean)

    external fun nativeSetHoverHapticsEnabled(enabled: Boolean)

    external fun nativeSetDirectVideoLayerEnabled(enabled: Boolean)

    external fun nativeSetIntroActive(active: Boolean)

    external fun nativeRequestFrameCapture(path: String)

    external fun nativeSetDebugCameraOffset(
        yaw: Float,
        pitch: Float,
        x: Float,
        y: Float,
        z: Float,
    )

    external fun nativeTakeLastPlaybackError(): String?

    // Fase 0.3 Seção 8: Fotos 360° e Fotos 3D estéreo (T8.3, T8.4)
    external fun nativeLoadPhotoBitmap(
        bitmap: Bitmap,
        screenMode: Int,
    ): Boolean

    external fun nativeClearPhoto()

    external fun nativeSetPhotoZoom(zoom: Float)

    external fun nativeSetPhotoPan(
        panX: Float,
        panY: Float,
    )

    /**
     * Hands [bitmap] to native; false when native did not take it (always on the GLES backend, which shows no photos).
     */
    fun loadPhoto(
        bitmap: Bitmap,
        screenMode: Int,
    ): Boolean = nativeLoadPhotoBitmap(bitmap, screenMode)

    fun clearPhoto() {
        nativeClearPhoto()
    }

    fun setPhotoZoom(zoom: Float) {
        nativeSetPhotoZoom(zoom)
    }

    fun setPhotoPan(
        panX: Float,
        panY: Float,
    ) {
        nativeSetPhotoPan(panX, panY)
    }

    external fun nativeLoadVideoLut(data: ByteArray): Boolean

    external fun nativeClearVideoLut()

    var onLutChanged: (() -> Unit)? = null

    fun openLutFilePicker() = openLutFilePicker(this)

    fun clearLut() {
        nativeClearVideoLut()
        lutStore.clear()
        runOnUiThread { onLutChanged?.invoke() }
    }

    fun loadLutFromUri(uri: Uri) {
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                if (bytes == null || bytes.isEmpty()) {
                    return@launch
                }
                val success = nativeLoadVideoLut(bytes)
                if (success) {
                    val name = displayNameOf(uri) ?: "custom.cube"
                    lutStore.save(name, bytes)
                    withContext(Dispatchers.Main) {
                        onLutChanged?.invoke()
                    }
                } else {
                    VRLog.w("Failed to parse or load .cube LUT from $uri")
                }
            } catch (e: Exception) {
                VRLog.e("Error loading LUT: ${e.message}")
            }
        }
    }

    /**
     * Exibe o modal de configurações e estilo do Passthrough no 3º Quad dedicado frontal (VRModalPresentation).
     */
    fun openPassthroughSettingsModal() {
        runOnUiThread {
            prepareCenteredModal()
            modalPresentation?.showPassthroughSettingsModal()
        }
    }

    /**
     * Executa a auto-detecção da cor de fundo de chroma key para o vídeo em reprodução.
     * Extrai um frame leve via [android.media.MediaMetadataRetriever] de forma assíncrona e analisa
     * as bordas perimétricas com [com.tucavr.chroma.ChromaColorDetector].
     */
    fun detectCurrentVideoChromaKey(onResult: (com.tucavr.chroma.ChromaDetectionResult?) -> Unit) {
        val source = currentPlaybackSource
        if (source == null) {
            onResult(null)
            return
        }
        val currentSec = lastMediaProgressCurrent
        val timeUs = (currentSec * 1_000_000L).toLong().coerceAtLeast(0L)
        val currentScreenMode = nativeGet3DMode()

        CoroutineScope(Dispatchers.IO).launch {
            var result: com.tucavr.chroma.ChromaDetectionResult? = null
            var tempProxyUrl: String? = null
            val retriever = android.media.MediaMetadataRetriever()
            try {
                when (source) {
                    is PlaybackSource.LocalFile -> retriever.setDataSource(source.path)
                    is PlaybackSource.Http -> retriever.setDataSource(source.url, emptyMap())
                    is PlaybackSource.Dlna -> retriever.setDataSource(source.url, emptyMap())
                    is PlaybackSource.Smb,
                    is PlaybackSource.Ftp,
                    is PlaybackSource.Sftp,
                    is PlaybackSource.Nfs,
                    is PlaybackSource.Webdav,
                    -> {
                        val internalUri = source.toDownloadInternalUri(this@VRActivity)
                        val proxyUrl = nativeGridProxyRegister(internalUri.toByteArray(Charsets.UTF_8))
                        if (proxyUrl != null) {
                            tempProxyUrl = proxyUrl
                            retriever.setDataSource(proxyUrl, emptyMap())
                        }
                    }
                }
                val sampleTimeUs = if (timeUs > 1_000_000L) timeUs else 5_000_000L
                val bitmap =
                    retriever.getScaledFrameAtTime(sampleTimeUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
                        ?: retriever.getScaledFrameAtTime(timeUs, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 320, 180)
                        ?: retriever.frameAtTime

                if (bitmap != null) {
                    result = com.tucavr.chroma.ChromaColorDetector.detectFromBitmap(bitmap, currentScreenMode)
                }
            } catch (e: Exception) {
                VRLog.e("VRActivity: Erro na auto-deteccao de chroma", e)
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
                tempProxyUrl?.let { url ->
                    runCatching { nativeGridProxyUnregister(url) }
                }
            }
            withContext(Dispatchers.Main) {
                onResult(result)
            }
        }
    }

    /**
     * Exibe o modal de seleção de Ambientes Virtuais 3D no 3º Quad dedicado frontal (VRModalPresentation).
     */
    fun openEnvironmentSelectorModal() {
        runOnUiThread {
            prepareCenteredModal()
            modalPresentation?.showEnvironmentSelectorModal()
        }
    }

    val ambientAudioManager: AmbientAudioManager by lazy { AmbientAudioManager(this) }

    fun setPassthroughEnabled(
        enabled: Boolean,
        updatePrefs: Boolean = true,
    ) {
        if (activeVideoProfileKey != null) {
            // While a video is playing, Passthrough is a per-video profile setting and must not
            // leak to other videos via the global FeatureFlags preference.
            activeVideoPassthroughEnabled = enabled
            activeVideoEffectivePassthrough = enabled
            persistActiveVideoChromaProfile()
        } else if (updatePrefs) {
            FeatureFlags.setEnabled(this, FeatureFlags.Flag.PASSTHROUGH, enabled)
        }
        nativeSetPassthroughEnabled(enabled)
        runOnUiThread {
            controlsPresentation?.updatePassthroughState(enabled)
            syncPassthroughMaskToggleUi()
        }
    }

    fun setVirtualEnvironment(environmentId: String) {
        environmentStore.setActiveEnvironment(environmentId)
        val requiresPassthrough = PassthroughSyncPolicy.shouldEnablePassthroughForEnvironment(environmentId)
        if (requiresPassthrough) {
            setPassthroughEnabled(true)
            nativeSetEnvironment(PassthroughSyncPolicy.resolveEffectiveEnvironment(environmentId))
            ambientAudioManager.stopAmbient()
        } else {
            if (nativeIsPassthroughSupported()) {
                setPassthroughEnabled(false)
            }
            nativeSetEnvironment(environmentId)

            // Aplica transform customizado se o usuário já tiver ajustado a tela para este ambiente.
            // Se nunca customizou, o C++ já aplica o default de config.ini em LoadEnvironmentMesh.
            val transform = screenTransformStore.get(environmentId)
            if (transform.isCustomized) {
                nativeSetScreenTransform(
                    transform.posX,
                    transform.posY,
                    transform.posZ,
                    transform.scaleX,
                    transform.scaleY,
                )
            }

            val volume = EnvironmentRegistry.get(environmentId)?.ambientVolume ?: 0.0f
            if (volume > 0.0f) {
                ambientAudioManager.playAmbient(environmentId, volume)
            } else {
                ambientAudioManager.stopAmbient()
            }
        }
    }

    fun resetScreenPosition() {
        val currentEnv = environmentStore.getActiveEnvironment()
        screenTransformStore.reset(currentEnv)
        nativeResetScreenPosition()
    }

    fun recenterAndResetScreen() {
        val currentEnv = environmentStore.getActiveEnvironment()
        screenTransformStore.reset(currentEnv)
        nativeResetScreenPosition()
        nativeRecenter()
    }

    /**
     * Fecha o modal frontal flutuante (3º Quad).
     */
    fun dismissModalPanel() {
        runOnUiThread {
            nativeHideModalPanel()
            modalPresentation?.dismissModal()
        }
    }

    fun openBrowserSession() {
        runOnUiThread {
            returnToBrowserOnPlaybackExit = false
            browserPresentation?.navigateToHome()
            nativeSetBrowserActive(true)
        }
    }

    fun closeBrowserSession() {
        runOnUiThread {
            returnToBrowserOnPlaybackExit = false
            nativeSetBrowserActive(false)
            browserPresentation?.navigateToHome()
            if (currentPlaybackSource == null && !isFinishing && !isDestroyed) {
                nativeRequestUiPanelVisible()
            }
        }
    }

    private fun suspendBrowserForPlayback() {
        nativeSetBrowserActive(false)
        browserPresentation?.suspendForPlayback()
    }

    private fun resumeBrowserSession() {
        browserPresentation?.resumeFromPlayback()
        nativeSetBrowserActive(true)
    }

    fun setBrowserGeometryMode(isCurved: Boolean) {
        nativeSetBrowserGeometryMode(isCurved)
    }

    fun canOpenInMetaBrowser(): Boolean = com.tucavr.browser.engine.MetaBrowserLauncher.isMetaBrowserInstalled(this)

    fun openUrlInMetaBrowser(url: String): Boolean = com.tucavr.browser.engine.MetaBrowserLauncher.openInMetaBrowser(this, url)

    fun playBrowserMedia(url: String) {
        runOnUiThread {
            returnToBrowserOnPlaybackExit = true
            suspendBrowserForPlayback()
            browserDrivenStart = true
            try {
                playUrl(url)
            } finally {
                browserDrivenStart = false
            }
        }
    }

    val modalStatsCoordinator = ModalStatsCoordinator()

    val debugStatsMode: DebugStatsDisplayMode
        get() = modalStatsCoordinator.debugStatsMode

    val statsTelemetryListeners = mutableListOf<(String) -> Unit>()

    private fun prepareCenteredModal() {
        modalStatsCoordinator.prepareForCenteredModal()
        nativeSetModalDocked(
            modalStatsCoordinator.isModalDocked,
            modalStatsCoordinator.dockedAzimuthDeg,
        )
        nativeShowModalPanel()
    }

    /**
     * Alterna o modo de exibição de estatísticas técnicas no ciclo de 3 estados (#99):
     * CLOSED -> COMPACT -> FULL -> CLOSED.
     */
    fun cycleDebugStatsMode() {
        runOnUiThread {
            when (modalStatsCoordinator.cycleMode()) {
                DebugStatsDisplayMode.COMPACT -> {
                    nativeSetModalDocked(
                        modalStatsCoordinator.isModalDocked,
                        modalStatsCoordinator.dockedAzimuthDeg,
                    )
                    nativeSetFullStatsActive(modalStatsCoordinator.isFullStatsActive)
                    nativeShowModalPanel()
                    modalPresentation?.showCompactDebugStats()
                    presentation?.hideFullDebugStats()
                }
                DebugStatsDisplayMode.FULL -> {
                    modalPresentation?.dismissModal()
                    nativeSetModalDocked(
                        modalStatsCoordinator.isModalDocked,
                        modalStatsCoordinator.dockedAzimuthDeg,
                    )
                    nativeSetFullStatsActive(modalStatsCoordinator.isFullStatsActive)
                    nativeRequestUiPanelVisible()
                    presentation?.showFullDebugStats()
                }
                DebugStatsDisplayMode.CLOSED -> {
                    presentation?.hideFullDebugStats()
                    nativeSetFullStatsActive(modalStatsCoordinator.isFullStatsActive)
                    modalPresentation?.dismissModal()
                }
            }
        }
    }

    fun onCompactStatsDismissed() {
        if (modalStatsCoordinator.onCompactStatsDismissed()) {
            nativeSetModalDocked(
                modalStatsCoordinator.isModalDocked,
                modalStatsCoordinator.dockedAzimuthDeg,
            )
        }
    }

    private fun dismissFullStats() {
        presentation?.hideFullDebugStats()
        onFullStatsDismissed()
    }

    fun onFullStatsDismissed() {
        if (modalStatsCoordinator.onFullStatsDismissed()) {
            nativeSetFullStatsActive(modalStatsCoordinator.isFullStatsActive)
        }
    }

    fun onModalDismissedFromNative() {
        if (modalStatsCoordinator.onModalDismissedFromNative()) {
            nativeSetModalDocked(
                modalStatsCoordinator.isModalDocked,
                modalStatsCoordinator.dockedAzimuthDeg,
            )
        }
    }

    /**
     * Exibe o modal de Estatísticas Técnicas no ciclo de 3 estados (ou modal frontal avulso).
     */
    fun openDebugStatsModal() {
        cycleDebugStatsMode()
    }

    /**
     * Aplica uma nova trilha de áudio e atualiza a reprodução imediatamente caso ativa.
     */
    fun switchAudioTrack(ordinal: Int) {
        currentAudioTrackOrdinal = ordinal
        nativeSetAudioTrack(ordinal)
        if (currentPlaybackSource != null && lastMediaProgressCurrent > 0f) {
            nativeSeekVideo(lastMediaProgressCurrent)
        }
    }

    /**
     * Exibe o prompt de confirmação de retomada ("Retomar de XX:XX?") no 3º Quad frontal (VRModalPresentation).
     */
    fun openResumePromptModal(
        entry: com.tucavr.history.PlaybackHistory,
        onResume: () -> Unit,
        onRestart: () -> Unit,
    ) {
        runOnUiThread {
            prepareCenteredModal()
            modalPresentation?.showResumePromptModal(entry, onResume, onRestart)
        }
    }

    /**
     * Exibe o modal de confirmação de exclusão no 3º Quad frontal (VRModalPresentation).
     */
    fun openConfirmDeleteModal(
        title: String,
        message: String,
        confirmText: String = localizedContext().getString(R.string.network_delete_server_confirm),
        cancelText: String = localizedContext().getString(R.string.network_delete_server_cancel),
        onCancel: () -> Unit = {},
        onConfirm: () -> Unit,
    ) {
        runOnUiThread {
            prepareCenteredModal()
            modalPresentation?.showConfirmDeleteModal(
                title = title,
                message = message,
                confirmText = confirmText,
                cancelText = cancelText,
                onCancel = onCancel,
                onConfirm = onConfirm,
            )
        }
    }

    /**
     * Exibe o modal de fila de reprodução / playlist no 3º Quad frontal (VRModalPresentation).
     */
    fun openPlaylistModal() {
        runOnUiThread {
            prepareCenteredModal()
            modalPresentation?.showPlaylistModal(playlistQueueManager) { index ->
                playlistQueueManager.skipTo(index)
            }
        }
    }

    /**
     * Inicia a reprodução sequencial de uma playlist.
     */
    fun startPlaylist(
        playlist: Playlist,
        items: List<PlaylistItem>,
        startIndex: Int = 0,
    ) {
        playlistQueueManager.startPlaylist(playlist, items, startIndex)
    }

    /**
     * Toca um item da playlist na sessão OpenXR / Rust.
     */
    fun playPlaylistItem(item: PlaylistItem) {
        CoroutineScope(Dispatchers.Main).launch {
            val smbStore = SmbCredentialStore.getInstance(this@VRActivity)
            val ftpStore = FtpCredentialStore.getInstance(this@VRActivity)
            val sftpStore = SftpCredentialStore.getInstance(this@VRActivity)
            val savedServerDao = AppDatabase.getInstance(this@VRActivity).savedServerDao()
            val source =
                withContext(Dispatchers.IO) {
                    item.toPlaybackSource(smbStore, ftpStore, sftpStore, savedServerDao)
                }
            if (source == null) {
                // Item indisponível (servidor offline / desconhecido). Pular para o próximo sem crashar.
                runOnUiThread {
                    val text = localizedContext().getString(R.string.playlists_item_unavailable, item.title)
                    Toast.makeText(this@VRActivity, text, Toast.LENGTH_SHORT).show()
                    playlistQueueManager.playNext()
                }
                return@launch
            }

            queueDrivenStart = true
            try {
                when (source) {
                    is PlaybackSource.LocalFile -> playFile(source.path, source.sizeBytes)
                    is PlaybackSource.Http -> playUrl(source.url)
                    is PlaybackSource.Smb -> playSmb(source.server, source.path, source.sizeBytes)
                    is PlaybackSource.Nfs -> playNfs(source.server, source.path, source.sizeBytes)
                    is PlaybackSource.Dlna -> playDlna(source.server, source.title, source.url, source.sizeBytes)
                    is PlaybackSource.Ftp -> playFtp(source.server, source.path, source.sizeBytes)
                    is PlaybackSource.Sftp -> playSftp(source.server, source.path, source.sizeBytes)
                    is PlaybackSource.Webdav -> playWebdav(source.server, source.path, source.sizeBytes)
                }
            } finally {
                queueDrivenStart = false
            }
        }
    }

    fun getBatteryPercent(): Int {
        val intent = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1) ?: -1
        return if (level >= 0 && scale > 0) (level * 100) / scale else 100
    }

    fun isBatteryCharging(): Boolean {
        val intent = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1) ?: -1
        return status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL
    }

    // T6.4: playback SMB (credenciais como parametros separados, ver playSmb()).
    external fun nativePlaySmb(
        host: String,
        port: Int,
        share: String,
        path: String,
        username: String,
        password: String,
        domain: String,
        startTimeSec: Float,
    )

    // T6.1/T6.4: listagem SMB (bloqueante — SEMPRE chamar de uma coroutine em
    // Dispatchers.IO, nunca da UI thread). Retorno: linhas separadas por \n,
    // ou "ERROR:<mensagem>" (ver rust/bridge/src/lib.rs).
    external fun nativeSmbListShares(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
    ): String

    external fun nativeSmbListDirectory(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        share: String,
        path: String,
    ): String

    external fun nativeSmbDeleteFile(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        share: String,
        path: String,
    ): String

    // Poda de pastas vazias (rede): varredura recursiva "esta pasta tem alguma midia
    // reproduzivel?" (ver rust/protocols/src/folder_scan.rs) -- UMA conexao pra toda a
    // subarvore, sem limite de profundidade fixo, com deadline de seguranca de 10s.
    // Chamada BLOQUEANTE (pode levar ate o deadline inteiro) -- SEMPRE de Dispatchers.IO.
    // Retorno: "{0|1}\t{0|1}" (has_media\tcompleted_fully) ou "ERROR:<mensagem>".
    external fun nativeSmbScanFolderHasMedia(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        share: String,
        path: String,
        cancelToken: Long,
    ): String

    // T7.1: probe HEAD-based de URL HTTP(S) (bloqueante, mesma ressalva acima).
    // Retorno: "OK\t{seekable 0|1}\t{content_length ou -1}" ou "ERROR:<mensagem>".
    external fun nativeProbeHttpUrl(url: String): String

    // T6.4: playback FTP (credenciais como parametros separados, ver playFtp()).
    external fun nativePlayFtp(
        host: String,
        port: Int,
        path: String,
        username: String,
        password: String,
        startTimeSec: Float,
    )

    // T6.1/T6.4: listagem FTP (bloqueante — SEMPRE de Dispatchers.IO).
    // Retorno: linhas separadas por \n, ou "ERROR:<mensagem>".
    external fun nativeFtpListDirectory(
        host: String,
        port: Int,
        username: String,
        password: String,
        path: String,
    ): String

    // Poda de pastas vazias (rede) — ver comentario em nativeSmbScanFolderHasMedia.
    external fun nativeFtpScanFolderHasMedia(
        host: String,
        port: Int,
        username: String,
        password: String,
        path: String,
        cancelToken: Long,
    ): String

    // T6.4: playback SFTP. `privateKey`: conteudo PEM da chave privada (nao
    // um caminho de arquivo, ver rust/protocols/src/sftp/uri.rs), string
    // vazia = autenticacao por senha.
    external fun nativePlaySftp(
        host: String,
        port: Int,
        path: String,
        username: String,
        password: String,
        privateKey: String,
        expectedFingerprint: String,
        startTimeSec: Float,
    )

    // T6.2/T6.4: listagem SFTP (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeSftpListDirectory(
        host: String,
        port: Int,
        username: String,
        password: String,
        privateKey: String,
        expectedFingerprint: String,
        path: String,
    ): String

    // Poda de pastas vazias (rede) — ver comentario em nativeSmbScanFolderHasMedia.
    external fun nativeSftpScanFolderHasMedia(
        host: String,
        port: Int,
        username: String,
        password: String,
        privateKey: String,
        expectedFingerprint: String,
        path: String,
        cancelToken: Long,
    ): String

    // T6.2 / #57: Consulta host key SFTP para confirmacao TOFU sem autenticar.
    external fun nativeSftpProbeHostKey(
        host: String,
        port: Int,
    ): String

    // Drops the pooled SMB/SFTP/FTP/NFS sessions of a removed server (does not block).
    external fun nativeSmbClosePooledSessions(
        host: String,
        port: Int,
    )

    external fun nativeSftpClosePooledSessions(
        host: String,
        port: Int,
    )

    external fun nativeFtpClosePooledSessions(
        host: String,
        port: Int,
    )

    external fun nativeNfsClosePooledSessions(
        host: String,
        port: Int,
    )

    // T5.1/T5.4: playback NFS
    external fun nativePlayNfs(
        host: String,
        port: Int,
        exportPath: String,
        filePath: String,
        version: Int,
        startTimeSec: Float,
    )

    // T5.2/T5.4: listagem de diretório NFS (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeNfsListDirectory(
        host: String,
        port: Int,
        exportPath: String,
        dirPath: String,
        version: Int,
    ): String

    // Poda de pastas vazias (rede) — ver comentario em nativeSmbScanFolderHasMedia.
    external fun nativeNfsScanFolderHasMedia(
        host: String,
        port: Int,
        exportPath: String,
        dirPath: String,
        version: Int,
        cancelToken: Long,
    ): String

    // T5.2/T5.4: listagem de exports NFS (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeNfsListExports(
        host: String,
        port: Int,
    ): String

    // T3.1/T3.2: playback WebDAV
    external fun nativePlayWebdav(
        host: String,
        port: Int,
        basePath: String,
        filePath: String,
        username: String,
        password: String,
        useHttps: Boolean,
        acceptInvalidCerts: Boolean,
        startTimeSec: Float,
    )

    // T3.1: listagem de diretório WebDAV (bloqueante — SEMPRE de Dispatchers.IO)
    external fun nativeWebdavListDirectory(
        host: String,
        port: Int,
        basePath: String,
        dirPath: String,
        username: String,
        password: String,
        useHttps: Boolean,
        acceptInvalidCerts: Boolean,
    ): String

    // Poda de pastas vazias (rede) — ver comentario em nativeSmbScanFolderHasMedia.
    external fun nativeWebdavScanFolderHasMedia(
        host: String,
        port: Int,
        basePath: String,
        dirPath: String,
        username: String,
        password: String,
        useHttps: Boolean,
        acceptInvalidCerts: Boolean,
        cancelToken: Long,
    ): String

    // T10.1: Varredura de servidores na rede local (bloqueante — SEMPRE de Dispatchers.IO).
    // Retorno: linhas separadas por \n, cada uma com "PROTOCOL\tNAME\tHOST\tPORT\tPATH"
    external fun nativeDiscoveryScan(timeoutMs: Int): String

    // T7.2: Device Description UPnP/DLNA (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeDlnaGetDevice(location: String): String

    // T7.3: Browse ContentDirectory UPnP/DLNA (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeDlnaBrowse(
        controlUrl: String,
        objectId: String,
        startIndex: Int,
        maxCount: Int,
    ): String

    // T8.1/T8.6: Probe de variantes HLS (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeHlsProbeVariants(url: String): String

    // T2.1/T2.6: Probe de representações DASH (bloqueante — SEMPRE de Dispatchers.IO).
    external fun nativeDashProbeRepresentations(url: String): String

    // Network thumbnails: open the remote file once (handle, 0 on failure), then read the metadata
    // wire string and decode one RGBA frame from that same session. Blocking, Dispatchers.IO only.
    // The handle must always be released with nativeThumbnailSessionClose; after a decode its metadata
    // may carry the stereo layout the decoded frame revealed.
    external fun nativeSmbThumbnailOpen(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        share: String,
        path: String,
        cancelToken: Long,
    ): Long

    external fun nativeFtpThumbnailOpen(
        host: String,
        port: Int,
        username: String,
        password: String,
        path: String,
        cancelToken: Long,
    ): Long

    external fun nativeSftpThumbnailOpen(
        host: String,
        port: Int,
        username: String,
        password: String,
        privateKey: String,
        expectedFingerprint: String,
        path: String,
        cancelToken: Long,
    ): Long

    external fun nativeNfsThumbnailOpen(
        host: String,
        port: Int,
        exportPath: String,
        filePath: String,
        version: Int,
        cancelToken: Long,
    ): Long

    external fun nativeWebdavThumbnailOpen(
        host: String,
        port: Int,
        basePath: String,
        filePath: String,
        username: String,
        password: String,
        useHttps: Boolean,
        acceptInvalidCerts: Boolean,
        cancelToken: Long,
    ): Long

    external fun nativeThumbnailSessionMetadata(handle: Long): String

    external fun nativeThumbnailSessionDecode(
        handle: Long,
        maxWidth: Int,
        maxHeight: Int,
    ): ByteArray?

    external fun nativeThumbnailSessionClose(handle: Long)

    // Cancela a geração de um thumbnail em andamento associada ao cancelToken
    external fun nativeCancelThumbnailGeneration(cancelToken: Long)

    // Stops the *ScanFolderHasMedia call running with cancelToken (see NativeCancellation).
    external fun nativeCancelFolderScan(cancelToken: Long)

    // Preview de arrasto no seekbar (T-seek-ux): mesma logica das duas
    // funcoes acima, so que devolve N frames concatenados (um a cada
    // intervalSeconds) em vez de 1 — ver core::thumbnail::generate_strip.
    // Retorno: RGBA cru, byteArray.size / (maxWidth*maxHeight*4) frames na
    // ordem do arquivo (posicao do frame i = (i+1)*intervalSeconds), ou
    // null em qualquer falha. So SMB/SFTP tem geracao de thumbnail hoje.
    external fun nativeSmbGenerateThumbnailStrip(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        share: String,
        path: String,
        intervalSeconds: Float,
        maxWidth: Int,
        maxHeight: Int,
    ): ByteArray?

    external fun nativeSftpGenerateThumbnailStrip(
        host: String,
        port: Int,
        username: String,
        password: String,
        privateKey: String,
        expectedFingerprint: String,
        path: String,
        intervalSeconds: Float,
        maxWidth: Int,
        maxHeight: Int,
    ): ByteArray?

    // Interrompe uma geracao de tira em andamento (as duas funcoes acima sao
    // bloqueantes/sincronas do lado Rust — cancelar a Job do Kotlin nao as
    // interrompe). Ver VRControlsPresentation.stopScrubPreview().
    external fun nativeCancelScrubStrip()

    // Preview de arrasto renderizado direto sobre o quad do video (T-seek-ux)
    // em modos planos (2D/SBS/OU) — ver VRControlsPresentation.updateScrubPreview.
    // Nao coberto: 360/180 (esfera, sem quad pra sobrepor); nesses modos o
    // painel pequeno de sempre (scrubPreview ImageView) continua sendo usado.
    external fun nativeUpdateScrubOverlay(
        rgba: ByteArray,
        width: Int,
        height: Int,
    )

    external fun nativeSetScrubOverlayVisible(visible: Boolean)

    // Bug de auto-hide durante digitacao (ver showNativeKeyboardFor/
    // hideNativeKeyboard abaixo, e KEYBOARD_ACTIVE em rust/bridge/src/lib.rs):
    // avisa o render loop C++ pra suprimir o fade-out do painel enquanto o
    // teclado nativo estiver aberto.
    external fun nativeSetKeyboardActive(active: Boolean)

    // Fase 0.4 T5: Foveated Rendering. So tem efeito real no caminho Vulkan
    // (padrao de build); GLES aceita a chamada mas nao aplica — ver
    // comentario em native/src/vr_player_app.cpp. Chamada barata (so um
    // atomic no lado Rust), segura direto da UI thread.
    @Deprecated(
        "Overrides granular foveation mode to Auto (4). Use nativeSetFoveationMode instead.",
        replaceWith = ReplaceWith("nativeSetFoveationMode(if (enabled) 4 else 0)"),
    )
    external fun nativeSetFoveationEnabled(enabled: Boolean)

    external fun nativeSetFoveationMode(mode: Int)

    external fun nativeGetFoveationMode(): Int

    external fun nativeSetPauseOnExit(enabled: Boolean)

    // Modo Ambiente: halo de luz atrás da tela, derivado da cor do
    // frame. Vulkan-only, GLES aceita a chamada mas não aplica. Só tem efeito visual
    // com ambiente Void ativo, fora de modos esfera e sem Passthrough ligado.
    external fun nativeSetAmbientMode(enabled: Boolean)

    // RF-ENV-007: Ajuste de Iluminação e Cor do Ambiente (Fase 0.5 §4)
    external fun nativeSetEnvironmentBrightness(brightness: Float)

    external fun nativeSetScreenGlowIntensity(intensity: Float)

    external fun nativeSetColorTemperature(kelvin: Float)

    external fun nativeSetHdrLuminance(luminance: Float)

    external fun nativeSetNightMode(enabled: Boolean)

    external fun nativeSetColorAdjustments(
        brightness: Float,
        contrast: Float,
        saturation: Float,
        shadows: Float,
        tintHue: Float,
        tintStrength: Float,
    )

    // Fase 0.3 Seção 5: Hand Tracking / Gestos (XR_EXT_hand_tracking).
    external fun nativeSetHandTrackingEnabled(enabled: Boolean)

    external fun nativeGetHandTrackingEnabled(): Boolean

    // Fase 0.3 Seção 2: Passthrough / Mixed Reality (Vulkan-only, XR_FB_passthrough).
    external fun nativeSetPassthroughEnabled(enabled: Boolean)

    external fun nativeIsPassthroughSupported(): Boolean

    external fun nativeSetPassthroughStyle(
        opacity: Float,
        edgeRendering: Boolean,
    )

    external fun nativeGetPassthroughOpacity(): Float

    external fun nativeGetPassthroughEdgeRendering(): Boolean

    // Chroma Key e Packed Alpha: recorte de fundo para Passthrough
    external fun nativeSetChromaKeyEnabled(enabled: Boolean)

    external fun nativeGetChromaKeyEnabled(): Boolean

    external fun nativeSetChromaKeyMode(mode: Int)

    external fun nativeGetChromaKeyMode(): Int

    external fun nativeSetChromaKeyColor(color: Int)

    external fun nativeGetChromaKeyColor(): Int

    external fun nativeSetChromaKeySimilarity(similarity: Float)

    external fun nativeGetChromaKeySimilarity(): Float

    external fun nativeSetChromaKeySmoothness(smoothness: Float)

    external fun nativeGetChromaKeySmoothness(): Float

    external fun nativeSetChromaKeyMinSaturation(minSaturation: Float)

    external fun nativeSetChromaKeyLumaWeight(lumaWeight: Float)

    external fun nativeSetChromaKeyDespill(despill: Float)

    external fun nativeSetPackedAlphaFalloff(falloff: Float)

    external fun nativeResetScreenPosition()

    external fun nativeSetBedMode(enabled: Boolean)

    external fun nativeGetBedMode(): Boolean

    external fun nativeRecenter()

    external fun nativeSetScreenTransform(
        posX: Float,
        posY: Float,
        posZ: Float,
        scaleX: Float,
        scaleY: Float,
    )

    external fun nativeSetScreenCurvature(curvature: Float)

    external fun nativeGetScreenCurvature(): Float

    /** Forces the video screen to [width]:[height]; 0 for either follows the content's aspect. Vulkan only. */
    external fun nativeSetScreenAspect(
        width: Int,
        height: Int,
    )

    external fun nativeSetEnvironment(environmentId: String)

    // T13.1: metadados de midia (container/duracao/bitrate/trilhas) pra tela
    // de detalhe do arquivo — bloqueante (probe de container, rede se remoto),
    // SEMPRE de Dispatchers.IO. Retorno: string na gramatica de
    // rust/media-logic/src/metadata_wire.rs, ou "ERROR:<mensagem>" (ver
    // MediaMetadataReader.parse).
    external fun nativeReadMediaMetadata(path: String): String

    external fun nativeSmbReadMetadata(
        host: String,
        port: Int,
        username: String,
        password: String,
        domain: String,
        share: String,
        path: String,
    ): String

    external fun nativeFtpReadMetadata(
        host: String,
        port: Int,
        username: String,
        password: String,
        path: String,
    ): String

    external fun nativeSftpReadMetadata(
        host: String,
        port: Int,
        username: String,
        password: String,
        privateKey: String,
        expectedFingerprint: String,
        path: String,
    ): String

    external fun nativeNfsReadMetadata(
        host: String,
        port: Int,
        exportPath: String,
        filePath: String,
        version: Int,
    ): String

    external fun nativeWebdavReadMetadata(
        host: String,
        port: Int,
        basePath: String,
        filePath: String,
        username: String,
        password: String,
        useHttps: Boolean,
        acceptInvalidCerts: Boolean,
    ): String

    // T13.2: seleciona a trilha de audio pro PROXIMO load — so tem efeito
    // combinada com um play logo em seguida (ver nota em rust/bridge/src/lib.rs
    // sobre select_audio_track). Chamada barata (so grava um campo), segura
    // direto da UI thread.
    external fun nativeSetAudioTrack(ordinal: Int)

    external fun nativeSetSpatialAudioMode(mode: Int)

    external fun nativeSetSpatialAudioHeadTracking(enabled: Boolean)

    // T4.4: Modo screen-locked — speakers fixos relativos à tela em vez do espaço absoluto.
    external fun nativeSetAudioScreenLocked(locked: Boolean)

    // Legendas (SRT / WebVTT — Fase 0.2 T9.1-T9.6)
    external fun nativeSetSubtitleTrack(trackIndex: Int)

    external fun nativeUpdateTextSubtitleBitmap(
        seq: Long,
        rgba: ByteArray,
        width: Int,
        height: Int,
    )

    external fun nativeGetSubtitleTrack(): Int

    external fun nativeSetSubtitleOffsetMs(offsetMs: Long)

    external fun nativeGetSubtitleOffsetMs(): Long

    external fun nativeLoadExternalSubtitle(path: String): Boolean

    external fun nativeGetSubtitleTrackCount(): Int

    external fun nativeGetSubtitleTrackInfoWire(): String?

    external fun nativeGetAudioTrackInfoWire(): String?

    // T7.6: idioma do sistema para auto-selecao de faixa embutida.
    external fun nativeSetPreferredSubtitleLanguage(lang: String)

    // T14.1/T14.2: Notifica o pipeline de render nativo (C++/Rust) sobre o nível térmico atual
    external fun nativeSetThermalLevel(level: Int)

    // "Buffer estilo YouTube" (ver media_logic::buffer_gate no lado Rust):
    // RAM total do aparelho, chamado uma vez no startup — escala o teto do
    // buffer profundo pausado pelo dispositivo real em vez de um número
    // fixo cravado pro Quest 3.
    external fun nativeSetDeviceTotalMemoryBytes(bytes: Long)

    // The device's video decoders for the native hardware-decoder fallback (#178), see
    // CodecCapabilityManager.nativeDecoderList.
    external fun nativeSetVideoDecoders(list: String)

    // Painel de Estatísticas Técnicas / Stats for Nerds (ver docs/DEBUGGING.md)
    external fun nativeSetDebugStatsEnabled(enabled: Boolean)

    // N1: Propaga o identificador de sessão ativo para C++ e Rust
    external fun nativeSetSessionId(sessionId: String)

    external fun nativeSetBrowserGeometryMode(isCurved: Boolean)

    external fun nativeSetBrowserActive(active: Boolean)

    // Upscaling de vídeo (Vulkan MQSR / SGSR1): 0=OFF, 1=QUALITY, 2=PERFORMANCE, 3=AUTO
    external fun nativeSetUpscalingMode(mode: Int)

    external fun nativeSetMatchContentFrameRate(enabled: Boolean)

    // Issue #67: Dominant hand mode (0=Auto, 1=Right, 2=Left) and network connect timeout (seconds)
    external fun nativeSetDominantHand(mode: Int)

    external fun nativeSetSeekStepSeconds(seconds: Int)

    external fun nativeSetNetworkConnectTimeoutSecs(seconds: Int)
}
