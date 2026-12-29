package com.v2ray.ang.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import ca.psiphon.PsiphonTunnel
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.core.PsiphonManager
import com.v2ray.ang.util.LogUtil
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Hosts the Psiphon tunnel for the Extra security chain in its own `:psiphon`
 * process.
 *
 * Psiphon's AAR and libv2ray both embed gomobile's shared `go.Seq` runtime and
 * both native libraries export the same `Java_go_Seq_*` symbols; inside one
 * process the first library loaded would take every glue call and break the
 * other. Splitting the processes keeps each runtime intact: this process
 * preloads `libApsijni.so` (which ART's ascending-path binding prefers over
 * `libgojni.so`; see [com.v2ray.ang.AngApplication]), while the core process
 * never loads it at all.
 *
 * The main process starts this service with fixed ports and then polls the
 * SOCKS port until it accepts connections, so no callback IPC is required.
 */
class PsiphonHostService : Service() {

    @Volatile
    private var tunnel: PsiphonTunnel? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val socksPort = intent?.getIntExtra(PsiphonManager.EXTRA_SOCKS_PORT, 0) ?: 0
        val upstreamPort = intent?.getIntExtra(PsiphonManager.EXTRA_UPSTREAM_PORT, 0) ?: 0
        val egressRegion = intent?.getStringExtra(PsiphonManager.EXTRA_EGRESS_REGION) ?: ""
        if (socksPort <= 0 || upstreamPort <= 0) {
            LogUtil.e(TAG, "PsiphonHostService started without ports (socks=$socksPort upstream=$upstreamPort)")
            stopSelf()
            return START_NOT_STICKY
        }
        startTunnel(socksPort, upstreamPort, egressRegion)
        // The main process owns the lifecycle: a restart re-delivers the intent,
        // and a stop arrives through stopService → onDestroy.
        return START_NOT_STICKY
    }

    private fun startTunnel(socksPort: Int, upstreamPort: Int, egressRegion: String) {
        stopTunnel()
        try {
            val listening = CountDownLatch(1)
            val hostService = object : PsiphonTunnel.HostService {
                override fun getContext(): Context = applicationContext

                override fun getPsiphonConfig(): String =
                    buildConfigJson(applicationContext, socksPort, upstreamPort, egressRegion)

                override fun onListeningSocksProxyPort(port: Int) {
                    LogUtil.i(TAG, "Psiphon local SOCKS listening on 127.0.0.1:$port")
                    listening.countDown()
                }

                override fun onSocksProxyPortInUse(port: Int) {
                    LogUtil.e(TAG, "Psiphon local SOCKS port $port already in use")
                    listening.countDown()
                }

                override fun onConnected() {
                    LogUtil.i(TAG, "Psiphon tunnel connected")
                }

                override fun onUpstreamProxyError(message: String) {
                    LogUtil.w(TAG, "Psiphon upstream proxy error: $message")
                }
            }

            // newPsiphonTunnel stops any previous instance first, so a rapid
            // stop → start cannot leave two tunnels racing for the port.
            val instance = PsiphonTunnel.newPsiphonTunnel(hostService)
            // Non-VPN mode: Psiphon only exposes a local SOCKS proxy; xray owns the VPN.
            instance.setVpnMode(false)
            tunnel = instance

            // startTunneling may block until the Go side is ready; readiness for
            // the caller is the port itself, which it polls independently.
            thread(name = "psiphon-start") {
                try {
                    instance.startTunneling("")
                } catch (e: Exception) {
                    LogUtil.e(TAG, "Psiphon startTunneling failed: ${e.message}", e)
                    listening.countDown()
                }
            }
            listening.await(LISTEN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: Exception) {
            LogUtil.e(TAG, "Failed to start Psiphon: ${e.message}", e)
            stopTunnel()
            stopSelf()
        }
    }

    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    private fun stopTunnel() {
        val instance = tunnel ?: return
        tunnel = null
        try {
            instance.stop()
            LogUtil.i(TAG, "Psiphon tunnel stopped")
        } catch (e: Exception) {
            LogUtil.e(TAG, "Failed to stop Psiphon cleanly: ${e.message}", e)
        }
    }

    /**
     * Minimal Psiphon client config. The core parses this with a plain
     * json.Unmarshal, so unknown keys are ignored across library versions.
     */
    private fun buildConfigJson(context: Context, socksPort: Int, upstreamPort: Int, egressRegion: String): String {
        val dataDir = java.io.File(context.filesDir, "psiphon").apply { mkdirs() }
        return JSONObject().apply {
            put("DataStoreTempDirectory", dataDir.absolutePath)
            // Official clients format the platform as <App>-<version>; reported to
            // Psiphon servers for aggregate statistics only.
            put("ClientPlatform", "LionBox-${BuildConfig.VERSION_NAME}")
            put("ClientVersion", BuildConfig.VERSION_CODE.toString())
            // Fixed port: the main process dials it as xray's final hop and polls
            // it for readiness.
            put("LocalSocksProxyPort", socksPort)
            // Psiphon's control channel rides the main proxy instead of the raw
            // network, so the handshake itself is hidden behind the selected server.
            put("UpstreamProxyURL", "socks5://127.0.0.1:$upstreamPort")
            // Only the SOCKS proxy is needed; xray never dials Psiphon's HTTP proxy.
            put("DisableLocalHTTPProxy", true)
            // ISO 3166-1 alpha-2 exit pin; empty means Psiphon's own
            // best-performing selection.
            if (egressRegion.isNotEmpty()) {
                put("EgressRegion", egressRegion)
            }
        }.toString()
    }

    companion object {
        private const val TAG = "PsiphonHost"
        private const val LISTEN_TIMEOUT_SECONDS = 6L
    }
}
