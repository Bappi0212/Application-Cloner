package com.mycloner.app.core

import android.content.pm.ApplicationInfo
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView
import top.niunaijun.blackbox.BlackBoxCore
import java.util.concurrent.Executors

/** Loads app icons off the main thread and keeps the most recently used ones. */
object IconCache {
    private val cache = LruCache<String, Drawable>(160)
    private val loaders = Executors.newFixedThreadPool(2) { runnable -> Thread(runnable, "icon-loader") }
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, info: ApplicationInfo) {
        val key = info.packageName + "|" + info.sourceDir
        view.tag = key
        val cached = cache.get(key)
        if (cached != null) {
            view.setImageDrawable(fresh(cached))
            return
        }
        view.setImageDrawable(null)
        loaders.execute {
            val icon = try {
                BlackBoxCore.getPackageManager().getApplicationIcon(info)
            } catch (e: Throwable) {
                null
            } ?: return@execute
            cache.put(key, icon)
            main.post {
                // The view may have been recycled for another app in the meantime.
                if (view.tag == key) {
                    view.setImageDrawable(fresh(icon))
                }
            }
        }
    }

    /** A drawable carries per-view state, so every view gets its own copy of a cached icon. */
    private fun fresh(icon: Drawable): Drawable = icon.constantState?.newDrawable()?.mutate() ?: icon
}
