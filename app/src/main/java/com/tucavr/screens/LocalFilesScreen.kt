package com.tucavr.screens

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Environment
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tucavr.R
import com.tucavr.VRActivity
import com.tucavr.designsystem.VoidButton
import com.tucavr.designsystem.VoidButtonStyle
import com.tucavr.designsystem.VoidPanelChrome
import com.tucavr.designsystem.VoidText
import com.tucavr.designsystem.VoidTheme
import com.tucavr.filebrowser.DateFilter
import com.tucavr.filebrowser.DetectedUsbDrive
import com.tucavr.filebrowser.DirectoryNavigator
import com.tucavr.filebrowser.FolderConfig
import com.tucavr.filebrowser.FolderConfigStore
import com.tucavr.filebrowser.FolderSummary
import com.tucavr.filebrowser.Format3DFilter
import com.tucavr.filebrowser.LocalDirectoryLoader
import com.tucavr.filebrowser.MediaEntry
import com.tucavr.filebrowser.MediaFilterEngine
import com.tucavr.filebrowser.MediaMetadataReader
import com.tucavr.filebrowser.MediaType
import com.tucavr.filebrowser.MediaTypeFilter
import com.tucavr.filebrowser.UsbOtgManager
import com.tucavr.filebrowser.ViewMode
import com.tucavr.filebrowser.sortMediaEntries
import com.tucavr.navigation.Destination
import com.tucavr.navigation.PlaybackSource
import com.tucavr.screens.adapters.FileAdapter
import com.tucavr.screens.components.MediaBrowserToolbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File

/**
 * Local library file browser screen.
 * Supports internal storage, OS-mounted external storage, and direct USB-OTG SSDs (via UsbManager +
 * libaums/java-fs), showing detected USB drives both as top-level selectable folders and in a quick
 * storage switcher bar.
 */
