package com.example.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material.icons.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.WifiTethering
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.network.NetworkUtils
import com.example.service.CastPhase
import com.example.ui.components.ErrorBanner
import com.example.ui.components.LocalNetworkPermissionCard
import com.example.ui.components.MetricChip
import com.example.ui.components.PulsingDot
import com.example.ui.components.StudioBackground
import com.example.ui.components.rememberIsTv
import com.example.ui.components.tvFocusHighlight
import com.example.ui.theme.AlertCoral
import com.example.ui.theme.InkMuted
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LiveCyan
import com.example.ui.theme.ReceiverBlue
import com.example.ui.theme.SignalAmber
import com.example.ui.theme.SignalAmberContainer
import com.example.ui.viewmodel.SenderViewModel
import java.util.Locale

@Composable
fun SenderScreen(
    viewModel: SenderViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isTv = rememberIsTv()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()

    var hasLocalNetPerm by remember {
        mutableStateOf(NetworkUtils.hasLocalNetworkPermission(context))
    }

    BackHandler { onBack() }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshLocalIp()
                hasLocalNetPerm = NetworkUtils.hasLocalNetworkPermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            viewModel.startCasting(result.resultCode, result.data!!)
        } else {
            viewModel.setPermissionError(context.getString(R.string.err_projection_denied))
        }
    }

    val launchProjectionConsent: () -> Unit = {
        val projectionManager =
            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay(),
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        mediaProjectionLauncher.launch(intent)
    }

    // Request RECORD_AUDIO (for internal playback audio capture) + POST_NOTIFICATIONS before projection
    val runtimePermsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        // Always proceed with projection consent; if audio was denied, video still streams cleanly
        launchProjectionConsent()
    }

    val localNetPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasLocalNetPerm = granted
        if (granted) {
            viewModel.setPermissionError(null)
        } else {
            viewModel.setPermissionError(context.getString(R.string.permission_local_network_denied))
        }
    }

    val isRunning = serviceState.isRunning
    val displayedPin = if (isRunning && serviceState.pin.isNotEmpty()) serviceState.pin else uiState.pin
    val displayedIp = uiState.localIp ?: serviceState.localIp
    val statusColor = when (serviceState.phase) {
        CastPhase.CONNECTED -> LiveCyan
        CastPhase.WAITING -> SignalAmber
        CastPhase.ERROR -> AlertCoral
        CastPhase.IDLE -> InkMuted
    }
    val statusText = when (serviceState.phase) {
        CastPhase.CONNECTED -> serviceState.clientIp ?: stringResource(R.string.sender_status_connected)
        CastPhase.WAITING -> stringResource(R.string.sender_status_waiting)
        CastPhase.ERROR -> serviceState.errorMessage ?: stringResource(R.string.sender_status_error)
        CastPhase.IDLE -> stringResource(R.string.sender_status_idle)
    }

    StudioBackground(topGlowColor = LiveCyan, bottomGlowColor = SignalAmber.copy(alpha = 0.7f)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = if (isTv) 680.dp else 580.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (isTv) 48.dp else 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .tvFocusHighlight(
                                accentColor = LiveCyan,
                                shape = CircleShape,
                                idleBorderWidth = 0.dp,
                                focusedBorderWidth = 2.5.dp,
                                focusedScale = 1.08f,
                            )
                            .testTag("sender_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    Text(
                        text = stringResource(R.string.sender_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    Surface(
                        shape = CircleShape,
                        color = statusColor.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.4f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            PulsingDot(color = statusColor, isPulsing = isRunning)
                            Text(
                                text = when (serviceState.phase) {
                                    CastPhase.CONNECTED -> "CANLI"
                                    CastPhase.WAITING -> "BEKLİYOR"
                                    CastPhase.ERROR -> "HATA"
                                    CastPhase.IDLE -> "HAZIR"
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = statusColor,
                            )
                        }
                    }
                }

                // Android 17+ Local Network Permission Card
                if (!hasLocalNetPerm) {
                    LocalNetworkPermissionCard(
                        onRequestPermission = {
                            localNetPermLauncher.launch(NetworkUtils.PERMISSION_ACCESS_LOCAL_NETWORK)
                        },
                        onOpenSettings = {
                            openAppSettings(context)
                        },
                    )
                }

                // Device Name Card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(
                        1.dp,
                        if (displayedIp != null) LiveCyan.copy(alpha = 0.4f) else AlertCoral.copy(alpha = 0.45f),
                    ),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = if (isRunning) Icons.Rounded.WifiTethering else Icons.Rounded.Wifi,
                            contentDescription = stringResource(R.string.cd_wifi_icon),
                            tint = if (displayedIp != null) LiveCyan else AlertCoral,
                            modifier = Modifier.size(24.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.sender_device_label),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = if (displayedIp != null) uiState.deviceName else stringResource(R.string.sender_ip_unavailable),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = if (displayedIp != null) MaterialTheme.colorScheme.onSurface else AlertCoral,
                                modifier = Modifier.testTag("sender_device_name_text"),
                            )
                        }
                        IconButton(
                            onClick = { viewModel.refreshLocalIp() },
                            modifier = Modifier.testTag("sender_refresh_network_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.cd_rescan),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                // Security PIN Card
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, SignalAmber.copy(alpha = 0.35f)),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.sender_pin_label),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!isRunning) {
                                IconButton(
                                    onClick = { viewModel.regeneratePin() },
                                    modifier = Modifier
                                        .tvFocusHighlight(
                                            accentColor = SignalAmber,
                                            shape = CircleShape,
                                            idleBorderWidth = 0.dp,
                                            focusedBorderWidth = 2.dp,
                                        )
                                        .testTag("sender_regenerate_pin_button"),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Refresh,
                                        contentDescription = stringResource(R.string.cd_pin_refresh),
                                        tint = SignalAmber,
                                        modifier = Modifier.size(22.dp),
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("sender_pin_display"),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            displayedPin.padEnd(4, '–').forEach { digit ->
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .height(74.dp)
                                        .clip(RoundedCornerShape(16.dp))
                                        .background(SignalAmberContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = digit.toString(),
                                        fontFamily = JetBrainsMonoFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 36.sp,
                                        color = SignalAmber,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }
                }

                // Error banner
                val activeError = uiState.permissionError
                    ?: if (serviceState.phase == CastPhase.ERROR) serviceState.errorMessage else null
                AnimatedVisibility(visible = activeError != null) {
                    activeError?.let { ErrorBanner(message = it) }
                }

                // Live Telemetry Card (shown only while running)
                AnimatedVisibility(visible = isRunning) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, statusColor.copy(alpha = 0.35f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    PulsingDot(color = statusColor, isPulsing = true)
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.testTag("sender_status_text"),
                                    )
                                }
                                if (serviceState.audioEnabled) {
                                    Icon(
                                        imageVector = Icons.Rounded.VolumeUp,
                                        contentDescription = "Ses",
                                        tint = LiveCyan,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }

                            if (serviceState.phase == CastPhase.CONNECTED && serviceState.width > 0) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    MetricChip(
                                        label = "FPS",
                                        value = String.format(Locale.US, "%.0f", serviceState.actualFps),
                                        accentColor = LiveCyan,
                                        modifier = Modifier.weight(1f),
                                    )
                                    MetricChip(
                                        label = "Mbps",
                                        value = String.format(Locale.US, "%.1f", serviceState.sendMbps),
                                        accentColor = ReceiverBlue,
                                        modifier = Modifier.weight(1f),
                                    )
                                    MetricChip(
                                        label = "ATILAN",
                                        value = serviceState.droppedFrames.toString(),
                                        accentColor = if (serviceState.droppedFrames > 0) SignalAmber else LiveCyan,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                // Primary Start / Stop CTA Button
                Button(
                    onClick = {
                        if (isRunning) {
                            viewModel.stopCasting()
                        } else {
                            viewModel.clearError()
                            if (NetworkUtils.needsLocalNetworkPermission() && !NetworkUtils.hasLocalNetworkPermission(context)) {
                                localNetPermLauncher.launch(NetworkUtils.PERMISSION_ACCESS_LOCAL_NETWORK)
                                return@Button
                            }
                            if (!viewModel.validateBeforeStart()) return@Button

                            val missingPerms = mutableListOf<String>()
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                                !NetworkUtils.hasNotificationPermission(context)
                            ) {
                                missingPerms.add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            if (NetworkUtils.supportsPlaybackAudioCapture() &&
                                !NetworkUtils.hasRecordAudioPermission(context)
                            ) {
                                missingPerms.add(Manifest.permission.RECORD_AUDIO)
                            }

                            if (missingPerms.isNotEmpty()) {
                                runtimePermsLauncher.launch(missingPerms.toTypedArray())
                            } else {
                                launchProjectionConsent()
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(58.dp)
                        .tvFocusHighlight(
                            accentColor = SignalAmber,
                            shape = RoundedCornerShape(18.dp),
                            idleBorderWidth = 0.dp,
                            focusedBorderWidth = 3.dp,
                            focusedScale = 1.025f,
                        )
                        .testTag("sender_toggle_button"),
                    shape = RoundedCornerShape(18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isRunning) AlertCoral else LiveCyan,
                        contentColor = MaterialTheme.colorScheme.background,
                    ),
                ) {
                    Icon(
                        imageVector = if (isRunning) Icons.Rounded.StopCircle else Icons.Rounded.Cast,
                        contentDescription = null,
                        modifier = Modifier.size(22.dp),
                    )
                    Spacer(modifier = Modifier.size(10.dp))
                    Text(
                        text = stringResource(
                            if (isRunning) R.string.sender_stop_btn else R.string.sender_start_btn,
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))
            }
        }
    }
}

internal fun openAppSettings(context: Context) {
    val intent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}
