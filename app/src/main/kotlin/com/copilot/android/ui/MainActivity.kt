package com.copilot.android.ui

import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.copilot.android.data.prefs.CopilotPreferences
import com.copilot.android.service.CopilotService
import com.copilot.android.ui.onboarding.OnboardingScreen
import com.copilot.android.ui.screens.DebugScreen
import com.copilot.android.ui.screens.HomeScreen
import com.copilot.android.ui.screens.WorkflowsMemoryScreen
import com.copilot.android.ui.settings.SettingsScreen
import com.copilot.android.ui.theme.AndroidCopilotTheme
import com.copilot.android.voice.VoiceInputManager
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var preferences: CopilotPreferences

    @Inject
    lateinit var voiceInputManager: VoiceInputManager

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Ensure CopilotService is running
        if (!CopilotService.isRunning(this)) {
            if (Settings.canDrawOverlays(this)) {
                CopilotService.start(this)
            }
        }

        setContent {
            val themeMode by preferences.theme.collectAsState(initial = "system")
            AndroidCopilotTheme(themeMode = themeMode) {
                // null = still loading from DataStore; don't compose NavHost yet
                // so the start destination is stable for the lifetime of the graph.
                val onboardingComplete by preferences.isOnboardingComplete
                    .collectAsState(initial = null)

                if (onboardingComplete != null) {
                    val navController = rememberNavController()

                    NavHost(
                        navController = navController,
                        startDestination = if (onboardingComplete == true) "home" else "onboarding",
                    ) {
                        composable("onboarding") {
                            OnboardingScreen(
                                onComplete = {
                                    navController.navigate("home") {
                                        popUpTo("onboarding") { inclusive = true }
                                    }
                                }
                            )
                        }
                        composable("home") {
                            HomeScreen(
                                onNavigateSettings = { navController.navigate("settings") },
                                onNavigateWorkflowsMemory = { navController.navigate("workflows_memory") },
                                onNavigateDebug = { navController.navigate("debug") },
                                voiceInputManager = voiceInputManager,
                            )
                        }
                        composable("workflows_memory") {
                            WorkflowsMemoryScreen(onBack = { navController.popBackStack() })
                        }
                        composable("settings") {
                            SettingsScreen(
                                onBack = { navController.popBackStack() },
                                onReplayOnboarding = {
                                    navController.navigate("onboarding") {
                                        popUpTo("settings") { inclusive = true }
                                    }
                                },
                            )
                        }
                        composable("debug") {
                            DebugScreen(onBack = { navController.popBackStack() })
                        }
                    }
                }
            }
        }
    }
}
