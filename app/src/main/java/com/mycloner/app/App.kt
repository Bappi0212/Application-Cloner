package com.mycloner.app

import android.app.Application
import android.content.Context
import android.util.Log
import com.mycloner.app.core.HostSettings
import com.mycloner.app.core.ServerLink
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.configuration.AppLifecycleCallback
import top.niunaijun.blackbox.app.configuration.ClientConfiguration
import java.io.File

/**
 * Starts the virtualization engine. This runs in every process of the app: the launcher UI, the
 * engine's server process and each process a cloned app lives in.
 */
class App : Application() {

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        try {
            val core = BlackBoxCore.get()
            core.doAttachBaseContext(base, HostConfiguration(base))
            core.addAppLifecycleCallback(HostLifecycle)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not attach the engine", e)
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            val core = BlackBoxCore.get()
            core.doCreate()
            // The launcher and every clone need the server process for as long as they run.
            if (!core.isServerProcess) {
                ServerLink.start(this)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Could not start the engine", e)
        }
    }

    private companion object {
        const val TAG = "MyCloner"
    }
}

/** What the engine asks its host. Every answer is local: nothing here touches the network. */
private class HostConfiguration(private val context: Context) : ClientConfiguration() {

    override fun getHostPackageName(): String = context.packageName

    override fun isHideRoot(): Boolean = HostSettings.hideRoot(context)

    override fun isHideXposed(): Boolean = HostSettings.hideXposed(context)

    // No persistent foreground service and notification.
    override fun isEnableDaemonService(): Boolean = false

    override fun isEnableLauncherActivity(): Boolean = true

    // Cloned apps use the phone's normal network; nothing is routed through a VPN.
    override fun isUseVpnNetwork(): Boolean = false

    override fun isDisableFlagSecure(): Boolean = false

    override fun requestInstallPackage(file: File?, userId: Int): Boolean = false
}

private object HostLifecycle : AppLifecycleCallback() {

    // A clone keeps its files inside this app's own storage, so a missing "all files access"
    // grant is no reason to refuse a launch.
    override fun onStoragePermissionNeeded(packageName: String?, userId: Int): Boolean = false
}
