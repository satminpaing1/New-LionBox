package com.v2ray.ang.ui.main

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.dto.ConnectionTestResult
import com.v2ray.ang.dto.GroupMapItem
import com.v2ray.ang.dto.LocateTarget
import com.v2ray.ang.dto.RealPingResult
import com.v2ray.ang.dto.TestServiceMessage
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.dto.entities.ServersCache
import com.v2ray.ang.dto.entities.SubscriptionCache
import com.v2ray.ang.extension.delay
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.extension.matchesPattern
import com.v2ray.ang.extension.moveItem
import com.v2ray.ang.handler.AppUpdateInstaller
import com.v2ray.ang.handler.ApkInstallAttempt
import com.v2ray.ang.handler.ApkInstallState
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.handler.SubscriptionInfoParser
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.LogcatBuffer
import com.v2ray.ang.util.Socks5Endpoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.regex.PatternSyntaxException

/** A cached real-ping result can be reused for this long before Auto re-tests the group. */
internal const val AUTO_CONNECT_FAST_CACHE_MS = 10 * 60 * 1000L
/** A working server at least this fast ends Auto testing immediately. */
internal const val AUTO_CONNECT_FAST_ENOUGH_MS = 250L
/** Upper bound Auto testing may add before connecting, whatever the servers do. */
internal const val AUTO_CONNECT_WAIT_WINDOW_MS = 3_000L
/** Per-server probe budget; slow and dead servers cannot stall the connection. */
internal const val AUTO_CONNECT_PROBE_TIMEOUT_MS = 3_000L
/** Probes in flight at once during Auto. */
internal const val AUTO_CONNECT_CONCURRENCY = 15
/** Hard per-server budget for a real-delay test; a blocked or dead key reports a timeout. */
internal const val REAL_PING_PROBE_BUDGET_MS = 3_000L

/** A manual latency test is always a real-delay test through each server's own outbound. */
internal fun realPingTestMessage(groupId: String, serverGuids: List<String>, allServers: Boolean) =
    TestServiceMessage(
        key = AppConfig.MSG_MEASURE_CONFIG_START,
        subscriptionId = groupId,
        serverGuids = if (allServers) serverGuids else emptyList(),
        probeTimeoutMillis = REAL_PING_PROBE_BUDGET_MS,
    )

/** Lowest positive latency among [candidates], or null when nothing answered. */
internal fun fastestServerGuid(results: Map<String, Long>, candidates: Collection<String>): String? =
    candidates.asSequence()
        .mapNotNull { guid -> results[guid]?.takeIf { it > 0L }?.let { guid to it } }
        .minByOrNull { it.second }
        ?.first

internal data class CachedLatency(val guid: String, val delayMillis: Long, val testedAtMillis: Long)

/**
 * Lowest-latency candidate whose last real-ping result is still fresh, or null when nothing
 * usable is cached. Failed (<= 0) and untested (no timestamp) servers never win.
 */
internal fun fastestCachedGuid(
    entries: Collection<CachedLatency>,
    nowMillis: Long,
    maxAgeMillis: Long = AUTO_CONNECT_FAST_CACHE_MS,
): String? =
    entries.asSequence()
        .filter { it.delayMillis > 0L && it.testedAtMillis > 0L }
        .filter { nowMillis - it.testedAtMillis in 0..maxAgeMillis }
        .minByOrNull { it.delayMillis }
        ?.guid

/**
 * Servers Auto may probe: the active tab/group, falling back to every saved server only when that
 * tab is empty, so a large subscription list elsewhere cannot slow the connect down.
 */
internal fun autoConnectCandidates(activeGroup: Collection<String>, all: Collection<String>): List<String> {
    val source = if (activeGroup.isNotEmpty()) activeGroup else all
    return source.filter { it.isNotBlank() }.distinct()
}

private fun applyTestDelayResults(
    servers: List<ServersCache>,
    updates: Map<String, Long>,
): List<ServersCache> = servers.map { server ->
    val delayMillis = updates[server.guid]
    if (delayMillis == null || delayMillis == server.testDelayMillis) {
        server
    } else {
        server.copy(testDelayMillis = delayMillis)
    }
}

private fun applyTestDelayResultsToRows(
    rows: List<ServerRowUiModel>,
    updates: Map<String, Long>,
): List<ServerRowUiModel> = rows.map { row ->
    val delayMillis = updates[row.guid]
    if (delayMillis == null || delayMillis == row.testDelayMillis) {
        row
    } else {
        row.copy(testDelayMillis = delayMillis)
    }
}

