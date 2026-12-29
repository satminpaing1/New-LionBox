package com.v2ray.ang

import android.app.Application
import android.content.Context
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.work.Configuration
import androidx.work.WorkManager
import com.v2ray.ang.AppConfig.ANG_PACKAGE
import com.v2ray.ang.handler.AppLocaleManager
import com.v2ray.ang.handler.MmkvManager
import com.v2ray.ang.handler.SettingsManager
import com.v2ray.ang.ui.compose.ThemeManager
import java.io.File

class AngApplication : Application() {
    companion object {
        lateinit var application: AngApplication

        /**
         * The :psiphon process must bind gomobile's shared `go.Seq` glue to
         * Psiphon's native library: both libApsijni.so and libgojni.so export
         * the same Java_go_Seq_* symbols and ART resolves them by ascending
         * library path, so "Apsijni" (< "gojni") wins the binding while
         * libgojni.so is also mapped for the shared dex class. The core
         * processes must never load libApsijni.so, so the preload is strictly
         * process-gated.
         *
         * attachBaseContext runs before ContentProviders, making it the earliest
         * deterministic hook in the process.
         */
        private fun preloadPsiphonNativeIfHostProcess() {
            val processName = try {
                File("/proc/self/cmdline").readText().trim('\u0000')
            } catch (e: Exception) {
                Log.w(AppConfig.TAG, "Unable to read process name: ${e.message}")
                ""
            }
            if (!processName.endsWith(":psiphon")) {
                return
            }
            try {
                System.loadLibrary("Apsijni")
            } catch (e: Throwable) {
                // Log early and keep the process alive: the tunnel start then
                // fails with a clear error instead of crashing the app.
                Log.e(AppConfig.TAG, "Failed to preload Psiphon native library", e)
            }
        }
    }

    /**
     * Attaches the base context to the application.
     * @param base The base context.
     */
    override fun attachBaseContext(base: Context?) {
        super.attachBaseContext(base?.let(ContextCompat::getContextForLanguage))
        application = this
        preloadPsiphonNativeIfHostProcess()
    }

    private val workManagerConfiguration: Configuration = Configuration.Builder()
        .setDefaultProcessName("${ANG_PACKAGE}:bg")
        .build()

    /**
     * Initializes the application.
     */
    override fun onCreate() {
        super.onCreate()

        MmkvManager.initialize(this)

        AppLocaleManager.initialize(this)

        // Initialize WorkManager with the custom configuration
        WorkManager.initialize(this, workManagerConfiguration)

        // Ensure critical preference defaults are present in MMKV early
        SettingsManager.initApp(this)

        // Initialize theme state from MMKV
        ThemeManager.refresh()
    }
}
