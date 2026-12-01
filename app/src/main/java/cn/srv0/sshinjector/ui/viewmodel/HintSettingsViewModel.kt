package cn.srv0.sshinjector.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.srv0.sshinjector.data.local.preferences.SettingsDataStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/** 输入框提示总开关: 所有页面的 supportingText 说明共用这一份状态。 */
@HiltViewModel
class HintSettingsViewModel
    @Inject
    constructor(
        private val settings: SettingsDataStore,
    ) : ViewModel() {
        val enabled: StateFlow<Boolean> =
            settings.showFieldHints.stateIn(viewModelScope, SharingStarted.Eagerly, true)

        fun setEnabled(value: Boolean) {
            viewModelScope.launch { settings.setShowFieldHints(value) }
        }
    }
