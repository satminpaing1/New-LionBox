package com.v2ray.ang.core

import android.content.Context
import android.content.Intent
import com.v2ray.ang.AngApplication
import com.v2ray.ang.AppConfig
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Main-process side of the Extra security chain: starts and stops the Psiphon
 * tunnel, which runs in its own `:psiphon` process (see [com.v2ray.ang.service.PsiphonHostService]
 * for why the two gomobile runtimes cannot share a process).
 *
 * Readiness is detected by polling Psiphon's local SOCKS port, so no binder or
 * broadcast handshake is needed: the port is fixed in the xray config anyway.
 */
object PsiphonManager {

    private const val TAG = "PsiphonManager"
    private const val HOST_SERVICE_CLASS = "com.v2ray.ang.service.PsiphonHostService"

    /** Budget for the tunnel host to come up; the listener normally binds in under a second. */
    private const val START_TIMEOUT_MS = 6_000L
    private const val CONNECT_ATTEMPT_TIMEOUT_MS = 250
    private const val CONNECT_POLL_MS = 200L

    const val EXTRA_SOCKS_PORT = "extra_psiphon_socks_port"
    const val EXTRA_UPSTREAM_PORT = "extra_psiphon_upstream_port"
    const val EXTRA_EGRESS_REGION = "extra_psiphon_egress_region"

    /**
     * Whether this session should carry app traffic through Psiphon.
     *
     * Ping tests must measure the servers themselves and custom configs own
     * their outbound layout, so both are excluded.
     */
    fun shouldEnable(isCustom: Boolean): Boolean {
        if (isCustom) {
            return false
        }
        return MmkvManager.decodeSettingsBool(AppConfig.PREF_EXTRA_SECURITY, false)
    }

    /**
     * Starts the tunnel host and blocks until its local SOCKS listener accepts
     * connections.
     *
     * @return true when the listener is up; false means the caller must build
     *         the config without the chain (fail-open) and the host is stopped.
     */
    fun startUpstreamProxy(context: Context, socksPort: Int, upstreamPort: Int): Boolean {
        return try {
            // "" = let Psiphon pick its best-performing exit; a country code pins it.
            val egressRegion = PsiphonRegions.normalize(
                MmkvManager.decodeSettingsString(AppConfig.PREF_PSIPHON_EGRESS_REGION, "")
            )
            val intent = hostServiceIntent(context)
                .putExtra(EXTRA_SOCKS_PORT, socksPort)
                .putExtra(EXTRA_UPSTREAM_PORT, upstreamPort)
                .putExtra(EXTRA_EGRESS_REGION, egressRegion)
            context.startService(intent)
            val ready = awaitListening(socksPort, START_TIMEOUT_MS)
            if (ready) {
                LogUtil.i(TAG, "Psiphon chain ready: socks=$socksPort upstream=$upstreamPort")
            } else {
                LogUtil.w(
                    TAG,
                    "Psiphon SOCKS port $socksPort not listening within ${START_TIMEOUT_MS}ms; " +
                        "continuing without Extra security",
                )
                stopTunnel()
            }
            ready
        } catch (e: Exception) {
            // Android rejects background service starts in edge cases; the session
            // must still connect normally without the chain.
            LogUtil.e(TAG, "Failed to start Psiphon host: ${e.message}", e)
            stopTunnel()
            false
        }
    }

    /**
     * Stops the tunnel host. Safe to call when nothing was started.
     */
    fun stopTunnel() {
        try {
            val context = AngApplication.application
            context.stopService(hostServiceIntent(context))
            LogUtil.i(TAG, "Psiphon host stop requested")
        } catch (e: Exception) {
            LogUtil.e(TAG, "Failed to stop Psiphon host: ${e.message}", e)
        }
    }

    private fun hostServiceIntent(context: Context): Intent =
        Intent().setClassName(context.packageName, HOST_SERVICE_CLASS)

    private fun awaitListening(port: Int, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            try {
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(AppConfig.LOOPBACK, port), CONNECT_ATTEMPT_TIMEOUT_MS)
                    return true
                }
            } catch (_: Exception) {
                // Not bound yet; poll again.
            }
            try {
                Thread.sleep(CONNECT_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }
}
