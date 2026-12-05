package com.thothassistant.stepdaddy.gateway.ui

import android.content.Intent
import android.view.View
import com.thothassistant.stepdaddy.gateway.databinding.ActivitySettingsBinding

internal object SettingsSupplementControls {
    private var syncingMaster = false

    fun load(binding: ActivitySettingsBinding, environment: com.thothassistant.stepdaddy.gateway.GatewayEnvironment) {
        binding.switchSupplementSports.isChecked = environment.supplementSportsEnabled
        binding.switchSupplementIptvOrg.isChecked = environment.supplementIptvOrgEnabled
        binding.switchSupplementFreeTv.isChecked = environment.supplementFreeTvEnabled
        binding.switchSupplementGlobalFreeTv.isChecked = environment.supplementGlobalFreeTvEnabled
        binding.switchSupplementDuloCx.isChecked = environment.supplementDuloCxEnabled
        binding.switchSupplementNtvCx.isChecked = environment.supplementNtvCxEnabled
        binding.switchSupplementAdultSwim.isChecked = environment.supplementAdultSwimEnabled
        binding.switchSupplementTmdbMovies.isChecked = environment.supplementTmdbMoviesEnabled
        binding.switchVodCatalogRelay.isChecked = environment.vodCatalogRelayEnabled
        SettingsImportModeUi.load(binding.iptvOrgImportMode, environment.supplementIptvOrgImportMode)
        SettingsImportModeUi.load(binding.freeTvImportMode, environment.supplementFreeTvImportMode)
        SettingsImportModeUi.load(binding.globalFreeTvImportMode, environment.supplementGlobalFreeTvImportMode)
        SettingsImportModeUi.load(binding.duloCxImportMode, environment.supplementDuloCxImportMode)
        SettingsImportModeUi.load(binding.ntvCxImportMode, environment.supplementNtvCxImportMode)
        SettingsImportModeUi.load(binding.adultSwimImportMode, environment.supplementAdultSwimImportMode)
        refreshMasterSwitch(binding)
        updateImportModeVisibility(binding)
    }

    fun wireListeners(binding: ActivitySettingsBinding, host: SettingsActivity) {
        val visibilityListener = { _: android.widget.CompoundButton, _: Boolean ->
            updateImportModeVisibility(binding)
        }
        binding.switchSupplementSports.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementIptvOrg.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementFreeTv.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementGlobalFreeTv.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementDuloCx.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementNtvCx.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementAdultSwim.setOnCheckedChangeListener(visibilityListener)
        binding.switchSupplementTmdbMovies.setOnCheckedChangeListener(visibilityListener)
        binding.buttonIptvOrgPlaylists.setOnClickListener {
            host.startActivity(Intent(host, IptvOrgPlaylistSettingsActivity::class.java))
        }
        binding.buttonChannelBackups.setOnClickListener {
            host.startActivity(Intent(host, ChannelBackupsActivity::class.java))
        }
        binding.switchEnableAllSupplements.setOnCheckedChangeListener { _, checked ->
            if (syncingMaster) return@setOnCheckedChangeListener
            syncingMaster = true
            binding.switchSupplementSports.isChecked = checked
            binding.switchSupplementIptvOrg.isChecked = checked
            binding.switchSupplementFreeTv.isChecked = checked
            binding.switchSupplementGlobalFreeTv.isChecked = checked
            // Keep retired dulo off when enabling all.
            if (!checked) {
                binding.switchSupplementDuloCx.isChecked = false
            }
            binding.switchSupplementNtvCx.isChecked = checked
            binding.switchSupplementAdultSwim.isChecked = checked
            binding.switchSupplementTmdbMovies.isChecked = checked
            syncingMaster = false
            updateImportModeVisibility(binding)
        }
        updateImportModeVisibility(binding)
    }

    fun save(binding: ActivitySettingsBinding, environment: com.thothassistant.stepdaddy.gateway.GatewayEnvironment) {
        environment.supplementSportsEnabled = binding.switchSupplementSports.isChecked
        environment.supplementIptvOrgEnabled = binding.switchSupplementIptvOrg.isChecked
        environment.supplementFreeTvEnabled = binding.switchSupplementFreeTv.isChecked
        environment.supplementGlobalFreeTvEnabled = binding.switchSupplementGlobalFreeTv.isChecked
        environment.supplementDuloCxEnabled = binding.switchSupplementDuloCx.isChecked
        environment.supplementNtvCxEnabled = binding.switchSupplementNtvCx.isChecked
        environment.supplementAdultSwimEnabled = binding.switchSupplementAdultSwim.isChecked
        environment.supplementTmdbMoviesEnabled = binding.switchSupplementTmdbMovies.isChecked
        environment.vodCatalogRelayEnabled = binding.switchVodCatalogRelay.isChecked
        environment.supplementIptvOrgImportMode = SettingsImportModeUi.read(binding.iptvOrgImportMode)
        environment.supplementFreeTvImportMode = SettingsImportModeUi.read(binding.freeTvImportMode)
        environment.supplementGlobalFreeTvImportMode = SettingsImportModeUi.read(binding.globalFreeTvImportMode)
        environment.supplementDuloCxImportMode = SettingsImportModeUi.read(binding.duloCxImportMode)
        environment.supplementNtvCxImportMode = SettingsImportModeUi.read(binding.ntvCxImportMode)
        environment.supplementAdultSwimImportMode = SettingsImportModeUi.read(binding.adultSwimImportMode)
    }

    private fun refreshMasterSwitch(binding: ActivitySettingsBinding) {
        if (syncingMaster) return
        syncingMaster = true
        val allOn = binding.switchSupplementSports.isChecked &&
            binding.switchSupplementIptvOrg.isChecked &&
            binding.switchSupplementFreeTv.isChecked &&
            binding.switchSupplementGlobalFreeTv.isChecked &&
            binding.switchSupplementNtvCx.isChecked &&
            binding.switchSupplementAdultSwim.isChecked &&
            binding.switchSupplementTmdbMovies.isChecked
        binding.switchEnableAllSupplements.isChecked = allOn
        syncingMaster = false
    }

    private fun updateImportModeVisibility(binding: ActivitySettingsBinding) {
        SettingsImportModeUi.setVisible(binding.iptvOrgImportMode, binding.switchSupplementIptvOrg.isChecked)
        binding.buttonIptvOrgPlaylists.visibility =
            if (binding.switchSupplementIptvOrg.isChecked) View.VISIBLE else View.GONE
        SettingsImportModeUi.setVisible(binding.freeTvImportMode, binding.switchSupplementFreeTv.isChecked)
        SettingsImportModeUi.setVisible(
            binding.globalFreeTvImportMode,
            binding.switchSupplementGlobalFreeTv.isChecked,
        )
        SettingsImportModeUi.setVisible(binding.duloCxImportMode, binding.switchSupplementDuloCx.isChecked)
        SettingsImportModeUi.setVisible(binding.ntvCxImportMode, binding.switchSupplementNtvCx.isChecked)
        SettingsImportModeUi.setVisible(binding.adultSwimImportMode, binding.switchSupplementAdultSwim.isChecked)
    }
}