class MainViewModel(
    application: Application,
    private val dataSource: MainDataSource
) : BaseViewModel(application) {

    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    private val defaultDispatcher: CoroutineDispatcher = Dispatchers.Default
    private val preloadDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val updatePrompt = MainUpdatePrompt(
        check = { com.v2ray.ang.handler.UpdateCheckerManager.checkForUpdate(false) },
        now = { android.os.SystemClock.elapsedRealtime() },
        onError = { LogUtil.e(AppConfig.TAG, "Automatic update check failed", it) },
        dismissedVersion = { MmkvManager.decodeSettingsString(AppConfig.PREF_DISMISSED_UPDATE_VERSION) },
        onDismissVersion = { MmkvManager.encodeSettings(AppConfig.PREF_DISMISSED_UPDATE_VERSION, it) }
    )
    private val updateInstaller = AppUpdateInstaller(application)
    val availableUpdate = updatePrompt.result
    val updateCheckStatus = updatePrompt.status
    val apkInstallState = updateInstaller.state

    fun checkForAppUpdate() {
        viewModelScope.launch { updatePrompt.refresh() }
    }

    fun checkForAppUpdateManually() {
        viewModelScope.launch { updatePrompt.checkManually() }
    }

    fun dismissAppUpdate() {
        updatePrompt.dismiss()
        resetAppUpdateInstall()
    }

    fun clearUpdateCheckStatus() {
        updatePrompt.clearStatus()
    }

    fun downloadAppUpdate() {
        val update = updatePrompt.result.value ?: return
        val version = update.latestVersion ?: return
        val url = update.downloadUrl ?: return
        _installError.value = null
        updateInstaller.startDownload(version, url)
    }

    fun cancelAppUpdateDownload() {
        updateInstaller.cancelDownload()
    }

    private val _installPermissionRequired = MutableStateFlow(false)
    val installPermissionRequired = _installPermissionRequired.asStateFlow()
    private val _installError = MutableStateFlow<String?>(null)
    val installError = _installError.asStateFlow()

    /** Hands the downloaded APK to the package installer, or reports what blocked it. */
    fun startAppUpdateInstall() {
        _installError.value = null
        handleInstallAttempt(updateInstaller.install(updateInstaller.state.value))
    }

    /** Called when the activity resumes after the "Install unknown apps" screen. */
    fun resumePendingAppUpdateInstall() {
        if (updateInstaller.state.value !is ApkInstallState.ReadyToInstall) return
        if (!updateInstaller.canInstallPackages()) return
        _installError.value = null
        handleInstallAttempt(updateInstaller.install(updateInstaller.state.value))
    }

    private fun handleInstallAttempt(attempt: ApkInstallAttempt) {
        when (attempt) {
            ApkInstallAttempt.Launched -> {
                _installPermissionRequired.value = false
                updateInstaller.reset()
            }
            ApkInstallAttempt.NeedsInstallPermission -> _installPermissionRequired.value = true
            is ApkInstallAttempt.Failed -> _installError.value = attempt.message
        }
    }

    fun installPermissionIntent(): android.content.Intent = updateInstaller.unknownSourcesSettingsIntent()

    fun resetAppUpdateInstall() {
        updateInstaller.cancelDownload()
        updateInstaller.reset()
        _installPermissionRequired.value = false
        _installError.value = null
    }

    // ---------- UI state ----------
    private val _uiState = MutableStateFlow(
        MainUiState(
            selectedGroupId = dataSource.getSelectedSubscriptionId(),
            selectedGuid = dataSource.getSelectServer(),
            confirmRemove = dataSource.getConfirmRemove(),
            doubleColumnDisplay = dataSource.getDoubleColumnDisplay(),
            autoSelectFastest = dataSource.getAutoSelectFastest()
        )
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    // ---------- Keyword filtering ----------
    @Volatile
    private var keywordFilter: String = ""
    private var filterJob: Job? = null

    // ---------- Groups & cache ----------
    private val cacheMutex = Mutex()
    private val groupDataCache = mutableMapOf<String, List<ServersCache>>()
    private val groupUiFlows = ConcurrentHashMap<String, MutableStateFlow<ServerGroupUiState>>()
    private val groupServerFlows = ConcurrentHashMap<String, StateFlow<List<ServersCache>>>()
    private val groupLoadMutexes = ConcurrentHashMap<String, Mutex>()
    private val serverOrderPersistenceJobs = mutableMapOf<String, Job>()

    private var setupGroupJob: Job? = null
    private var preloadJob: Job? = null
    private var selectedGroupLoadJob: Job? = null
    private var reloadJob: Job? = null
    private var testResultFlushJob: Job? = null
    private val pendingTestResults = linkedMapOf<String, Long>()

    // ---------- Auto (fastest server) selection ----------
    private var autoConnectJob: Job? = null
    private var autoConnectWaiter: CompletableDeferred<Unit>? = null
    private var autoConnectRequestId: String? = null
    private val autoConnectResults = linkedMapOf<String, Long>()

    private val testRequests = MainTestRequests()
    private var bulkTestJob: Job? = null

    private val initialPageReady = CompletableDeferred<Unit>()

    // ---------- Service events ----------
    init {
        collectServiceEvents()
        setupGroupTab()
    }

    private fun collectServiceEvents() {
        viewModelScope.launch {
            dataSource.mainServiceEvent.collect { event ->
                handleServiceEvent(event)
            }
        }
    }

    private fun handleServiceEvent(event: MainServiceEvent) {
        when (event) {
            is MainServiceEvent.RuntimeUpdated -> _uiState.update { state ->
                if (state.isRunning) state.copy(runtime = event.telemetry) else state
            }
            MainServiceEvent.StateRunning -> updateRunningState(true, clearTestingText = false)
            MainServiceEvent.StateNotRunning -> updateRunningState(false, clearTestingText = false)
            MainServiceEvent.StateStartSuccess -> {
                toastSuccess(R.string.toast_services_success)
                updateRunningState(true)
            }

            is MainServiceEvent.StateStartFailure -> {
                if (!event.message.isNullOrBlank()) {
                    toastError(event.message)
                } else {
                    toastError(R.string.toast_services_failure)
                }
                updateRunningState(false)
            }

            MainServiceEvent.StateStopSuccess -> {
                // A finished session must not leave its logs behind for the next one.
                LogcatBuffer.clearForNewSession()
                updateRunningState(false)
            }
            is MainServiceEvent.MeasureDelayResult -> {
                if (!uiState.value.isRunning || !testRequests.completeCurrent(event.requestId)) return
                _uiState.update { it.copy(isTesting = testRequests.isTesting, status = MainStatus.ConnectionTest(event.result)) }
                publishConnectedTestDelay(event.result.delayMillis)
            }

            is MainServiceEvent.MeasureConfigSuccess -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                queueTestResult(event.result, request)
            }

            is MainServiceEvent.MeasureConfigNotify -> {
                if (event.requestId == testRequests.bulk?.id) {
                    _uiState.update { it.copy(status = MainStatus.TestProgress(event.progress)) }
                }
            }

            is MainServiceEvent.MeasureConfigFinish -> {
                val request = testRequests.bulk?.takeIf { it.id == event.requestId } ?: return
                if (event.requestId == autoConnectRequestId) autoConnectWaiter?.complete(Unit)
                val scheduledFlush = testResultFlushJob
                testResultFlushJob = viewModelScope.launch {
                    scheduledFlush?.cancelAndJoin()
                    if (testRequests.bulk?.id != request.id) return@launch
                    flushPendingTestResults(request)
                    onTestsFinished(request.id)
                }
            }

            is MainServiceEvent.MeasureDelayCancelled -> {
                if (testRequests.completeCurrent(event.requestId)) resetTestStatus()
            }

            is MainServiceEvent.MeasureConfigCancelled -> {
                if (testRequests.completeBulk(event.requestId) != null) {
                    cancelPendingTestResults()
                    resetTestStatus()
                }
            }
        }
    }

    private fun queueTestResult(result: RealPingResult, request: MainTestRequests.Bulk) {
        if (request.id == autoConnectRequestId) {
            autoConnectResults[result.guid] = result.delayMillis
            // Fastest-first: stop waiting as soon as a server answers quickly.
            if (result.delayMillis in 1..AUTO_CONNECT_FAST_ENOUGH_MS) autoConnectWaiter?.complete(Unit)
        }
        pendingTestResults[result.guid] = result.delayMillis
        if (testResultFlushJob?.isActive == true) return

        testResultFlushJob = viewModelScope.launch {
            while (pendingTestResults.isNotEmpty()) {
                delay(TEST_RESULT_FLUSH_INTERVAL_MS)
                flushPendingTestResults(request)
            }
        }
    }

    private suspend fun flushPendingTestResults(request: MainTestRequests.Bulk) {
        if (pendingTestResults.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return

        val updates = cacheMutex.withLock {
            val drained = pendingTestResults.toMap()
            pendingTestResults.clear()
            groupDataCache[request.groupId]?.let { cached ->
                groupDataCache[request.groupId] = applyTestDelayResults(cached, drained)
            }
            drained
        }
        if (updates.isEmpty()) return
        if (testRequests.bulk?.id != request.id) return
        mutableServerGroupState(request.groupId).update { current ->
            current.copy(
                servers = applyTestDelayResults(current.servers, updates),
                rows = applyTestDelayResultsToRows(current.rows, updates),
            )
        }
    }

    /**
     * Writes a successful latency test for the connected server into the cached rows, so the
     * active server's ping badge and the dashboard Latency card update without a reload.
     * A failed test (-1) keeps the previous value and is reported through the status text/log.
     */
    private fun publishConnectedTestDelay(delayMillis: Long) {
        val guid = uiState.value.selectedGuid
        if (delayMillis < 0 || guid.isNullOrBlank()) return
        val updates = mapOf(guid to delayMillis)
        viewModelScope.launch {
            val groups = cacheMutex.withLock {
                groupDataCache.keys
                    .filter { group -> groupDataCache[group]?.any { it.guid == guid } == true }
                    .onEach { group ->
                        groupDataCache[group] = applyTestDelayResults(groupDataCache[group].orEmpty(), updates)
                    }
            }
            groups.ifEmpty { listOf(uiState.value.selectedGroupId) }.forEach { groupId ->
                mutableServerGroupState(groupId).update { current ->
                    current.copy(
                        servers = applyTestDelayResults(current.servers, updates),
                        rows = applyTestDelayResultsToRows(current.rows, updates),
                    )
                }
            }
        }
    }

    internal fun formatStatus(status: MainStatus): String = when (status) {
        MainStatus.Disconnected -> dataSource.getString(R.string.connection_not_connected)
        MainStatus.Connected -> dataSource.getString(R.string.connection_connected)
        MainStatus.Testing -> dataSource.getString(R.string.connection_test_testing)
        is MainStatus.TestProgress -> dataSource.getString(
            R.string.connection_running_task_left,
            status.progress
        )

        is MainStatus.ConnectionTest -> formatConnectionTestResult(status.result)
    }

    private fun formatConnectionTestResult(result: ConnectionTestResult): String {
        val status = if (result.delayMillis >= 0) {
            val delay = dataSource.getString(R.string.server_test_delay_value, result.delayMillis)
            dataSource.getString(R.string.connection_test_available, delay)
        } else {
            val detail = result.errorMessage.ifBlank {
                dataSource.getString(R.string.connection_test_empty_message)
            }
            dataSource.getString(R.string.connection_test_error, detail)
        }

        if (result.delayMillis < 0 || (result.country == null && result.ipAddress == null)) {
            return status
        }

        val unknown = dataSource.getString(R.string.value_unknown)
        return "$status\n(${result.country ?: unknown}) ${result.ipAddress ?: unknown}"
    }

    // ---------- Public state accessors ----------
    fun serversForGroup(groupId: String): StateFlow<List<ServersCache>> =
        groupServerFlows.computeIfAbsent(groupId) {
            val groupState = mutableServerGroupState(groupId)
            groupState
                .map { it.servers }
                .stateIn(
                    scope = viewModelScope,
                    started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 5_000),
                    initialValue = groupState.value.servers,
                )
        }

    internal fun serverGroupState(groupId: String): StateFlow<ServerGroupUiState> =
        mutableServerGroupState(groupId).asStateFlow()

    private fun mutableServerGroupState(groupId: String): MutableStateFlow<ServerGroupUiState> =
        groupUiFlows.computeIfAbsent(groupId) { MutableStateFlow(ServerGroupUiState()) }

    private fun currentServers(): List<ServersCache> =
        mutableServerGroupState(uiState.value.selectedGroupId).value.servers

    // ---------- Action handler ----------
    fun onAction(action: MainAction) {
        when (action) {
            MainAction.DismissAppUpdate -> dismissAppUpdate()
            MainAction.CheckAppUpdate -> checkForAppUpdateManually()
            MainAction.DownloadAppUpdate -> downloadAppUpdate()
            MainAction.CancelAppUpdateDownload -> cancelAppUpdateDownload()
            MainAction.InstallAppUpdate -> startAppUpdateInstall()
            MainAction.OpenInstallPermissionSettings -> Unit
            MainAction.Initialize -> initialize()
            MainAction.RefreshGroups -> setupGroupTab(forceRefresh = true)
            MainAction.TestAllServers -> testAllRealPing()
            MainAction.TestRealAllServers -> testAllRealPing()
            MainAction.CancelTesting -> cancelAllPing()
            MainAction.RemoveAllServers -> removeAllServerAsync()
            MainAction.RemoveDuplicateServers -> removeDuplicateServerAsync()
            MainAction.RemoveInvalidServers -> removeInvalidServerAsync()
            MainAction.SortByTestResults -> sortByTestResultsAsync()
            MainAction.UpdateSubscriptions -> importConfigViaSub(uiState.value.selectedGroupId)
            is MainAction.UpdateGroupSubscription -> importConfigViaSub(action.groupId)
            MainAction.ExportAll -> exportAllAsync()
            is MainAction.SelectGroup -> subscriptionIdChanged(action.groupId)
            is MainAction.SelectServer -> updateSelectedGuid(action.guid)
            is MainAction.SetAutoSelectFastest -> setAutoSelectFastest(action.enabled)
            is MainAction.RemoveServer -> removeServerAndRefresh(action.guid)
            is MainAction.Search -> filterConfig(action.query)
            is MainAction.ImportBatchConfig -> importBatchConfig(action.configText)
            MainAction.LocateHandled -> consumeLocateTarget()
            MainAction.RetryTunnelCheck -> startTunnelCheck()
            // Picking and connecting the fastest server needs the activity's service plumbing.
            MainAction.ReconnectFastestServer -> Unit
            is MainAction.ShareQRCode -> {
                val bitmap = dataSource.share2QRCode(action.guid)
                _uiState.update { it.copy(shareQRCodeBitmap = bitmap) }
            }

            MainAction.DismissQRCodeDialog -> {
                _uiState.update { it.copy(shareQRCodeBitmap = null) }
            }

            MainAction.ToggleService,
            MainAction.TestCurrentServer,
            MainAction.ImportQRcode,
            MainAction.ImportClipboard,
            MainAction.ImportConfigLocal,
            is MainAction.ImportManually,
            MainAction.RestartService,
            MainAction.LocateSelectedServer,
            is MainAction.EditServer,
            is MainAction.ShareClipboard,
            is MainAction.ShareFullContent,
            is MainAction.OpenSubscriptionLink,
            is MainAction.SetExtraSecurity,
            is MainAction.SetPsiphonRegion -> {
                // Handled by Activity via its onAction lambda
            }
        }
    }

    // ---------- Initialization ----------
    fun initialize() {
        viewModelScope.launch(preloadDispatcher) {
            try {
                initialPageReady.await()
                delay(32)
                dataSource.initAssets()
                dataSource.syncSubscriptions()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Main background initialization failed", error)
            }
        }
    }

    fun refreshUiSettings() {
        _uiState.update {
            it.copy(
                confirmRemove = dataSource.getConfirmRemove(),
                doubleColumnDisplay = dataSource.getDoubleColumnDisplay(),
                autoSelectFastest = dataSource.getAutoSelectFastest()
            )
        }
    }

    // ---------- Group & server loading ----------
    private suspend fun buildServersCache(guids: List<String>): List<ServersCache> =
        guids.mapNotNull { guid ->
            currentCoroutineContext().ensureActive()
            val profile = dataSource.decodeServerConfig(guid) ?: return@mapNotNull null
            val affiliation = dataSource.decodeAffiliationInfo(guid)
            ServersCache(
                guid = guid,
                profile = profile.copy(),
                testDelayMillis = affiliation?.testDelayMillis ?: 0L
            )
        }

    private suspend fun loadGroup(
        groupId: String,
        forceRefresh: Boolean = false
    ): List<ServersCache> {
        val loadMutex = groupLoadMutexes.computeIfAbsent(groupId) { Mutex() }
        return loadMutex.withLock {
            if (!forceRefresh) {
                cacheMutex.withLock { groupDataCache[groupId]?.let { return@withLock it } }
            }
            val servers = buildServersCache(dataSource.getServerGuidList(groupId))
            currentCoroutineContext().ensureActive()
            cacheMutex.withLock { groupDataCache[groupId] = servers }
            servers
        }
    }

    private fun applyKeywordFilter(servers: List<ServersCache>): List<ServersCache> {
        val keyword = keywordFilter.trim()
        if (keyword.isEmpty()) return servers
        val regex = try {
            Regex(keyword, RegexOption.IGNORE_CASE)
        } catch (_: PatternSyntaxException) {
            return servers
        }
        return servers.filter { cache ->
            val profile = cache.profile
            profile.remarks.matchesPattern(regex, keyword) ||
                    profile.description.orEmpty().matchesPattern(regex, keyword) ||
                    profile.server.orEmpty().matchesPattern(regex, keyword) ||
                    profile.configType.name.matchesPattern(regex, keyword)
        }
    }

    private fun updateGroupUi(groupId: String, servers: List<ServersCache>) {
        val filteredServers = applyKeywordFilter(servers)
        mutableServerGroupState(groupId).value = ServerGroupUiState(
            servers = filteredServers,
            rows = buildServerRows(groupId, filteredServers),
            loaded = true
        )
    }

    private fun buildServerRows(groupId: String, servers: List<ServersCache>): List<ServerRowUiModel> {
        val subscriptionRemarks = if (groupId.isEmpty()) {
            servers.asSequence()
                .map { it.profile.subscriptionId }
                .filter { it.isNotEmpty() }
                .distinct()
                .associateWith { subscriptionId ->
                    dataSource.getSubscriptionItem(subscriptionId)?.remarks.orEmpty()
                }
        } else {
            emptyMap()
        }
        return servers.map { server ->
            buildServerRowUiModel(
                server = server,
                subscriptionRemarks = subscriptionRemarks[server.profile.subscriptionId].orEmpty()
            )
        }
    }

    fun getSubscriptions(): List<SubscriptionCache> = dataSource.getSubscriptions()

    private fun resolveSelectedGroup(groups: List<GroupMapItem>): String {
        val current = uiState.value.selectedGroupId
        val resolved = when {
            groups.isEmpty() -> ""
            groups.any { it.id == current } -> current
            else -> groups.first().id
        }
        if (resolved != current) {
            dataSource.setSelectedSubscriptionId(resolved)
        }
        return resolved
    }

    private fun radialPreloadOrder(groups: List<GroupMapItem>, selectedIndex: Int): List<String> {
        if (groups.isEmpty()) return emptyList()
        val result = ArrayList<String>((groups.size - 1).coerceAtLeast(0))
        for (distance in 1 until groups.size) {
            val right = selectedIndex + distance
            val left = selectedIndex - distance
            if (right in groups.indices) result += groups[right].id
            if (left in groups.indices) result += groups[left].id
        }
        return result
    }

    fun setupGroupTab(forceRefresh: Boolean = false): Job {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()

        return viewModelScope.launch(ioDispatcher) {
            try {
                if (forceRefresh) {
                    cacheMutex.withLock { groupDataCache.clear() }
                }
                val groups = dataSource.getSubscriptions().map {
                    GroupMapItem(
                        id = it.guid,
                        remarks = it.subscription.remarks,
                        usageInfo = it.subscription.usageInfo?.let { info ->
                            SubscriptionInfoParser.withWebPageFallback(info, it.subscription.url)
                        },
                    )
                }
                val selectedGroup = resolveSelectedGroup(groups)
                val validIds = groups.mapTo(HashSet()) { it.id }
                groupUiFlows.keys.removeAll { it !in validIds }
                groupServerFlows.keys.removeAll { it !in validIds }
                groupLoadMutexes.keys.removeAll { it !in validIds }

                _uiState.update {
                    it.copy(
                        groups = groups,
                        selectedGroupId = selectedGroup,
                        selectedGuid = dataSource.getSelectServer(),
                    )
                }
                groups.forEach { mutableServerGroupState(it.id) }

                if (groups.isEmpty()) {
                    cacheMutex.withLock { groupDataCache.clear() }
                    return@launch
                }

                val selectedServers = loadGroup(selectedGroup, forceRefresh)
                updateGroupUi(selectedGroup, selectedServers)

                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }

                val selectedIndex =
                    groups.indexOfFirst { it.id == selectedGroup }.coerceAtLeast(0)
                val preloadOrder = radialPreloadOrder(groups, selectedIndex)
                preloadJob = viewModelScope.launch(preloadDispatcher) {
                    preloadOrder.forEach { groupId ->
                        ensureActive()
                        delay(32)
                        val servers = loadGroup(groupId, forceRefresh)
                        updateGroupUi(groupId, servers)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to set up group tabs", error)
            } finally {
                if (!initialPageReady.isCompleted) {
                    initialPageReady.complete(Unit)
                }
            }
        }.also { setupGroupJob = it }
    }

    /**
     * Cheap tab-list rebuild from storage, run on every return to the Servers screen.
     * A missed or already-consumed refresh flag would otherwise leave a deleted group tab
     * (or an old subscription name) on screen; while a flagged refresh is already in flight
     * this steps aside so it is not cancelled halfway.
     */
    fun reconcileGroupTabs() {
        if (setupGroupJob?.isActive == true) return
        setupGroupTab(forceRefresh = false)
    }

    // ---------- Business actions (coroutine-based) ----------
    private fun importBatchConfig(configText: String) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val (count, countSub) = dataSource.importBatchConfig(
                        configText, uiState.value.selectedGroupId, true
                    )
                    when {
                        count > 0 -> {
                            toast(dataSource.getString(R.string.title_import_config_count, count))
                            setupGroupTab(forceRefresh = true)
                        }

                        countSub > 0 -> setupGroupTab(forceRefresh = true)
                        else -> toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Failed to import batch config", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun importConfigViaSub(subId: String) {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val result = if (subId.isEmpty()) {
                        dataSource.updateConfigViaSubAll()
                    } else {
                        val item = dataSource.getSubscriptionItem(subId) ?: return@withContext
                        dataSource.updateConfigViaSub(SubscriptionCache(subId, item))
                    }
                    when {
                        result.successCount + result.failureCount + result.skipCount == 0 ->
                            toast(R.string.title_update_subscription_no_subscription)

                        result.successCount > 0 && result.failureCount + result.skipCount == 0 ->
                            toast(
                                getQuantityString(
                                    R.plurals.title_update_config_count,
                                    result.configCount,
                                    result.configCount,
                                )
                            )

                        else ->
                            toast(dataSource.getString(R.string.title_update_subscription_result, result.configCount, result.successCount, result.failureCount, result.skipCount))
                    }
                    if (result.configCount > 0) {
                        setupGroupTab(forceRefresh = true)
                        refreshSelectedGuid()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Subscription update failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun exportAllAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val groupId = uiState.value.selectedGroupId
                    val list = if (groupId.isEmpty() && keywordFilter.isEmpty()) {
                        dataSource.getServerGuidList("")
                    } else {
                        currentServers().map { it.guid }
                    }
                    val ret = dataSource.shareNonCustomConfigsToClipboard(list)
                    if (ret > 0) {
                        toast(dataSource.getString(R.string.title_export_config_count, ret))
                    } else {
                        toastError(R.string.toast_failure)
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Export failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeAllServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count =
                        if (uiState.value.selectedGroupId.isEmpty() && keywordFilter.isEmpty()) {
                            dataSource.removeAllServer()
                        } else {
                            val guids = currentServers().map { it.guid }
                            guids.forEach { dataSource.removeServer(it) }
                            guids.size
                        }
                    viewModelScope.launch(ioDispatcher) {
                        cacheMutex.withLock { groupDataCache.clear() }
                    }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete all failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeDuplicateServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val seen = HashSet<ProfileItem>()
                    val duplicates = ArrayList<String>()
                    currentServers().forEach { server ->
                        val profile = server.profile
                        if (!profile.configType.isComplexType()) {
                            val identity = profile.duplicateIdentity()
                            if (!seen.add(identity)) duplicates += server.guid
                        }
                    }
                    duplicates.forEach { dataSource.removeServer(it) }
                    setupGroupTab(forceRefresh = true)
                    toast(dataSource.getString(R.string.title_del_duplicate_config_count, duplicates.size))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete duplicate failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    val count = removeInvalidServerInternal()
                    viewModelScope.launch(ioDispatcher) {
                        cacheMutex.withLock { groupDataCache.clear() }
                        setupGroupTab(forceRefresh = true)
                    }
                    toast(dataSource.getString(R.string.title_del_config_count, count))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Delete invalid failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun removeInvalidServerInternal(): Int {
        val visibleServersOnly =
            uiState.value.selectedGroupId.isNotEmpty() || keywordFilter.isNotBlank()
        return if (visibleServersOnly) {
            currentServers().sumOf { server ->
                dataSource.removeInvalidServerByGuid(server.guid)
            }
        } else {
            dataSource.removeInvalidServersInGroup("")
        }
    }

    private fun sortByTestResultsAsync() {
        launchLoading {
            withContext(ioDispatcher) {
                try {
                    sortByTestResultsInternal()
                    cacheMutex.withLock { groupDataCache.clear() }
                    setupGroupTab(forceRefresh = true)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    LogUtil.e(AppConfig.TAG, "Sort by test results failed", e)
                    toastError(R.string.toast_failure)
                }
            }
        }
    }

    private fun sortByTestResultsInternal() {
        val subs = if (uiState.value.selectedGroupId.isEmpty()) {
            dataSource.getSubsList()
        } else {
            listOf(uiState.value.selectedGroupId)
        }
        subs.forEach { dataSource.sortByTestResultsForSub(it) }
    }

    fun subscriptionIdChanged(id: String) {
        if (id.isNotEmpty() && _uiState.value.groups.none { it.id == id }) return
        mutableServerGroupState(id)
        if (uiState.value.selectedGroupId != id) {
            dataSource.setSelectedSubscriptionId(id)
            _uiState.update { it.copy(selectedGroupId = id) }
        }
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            try {
                updateGroupUi(id, loadGroup(id))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                LogUtil.e(AppConfig.TAG, "Failed to load selected group: $id", error)
            }
        }
    }

    fun reloadServerList() {
        val groupId = uiState.value.selectedGroupId
        selectedGroupLoadJob?.cancel()
        selectedGroupLoadJob = viewModelScope.launch(ioDispatcher) {
            updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
        }
    }

    fun reloadAllGroups(groupIds: List<String>) {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch(preloadDispatcher) {
            val selected = uiState.value.selectedGroupId
            val order = buildList {
                if (selected in groupIds) add(selected)
                addAll(groupIds.filter { it != selected })
            }
            order.forEachIndexed { index, groupId ->
                ensureActive()
                if (index > 0) delay(32)
                updateGroupUi(groupId, loadGroup(groupId, forceRefresh = true))
            }
        }
    }

    fun filterConfig(keyword: String) {
        if (keyword == keywordFilter) return
        keywordFilter = keyword
        filterJob?.cancel()
        filterJob = viewModelScope.launch(defaultDispatcher) {
            delay(300)
            val snapshot = cacheMutex.withLock { groupDataCache.toMap() }
            ensureActive()
            snapshot.forEach { (groupId, servers) ->
                ensureActive()
                updateGroupUi(groupId, servers)
            }
        }
    }

    fun updateSelectedGuid(guid: String) {
        // Auto mode is sticky: only its own switch turns it off, so a manual pick never
        // silently disables fastest-server selection for the next connect.
        // A different server gets a fresh verdict; the stale warning must disappear immediately.
        if (uiState.value.selectedGuid != guid) resetTunnelReachability()
        dataSource.setSelectServer(guid)
        _uiState.update { it.copy(selectedGuid = guid) }
    }

    fun setAutoSelectFastest(enabled: Boolean) {
        if (dataSource.getAutoSelectFastest() != enabled) dataSource.setAutoSelectFastest(enabled)
        if (uiState.value.autoSelectFastest != enabled) {
            _uiState.update { it.copy(autoSelectFastest = enabled) }
        }
    }

    /**
     * Picks the fastest server for Auto and then calls [onReady] so the caller can start the
     * service, without waiting for a full sweep:
     * 1. fresh cached latency (< [AUTO_CONNECT_FAST_CACHE_MS]) connects immediately, no probing;
     * 2. otherwise the active tab is probed in parallel (capped, [AUTO_CONNECT_PROBE_TIMEOUT_MS]),
     *    and the first result under [AUTO_CONNECT_FAST_ENOUGH_MS] — or [AUTO_CONNECT_WAIT_WINDOW_MS]
     *    of testing — ends the sweep and connects to the fastest server found so far.
     * The current selection is kept when nothing answers.
     */
    fun connectWithFastestServer(onReady: () -> Unit) {
        autoConnectJob?.cancel()
        autoConnectJob = viewModelScope.launch {
            val groupId = uiState.value.selectedGroupId
            val guids = withContext(ioDispatcher) {
                autoConnectCandidates(
                    dataSource.getServerGuidList(groupId),
                    dataSource.getServerGuidList(""),
                )
            }
            if (guids.isEmpty()) {
                onReady()
                return@launch
            }
            if (guids.size == 1) {
                selectForAutoConnect(guids.first())
                onReady()
                return@launch
            }

            val cached = withContext(ioDispatcher) {
                fastestCachedGuid(
                    guids.map { guid ->
                        val affiliation = dataSource.decodeAffiliationInfo(guid)
                        CachedLatency(
                            guid = guid,
                            delayMillis = affiliation?.testDelayMillis ?: 0L,
                            testedAtMillis = affiliation?.testTimeMillis ?: 0L,
                        )
                    },
                    System.currentTimeMillis(),
                )
            }
            if (cached != null) {
                selectForAutoConnect(cached)
                onReady()
                return@launch
            }

            autoConnectResults.clear()
            cancelAllPing()
            val waiter = CompletableDeferred<Unit>()
            autoConnectWaiter = waiter
            val request = testRequests.beginBulk(groupId)
            autoConnectRequestId = request.id
            _uiState.update { it.copy(isTesting = true, status = MainStatus.Testing) }
            dataSource.sendMsg2TestService(
                TestServiceMessage(
                    key = AppConfig.MSG_MEASURE_CONFIG_START,
                    subscriptionId = groupId,
                    serverGuids = guids,
                    concurrency = AUTO_CONNECT_CONCURRENCY,
                    probeTimeoutMillis = AUTO_CONNECT_PROBE_TIMEOUT_MS
                ),
                request.id
            )
            withTimeoutOrNull(AUTO_CONNECT_WAIT_WINDOW_MS) { waiter.await() }
            if (autoConnectWaiter === waiter) autoConnectWaiter = null
            if (autoConnectRequestId == request.id) autoConnectRequestId = null
            // A fast hit or the wait window expires while other probes are still running.
            cancelAllPing()
            fastestServerGuid(autoConnectResults, guids)?.let { selectForAutoConnect(it) }
            onReady()
        }
    }

    private fun selectForAutoConnect(guid: String) {
        val profile = dataSource.decodeServerConfig(guid) ?: return
        dataSource.setSelectServer(guid)
        if (uiState.value.selectedGroupId != profile.subscriptionId) {
            dataSource.setSelectedSubscriptionId(profile.subscriptionId)
        }
        _uiState.update {
            it.copy(selectedGuid = guid, selectedGroupId = profile.subscriptionId)
        }
        mutableServerGroupState(profile.subscriptionId)
    }

    fun refreshSelectedGuid() {
        _uiState.update { it.copy(selectedGuid = dataSource.getSelectServer()) }
    }

    fun removeServerAndRefresh(guid: String) {
        if (guid == uiState.value.selectedGuid) {
            toast(R.string.toast_action_not_allowed)
            return
        }
        viewModelScope.launch(ioDispatcher) {
            dataSource.removeServer(guid)
            cacheMutex.withLock { groupDataCache.clear() }
            setupGroupTab(forceRefresh = true).join()
        }
    }

    fun moveServer(groupId: String, fromPosition: Int, toPosition: Int) {
        val groupState = mutableServerGroupState(groupId).value
        val servers = groupState.servers.toMutableList()
        if (!servers.moveItem(fromPosition, toPosition)) return
        val rows = groupState.rows.toMutableList()
        rows.moveItem(fromPosition, toPosition)
        val guids = servers.map { it.guid }
        mutableServerGroupState(groupId).value = ServerGroupUiState(servers, rows, groupState.loaded)
        // A drag emits several moves; serialize writes so an older order cannot overwrite a newer one.
        val previousPersistenceJob = serverOrderPersistenceJobs[groupId]
        serverOrderPersistenceJobs[groupId] = viewModelScope.launch(ioDispatcher) {
            previousPersistenceJob?.join()
            dataSource.encodeServerList(guids, groupId)
            cacheMutex.withLock { groupDataCache[groupId] = servers }
        }
    }

    // ---------- Testing ----------
    fun cancelAllPing() {
        bulkTestJob?.cancel()
        bulkTestJob = null
        testRequests.cancelBulk()
        testRequests.invalidateCurrent()
        cancelPendingTestResults()
        resetTestStatus()
        dataSource.cancelAllPing()
    }

    private fun resetTestStatus() {
        _uiState.update {
            it.copy(
                isTesting = testRequests.isTesting,
                status = if (testRequests.isTesting) MainStatus.Testing
                else if (it.isRunning) MainStatus.Connected else MainStatus.Disconnected
            )
        }
    }

    fun testAllRealPing() {
        cancelAllPing()
        val groupId = uiState.value.selectedGroupId
        val servers = currentServers()
        if (servers.isEmpty()) {
            return
        }
        val serverGuids = servers.map { it.guid }
        mutableServerGroupState(groupId).update { current ->
            current.copy(
                servers = current.servers.map { server ->
                    if (server.testDelayMillis == 0L) server
                    else server.copy(testDelayMillis = 0L)
                },
                rows = current.rows.map { row ->
                    if (row.testDelayMillis == 0L) row
                    else row.copy(testDelayMillis = 0L)
                }
            )
        }
        val request = testRequests.beginBulk(groupId)
        val message = realPingTestMessage(
            groupId,
            serverGuids,
            allServers = keywordFilter.isEmpty(),
        )
        _uiState.update {
            it.copy(
                isTesting = true,
                status = MainStatus.Testing
            )
        }
        bulkTestJob = viewModelScope.launch {
            withContext(ioDispatcher) {
                dataSource.clearAllTestDelayResults(serverGuids)
                val resetGuids = serverGuids.toHashSet()
                cacheMutex.withLock {
                    groupDataCache[groupId]?.let { cached ->
                        groupDataCache[groupId] = cached.map { server ->
                            if (server.guid !in resetGuids || server.testDelayMillis == 0L) server
                            else server.copy(testDelayMillis = 0L)
                        }
                    }
                }
            }
            dataSource.sendMsg2TestService(message, request.id)
        }
    }

    private fun cancelPendingTestResults() {
        testResultFlushJob?.cancel()
        testResultFlushJob = null
        pendingTestResults.clear()
    }

    fun testCurrentServerRealPing() {
        if (!uiState.value.isRunning) return
        val requestId = testRequests.beginCurrent()
        _uiState.update { it.copy(isTesting = true, status = MainStatus.Testing) }
        dataSource.testCurrentServerRealPing(requestId)
    }

    private fun onTestsFinished(requestId: String) {
        if (testRequests.completeBulk(requestId) == null) return
        resetTestStatus()
        viewModelScope.launch(ioDispatcher) {
            try {
                // Re-order the group that was just tested: fastest first, with high-ping and
                // timed-out servers pushed to the bottom of the list.
                sortByTestResultsInternal()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                LogUtil.e(AppConfig.TAG, "Sort by test results failed", e)
            }
            cacheMutex.withLock { groupDataCache.clear() }
            reloadAllGroups(_uiState.value.groups.map { it.id })
        }
    }

    fun triggerLocateSelectedServer() {
        val selected = dataSource.getSelectServer() ?: return
        val profile = dataSource.decodeServerConfig(selected) ?: return
        val groupId = profile.subscriptionId
        if (_uiState.value.groups.none { it.id == groupId }) return
        viewModelScope.launch(ioDispatcher) {
            updateGroupUi(groupId, loadGroup(groupId))
            if (_uiState.value.selectedGroupId != groupId) {
                dataSource.setSelectedSubscriptionId(groupId)
            }
            val target = LocateTarget(groupId, selected)
            _uiState.update {
                it.copy(selectedGroupId = groupId, locateTarget = target)
            }
        }
    }

    private fun consumeLocateTarget() {
        _uiState.update { it.copy(locateTarget = null) }
    }

    // ---------- Running state ----------
    private fun updateRunningState(running: Boolean, clearTestingText: Boolean = true) {
        val wasRunning = uiState.value.isRunning
        if (!running || clearTestingText) testRequests.invalidateCurrent()
        _uiState.update { state ->
            state.copy(
                isRunning = running,
                runtime = if (running) state.runtime else null,
                isTesting = testRequests.isTesting,
                status = if (!clearTestingText && state.isRunning == running) state.status
                else if (running) MainStatus.Connected else MainStatus.Disconnected
            )
        }
        // Probe real reachability once per transition into Connected; a repeated running event must
        // not restart the check (the user may be retrying) or flicker the banner.
        when {
            running && !wasRunning -> startTunnelCheck()
            !running && wasRunning -> resetTunnelReachability()
        }
    }

    // ---------- Post-connect reachability ----------
    private var tunnelCheckJob: Job? = null
    private val tunnelChecker by lazy {
        TunnelReachabilityChecker(endpoint = {
            val port = SettingsManager.getSocksPort()
            if (port <= 0) {
                null
            } else {
                Socks5Endpoint(
                    host = AppConfig.LOOPBACK,
                    port = port,
                    username = SettingsManager.getSocksUsername(),
                    password = SettingsManager.getSocksPassword(),
                )
            }
        })
    }

    /** Runs a real-traffic check through the tunnel: on connect, and on the warning's Retry. */
    private fun startTunnelCheck() {
        tunnelCheckJob?.cancel()
        if (!uiState.value.isRunning) return
        // A retry keeps the published verdict on screen until it is overturned, so the banner does
        // not blink away for the length of the check.
        _uiState.update { state ->
            state.copy(
                tunnelReachability = if (state.tunnelReachability == TunnelReachability.Blocked) {
                    TunnelReachability.Blocked
                } else {
                    TunnelReachability.Checking
                }
            )
        }
        tunnelCheckJob = viewModelScope.launch {
            val extraSecurity = MmkvManager.decodeSettingsBool(AppConfig.PREF_EXTRA_SECURITY, false)
            // Extra security needs Psiphon to finish connecting after xray starts; the tunnel
            // can reject traffic for a few seconds (or longer when a pinned egress region
            // falls back to Auto), so wait and retry before declaring blocked.
            val attempts = if (extraSecurity) 12 else 1
            var reachable = false
            for (attempt in 0 until attempts) {
                if (!uiState.value.isRunning) return@launch
                reachable = withContext(Dispatchers.IO) {
                    try {
                        tunnelChecker.reachable()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        LogUtil.w(AppConfig.TAG, "Tunnel reachability check failed", error)
                        false
                    }
                }
                if (reachable) break
                if (attempt < attempts - 1) {
                    // Keep the "checking" state during warmup so the dashboard does not flash
                    // "No Internet" while Psiphon is still connecting.
                    _uiState.update { state ->
                        if (state.isRunning && state.tunnelReachability != TunnelReachability.Reachable) {
                            state.copy(tunnelReachability = TunnelReachability.Checking)
                        } else {
                            state
                        }
                    }
                    delay(if (extraSecurity) 3_000L else 1_500L)
                }
            }
            if (!uiState.value.isRunning) return@launch
            _uiState.update {
                it.copy(
                    tunnelReachability = if (reachable) TunnelReachability.Reachable
                    else TunnelReachability.Blocked
                )
            }
            if (!reachable) {
                LogUtil.w(AppConfig.TAG, "Connected, but no traffic could pass through the tunnel")
            }
        }
    }

    private fun resetTunnelReachability() {
        tunnelCheckJob?.cancel()
        tunnelCheckJob = null
        if (uiState.value.tunnelReachability != TunnelReachability.Unknown) {
            _uiState.update { it.copy(tunnelReachability = TunnelReachability.Unknown) }
        }
    }

    override fun onCleared() {
        setupGroupJob?.cancel()
        preloadJob?.cancel()
        selectedGroupLoadJob?.cancel()
        reloadJob?.cancel()
        filterJob?.cancel()
        tunnelCheckJob?.cancel()
        cancelAllPing()
        dataSource.close()
        super.onCleared()
    }

    // ---------- Factory ----------
    class Factory(private val application: Application, private val dataSource: MainDataSource) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                return MainViewModel(application, dataSource) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }

    private companion object {
        const val TEST_RESULT_FLUSH_INTERVAL_MS = 500L
    }
}
