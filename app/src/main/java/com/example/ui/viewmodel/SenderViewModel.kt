package com.example.ui.viewmodel

import android.app.Application
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import com.example.R
import com.example.network.LanDiscoveryProtocol
import com.example.network.NetworkUtils
import com.example.protocol.StreamProtocol
import com.example.service.CastPhase
import com.example.service.ScreenCastService
import com.example.service.ScreenCastState
import com.example.service.ScreenCastStateHolder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class SenderUiState(
    val localIp: String? = null,
    val deviceName: String = LanDiscoveryProtocol.getDeviceDisplayName(),
    val pin: String = "",
    val permissionError: String? = null,
    val castState: ScreenCastState = ScreenCastState(),
)

class SenderViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext

    private val _uiState = MutableStateFlow(
        SenderUiState(
            localIp = NetworkUtils.getLocalIpAddress(appContext),
            deviceName = LanDiscoveryProtocol.getDeviceDisplayName(),
            pin = ScreenCastStateHolder.state.value.pin.ifEmpty { NetworkUtils.generatePin() },
            castState = ScreenCastStateHolder.state.value,
        ),
    )
    val uiState: StateFlow<SenderUiState> = _uiState.asStateFlow()

    val serviceState: StateFlow<ScreenCastState> = ScreenCastStateHolder.state

    fun refreshLocalIp() {
        val ip = NetworkUtils.getLocalIpAddress(appContext)
        _uiState.update { it.copy(localIp = ip) }
    }

    fun regeneratePin() {
        if (serviceState.value.isRunning) return
        _uiState.update { it.copy(pin = NetworkUtils.generatePin()) }
    }

    fun setPermissionError(message: String?) {
        _uiState.update { it.copy(permissionError = message) }
    }

    fun validateBeforeStart(): Boolean {
        refreshLocalIp()
        if (_uiState.value.localIp == null) {
            _uiState.update { it.copy(permissionError = appContext.getString(R.string.err_wifi_missing)) }
            return false
        }
        _uiState.update { it.copy(permissionError = null) }
        return true
    }

    fun startCasting(resultCode: Int, resultData: Intent) {
        val pin = _uiState.value.pin.ifEmpty { NetworkUtils.generatePin() }
        _uiState.update { it.copy(pin = pin, permissionError = null) }

        val intent = ScreenCastService.buildStartIntent(
            context = appContext,
            resultCode = resultCode,
            resultData = resultData,
            port = StreamProtocol.STREAM_PORT,
            pin = pin,
        )
        ContextCompat.startForegroundService(appContext, intent)
    }

    fun stopCasting() {
        appContext.startService(ScreenCastService.buildStopIntent(appContext))
    }

    fun clearError() {
        _uiState.update { it.copy(permissionError = null) }
        if (serviceState.value.phase == CastPhase.ERROR) {
            ScreenCastStateHolder.reset(
                localIp = NetworkUtils.getLocalIpAddress(appContext),
                port = StreamProtocol.STREAM_PORT,
                pin = _uiState.value.pin,
            )
        }
    }
}
