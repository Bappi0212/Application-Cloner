package com.mycloner.app.core

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.SystemClock
import android.util.Log
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.GmsCore
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import top.niunaijun.blackbox.fake.device.DeviceSpoofProfile
import top.niunaijun.blackbox.utils.AbiUtils
import java.io.File

/**
 * Everything the launcher asks of the virtualization engine.
 *
 * All functions block (most of them call into the engine's server process) and must be called
 * through [Tasks], never on the main thread.
 */
object Engine {
    private const val TAG = "MyCloner"

    class EngineException(message: String) : Exception(message)

    private val core: BlackBoxCore get() = BlackBoxCore.get()
    private val hostPm: PackageManager get() = BlackBoxCore.getPackageManager()

    // ---------------------------------------------------------------------------------------
    // Start-up
    // ---------------------------------------------------------------------------------------

    /**
     * Waits until the engine's server process is up and has loaded its state, and makes sure
     * there is at least one space. Returns false when the engine did not come up in time.
     */
    fun awaitReady(timeoutMs: Long = 20_000L): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (isUp()) {
                return true
            }
            if (SystemClock.elapsedRealtime() >= deadline) {
                return false
            }
            try {
                Thread.sleep(200)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
    }

    private fun isUp(): Boolean = try {
        // A server that has not finished loading reports no spaces, exactly like a fresh
        // install does. Unlike a fresh install it refuses to create one, which tells them apart.
        userIds().isNotEmpty() || core.createUser(0) != null
    } catch (e: Throwable) {
        Log.w(TAG, "Engine is not ready yet: ${e.message}")
        false
    }

    // ---------------------------------------------------------------------------------------
    // Spaces
    // ---------------------------------------------------------------------------------------

    fun userIds(): List<Int> =
        core.users.orEmpty().map { it.id }.filter { it >= 0 }.distinct().sorted()

    fun listSpaces(context: Context): List<Space> {
        val ids = userIds()
        val allIds = ids.toIntArray()
        return ids.map { userId ->
            // Gives a space that has no stored device yet its own one, once.
            val profile = DeviceSpoofManager.ensureProfile(userId, allIds)
            Space(
                userId = userId,
                clones = listClones(context, userId),
                spoofEnabled = DeviceSpoofManager.isEnabled(userId),
                deviceModel = deviceName(profile),
            )
        }
    }

    /** The name people know a device by ("OnePlus 12"), or its model string when it has none. */
    private fun deviceName(profile: DeviceSpoofProfile): String =
        DeviceSpoofManager.getPresets().firstOrNull {
            it.model == profile.model && it.device == profile.device && it.manufacturer == profile.manufacturer
        }?.label ?: profile.model

    /** Creates the space with the lowest free number and returns its user id. */
    fun createSpace(): Int {
        val taken = userIds().toSet()
        var userId = 0
        while (userId in taken) {
            userId++
        }
        core.createUser(userId)
            ?: throw EngineException("The engine could not create Space ${Space.numberOf(userId)}.")
        DeviceSpoofManager.ensureProfile(userId, userIds().toIntArray())
        return userId
    }

    /** Removes a space with every clone and all data in it. */
    fun deleteSpace(context: Context, userId: Int) {
        try {
            core.deleteUser(userId)
        } catch (e: Throwable) {
            Log.e(TAG, "Could not delete user $userId", e)
            throw EngineException("Space ${Space.numberOf(userId)} could not be deleted completely. Try again.")
        }
        DeviceSpoofManager.clearUser(userId)
        HostSettings.forgetSpace(context, userId)
    }

    /** Stops every running clone of a space, so that changed settings apply on the next start. */
    fun stopSpace(userId: Int) {
        for (info in installedIn(userId)) {
            try {
                core.stopPackage(info.packageName, userId)
            } catch (e: Throwable) {
                Log.w(TAG, "Could not stop ${info.packageName} in user $userId: ${e.message}")
            }
        }
    }

    fun stopAllSpaces() {
        userIds().forEach { stopSpace(it) }
    }

    // ---------------------------------------------------------------------------------------
    // Clones
    // ---------------------------------------------------------------------------------------

    private fun installedIn(userId: Int): List<ApplicationInfo> = try {
        core.getInstalledApplications(0, userId).orEmpty().filter { !it.packageName.isNullOrEmpty() }
    } catch (e: Throwable) {
        Log.w(TAG, "Could not list the apps of user $userId: ${e.message}")
        emptyList()
    }

    private fun listClones(context: Context, userId: Int): List<Clone> =
        installedIn(userId)
            // Google's background services have no screen of their own; they are managed with
            // the "Google Play services" switch of the space. The apps that come along with
            // them (the Play Store) are shown where they have something to open.
            .filter { !GmsCore.isGoogleService(it.packageName) }
            .filter { !GmsCore.isGoogleAppOrService(it.packageName) || isLaunchable(it.packageName) }
            .map { info ->
                Clone(
                    userId = userId,
                    packageName = info.packageName,
                    label = loadLabel(info),
                    customLabel = HostSettings.customLabel(context, userId, info.packageName),
                    spoofEnabled = DeviceSpoofManager.isPackageEnabled(userId, info.packageName),
                    info = info,
                )
            }
            .sortedBy { it.displayLabel.lowercase() }