class LocalFilesScreen(
    private val context: Context,
    private val activity: VRActivity,
    private val host: ScreenHost,
    private val scope: CoroutineScope,
    private val dirNavigator: DirectoryNavigator,
    private val onNavigate: (Destination) -> Unit,
    private val onBack: () -> Unit,
    private val onPlayLocalVideo: (MediaEntry) -> Unit,
) {
    private val folderConfigStore = FolderConfigStore.getInstance(context)
    private var configLoadJob: Job? = null
    private var usbLoadJob: Job? = null
    private val localLoader =
        LocalDirectoryLoader(
            scope = scope,
            batchHistoryFor = { entries ->
                activity.historyTracker.findExistingForMediaEntries(entries) { entry ->
                    PlaybackSource.LocalFile(entry.path, entry.sizeBytes)
                }
            },
        )
    private var adapter: FileAdapter? = null
    private var recyclerView: RecyclerView? = null
    private var countLabel: android.widget.TextView? = null
    private var emptyContainer: LinearLayout? = null
    private var mediaToolbar: MediaBrowserToolbar? = null
    private var storageReceiver: BroadcastReceiver? = null
    private val internalStorageRoot: File = Environment.getExternalStorageDirectory()

    // Direct USB-OTG navigation state (when browsing a libaums usb:// volume)
    private var activeUsbPath: String? = null
    private val usbBackStack = ArrayDeque<String>()
    private var detectedUsbDrives: List<DetectedUsbDrive> = emptyList()
    private var pendingOpenUsbDriveId: String? = null

    // Filter and search states
    private var searchQuery = ""
    private var currentTypeFilter = MediaTypeFilter.ALL
    private var currentFormat3DFilter = Format3DFilter.ALL
    private var currentDateFilter = DateFilter.ALL
    private var currentConfig = FolderConfig()

    // Cached entries for current directory
    private var cachedRawEntries: List<MediaEntry> = emptyList()
    private var hasLoadedCurrentDir = false
    private val folderSummaries = mutableMapOf<String, FolderSummary>()

    fun requestOpenUsbDrive(drive: DetectedUsbDrive) {
        if (!drive.isOtgDirect) {
            activeUsbPath = null
            usbBackStack.clear()
            drive.osRootDir?.takeIf { it.isDirectory }?.let { dirNavigator.resetRoot(it) }
            return
        }
        if (drive.hasPermission) {
            pendingOpenUsbDriveId = null
            usbBackStack.clear()
            activeUsbPath = UsbOtgManager.buildUsbPath(drive.id, "")
            UsbOtgManager.requestPermission(context, drive)
        } else {
            pendingOpenUsbDriveId = drive.id
            UsbOtgManager.requestPermission(context, drive)
        }
    }

    fun onUsbStateChanged() {
        val drives = UsbOtgManager.scanDrives(context, context.getString(R.string.browser_storage_usb_default))
        val pendingId = pendingOpenUsbDriveId
        if (pendingId != null) {
            val ready = drives.firstOrNull { it.id == pendingId && it.hasPermission }
            if (ready != null) {
                pendingOpenUsbDriveId = null
                usbBackStack.clear()
                activeUsbPath = UsbOtgManager.buildUsbPath(ready.id, "")
            }
        }
        val usbPath = activeUsbPath
        if (usbPath != null) {
            val activeDriveId = UsbOtgManager.parseUsbPath(usbPath)?.first
            if (activeDriveId == null || drives.none { it.id == activeDriveId }) {
                activeUsbPath = null
                usbBackStack.clear()
            }
        }
        renderLocalFiles()
    }

    fun renderLocalFiles() {
        cancelPendingLoads()
        cachedRawEntries = emptyList()
        hasLoadedCurrentDir = false

        detectedUsbDrives =
            UsbOtgManager.scanDrives(
                context = context,
                defaultLabel = context.getString(R.string.browser_storage_usb_default),
            )

        // If browsing a USB OTG drive that was unplugged, fall back cleanly to internal storage
        val currentUsbPath = activeUsbPath
        if (currentUsbPath != null) {
            val driveId = UsbOtgManager.parseUsbPath(currentUsbPath)?.first
            if (driveId == null || detectedUsbDrives.none { it.id == driveId }) {
                activeUsbPath = null
                usbBackStack.clear()
            }
        }

        if (activeUsbPath == null && (!dirNavigator.currentPath.exists() || !dirNavigator.currentPath.isDirectory)) {
            if (internalStorageRoot.isDirectory) {
                dirNavigator.resetRoot(internalStorageRoot)
            }
        }

        val currentDirKey = activeUsbPath ?: dirNavigator.currentPath.absolutePath
        currentConfig = folderConfigStore.getConfigFor(currentDirKey)

        val root = VoidPanelChrome.newRoot(context)

        // 1. Navigation Header
        root.addView(
            VoidPanelChrome.buildHeader(
                context,
                title = context.getString(R.string.browser_title_local_files),
                subtitle = formatHeaderSubtitle(currentDirKey),
                onBack = {
                    if (!handleBack()) {
                        exitScreen()
                    }
                },
            ),
        )

        // 1b. Storage switcher bar (shown whenever one or more USB SSD / external drives are detected)
        if (detectedUsbDrives.isNotEmpty()) {
            root.addView(buildStorageBar(detectedUsbDrives))
        }

        attachStorageHotplugListener(root)

        // 2. Shared Media Browser Toolbar (Search + Sort + View Mode + Filters)
        val toolbar =
            MediaBrowserToolbar(
                context = context,
                host = host,
                activity = activity,
                scope = scope,
                initialSortBy = currentConfig.sortBy,
                initialAscending = currentConfig.ascending,
                initialViewMode = currentConfig.viewMode,
                initialTypeFilter = currentTypeFilter,
                initialFormat3DFilter = currentFormat3DFilter,
                initialDateFilter = currentDateFilter,
                showDateFilter = true,
                onQueryChanged = { query ->
                    searchQuery = query
                    applyFiltersAndSort()
                },
                onSortChanged = { newSort, newAscending ->
                    currentConfig = currentConfig.copy(sortBy = newSort, ascending = newAscending)
                    folderConfigStore.saveConfigFor(currentDirKey, currentConfig)
                    applyFiltersAndSort()
                },
                onViewModeChanged = { nextMode ->
                    currentConfig = currentConfig.copy(viewMode = nextMode)
                    folderConfigStore.saveConfigFor(currentDirKey, currentConfig)
                    updateLayoutManager()
                    applyFiltersAndSort()
                },
                onFilterChanged = { newType, newFormat3D, newDate ->
                    currentTypeFilter = newType
                    currentFormat3DFilter = newFormat3D
                    currentDateFilter = newDate
                    applyFiltersAndSort()
                },
            )
        mediaToolbar = toolbar
        root.addView(toolbar)

        // 4. Result Counter
        val counterView =
            VoidText.mono(context, "", sizeSp = 13f, secondary = true).apply {
                layoutParams =
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).also {
                        it.bottomMargin = VoidTheme.dpToPx(context, 6f)
                    }
            }
        countLabel = counterView
        root.addView(counterView)

        // 5. List / Grid Container
        val recycler =
            RecyclerView(context).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                itemAnimator = null
            }
        recyclerView = recycler
        updateLayoutManager()

        val fileAdapter =
            FileAdapter(
                context = context,
                scope = scope,
                onUpClick = {
                    if (!handleBack()) {
                        exitScreen()
                    }
                },
                onDirectoryClick = { entry -> handleDirectoryClick(entry) },
                onVideoClick = { entry -> handleMediaClick(entry) },
                onFileSelected = { entry ->
                    if (UsbOtgManager.isUsbPath(entry.path)) {
                        handleMediaClick(entry)
                    } else {
                        val source = PlaybackSource.LocalFile(entry.path, entry.sizeBytes)
                        host.showFileDetail(
                            entry = entry,
                            source = source,
                            onPlay = { resumeAtMs ->
                                if (entry.type == MediaType.IMAGE) {
                                    onPlayLocalVideo(entry)
                                } else {
                                    registerFolderSkipQueueFor(entry)
                                    activity.playFile(entry.path, entry.sizeBytes, resumeAtMs)
                                    activity.requestUiPanelHidden()
                                }
                            },
                        )
                    }
                },
                contextRailHost = host,
                metadataBadgeLoader = { entry ->
                    if (UsbOtgManager.isUsbPath(entry.path)) {
                        null
                    } else {
                        MediaMetadataReader.readCachedSummary(context, PlaybackSource.LocalFile(entry.path, entry.sizeBytes))
                    }
                },
            )
        adapter = fileAdapter
        recycler.adapter = fileAdapter
        root.addView(recycler)

        // 6. Empty State View
        emptyContainer =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                visibility = View.GONE

                addView(
                    VoidText.body(context, context.getString(R.string.browser_empty_search), sizeSp = 16f, secondary = true).apply {
                        gravity = Gravity.CENTER
                    },
                )

                addView(
                    VoidButton(context, VoidButtonStyle.SECONDARY).apply {
                        text = context.getString(R.string.browser_btn_clear_filters)
                        textSize = 15f
                        minHeight = VoidTheme.dpToPx(context, 48f)
                        val padH = VoidTheme.dpToPx(context, 16f)
                        val padV = VoidTheme.dpToPx(context, 10f)
                        setPadding(padH, padV, padH, padV)
                        setOnClickListener {
                            mediaToolbar?.resetFilters()
                            searchQuery = ""
                            currentTypeFilter = MediaTypeFilter.ALL
                            currentFormat3DFilter = Format3DFilter.ALL
                            currentDateFilter = DateFilter.ALL
                            applyFiltersAndSort()
                        }
                    },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = VoidTheme.dpToPx(context, 12f)
                    },
                )
            }
        root.addView(emptyContainer)

        host.showScreen(root)
        loadFiles()
    }

    private fun handleDirectoryClick(entry: MediaEntry) {
        // Check if user tapped a top-level USB drive folder item
        val matchedUsbDrive =
            detectedUsbDrives.firstOrNull { drive ->
                if (drive.isOtgDirect) {
                    entry.path == UsbOtgManager.buildUsbPath(drive.id, "")
                } else {
                    drive.osRootDir != null && entry.path == drive.osRootDir.absolutePath
                }
            }
        if (matchedUsbDrive != null && matchedUsbDrive.isOtgDirect) {
            if (!matchedUsbDrive.hasPermission) {
                pendingOpenUsbDriveId = matchedUsbDrive.id
                UsbOtgManager.requestPermission(context, matchedUsbDrive)
                return
            }
            usbBackStack.clear()
            activeUsbPath = UsbOtgManager.buildUsbPath(matchedUsbDrive.id, "")
            mediaToolbar?.clearSearch()
            searchQuery = ""
            renderLocalFiles()
            return
        }

        if (UsbOtgManager.isUsbPath(entry.path)) {
            activeUsbPath?.let { usbBackStack.addLast(it) }
            activeUsbPath = entry.path
            mediaToolbar?.clearSearch()
            searchQuery = ""
            renderLocalFiles()
            return
        }

        dirNavigator.enter(File(entry.path))
        mediaToolbar?.clearSearch()
        searchQuery = ""
        renderLocalFiles()
    }

    private fun registerFolderSkipQueueFor(entry: MediaEntry) {
        if (entry.type != MediaType.VIDEO) return
        val playableVideos =
            sortMediaEntries(
                cachedRawEntries.filter { it.type == MediaType.VIDEO },
                currentConfig.sortBy,
                currentConfig.ascending,
            )
        val currentIdx = playableVideos.indexOfFirst { it.path == entry.path }
        if (playableVideos.isNotEmpty() && currentIdx >= 0) {
            val actions: List<() -> Unit> =
                playableVideos.map { videoEntry ->
                    {
                        if (UsbOtgManager.isUsbPath(videoEntry.path)) {
                            scope.launch {
                                val streamUrl = UsbOtgManager.openStreamUrl(context, videoEntry.path) ?: return@launch
                                activity.playUrl(streamUrl, profileKey = videoEntry.path, title = videoEntry.name)
                                activity.requestUiPanelHidden()
                            }
                        } else {
                            onPlayLocalVideo(videoEntry)
                        }
                        Unit
                    }
                }
            val sources = playableVideos.map { PlaybackSource.LocalFile(it.path, it.sizeBytes) }
            activity.setFolderSkipQueue(actions, currentIdx, sources)
        }
    }

    private fun handleMediaClick(entry: MediaEntry) {
        registerFolderSkipQueueFor(entry)
        if (UsbOtgManager.isUsbPath(entry.path)) {
            scope.launch {
                val streamUrl = UsbOtgManager.openStreamUrl(context, entry.path) ?: return@launch
                activity.playUrl(streamUrl, profileKey = entry.path, title = entry.name)
                activity.requestUiPanelHidden()
            }
            return
        }
        onPlayLocalVideo(entry)
    }

    private fun formatHeaderSubtitle(rawKey: String): String {
        val parsed = UsbOtgManager.parseUsbPath(rawKey) ?: return rawKey
        val (driveId, rel) = parsed
        val label =
            detectedUsbDrives.firstOrNull { it.id == driveId }?.label
                ?: context.getString(R.string.browser_storage_usb_default)
        return if (rel.isEmpty()) "USB: $label /" else "USB: $label / $rel"
    }

    private fun buildStorageBar(usbDrives: List<DetectedUsbDrive>): View {
        val activeUsbDriveId = activeUsbPath?.let { UsbOtgManager.parseUsbPath(it)?.first }
        val activeRootPath = runCatching { dirNavigator.rootPath.canonicalPath }.getOrDefault(dirNavigator.rootPath.absolutePath)
        val internalPath = runCatching { internalStorageRoot.canonicalPath }.getOrDefault(internalStorageRoot.absolutePath)

        val row =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

        fun addStoragePill(
            label: String,
            isSelected: Boolean,
            onClick: () -> Unit,
        ) {
            val btn =
                VoidButton(
                    context,
                    if (isSelected) VoidButtonStyle.PRIMARY else VoidButtonStyle.SECONDARY,
                ).apply {
                    text = label
                    textSize = 14f
                    minHeight = VoidTheme.dpToPx(context, 42f)
                    val padH = VoidTheme.dpToPx(context, 16f)
                    val padV = VoidTheme.dpToPx(context, 8f)
                    setPadding(padH, padV, padH, padV)
                    setOnClickListener { onClick() }
                }
            val lp =
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = VoidTheme.dpToPx(context, 8f)
                }
            row.addView(btn, lp)
        }

        addStoragePill(
            label = context.getString(R.string.browser_storage_internal),
            isSelected = activeUsbDriveId == null && activeRootPath == internalPath,
            onClick = {
                activeUsbPath = null
                usbBackStack.clear()
                if (internalStorageRoot.isDirectory) {
                    dirNavigator.resetRoot(internalStorageRoot)
                }
                mediaToolbar?.clearSearch()
                searchQuery = ""
                renderLocalFiles()
            },
        )

        for (drive in usbDrives) {
            val isSelected =
                if (drive.isOtgDirect) {
                    activeUsbDriveId == drive.id
                } else {
                    val drivePath =
                        drive.osRootDir?.let { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
                    activeUsbDriveId == null && drivePath != null && activeRootPath == drivePath
                }
            addStoragePill(
                label = context.getString(R.string.browser_storage_usb_format, drive.label),
                isSelected = isSelected,
                onClick = {
                    if (drive.isOtgDirect) {
                        if (!drive.hasPermission) {
                            pendingOpenUsbDriveId = drive.id
                            UsbOtgManager.requestPermission(context, drive)
                        } else {
                            usbBackStack.clear()
                            activeUsbPath = UsbOtgManager.buildUsbPath(drive.id, "")
                            mediaToolbar?.clearSearch()
                            searchQuery = ""
                            renderLocalFiles()
                        }
                    } else if (drive.osRootDir?.isDirectory == true) {
                        activeUsbPath = null
                        usbBackStack.clear()
                        dirNavigator.resetRoot(drive.osRootDir)
                        mediaToolbar?.clearSearch()
                        searchQuery = ""
                        renderLocalFiles()
                    }
                },
            )
        }

        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams =
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = VoidTheme.dpToPx(context, 8f)
                }
            addView(row)
        }
    }

    private fun attachStorageHotplugListener(root: View) {
        unregisterStorageReceiver()
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(
                    ctx: Context?,
                    intent: Intent?,
                ) {
                    activity.runOnUiThread {
                        if (root.isAttachedToWindow) {
                            onUsbStateChanged()
                        }
                    }
                }
            }
        storageReceiver = receiver
        val appContext = context.applicationContext
        val mediaFilter =
            IntentFilter().apply {
                addAction(Intent.ACTION_MEDIA_MOUNTED)
                addAction(Intent.ACTION_MEDIA_UNMOUNTED)
                addAction(Intent.ACTION_MEDIA_REMOVED)
                addAction(Intent.ACTION_MEDIA_EJECT)
                addDataScheme("file")
            }
        val usbFilter =
            IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
        runCatching {
            ContextCompat.registerReceiver(appContext, receiver, mediaFilter, ContextCompat.RECEIVER_EXPORTED)
            ContextCompat.registerReceiver(appContext, receiver, usbFilter, ContextCompat.RECEIVER_EXPORTED)
        }
        root.addOnAttachStateChangeListener(
            object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit

                override fun onViewDetachedFromWindow(v: View) {
                    if (storageReceiver === receiver) {
                        unregisterStorageReceiver()
                    }
                }
            },
        )
    }

    private fun unregisterStorageReceiver() {
        val receiver = storageReceiver ?: return
        storageReceiver = null
        runCatching { context.applicationContext.unregisterReceiver(receiver) }
    }

    private fun isShowingUpRow(): Boolean = activeUsbPath != null || dirNavigator.canGoBack()

    private fun updateLayoutManager() {
        val recycler = recyclerView ?: return
        if (currentConfig.viewMode == ViewMode.GRID) {
            val gridLayout =
                GridLayoutManager(context, 3).apply {
                    spanSizeLookup =
                        object : GridLayoutManager.SpanSizeLookup() {
                            override fun getSpanSize(position: Int): Int {
                                return if (position == 0 && isShowingUpRow()) 3 else 1
                            }
                        }
                }
            recycler.layoutManager = gridLayout
        } else {
            recycler.layoutManager = LinearLayoutManager(context)
        }
    }

    /** Loads entries from either the active USB OTG directory or [DirectoryLister]. */
    fun loadFiles() {
        val usbPath = activeUsbPath
        val dirKey = usbPath ?: dirNavigator.currentPath.absolutePath
        configLoadJob?.cancel()
        configLoadJob =
            scope.launch {
                val diskConfig = folderConfigStore.loadConfigFor(dirKey)
                if (diskConfig != currentConfig) {
                    currentConfig = diskConfig
                    mediaToolbar?.setSort(diskConfig.sortBy, diskConfig.ascending)
                    mediaToolbar?.setViewMode(diskConfig.viewMode)
                    updateLayoutManager()
                    if (hasLoadedCurrentDir) {
                        applyFiltersAndSort()
                    }
                }
            }

        if (usbPath != null) {
            usbLoadJob?.cancel()
            usbLoadJob =
                scope.launch {
                    val entries = UsbOtgManager.listUsbDirectory(context, usbPath)
                    cachedRawEntries = entries
                    hasLoadedCurrentDir = true
                    applyFiltersAndSort()
                }
            return
        }

        val dir = dirNavigator.currentPath
        localLoader.loadDirectory(dir) { entries, summaries ->
            if (summaries.isNotEmpty()) {
                folderSummaries.putAll(summaries)
            }
            cachedRawEntries = entries
            hasLoadedCurrentDir = true
            applyFiltersAndSort()
        }
    }

    /** Builds top-level selectable USB Drive folder entries when viewing Internal Storage root. */
    private fun buildPinnedUsbFolderEntries(): List<MediaEntry> {
        if (activeUsbPath != null || dirNavigator.canGoBack()) return emptyList()
        val internalPath = runCatching { internalStorageRoot.canonicalPath }.getOrDefault(internalStorageRoot.absolutePath)
        val currentPath = runCatching { dirNavigator.currentPath.canonicalPath }.getOrDefault(dirNavigator.currentPath.absolutePath)
        if (currentPath != internalPath) return emptyList()

        return detectedUsbDrives.mapNotNull { drive ->
            val targetPath =
                if (drive.isOtgDirect) {
                    UsbOtgManager.buildUsbPath(drive.id, "")
                } else {
                    drive.osRootDir?.absolutePath ?: return@mapNotNull null
                }
            val displayName =
                if (drive.isOtgDirect && !drive.hasPermission) {
                    context.getString(R.string.usb_folder_permission_needed_format, drive.label)
                } else {
                    context.getString(R.string.usb_folder_item_format, drive.label)
                }
            MediaEntry(
                name = displayName,
                path = targetPath,
                sizeBytes = 0L,
                lastModified = System.currentTimeMillis(),
                type = MediaType.DIRECTORY,
            )
        }
    }

    /** Applies search, type/3D/date filters, sorting, and pins detected USB drives at root. */
    private fun applyFiltersAndSort() {
        val currentAdapter = adapter ?: return
        val showUp = isShowingUpRow()

        val filtered =
            cachedRawEntries.filter { entry ->
                val summary = if (entry.type == MediaType.DIRECTORY) folderSummaries[entry.path] else null
                MediaFilterEngine.matchesFilter(
                    entry = entry,
                    query = searchQuery,
                    typeFilter = currentTypeFilter,
                    format3DFilter = currentFormat3DFilter,
                    dateFilter = currentDateFilter,
                    folderSummary = summary,
                )
            }

        val pinnedUsbFolders =
            buildPinnedUsbFolderEntries().filter { usbEntry ->
                searchQuery.isBlank() || usbEntry.name.contains(searchQuery, ignoreCase = true)
            }

        val sorted = pinnedUsbFolders + sortMediaEntries(filtered, currentConfig.sortBy, currentConfig.ascending)
        val totalCount = cachedRawEntries.size + pinnedUsbFolders.size

        currentAdapter.submit(sorted, showUp, currentConfig.viewMode, searchQuery)

        countLabel?.text =
            context.resources.getQuantityString(
                R.plurals.browser_results_count_format,
                totalCount,
                sorted.size,
                totalCount,
            )

        val isEmpty = sorted.isEmpty() && !showUp
        recyclerView?.visibility = if (isEmpty) View.GONE else View.VISIBLE
        emptyContainer?.visibility = if (isEmpty) View.VISIBLE else View.GONE
    }

    private fun cancelPendingLoads() {
        localLoader.cancel()
        configLoadJob?.cancel()
        usbLoadJob?.cancel()
    }

    private fun exitScreen() {
        unregisterStorageReceiver()
        cancelPendingLoads()
        onBack()
    }

    fun handleBack(): Boolean {
        if (activeUsbPath != null) {
            val prevUsb = usbBackStack.removeLastOrNull()
            activeUsbPath = prevUsb
            mediaToolbar?.clearSearch()
            searchQuery = ""
            renderLocalFiles()
            return true
        }
        if (dirNavigator.canGoBack()) {
            dirNavigator.goBack()
            mediaToolbar?.clearSearch()
            searchQuery = ""
            renderLocalFiles()
            return true
        }
        cancelPendingLoads()
        return false
    }
}
