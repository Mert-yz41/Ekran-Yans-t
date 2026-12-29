package com.example

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.service.ScreenCastStateHolder
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ReceiverScreen
import com.example.ui.screens.SenderScreen
import com.example.ui.theme.EkranYansitTheme
import com.example.ui.viewmodel.ReceiverViewModel
import com.example.ui.viewmodel.SenderViewModel

enum class AppScreen {
    HOME,
    SENDER,
    RECEIVER,
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        setContent {
            EkranYansitTheme {
                EkranYansitApp(
                    onSetFullscreenKeepAwake = { fullscreen ->
                        setFullscreenKeepAwake(fullscreen)
                    },
                )
            }
        }
    }

    private fun setFullscreenKeepAwake(enabled: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }
}

@Composable
private fun EkranYansitApp(
    onSetFullscreenKeepAwake: (Boolean) -> Unit,
) {
    val senderViewModel: SenderViewModel = viewModel()
    val receiverViewModel: ReceiverViewModel = viewModel()
    val castState by ScreenCastStateHolder.state.collectAsStateWithLifecycle()
    val receiverState by receiverViewModel.streamState.collectAsStateWithLifecycle()

    var currentScreen by rememberSaveable {
        mutableStateOf(
            if (castState.isRunning) AppScreen.SENDER else AppScreen.HOME,
        )
    }

    val isReceiverFullscreen = currentScreen == AppScreen.RECEIVER && receiverState.isActive
    LaunchedEffect(isReceiverFullscreen) {
        onSetFullscreenKeepAwake(isReceiverFullscreen)
    }

    AnimatedContent(
        targetState = currentScreen,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "screen_transition",
    ) { screen ->
        when (screen) {
            AppScreen.HOME -> {
                HomeScreen(
                    isSenderActive = castState.isRunning,
                    onSelectSender = { currentScreen = AppScreen.SENDER },
                    onSelectReceiver = { currentScreen = AppScreen.RECEIVER },
                )
            }

            AppScreen.SENDER -> {
                SenderScreen(
                    viewModel = senderViewModel,
                    onBack = { currentScreen = AppScreen.HOME },
                )
            }

            AppScreen.RECEIVER -> {
                ReceiverScreen(
                    viewModel = receiverViewModel,
                    onBack = { currentScreen = AppScreen.HOME },
                )
            }
        }
    }
}
