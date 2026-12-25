package com.mycloner.app.ui

import android.app.Dialog
import android.content.Context
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mycloner.app.core.Tasks
import com.mycloner.app.databinding.DialogProgressBinding

fun Context.toast(message: CharSequence) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}

val Throwable.readable: String
    get() = message?.takeIf { it.isNotBlank() } ?: javaClass.simpleName

/** What every screen shares: background engine work, and dialogs that close with the screen. */
abstract class BaseActivity : AppCompatActivity() {
    private val dialogs = ArrayList<Dialog>()

    /** Remembers a dialog so that it is closed together with the screen. */
    protected fun <T : Dialog> track(dialog: T): T {
        dialogs.removeAll { !it.isShowing }
        dialogs.add(dialog)
        return dialog
    }

    /** Runs engine work off the main thread. The outcome is dropped if the screen is gone by then. */
    protected fun <T> background(work: () -> T, done: (Result<T>) -> Unit) {
        Tasks.run(work) { result ->
            if (!isDestroyed) {
                done(result)
            }
        }
    }

    /** A dialog for work that has to finish before anything else can be done. */
    protected fun showProgress(message: CharSequence): AlertDialog {
        val binding = DialogProgressBinding.inflate(layoutInflater)
        binding.message.text = message
        return track(
            MaterialAlertDialogBuilder(this)
                .setView(binding.root)
                .setCancelable(false)
                .show()
        )
    }

    protected fun showError(title: CharSequence, error: Throwable) {
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(title)
                .setMessage(error.readable)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        )
    }

    override fun onDestroy() {
        for (dialog in dialogs) {
            if (dialog.isShowing) {
                dialog.dismiss()
            }
        }
        dialogs.clear()
        super.onDestroy()
    }
}
