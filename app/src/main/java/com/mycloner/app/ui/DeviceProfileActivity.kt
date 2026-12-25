package com.mycloner.app.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import com.mycloner.app.R
import com.mycloner.app.core.Engine
import com.mycloner.app.core.Space
import com.mycloner.app.databinding.ActivityDeviceProfileBinding
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import top.niunaijun.blackbox.fake.device.DeviceSpoofPreset
import top.niunaijun.blackbox.fake.device.DeviceSpoofProfile

/** The device a space presents to its apps: model, build fingerprint and identifiers. */
class DeviceProfileActivity : BaseActivity() {
    private lateinit var binding: ActivityDeviceProfileBinding
    private var userId = -1
    /** Every known device, to name what the fields describe. */
    private val presets: List<DeviceSpoofPreset> = DeviceSpoofManager.getPresets()

    /** The devices on offer: those with a build for the Android version this phone runs. */
    private val offered: List<DeviceSpoofPreset> = DeviceSpoofManager.getPresetsForHost()

    private class Stored(val profile: DeviceSpoofProfile, val enabled: Boolean, val imei: String, val meid: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityDeviceProfileBinding.inflate(layoutInflater)
        setContentView(binding.root)
        userId = intent.getIntExtra(EXTRA_USER_ID, -1)
        if (userId < 0) {
            finish()
            return
        }

        binding.title.text = getString(R.string.profile_title, Space.numberOf(userId))
        binding.buttonBack.setOnClickListener { finish() }
        binding.buttonSave.setOnClickListener { save() }
        binding.buttonNewIdentity.setOnClickListener { confirmNewIdentity() }
        binding.androidIdLayout.setEndIconOnClickListener {
            binding.androidId.setText(DeviceSpoofManager.newRandomAndroidId())
        }

        // The preset box and the switch always mirror what is stored or typed, never a saved
        // view state.
        binding.preset.isSaveEnabled = false
        binding.switchSpoof.isSaveEnabled = false
        binding.preset.setSimpleItems(
            (listOf(getString(R.string.preset_this_phone, Build.MODEL)) + offered.map { it.label }).toTypedArray()
        )
        binding.preset.setOnItemClickListener { _, _, position, _ -> applyPreset(position) }

        // Whatever ends up in the fields, the preset box names the device they describe.
        val namePreset = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = showPresetName()
        }
        for (field in listOf(binding.manufacturer, binding.model, binding.device, binding.fingerprint)) {
            field.addTextChangedListener(namePreset)
        }