    private fun isLaunchable(packageName: String): Boolean = try {
        hostPm.getLaunchIntentForPackage(packageName) != null
    } catch (e: Throwable) {
        false
    }

    fun loadLabel(info: ApplicationInfo): String = try {
        hostPm.getApplicationLabel(info).toString().ifBlank { info.packageName }
    } catch (e: Throwable) {
        info.packageName
    }

    /**
     * Clones an app that is installed on the phone into a space. The clone runs from the
     * installed APK, so it stays in step with updates of the original.
     */
    fun clone(packageName: String, userId: Int) {
        val info = try {
            hostPm.getApplicationInfo(packageName, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            throw EngineException("$packageName is no longer installed on this phone.")
        }
        if (!AbiUtils.isSupportPackage(File(info.sourceDir), info.splitSourceDirs)) {
            val wanted = if (BlackBoxCore.is64Bit()) "64-bit" else "32-bit"
            throw EngineException("This app has no $wanted native code, so it cannot run in a clone.")
        }
        core.createUser(userId)
            ?: throw EngineException("The engine could not create Space ${Space.numberOf(userId)}.")
        val result = core.installPackageAsUser(packageName, userId)
        if (result == null || !result.success) {
            throw EngineException(result?.msg?.takeIf { it.isNotBlank() } ?: "The engine refused this app.")
        }
        DeviceSpoofManager.ensureProfile(userId, userIds().toIntArray())
    }

    fun launch(packageName: String, userId: Int): Boolean = core.launchApk(packageName, userId)

    fun isRunning(packageName: String, userId: Int): Boolean = try {
        BlackBoxCore.isRunningApplication(packageName, userId)
    } catch (e: Throwable) {
        false
    }

    fun stop(packageName: String, userId: Int) = core.stopPackage(packageName, userId)

    /** Wipes the clone's data, as "Clear storage" does for a normal app. */
    fun clearData(packageName: String, userId: Int) = core.clearPackage(packageName, userId)

    fun deleteClone(context: Context, packageName: String, userId: Int) {
        core.uninstallPackageAsUser(packageName, userId)
        if (installedIn(userId).any { it.packageName == packageName }) {
            throw EngineException("The clone could not be removed. Try again.")
        }
        HostSettings.setCustomLabel(context, userId, packageName, null)
        DeviceSpoofManager.setPackageEnabled(userId, packageName, true)
    }

    // ---------------------------------------------------------------------------------------
    // Apps installed on the phone
    // ---------------------------------------------------------------------------------------

    fun listHostApps(): List<HostApp> {
        val clonedIn = HashMap<String, MutableList<Int>>()
        for (userId in userIds()) {
            for (info in installedIn(userId)) {
                clonedIn.getOrPut(info.packageName) { ArrayList() }.add(Space.numberOf(userId))
            }
        }
        val launchable = launchablePackages()
        val apps = ArrayList<HostApp>()
        for (info in hostPm.getInstalledApplications(0)) {
            val packageName = info.packageName ?: continue
            if (core.isBlackBoxApp(packageName) || !info.enabled) {
                continue
            }
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            // Of the hundreds of system packages only the ones with a launcher icon are apps.
            if (isSystem && packageName !in launchable) {
                continue
            }
            apps.add(
                HostApp(
                    packageName = packageName,
                    label = loadLabel(info),
                    info = info,
                    isSystem = isSystem,
                    clonedInSpaces = clonedIn[packageName].orEmpty(),
                )
            )
        }
        apps.sortBy { it.label.lowercase() }
        return apps
    }

    private fun launchablePackages(): Set<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return try {
            hostPm.queryIntentActivities(intent, 0).mapNotNull { it.activityInfo?.packageName }.toSet()
        } catch (e: Throwable) {
            emptySet()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Google Play services inside a space
    // ---------------------------------------------------------------------------------------

    /** Whether the phone itself has Google Play services that a space could use. */
    fun isGmsSupported(): Boolean = try {
        core.isSupportGms
    } catch (e: Throwable) {
        false
    }

    fun isGmsInstalled(userId: Int): Boolean = try {
        core.isInstallGms(userId)
    } catch (e: Throwable) {
        false
    }

    fun setGmsInstalled(userId: Int, installed: Boolean) {
        if (installed) {
            val result = core.installGms(userId)
            if (result == null || !result.success) {
                throw EngineException(result?.msg?.takeIf { it.isNotBlank() }
                    ?: "Google Play services could not be added to this space.")
            }
        } else if (!core.uninstallGms(userId)) {
            throw EngineException("Google Play services could not be removed from this space.")
        }
    }
}
