package io.github.dopoil.phonemicguard.ui

import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import io.github.dopoil.phonemicguard.R
import io.github.dopoil.phonemicguard.config.ModuleConfig
import io.github.dopoil.phonemicguard.config.UiPrefsStore
import io.github.dopoil.phonemicguard.databinding.ActivityAdvancedSettingsBinding

class AdvancedSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAdvancedSettingsBinding
    private var config = ModuleConfig()
    private var suppressCallbacks = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAdvancedSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        UiEdgeToEdge.apply(this, binding.scrollView)

        binding.toolbar.setNavigationOnClickListener { finish() }

        config = UiPrefsStore.load(this)
        bindViews()
        setupListeners()
    }

    private fun bindViews() {
        suppressCallbacks = true
        binding.switchAppFallback.isChecked = config.appFallbackEnabled
        binding.switchAppFilter.isChecked = config.appFallbackFilterDeviceList
        binding.switchVerboseLog.isChecked = config.verboseLog
        updateSubSwitchState()
        suppressCallbacks = false
    }

    private fun updateSubSwitchState() {
        val enabled = config.appFallbackEnabled
        binding.switchAppFilter.isEnabled = enabled
        binding.rowAppFilter.alpha = if (enabled) 1f else 0.48f
    }

    private fun setupListeners() {
        val saveAndSync = {
            if (!suppressCallbacks) {
                config = config.copy(
                    appFallbackEnabled = binding.switchAppFallback.isChecked,
                    appFallbackFilterDeviceList = binding.switchAppFilter.isChecked,
                    verboseLog = binding.switchVerboseLog.isChecked
                )
                updateSubSwitchState()
                UiPrefsStore.save(this, config)
                ModuleStatus.pushConfigToSystemServer(this, config)
                Toast.makeText(this, R.string.toast_settings_saved, Toast.LENGTH_SHORT).show()
            }
        }

        binding.switchAppFallback.setOnCheckedChangeListener { _, _ -> saveAndSync() }
        binding.switchAppFilter.setOnCheckedChangeListener { _, _ -> saveAndSync() }
        binding.switchVerboseLog.setOnCheckedChangeListener { _, _ -> saveAndSync() }

        binding.rowAppFallback.setOnClickListener { binding.switchAppFallback.toggle() }
        binding.rowAppFilter.setOnClickListener {
            if (binding.switchAppFilter.isEnabled) binding.switchAppFilter.toggle()
        }
        binding.rowVerboseLog.setOnClickListener { binding.switchVerboseLog.toggle() }
    }
}