        // A complaint about a field goes away as soon as the field is edited.
        val checked = listOf(
            binding.manufacturerLayout to binding.manufacturer,
            binding.brandLayout to binding.brand,
            binding.modelLayout to binding.model,
            binding.deviceLayout to binding.device,
            binding.productLayout to binding.product,
            binding.fingerprintLayout to binding.fingerprint,
            binding.androidIdLayout to binding.androidId,
            binding.serialLayout to binding.serial,
        )
        for ((layout, field) in checked) {
            field.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    if (layout.error != null) {
                        layout.error = null
                    }
                }
            })
        }

        // Android 10 and newer never reveal a serial number or telephony identifiers to an
        // ordinary app, so in a clone there is nothing of the kind to replace or to show.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            binding.serialLayout.visibility = View.GONE
            binding.derived.visibility = View.GONE
            binding.identifiersHelp.setText(R.string.identifiers_modern_help)
        }

        // After the screen was turned, the fields hold what was typed; do not overwrite it.
        load(fillFields = savedInstanceState == null)
    }

    private fun load(fillFields: Boolean) {
        val id = userId
        background({
            Stored(
                DeviceSpoofManager.getProfile(id),
                DeviceSpoofManager.isEnabled(id),
                DeviceSpoofManager.getImei(id),
                DeviceSpoofManager.getMeid(id),
            )
        }) { result ->
            result.onSuccess { stored ->
                if (fillFields) {
                    val profile = stored.profile
                    fillDevice(
                        profile.manufacturer, profile.brand, profile.model,
                        profile.device, profile.product, profile.fingerprint,
                    )
                    binding.androidId.setText(profile.androidId)
                    binding.serial.setText(profile.serial)
                }
                showPresetName()
                binding.derived.text = getString(R.string.derived_ids, stored.imei, stored.meid)
                binding.switchSpoof.isChecked = stored.enabled
                showSpoofSummary(stored.enabled)
                binding.switchSpoof.setOnCheckedChangeListener { _, checked -> setSpoofing(checked) }
            }.onFailure {
                toast(getString(R.string.operation_failed, it.readable))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Device
    // ---------------------------------------------------------------------------------------

    private fun applyPreset(position: Int) {
        if (position == 0) {
            fillDevice(
                Build.MANUFACTURER, Build.BRAND, Build.MODEL, Build.DEVICE, Build.PRODUCT, Build.FINGERPRINT,
            )
        } else {
            val preset = offered.getOrNull(position - 1) ?: return
            fillDevice(
                preset.manufacturer, preset.brand, preset.model,
                preset.device, preset.product, preset.fingerprintForHost(),
            )
        }
    }

    private fun fillDevice(
        manufacturer: String, brand: String, model: String, device: String, product: String, fingerprint: String,
    ) {
        binding.manufacturer.setText(manufacturer)
        binding.brand.setText(brand)
        binding.model.setText(model)
        binding.device.setText(device)
        binding.product.setText(product)
        binding.fingerprint.setText(fingerprint)
    }

    private fun showPresetName() {
        val model = binding.model.value
        val device = binding.device.value
        val name = when {
            model == Build.MODEL && device == Build.DEVICE && binding.fingerprint.value == Build.FINGERPRINT ->
                getString(R.string.preset_this_phone, Build.MODEL)
            else -> presets.firstOrNull {
                it.model == model && it.device == device && it.manufacturer == binding.manufacturer.value
            }?.label ?: getString(R.string.preset_custom)
        }
        if (binding.preset.text?.toString() != name) {
            // "false": naming the device must not filter the list of presets by that name.
            binding.preset.setText(name, false)
        }
    }

    private fun setSpoofing(enabled: Boolean) {
        showSpoofSummary(enabled)
        val id = userId
        background({
            DeviceSpoofManager.setEnabled(id, enabled)
            // Clones read their device once, when they start.
            Engine.stopSpace(id)
        }) { result ->
            result.onFailure { toast(getString(R.string.operation_failed, it.readable)) }
        }
    }

    private fun showSpoofSummary(enabled: Boolean) {
        binding.spoofSummary.text =
            getString(if (enabled) R.string.profile_spoof_on else R.string.profile_spoof_off)
    }

    // ---------------------------------------------------------------------------------------
    // Identifiers
    // ---------------------------------------------------------------------------------------

    private fun confirmNewIdentity() {
        track(
            MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.new_identity_title, Space.numberOf(userId)))
                .setMessage(R.string.new_identity_message)
                .setPositiveButton(R.string.new_identity_confirm) { _, _ -> newIdentity() }
                .setNegativeButton(R.string.cancel, null)
                .show()
        )
    }

    private fun newIdentity() {
        val id = userId
        background({
            val profile = DeviceSpoofManager.regenerateIdentity(id)
            Engine.stopSpace(id)
            Stored(profile, true, DeviceSpoofManager.getImei(id), DeviceSpoofManager.getMeid(id))
        }) { result ->
            result.onSuccess { stored ->
                binding.androidId.setText(stored.profile.androidId)
                binding.serial.setText(stored.profile.serial)
                binding.androidIdLayout.error = null
                binding.serialLayout.error = null
                binding.derived.text = getString(R.string.derived_ids, stored.imei, stored.meid)
                toast(getString(R.string.identity_renewed, Space.numberOf(id)))
            }.onFailure {
                toast(getString(R.string.operation_failed, it.readable))
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Saving
    // ---------------------------------------------------------------------------------------

    private fun save() {
        var valid = true
        fun check(layout: TextInputLayout, problem: String?) {
            layout.error = problem
            if (problem != null) {
                valid = false
            }
        }

        val required = getString(R.string.error_required)
        // A fingerprint is one token; line breaks from the multi-line box are not part of it.
        val fingerprint = binding.fingerprint.value.replace(Regex("\\s+"), "")
        val androidId = binding.androidId.value.lowercase()
        val serial = binding.serial.value

        check(binding.manufacturerLayout, required.takeIf { binding.manufacturer.value.isEmpty() })
        check(binding.brandLayout, required.takeIf { binding.brand.value.isEmpty() })
        check(binding.modelLayout, required.takeIf { binding.model.value.isEmpty() })
        check(binding.deviceLayout, required.takeIf { binding.device.value.isEmpty() })
        check(binding.productLayout, required.takeIf { binding.product.value.isEmpty() })
        check(binding.fingerprintLayout, required.takeIf { fingerprint.isEmpty() })
        check(
            binding.androidIdLayout,
            getString(R.string.error_android_id).takeIf { !DeviceSpoofManager.isValidAndroidId(androidId) },
        )
        // An empty serial number means "the one generated for this space".
        check(
            binding.serialLayout,
            getString(R.string.error_serial).takeIf { serial.isNotEmpty() && !serial.matches(SERIAL) },
        )
        if (!valid) {
            return
        }

        val profile = DeviceSpoofProfile(
            binding.manufacturer.value, binding.brand.value, binding.model.value,
            binding.device.value, binding.product.value, fingerprint, serial, androidId,
        )
        val id = userId
        binding.buttonSave.isEnabled = false
        background({
            DeviceSpoofManager.saveProfile(id, profile)
            Engine.stopSpace(id)
        }) { result ->
            binding.buttonSave.isEnabled = true
            result.onSuccess {
                toast(getString(R.string.profile_saved, Space.numberOf(id)))
                finish()
            }.onFailure {
                toast(getString(R.string.operation_failed, it.readable))
            }
        }
    }

    private val EditText.value: String get() = text?.toString()?.trim().orEmpty()

    companion object {
        private const val EXTRA_USER_ID = "user_id"
        private val SERIAL = Regex("[A-Za-z0-9]{1,32}")

        fun intent(context: Context, userId: Int): Intent =
            Intent(context, DeviceProfileActivity::class.java).putExtra(EXTRA_USER_ID, userId)
    }
}
