package com.example.xposed

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object SelfHookStatus {
    @Volatile
    private var selfHookActivated: Boolean = false

    @Volatile
    private var serviceBound: Boolean = false

    @Volatile
    private var engineVersion: String = "MinatiVCam Engine v2.0 (API 31-37)"

    private val _isActiveFlow = MutableStateFlow(false)
    val isActiveFlow: StateFlow<Boolean> = _isActiveFlow.asStateFlow()

    private val _frameworkLabelFlow = MutableStateFlow<String?>(null)
    val frameworkLabelFlow: StateFlow<String?> = _frameworkLabelFlow.asStateFlow()

    @JvmStatic
    fun markActivated(version: String) {
        selfHookActivated = true
        if (version.isNotBlank()) {
            engineVersion = version
        }
        _isActiveFlow.value = true
    }

    fun onServiceBound(frameworkLabel: String) {
        serviceBound = true
        if (frameworkLabel.isNotBlank()) {
            engineVersion = frameworkLabel
            _frameworkLabelFlow.value = frameworkLabel
        }
        _isActiveFlow.value = true
    }

    fun onServiceDied() {
        serviceBound = false
        _frameworkLabelFlow.value = null
        _isActiveFlow.value = selfHookActivated
    }

    @JvmStatic
    fun isModuleActive(): Boolean {
        return serviceBound || selfHookActivated
    }

    @JvmStatic
    fun getHookEngineVersion(): String {
        return engineVersion
    }
}
