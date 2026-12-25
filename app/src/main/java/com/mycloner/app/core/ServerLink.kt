package com.mycloner.app.core

import android.content.ContentProviderClient
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.util.Log
import top.niunaijun.blackbox.core.system.ServiceManager
import top.niunaijun.blackbox.proxy.ProxyManifest
import top.niunaijun.blackbox.utils.compat.BundleCompat
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Ties the importance of the engine's server process to the process this runs in.
 *
 * The launcher and every running clone depend on the server process, but they only talk to it
 * through plain binder calls, which Android does not count as "depending". Left alone, the
 * system treats the server as an idle background process: ten seconds later it is frozen, every
 * call made to it while frozen fails, and it is killed for having been called.
 *
 * An open connection to a content provider is the system's own way of saying "this process
 * needs that one". While the process holding the connection is in use, so is the server; when
 * everything is in the background they all rest together.
 */
object ServerLink {
    private const val TAG = "MyCloner"

    // The engine's own protocol for asking its server for a service.
    private const val METHOD_GET_SERVICE = "VM"
    private const val KEY_SERVICE_NAME = "_B_|_server_name_"
    private const val KEY_SERVICE_BINDER = "_B_|_server_"

    private const val MAX_ATTEMPTS = 12

    private val worker = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "server-link").apply { isDaemon = true }
    }

    // Only touched on the worker thread.
    private var client: ContentProviderClient? = null
    private var server: IBinder? = null

    /** Call once per process. Never blocks the caller. */
    fun start(context: Context) {
        val appContext = context.applicationContext ?: context
        worker.execute { connect(appContext, 0) }
    }

    private fun connect(context: Context, attempt: Int) {
        if (server?.isBinderAlive == true) {
            return
        }
        release()
        try {
            val acquired = context.contentResolver
                .acquireUnstableContentProviderClient(ProxyManifest.getBindProvider())
            if (acquired != null) {
                client = acquired
                // A binder that lives in the server tells us when that process goes away, so
                // that the connection can be made again with the process that replaces it.
                val request = Bundle().apply { putString(KEY_SERVICE_NAME, ServiceManager.USER_MANAGER) }
                val binder = acquired.call(METHOD_GET_SERVICE, null, request)
                    ?.let { BundleCompat.getBinder(it, KEY_SERVICE_BINDER) }
                if (binder != null) {
                    binder.linkToDeath({ retry(context, 0, 500) }, 0)
                    server = binder
                    return
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Could not connect to the engine's server process: $e")
        }
        // The server is still starting, or just went away: try again, less and less often.
        if (attempt < MAX_ATTEMPTS) {
            retry(context, attempt + 1, minOf(250L shl attempt, 8_000L))
        }
    }

    private fun retry(context: Context, attempt: Int, delayMs: Long) {
        worker.schedule({ connect(context, attempt) }, delayMs, TimeUnit.MILLISECONDS)
    }

    private fun release() {
        server = null
        val old = client ?: return
        client = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                old.close()
            } else {
                @Suppress("DEPRECATION")
                old.release()
            }
        } catch (e: Throwable) {
            // It pointed at a process that is gone.
        }
    }
}
