package com.mycloner.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.CompoundButton
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.mycloner.app.R
import com.mycloner.app.core.Engine
import com.mycloner.app.core.HostSettings
import com.mycloner.app.core.Space
import com.mycloner.app.databinding.ActivitySettingsBinding
import com.mycloner.app.databinding.ItemSettingsSpaceBinding
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager

/** Spaces and their device spoofing, the engine's anti-detection switches, and nothing else. */
class SettingsActivity : BaseActivity() {
    private lateinit var binding: ActivitySettingsBinding

    private class State(val spaces: List<Space>, val gmsSupported: Boolean, val gmsInstalled: Set<Int>)

    private val smsPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (!hasReceiveSms()) {
                toast(getString(R.string.auto_otp_denied))
            }
            refreshAutoOtp()
        }

    private val autoOtpListener = CompoundButton.OnCheckedChangeListener { _, checked ->
        val granted = hasReceiveSms()
        if (checked && !granted) {
            smsPermissionLauncher.launch(
                arrayOf(Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS)
            )
        } else if (!checked && granted) {
            // Android has no API to drop a permission; send the user to do it, and leave the switch on.
            showRevokeAutoOtp()
            binding.switchAutoOtp.isChecked = true
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.buttonBack.setOnClickListener { finish() }
        binding.buttonAddSpace.setOnClickListener { addSpace() }

        // These two are set from storage, never from a saved view state, so that turning the
        // screen cannot fire their listeners.
        binding.switchHideRoot.isSaveEnabled = false
        binding.switchHideXposed.isSaveEnabled = false
        binding.switchHideRoot.isChecked = HostSettings.hideRoot(this)
        binding.switchHideXposed.isChecked = HostSettings.hideXposed(this)
        binding.switchHideRoot.setOnCheckedChangeListener { _, checked ->
            if (checked != HostSettings.hideRoot(this)) {
                HostSettings.setHideRoot(this, checked)
                restartClones()
            }
        }
        binding.switchHideXposed.setOnCheckedChangeListener { _, checked ->
            if (checked != HostSettings.hideXposed(this)) {
                HostSettings.setHideXposed(this, checked)
                restartClones()
            }
        }

        binding.switchAutoOtp.isSaveEnabled = false
        refreshAutoOtp()

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()
        } catch (e: Exception) {
            ""
        }
        val runtime = (if (BlackBoxCore.is64Bit()) "64-bit" else "32-bit") + " on Android " + Build.VERSION.RELEASE
        binding.about.text = getString(R.string.about_text, version, runtime)
    }

    override fun onResume() {
        super.onResume()
        // Also picks up what the device-profile screen changed.
        load()
        // The SMS permission may have changed in Android's settings while we were away.
        refreshAutoOtp()
    }

    // ---------------------------------------------------------------------------------------
    // Auto-OTP (SMS)
    // ---------------------------------------------------------------------------------------

    private fun hasReceiveSms(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED

    private fun refreshAutoOtp() {
        binding.switchAutoOtp.setOnCheckedChangeListener(null)
        binding.switchAutoOtp.isChecked = hasReceiveSms()
        binding.switchAutoOtp.setOnCheckedChangeListener(autoOtpListener)
    }

    private fun showRevokeAutoOtp() {
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.auto_otp_revoke_title)
                .setMessage(R.string.auto_otp_revoke_message)
                .setPositiveButton(R.string.auto_otp_open_settings) { _, _ ->
                    startActivity(
                        Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null)
                        )
                    )
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }

    // ---------------------------------------------------------------------------------------
    // Spaces
    // ---------------------------------------------------------------------------------------

    private fun load() {
        val appContext = applicationContext
        val notReady = getString(R.string.engine_not_ready)
        background({
            if (!Engine.awaitReady()) {
                throw Engine.EngineException(notReady)
            }
            val spaces = Engine.listSpaces(appContext)
            val gmsSupported = Engine.isGmsSupported()
            val gmsInstalled = if (gmsSupported) {
                spaces.map { it.userId }.filter { Engine.isGmsInstalled(it) }.toSet()
            } else {
                emptySet()
            }
            State(spaces, gmsSupported, gmsInstalled)
        }) { result ->
            binding.progress.visibility = View.GONE
            result.onSuccess(::render).onFailure { toast(it.readable) }
        }
    }

    private fun render(state: State) {
        binding.spacesContainer.removeAllViews()
        for (space in state.spaces) {
            val card = ItemSettingsSpaceBinding.inflate(layoutInflater, binding.spacesContainer, false)
            val count = space.clones.size
            card.badge.text = space.number.toString()
            card.title.text = getString(R.string.space_title, space.number)
            card.subtitle.text = resources.getQuantityString(R.plurals.clone_count, count, count)
            card.spoofSummary.text = spoofSummary(space, space.spoofEnabled)

            // Every card reuses the same view ids, so saved view state must not be applied to them.
            card.switchSpoof.isSaveEnabled = false
            card.switchGms.isSaveEnabled = false
            card.switchSpoof.isChecked = space.spoofEnabled
            card.switchSpoof.setOnCheckedChangeListener { _, checked ->
                card.spoofSummary.text = spoofSummary(space, checked)
                setSpoofing(space, checked)
            }

            card.rowGms.visibility = if (state.gmsSupported) View.VISIBLE else View.GONE
            card.switchGms.isChecked = space.userId in state.gmsInstalled
            card.switchGms.setOnCheckedChangeListener { _, checked -> setGms(space, checked) }

            card.buttonProfile.setOnClickListener {
                startActivity(DeviceProfileActivity.intent(this, space.userId))
            }
            card.buttonDelete.setOnClickListener { confirmDelete(space) }
            binding.spacesContainer.addView(card.root)
        }
    }

    private fun spoofSummary(space: Space, enabled: Boolean): String =
        if (enabled) {
            getString(R.string.space_subtitle_spoofed, space.deviceModel)
        } else {
            getString(R.string.space_subtitle_real)
        }

    private fun addSpace() {
        background({ Engine.createSpace() }) { result ->
            result.onSuccess { toast(getString(R.string.space_added, Space.numberOf(it))) }
                .onFailure { toast(getString(R.string.operation_failed, it.readable)) }
            load()
        }
    }

    private fun setSpoofing(space: Space, enabled: Boolean) {
        background({
            DeviceSpoofManager.setEnabled(space.userId, enabled)
            // Clones read their device once, when they start.
            Engine.stopSpace(space.userId)
        }) { result ->
            result.onFailure {
                toast(getString(R.string.operation_failed, it.readable))
                load()
            }
        }
    }

    private fun setGms(space: Space, installed: Boolean) {
        val progress = showProgress(getString(R.string.google_services_working, space.number))
        background({
            Engine.stopSpace(space.userId)
            Engine.setGmsInstalled(space.userId, installed)
        }) { result ->
            progress.dismiss()
            result.onFailure { showError(getString(R.string.google_services), it) }
            // The switch added or removed apps of the space.
            load()
        }
    }

    private fun confirmDelete(space: Space) {
        val count = space.clones.size
        val message = if (count == 0) {
            getString(R.string.delete_space_message_empty)
        } else {
            resources.getQuantityString(R.plurals.delete_space_message, count, count)
        }
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.delete_space_title, space.number))
                .setMessage(message)
                .setPositiveButton(R.string.delete_confirm) { _, _ -> delete(space) }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }

    private fun delete(space: Space) {
        val progress = showProgress(getString(R.string.deleting_space, space.number))
        val appContext = applicationContext
        background({ Engine.deleteSpace(appContext, space.userId) }) { result ->
            progress.dismiss()
            result.onSuccess { toast(getString(R.string.space_deleted, space.number)) }
                .onFailure { showError(getString(R.string.delete_space), it) }
            load()
        }
    }

    // ---------------------------------------------------------------------------------------
    // Anti-detection
    // ---------------------------------------------------------------------------------------

    /** The engine reads these switches when a clone starts, so running clones are stopped. */
    private fun restartClones() {
        background({ Engine.stopAllSpaces() }) { }
    }
}
