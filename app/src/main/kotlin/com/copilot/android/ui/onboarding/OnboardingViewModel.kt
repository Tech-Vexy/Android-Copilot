package com.copilot.android.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.copilot.android.data.prefs.CopilotPreferences
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val preferences: CopilotPreferences,
) : ViewModel() {

    private val _currentStep = MutableStateFlow(0)
    val currentStep: StateFlow<Int> = _currentStep.asStateFlow()

    fun advance() {
        _currentStep.value++
        // If we've passed all steps, mark onboarding complete
        if (_currentStep.value >= TOTAL_STEPS) {
            viewModelScope.launch {
                preferences.setOnboardingComplete(true)
            }
        }
    }

    fun previous() {
        _currentStep.value = (_currentStep.value - 1).coerceAtLeast(0)
    }

    fun setWakeWordEnabled(enabled: Boolean) {
        viewModelScope.launch { preferences.setWakeWordEnabled(enabled) }
    }

    fun onPermissionsResult(results: Map<String, Boolean>) {
        // Advance regardless — some permissions may be denied but app still works partially
        advance()
    }

    companion object {
        private const val TOTAL_STEPS = 8
    }
}
