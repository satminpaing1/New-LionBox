package com.v2ray.ang.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import ca.psiphon.PsiphonTunnel
import com.v2ray.ang.AppConfig
import com.v2ray.ang.BuildConfig
import com.v2ray.ang.core.PsiphonManager
import com.v2ray.ang.core.PsiphonRegions
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.util.LogUtil
import org.json.JSONArray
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

    /** Bumped on every start/stop so stale callbacks and pending fallback timers are ignored. */
    @Volatile
    private var generation = 0

    @Volatile
    private var connected = false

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

    @Synchronized
    private fun startTunnel(socksPort: Int, upstreamPort: Int, egressRegion: String) {
        stopTunnel()
        val token = generation
        connected = false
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

                override fun onConnecting() {
                    LogUtil.i(TAG, "Psiphon connecting")
                }

                override fun onConnected() {
                    if (generation == token) connected = true
                    LogUtil.i(TAG, "Psiphon tunnel connected")
                }

                override fun onUpstreamProxyError(message: String) {
                    LogUtil.w(TAG, "Psiphon upstream proxy error: $message")
                }

                override fun onConnectedServerRegion(region: String) {
                    LogUtil.i(TAG, "Psiphon connected server region: $region")
                }

                override fun onAvailableEgressRegions(regions: MutableList<String>) {
                    LogUtil.i(TAG, "Psiphon available egress regions: ${regions.joinToString(",")}")
                }

                override fun onDiagnosticMessage(message: String) {
                    LogUtil.d(TAG, "Psiphon diagnostic: $message")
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
            return
        }
        if (egressRegion.isNotEmpty()) {
            scheduleRegionFallback(token, socksPort, upstreamPort, egressRegion)
        }
    }

    /**
     * A pinned egress region can be unreachable on Psiphon's side: the local SOCKS port
     * comes up, but the tunnel never finishes connecting and every app connection is
     * rejected. If the pin has not connected after [REGION_FALLBACK_DELAY_MS], restart
     * the tunnel without a pin so Psiphon picks a working exit instead of leaving the
     * device with no internet.
     */
    private fun scheduleRegionFallback(token: Int, socksPort: Int, upstreamPort: Int, egressRegion: String) {
        thread(name = "psiphon-region-fallback") {
            try {
                Thread.sleep(REGION_FALLBACK_DELAY_MS)
            } catch (_: InterruptedException) {
                return@thread
            }
            if (generation != token || connected) return@thread
            LogUtil.w(
                TAG,
                "Psiphon egress region $egressRegion did not connect within ${REGION_FALLBACK_DELAY_MS}ms; " +
                    "retrying with automatic region"
            )
            // Keep the saved choice in line with what is actually used so Quick Settings
            // shows Auto and later sessions connect without waiting for the fallback again.
            try {
                MmkvManager.encodeSettings(AppConfig.PREF_PSIPHON_EGRESS_REGION, PsiphonRegions.AUTO)
            } catch (e: Exception) {
                LogUtil.w(TAG, "Could not clear pinned Psiphon region: ${e.message}")
            }
            startTunnel(socksPort, upstreamPort, "")
        }
    }

    @Synchronized
    override fun onDestroy() {
        stopTunnel()
        super.onDestroy()
    }

    @Synchronized
    private fun stopTunnel() {
        generation++
        connected = false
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
     *
     * The identifiers below are the public placeholder values (all-F and
     * "test") that open-source Psiphon clients ship with; tunnel-core rejects a
     * config that omits them. The remote server list is signed with Psiphon's
     * published key and gives the library the current pool of entry servers.
     */
    private fun buildConfigJson(context: Context, socksPort: Int, upstreamPort: Int, egressRegion: String): String {
        val dataDir = java.io.File(context.filesDir, "psiphon").apply { mkdirs() }
        return JSONObject().apply {
            put("PropagationChannelId", PROPAGATION_CHANNEL_ID)
            put("SponsorId", SPONSOR_ID)
            put("NetworkID", NETWORK_ID)
            put("ClientVersion", BuildConfig.VERSION_CODE.toString())
            put("DataRootDirectory", dataDir.absolutePath)
            put("RemoteServerListUrl", REMOTE_SERVER_LIST_URL)
            put("RemoteServerListDownloadFilename", REMOTE_SERVER_LIST_FILENAME)
            put("RemoteServerListSignaturePublicKey", REMOTE_SERVER_LIST_SIGNATURE_PUBLIC_KEY)
            // Fixed port: the main process dials it as xray's final hop and polls
            // it for readiness.
            put("LocalSocksProxyPort", socksPort)
            // Psiphon's control channel rides the main proxy instead of the raw
            // network, so the handshake itself is hidden behind the selected server.
            put("UpstreamProxyURL", "socks5://127.0.0.1:$upstreamPort")
            // Only the SOCKS proxy is needed; xray never dials Psiphon's HTTP proxy.
            put("DisableLocalHTTPProxy", true)
            // The Psiphon hop always rides behind the user's proxy: the core only needs the TCP
            // tunnel protocols that accept an upstream proxy. Network-local tactics are skipped
            // for the same reason Hiddify does behind a detour — they describe the client's own
            // network, and the provider restrictions they carry were skipping every server of
            // some regions (for example Japan) even though those exits answer fine.
            put("DisableTactics", true)
            put("LimitTunnelProtocols", JSONArray(CHAINED_TUNNEL_PROTOCOLS))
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
        /**
         * How long a pinned region gets to connect before falling back to Auto.
         * The Psiphon core allows each candidate attempt 20s and pauses 10-30s after
         * an upstream-proxy error, so a shorter grace period cut off regions that
         * were only slow through the chained server rather than unavailable.
         */
        private const val REGION_FALLBACK_DELAY_MS = 40_000L

        /** TCP tunnel protocols that work through an upstream SOCKS proxy (no QUIC/in-proxy). */
        private val CHAINED_TUNNEL_PROTOCOLS = listOf(
            "SSH",
            "OSSH",
            "TLS-OSSH",
            "UNFRONTED-MEEK-OSSH",
            "UNFRONTED-MEEK-HTTPS-OSSH",
            "UNFRONTED-MEEK-SESSION-TICKET-OSSH",
            "SHADOWSOCKS-OSSH",
            "FRONTED-MEEK-OSSH",
            "FRONTED-MEEK-HTTP-OSSH",
        )

        private const val PROPAGATION_CHANNEL_ID = "FFFFFFFFFFFFFFFF"
        private const val SPONSOR_ID = "FFFFFFFFFFFFFFFF"
        private const val NETWORK_ID = "test"
        private const val REMOTE_SERVER_LIST_FILENAME = "remote_server_list"
        private const val REMOTE_SERVER_LIST_URL =
            "https://s3.amazonaws.com//psiphon/web/mjr4-p23r-puwl/server_list_compressed"
        private const val REMOTE_SERVER_LIST_SIGNATURE_PUBLIC_KEY =
            "MIICIDANBgkqhkiG9w0BAQEFAAOCAg0AMIICCAKCAgEAt7Ls+/39r+T6zNW7GiVpJfzq/xvL9SBH5rIFnk0RXYEYavax3WS6HOD35eTAqn8AniOwiH+DOkvgSKF2caqk/y1dfq47Pdymtwzp9ikpB1C5OfAysXzBiwVJlCdajBKvBZDerV1cMvRzCKvKwRmvDmHgphQQ7WfXIGbRbmmk6opMBh3roE42KcotLFtqp0RRwLtcBRNtCdsrVsjiI1Lqz/lH+T61sGjSjQ3CHMuZYSQJZo/KrvzgQXpkaCTdbObxHqb6/+i1qaVOfEsvjoiyzTxJADvSytVtcTjijhPEV6XskJVHE1Zgl+7rATr/pDQkw6DPCNBS1+Y6fy7GstZALQXwEDN/qhQI9kWkHijT8ns+i1vGg00Mk/6J75arLhqcodWsdeG/M/moWgqQAnlZAGVtJI1OgeF5fsPpXu4kctOfuZlGjVZXQNW34aOzm8r8S0eVZitPlbhcPiR4gT/aSMz/wd8lZlzZYsje/Jr8u/YtlwjjreZrGRmG8KMOzukV3lLmMppXFMvl4bxv6YFEmIuTsOhbLTwFgh7KYNjodLj/LsqRVfwz31PgWQFTEPICV7GCvgVlPRxnofqKSjgTWI4mxDhBpVcATvaoBl1L/6WLbFvBsoAUBItWwctO2xalKxF5szhGm8lccoc5MZr8kfE0uxMgsxz4er68iCID+rsCAQM="
    }
}
