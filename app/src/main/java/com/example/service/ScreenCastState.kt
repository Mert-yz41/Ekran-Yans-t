package com.example.service

import com.example.protocol.StreamProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class CastPhase {
    IDLE,
    WAITING,
    CONNECTED,
    ERROR,
}

data class ScreenCastState(
    val phase: CastPhase = CastPhase.IDLE,
    val localIp: String? = null,
    val deviceName: String = "",
    val port: Int = StreamProtocol.STREAM_PORT,
    val pin: String = "",
    val clientIp: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    val targetFps: Int = 0,
    val actualFps: Float = 0f,
    val sendMbps: Float = 0f,
    val droppedFrames: Long = 0L,
    val audioEnabled: Boolean = false,
    val codecName: String = "",
    val isHardwareCodec: Boolean = true,
    val errorMessage: String? = null,
) {
    val isRunning: Boolean
        get() = phase == CastPhase.WAITING || phase == CastPhase.CONNECTED

    val resolutionLabel: String
        get() = if (width > 0 && height > 0) "${width}×${height}" else ""
}

object ScreenCastStateHolder {
    private val _state = MutableStateFlow(ScreenCastState())
    val state: StateFlow<ScreenCastState> = _state.asStateFlow()

    fun update(transform: (ScreenCastState) -> ScreenCastState) {
        _state.update(transform)
    }

    fun reset(
        localIp: String? = _state.value.localIp,
        port: Int = _state.value.port,
        pin: String = _state.value.pin,
    ) {
        _state.value = ScreenCastState(
            phase = CastPhase.IDLE,
            localIp = localIp,
            port = port,
            pin = pin,
        )
    }
}
