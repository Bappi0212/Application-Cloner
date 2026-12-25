package com.mycloner.app.core

import android.content.Context
import android.content.SharedPreferences

/**
 * Settings kept by the launcher itself.
 *
 * The engine flags are read by every process of the app (the engine asks for them when a cloned
 * app starts), so they live in a file that is re-read whenever it changed. Only the launcher UI
 * writes them.
 */
object HostSettings {
    private const val FILE_FLAGS = "engine_flags"
    private const val KEY_HIDE_ROOT = "hide_root"
    private const val KEY_HIDE_XPOSED = "hide_xposed"

    private const val FILE_LABELS = "clone_labels"

    @Suppress("DEPRECATION")
    private fun flags(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_FLAGS, Context.MODE_PRIVATE or Context.MODE_MULTI_PROCESS)

    fun hideRoot(context: Context): Boolean = flags(context).getBoolean(KEY_HIDE_ROOT, false)

    fun setHideRoot(context: Context, value: Boolean) {
        flags(context).edit().putBoolean(KEY_HIDE_ROOT, value).commit()
    }

    fun hideXposed(context: Context): Boolean = flags(context).getBoolean(KEY_HIDE_XPOSED, false)

    fun setHideXposed(context: Context, value: Boolean) {
        flags(context).edit().putBoolean(KEY_HIDE_XPOSED, value).commit()
    }

    // The names given to clones. Only the launcher UI reads and writes these.

    private fun labels(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE_LABELS, Context.MODE_PRIVATE)

    private fun labelKey(userId: Int, packageName: String) = "$userId:$packageName"

    fun customLabel(context: Context, userId: Int, packageName: String): String? =
        labels(context).getString(labelKey(userId, packageName), null)?.takeIf { it.isNotBlank() }

    fun setCustomLabel(context: Context, userId: Int, packageName: String, label: String?) {
        val editor = labels(context).edit()
        val trimmed = label?.trim()
        if (trimmed.isNullOrEmpty()) {
            editor.remove(labelKey(userId, packageName))
        } else {
            editor.putString(labelKey(userId, packageName), trimmed)
        }
        editor.apply()
    }

    fun forgetSpace(context: Context, userId: Int) {
        val prefs = labels(context)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("$userId:") }.forEach { editor.remove(it) }
        editor.apply()
    }
}
