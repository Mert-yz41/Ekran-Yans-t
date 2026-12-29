package com.example.ui.viewmodel

import android.app.Application
import android.view.Surface
import androidx.lifecycle.AndroidViewModel
import com.example.R
import com.example.network.DiscoveredSender
import com.example.network.NetworkUtils
import com.example.network.ReceiverDiscoveryClient
import com.example.protocol.StreamProtocol
import com.example.video.ReceiverState
import com.example.video.ScreenMirrorReceiver
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class ReceiverFormState(
    val selectedSenderIp: String? = null,
    val pinText: String = "",
    val formError: String? = null,
    val permissionError: String? = null,
    val showStatsOverlay: Boolean = true,
    val showControlsOverlay: Boolean = true,
)

class ReceiverViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val receiver = ScreenMirrorReceiver(appContext)
    private val discoveryClient = ReceiverDiscoveryClient(appContext)

    val streamState: StateFlow<ReceiverState> = receiver.state
    val discoveredSenders: StateFlow<List<DiscoveredSender>> = discoveryClient.senders
    val isScanning: StateFlow<Boolean> = discoveryClient.isScanning

    private val _formState = MutableStateFlow(ReceiverFormState())
    val formState: StateFlow<ReceiverFormState> = _formState.asStateFlow()

    fun startDiscovery() {
        if (!NetworkUtils.hasLocalNetworkPermission(appContext)) return
        discoveryClient.start()
    }

    fun stopDiscovery() {
        discoveryClient.stop()
    }

    fun refreshDiscovery() {
        if (!NetworkUtils.hasLocalNetworkPermission(appContext)) return
        _formState.update { it.copy(formError = null) }
        discoveryClient.restartScan()
    }

    fun selectSender(sender: DiscoveredSender) {
        _formState.update { it.copy(selectedSenderIp = sender.ip, formError = null) }
    }

    fun updatePin(value: String) {
        val cleaned = value.filter { it.isDigit() }.take(4)
        _formState.update { it.copy(pinText = cleaned, formError = null) }
    }

    fun setPermissionError(message: String?) {
        _formState.update { it.copy(permissionError = message) }
    }

    fun toggleStatsOverlay() {
        _formState.update { it.copy(showStatsOverlay = !it.showStatsOverlay) }
    }

    fun toggleControlsOverlay() {
        _formState.update { it.copy(showControlsOverlay = !it.showControlsOverlay) }
    }

    fun resolveSelectedSender(): DiscoveredSender? {
        val list = discoveredSenders.value
        if (list.isEmpty()) return null
        val selectedIp = _formState.value.selectedSenderIp
        if (selectedIp != null) {
            list.firstOrNull { it.ip == selectedIp }?.let { return it }
        }
        return list.firstOrNull { !it.isBusy } ?: list.first()
    }

    fun validateAndConnect(): Boolean {
        val sender = resolveSelectedSender()
        if (sender == null) {
            _formState.update { it.copy(formError = appContext.getString(R.string.err_no_sender_found)) }
            return false
        }
        if (sender.isBusy) {
            _formState.update { it.copy(formError = appContext.getString(R.string.err_sender_busy)) }
            return false
        }
        val pin = _formState.value.pinText
        if (!NetworkUtils.isValidPin(pin)) {
            _formState.update { it.copy(formError = appContext.getString(R.string.err_invalid_pin)) }
            return false
        }

        _formState.update {
            it.copy(
                selectedSenderIp = sender.ip,
                formError = null,
                permissionError = null,
                showControlsOverlay = true,
            )
        }
        discoveryClient.stop()
        receiver.connect(
            ip = sender.ip,
            port = if (sender.port in 1024..65535) sender.port else StreamProtocol.STREAM_PORT,
            pin = pin,
            deviceName = sender.deviceName,
        )
        return true
    }

    fun attachSurface(surface: Surface) {
        receiver.attachSurface(surface)
    }

    fun detachSurface() {
        receiver.detachSurface()
    }

    fun disconnect() {
        receiver.disconnect(clearError = true)
        startDiscovery()
    }

    override fun onCleared() {
        discoveryClient.release()
        receiver.disconnect(clearError = true)
        super.onCleared()
    }
}
