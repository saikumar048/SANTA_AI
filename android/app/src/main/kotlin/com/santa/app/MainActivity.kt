package com.santa.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.dropUnlessResumed
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.santa.core.ui.SantaTheme
import com.santa.feature.assistant.AssistantRoute
import com.santa.feature.permissions.AboutScreen
import com.santa.feature.settings.SettingsRoute
import com.santa.feature.settings.VoiceStatusRoute
import dagger.hilt.android.AndroidEntryPoint

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // Android 15 enforces edge-to-edge. This gives older versions the same layout.
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { SantaTheme { SantaNavigation() } }
    }
}

private object Routes {
    const val ASSISTANT = "assistant"
    const val SETTINGS = "settings"
    const val ABOUT = "about"
    const val VOICE_STATUS = "voice-status"
}

@Composable
private fun SantaNavigation() {
    val navigation = rememberNavController()
    // dropUnlessResumed ignores a second tap during a transition, which could pop too far.
    NavHost(navigation, startDestination = Routes.ASSISTANT) {
        composable(Routes.ASSISTANT) {
            AssistantRoute(
                onOpenSettings = dropUnlessResumed { navigation.navigate(Routes.SETTINGS) },
                onOpenVoiceStatus = dropUnlessResumed { navigation.navigate(Routes.VOICE_STATUS) },
            )
        }
        composable(Routes.SETTINGS) {
            SettingsRoute(
                onBack = dropUnlessResumed { navigation.popBackStack() },
                onOpenAbout = dropUnlessResumed { navigation.navigate(Routes.ABOUT) },
                onOpenVoiceStatus = dropUnlessResumed { navigation.navigate(Routes.VOICE_STATUS) },
            )
        }
        composable(Routes.VOICE_STATUS) {
            VoiceStatusRoute(onBack = dropUnlessResumed { navigation.popBackStack() })
        }
        composable(Routes.ABOUT) {
            AboutScreen(BuildConfig.VERSION_NAME, onBack = dropUnlessResumed { navigation.popBackStack() })
        }
    }
}
