package com.v2ray.ang.ui.logcat

import android.app.Application
import androidx.lifecycle.viewModelScope
import com.v2ray.ang.AppConfig
import com.v2ray.ang.R
import com.v2ray.ang.ui.base.BaseViewModel
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.LogcatBuffer
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class LogcatViewModel(application: Application) : BaseViewModel(application) {
    private val logsetsAll: MutableList<String> = mutableListOf()
    private var currentFilter: String = ""

    private val _filteredLogs = MutableStateFlow<List<String>>(emptyList())
    val filteredLogs: StateFlow<List<String>> = _filteredLogs.asStateFlow()
    val logEntries: StateFlow<List<LogcatEntry>> = filteredLogs
        .map(::createLogcatEntries)
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            LogcatBuffer.cleared.collect { cleared ->
                logsetsAll.clear()
                _filteredLogs.value = emptyList()
                if (cleared) loadLogcat()
            }
        }
    }

    fun loadLogcat() {
        launchLoading {
            try {
                val allText = withContext(Dispatchers.IO) { readLogcat() }

                logsetsAll.clear()
                logsetsAll.addAll(LogcatBuffer.cap(allText))
                applyFilter()
            } catch (e: IOException) {
                LogUtil.e(AppConfig.TAG, "Failed to get logcat", e)
            }
        }
    }

    private fun readLogcat(): List<String> {
        val lst = LinkedHashSet<String>()
        lst.add("logcat")
        lst.add("-d")
        lst.add("-v")
        lst.add("time")
        lst.add("-s")
        // Extra security runs Psiphon in its own process under its own tags; include
        // them so a failing pinned region or upstream-proxy error shows on the Log screen.
        lst.add("GoLog,${AppConfig.ANG_PACKAGE},AndroidRuntime,System.err,PsiphonHost,PsiphonManager")
        val process = Runtime.getRuntime().exec(lst.toTypedArray())
        val lines = process.inputStream.bufferedReader().use { it.readLines() }
        return dropFrameworkNoise(lines).reversed()
    }

    fun copyLogcat() {
        val all = filteredLogs.value.joinToString("\n")
        Utils.setClipboard(app, all)
        toast(R.string.toast_success)
    }

    fun clearLogcat() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    Runtime.getRuntime().exec(arrayOf("logcat", "-c")).waitFor()
                }
                logsetsAll.clear()
                _filteredLogs.value = emptyList()
            } catch (e: IOException) {
                LogUtil.e(AppConfig.TAG, "Failed to clear logcat", e)
            }
        }
    }

    fun filter(content: String?) {
        currentFilter = content?.trim() ?: ""
        applyFilter()
    }

    private fun applyFilter() {
        val matched = if (currentFilter.isEmpty()) {
            logsetsAll.toList()
        } else {
            logsetsAll.filter { it.contains(currentFilter) }
        }
        _filteredLogs.value = LogcatBuffer.cap(matched)
    }
}

data class LogcatEntry(val key: String, val text: String)

/**
 * Removes the OS's PerfDebug stack dumps from the raw logcat lines.
 *
 * The framework's version-control probe opens a file that does not exist on most devices and
 * prints the resulting `ErrnoException` stack trace to `System.err` inside every app process,
 * so the Log screen would otherwise fill with lines the app never wrote. The dump's message
 * lines arrive before its frames, so System.err lines are held back until the next
 * non-System.err line proves they are real; a `PerfDebugMonitor` frame discards them and
 * drops the rest of that stack.
 */
internal fun dropFrameworkNoise(lines: List<String>): List<String> {
    val kept = ArrayList<String>(lines.size)
    val pending = ArrayList<String>()
    var skippingStack = false

    fun flushPending() {
        kept.addAll(pending)
        pending.clear()
    }

    for (line in lines) {
        if (!line.contains("System.err")) {
            flushPending()
            skippingStack = false
            kept.add(line)
            continue
        }
        if (line.contains("PerfDebugMonitor")) {
            pending.clear()
            skippingStack = true
            continue
        }
        if (skippingStack) {
            val payload = line.substringAfterLast(": ", "")
            if (payload.startsWith("at ") || payload.startsWith("...")) continue
            skippingStack = false
        }
        pending.add(line)
    }
    flushPending()
    return kept
}

internal fun createLogcatEntries(logs: List<String>): List<LogcatEntry> {
    val occurrences = HashMap<String, Int>()
    // Identical lines are valid. Count oldest-first so filtering other lines or
    // prepending newer entries does not change the keys of existing occurrences.
    return logs.asReversed().map { line ->
        val occurrence = occurrences.getOrDefault(line, 0)
        occurrences[line] = occurrence + 1
        LogcatEntry("$occurrence:$line", line)
    }.asReversed()
}
