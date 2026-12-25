package com.mycloner.app.ui

import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mycloner.app.R
import com.mycloner.app.core.Clone
import com.mycloner.app.core.Engine
import com.mycloner.app.core.HostSettings
import com.mycloner.app.core.IconCache
import com.mycloner.app.core.Space
import com.mycloner.app.databinding.ActivityMainBinding
import com.mycloner.app.databinding.DialogTextInputBinding
import com.mycloner.app.databinding.SheetCloneActionsBinding
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager

/** The launcher: numbered spaces, each with a grid of the apps cloned into it. */
class MainActivity : BaseActivity(), SpacesAdapter.Listener {
    private lateinit var binding: ActivityMainBinding
    private val adapter = SpacesAdapter(this)

    private var spaces: List<Space> = emptyList()
    private var loading = false
    private var reloadWanted = false
    private var scrollToUserId = -1
    private var lastLaunchAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.spaces.layoutManager = LinearLayoutManager(this)
        binding.spaces.itemAnimator = null
        binding.spaces.adapter = adapter

        binding.buttonSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.fabAdd.setOnClickListener {
            startActivity(AppPickerActivity.intent(this, AppPickerActivity.ASK_FOR_SPACE))
        }
        binding.statusRetry.setOnClickListener { refresh() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ---------------------------------------------------------------------------------------
    // Loading
    // ---------------------------------------------------------------------------------------

    private fun refresh() {
        if (loading) {
            reloadWanted = true
            return
        }
        loading = true
        if (spaces.isEmpty()) {
            showStatus(getString(R.string.starting_engine), failed = false)
        }
        val appContext = applicationContext
        val notReady = getString(R.string.engine_not_ready)
        background({
            if (!Engine.awaitReady()) {
                throw Engine.EngineException(notReady)
            }
            Engine.listSpaces(appContext)
        }) { result ->
            loading = false
            result.onSuccess(::show).onFailure { showStatus(it.readable, failed = true) }
            if (reloadWanted) {
                reloadWanted = false
                refresh()
            }
        }
    }

    private fun show(loaded: List<Space>) {
        spaces = loaded
        binding.status.visibility = View.GONE
        binding.spaces.visibility = View.VISIBLE
        binding.fabAdd.show()
        adapter.submit(loaded)
        if (scrollToUserId >= 0) {
            val position = adapter.positionOf(scrollToUserId)
            scrollToUserId = -1
            if (position >= 0) {
                binding.spaces.scrollToPosition(position)
            }
        }
    }

    private fun showStatus(message: CharSequence, failed: Boolean) {
        spaces = emptyList()
        binding.spaces.visibility = View.GONE
        binding.fabAdd.hide()
        binding.status.visibility = View.VISIBLE
        binding.statusProgress.visibility = if (failed) View.GONE else View.VISIBLE
        binding.statusRetry.visibility = if (failed) View.VISIBLE else View.GONE
        binding.statusText.text = message
    }

    // ---------------------------------------------------------------------------------------
    // The grid
    // ---------------------------------------------------------------------------------------

    override fun onCloneClick(clone: Clone) = launch(clone)

    override fun onCloneLongClick(clone: Clone) {
        val space = spaces.firstOrNull { it.userId == clone.userId } ?: return
        showActions(clone, space)
    }

    override fun onAddApp(space: Space) {
        startActivity(AppPickerActivity.intent(this, space.userId))
    }

    override fun onAddSpace() {
        background({ Engine.createSpace() }) { result ->
            result.onSuccess { userId ->
                toast(getString(R.string.space_added, Space.numberOf(userId)))
                scrollToUserId = userId
                refresh()
            }.onFailure {
                toast(getString(R.string.operation_failed, it.readable))
            }
        }
    }

    private fun launch(clone: Clone) {
        // A second tap while the first launch is still on its way would start the app twice.
        val now = SystemClock.elapsedRealtime()
        if (now - lastLaunchAt < 800) {
            return
        }
        lastLaunchAt = now
        background({ Engine.launch(clone.packageName, clone.userId) }) { result ->
            if (result.getOrNull() != true) {
                toast(getString(R.string.launch_failed, clone.displayLabel))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Long-press actions
    // ---------------------------------------------------------------------------------------

    private fun showActions(clone: Clone, space: Space) {
        val sheet = track(BottomSheetDialog(this))
        val views = SheetCloneActionsBinding.inflate(layoutInflater)
        sheet.setContentView(views.root)

        IconCache.load(views.icon, clone.info)
        views.title.text = clone.displayLabel
        views.subtitle.text = getString(R.string.clone_subtitle, space.number, clone.packageName)

        views.actionLaunch.setOnClickListener {
            sheet.dismiss()
            launch(clone)
        }
        views.actionRename.setOnClickListener {
            sheet.dismiss()
            rename(clone)
        }
        views.actionClear.setOnClickListener {
            sheet.dismiss()
            confirmClearData(clone)
        }
        views.actionDeviceInfo.setOnClickListener {
            sheet.dismiss()
            startActivity(DeviceProfileActivity.intent(this, clone.userId))
        }
        views.actionDelete.setOnClickListener {
            sheet.dismiss()
            confirmDelete(clone)
        }

        // The clone's own switch only matters while the space spoofs at all.
        fun describeSpoofing(on: Boolean) {
            views.spoofSummary.text = when {
                !space.spoofEnabled -> getString(R.string.spoof_space_off_summary, space.number)
                on -> getString(R.string.spoof_on_summary, space.deviceModel)
                else -> getString(R.string.spoof_off_summary)
            }
        }
        val spoofed = space.spoofEnabled && clone.spoofEnabled
        views.spoofSwitch.isChecked = spoofed
        views.spoofSwitch.isEnabled = space.spoofEnabled
        describeSpoofing(spoofed)
        views.spoofSwitch.setOnCheckedChangeListener { _, checked ->
            describeSpoofing(checked)
            setSpoofing(clone, checked)
        }
        views.actionSpoof.setOnClickListener {
            if (views.spoofSwitch.isEnabled) {
                views.spoofSwitch.toggle()
            }
        }

        sheet.show()
    }

    private fun setSpoofing(clone: Clone, enabled: Boolean) {
        background({
            DeviceSpoofManager.setPackageEnabled(clone.userId, clone.packageName, enabled)
            // The clone reads its device once, when it starts.
            Engine.stop(clone.packageName, clone.userId)
        }) { result ->
            result.onSuccess { toast(getString(R.string.spoof_changed)) }
                .onFailure { toast(getString(R.string.operation_failed, it.readable)) }
            refresh()
        }
    }

    private fun rename(clone: Clone) {
        val views = DialogTextInputBinding.inflate(layoutInflater)
        views.inputLayout.hint = getString(R.string.rename_hint)
        views.input.setText(clone.displayLabel)
        views.input.setSelection(views.input.text?.length ?: 0)

        val dialog = track(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.rename_title)
                .setView(views.root)
                .setPositiveButton(R.string.save) { _, _ -> setLabel(clone, views.input.text?.toString()) }
                .setNeutralButton(R.string.rename_reset) { _, _ -> setLabel(clone, null) }
                .setNegativeButton(R.string.cancel, null)
                .create()
        )
        views.input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                setLabel(clone, views.input.text?.toString())
                dialog.dismiss()
                true
            } else {
                false
            }
        }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        dialog.show()
        views.input.requestFocus()
    }

    private fun setLabel(clone: Clone, label: String?) {
        // The app's own name needs no entry; storing it would freeze it against app updates.
        val custom = label?.trim()?.takeIf { it.isNotEmpty() && it != clone.label }
        HostSettings.setCustomLabel(this, clone.userId, clone.packageName, custom)
        refresh()
    }

    private fun confirmClearData(clone: Clone) {
        val number = Space.numberOf(clone.userId)
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.clear_title)
                .setMessage(getString(R.string.clear_message, clone.displayLabel, number))
                .setPositiveButton(R.string.clear_confirm) { _, _ ->
                    background({ Engine.clearData(clone.packageName, clone.userId) }) { result ->
                        result.onSuccess { toast(getString(R.string.clear_done, clone.displayLabel)) }
                            .onFailure { toast(getString(R.string.clear_failed, it.readable)) }
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }

    private fun confirmDelete(clone: Clone) {
        val number = Space.numberOf(clone.userId)
        val appContext = applicationContext
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.delete_clone_title)
                .setMessage(getString(R.string.delete_clone_message, clone.displayLabel, number))
                .setPositiveButton(R.string.delete_confirm) { _, _ ->
                    background({ Engine.deleteClone(appContext, clone.packageName, clone.userId) }) { result ->
                        result.onSuccess { toast(getString(R.string.delete_clone_done, clone.displayLabel, number)) }
                            .onFailure { toast(getString(R.string.operation_failed, it.readable)) }
                        refresh()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }
}
