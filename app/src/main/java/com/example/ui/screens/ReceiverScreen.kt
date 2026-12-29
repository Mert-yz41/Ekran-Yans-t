package com.example.ui.screens

import android.graphics.Color
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.BarChart
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ConnectedTv
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.network.DiscoveredSender
import com.example.network.NetworkUtils
import com.example.ui.components.ErrorBanner
import com.example.ui.components.LocalNetworkPermissionCard
import com.example.ui.components.PulsingDot
import com.example.ui.components.StudioBackground
import com.example.ui.components.rememberIsTv
import com.example.ui.components.tvFocusHighlight
import com.example.ui.theme.AlertCoral
import com.example.ui.theme.InkMuted
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.LiveCyan
import com.example.ui.theme.PureBlack
import com.example.ui.theme.ReceiverBlue
import com.example.ui.theme.SignalAmber
import com.example.ui.viewmodel.ReceiverViewModel
import com.example.video.ReceiverPhase
import com.example.video.ReceiverState
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ReceiverScreen(
    viewModel: ReceiverViewModel,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isTv = rememberIsTv()
    val formState by viewModel.formState.collectAsStateWithLifecycle()
    val streamState by viewModel.streamState.collectAsStateWithLifecycle()
    val senders by viewModel.discoveredSenders.collectAsStateWithLifecycle()

    val pinFocusRequester = remember { FocusRequester() }
    val rescanFocusRequester = remember { FocusRequester() }

    var hasLocalNetPerm by remember {
        mutableStateOf(NetworkUtils.hasLocalNetworkPermission(context))
    }

    val selectedSender = remember(senders, formState.selectedSenderIp) {
        if (senders.isEmpty()) {
            null
        } else {
            senders.firstOrNull { it.ip == formState.selectedSenderIp }
                ?: senders.firstOrNull { !it.isBusy }
                ?: senders.first()
        }
    }

    BackHandler {
        if (streamState.isActive) {
            viewModel.disconnect()
        } else {
            viewModel.stopDiscovery()
            onBack()
        }
    }

    DisposableEffect(lifecycleOwner, hasLocalNetPerm, streamState.isActive) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    val perm = NetworkUtils.hasLocalNetworkPermission(context)
                    hasLocalNetPerm = perm
                    if (perm && !streamState.isActive) {
                        viewModel.startDiscovery()
                    }
                }

                Lifecycle.Event.ON_PAUSE -> {
                    viewModel.stopDiscovery()
                }

                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (hasLocalNetPerm && !streamState.isActive) {
            viewModel.startDiscovery()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            viewModel.stopDiscovery()
        }
    }

    val localNetPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasLocalNetPerm = granted
        if (granted) {
            viewModel.setPermissionError(null)
            viewModel.startDiscovery()
        } else {
            viewModel.setPermissionError(context.getString(R.string.permission_local_network_denied))
        }
    }

    val triggerConnect: () -> Unit = {
        if (NetworkUtils.needsLocalNetworkPermission() && !NetworkUtils.hasLocalNetworkPermission(context)) {
            localNetPermLauncher.launch(NetworkUtils.PERMISSION_ACCESS_LOCAL_NETWORK)
        } else {
            viewModel.validateAndConnect()
        }
    }

    LaunchedEffect(isTv, streamState.isActive, selectedSender?.ip) {
        if (isTv && !streamState.isActive) {
            try {
                if (selectedSender != null && !selectedSender.isBusy) {
                    pinFocusRequester.requestFocus()
                } else {
                    rescanFocusRequester.requestFocus()
                }
            } catch (_: IllegalStateException) {
            }
        }
    }

    if (streamState.isActive) {
        ReceiverFullscreenPlayer(
            isTv = isTv,
            streamState = streamState,
            showStats = formState.showStatsOverlay,
            showControls = formState.showControlsOverlay,
            onToggleStats = { viewModel.toggleStatsOverlay() },
            onToggleControls = { viewModel.toggleControlsOverlay() },
            onSurfaceReady = { viewModel.attachSurface(it) },
            onSurfaceDestroyed = { viewModel.detachSurface() },
            onDisconnect = { viewModel.disconnect() },
        )
        return
    }

    val hPad = if (isTv) 48.dp else 20.dp

    StudioBackground(topGlowColor = ReceiverBlue, bottomGlowColor = LiveCyan.copy(alpha = 0.7f)) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = if (isTv) Alignment.Center else Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = if (isTv) 640.dp else 560.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = hPad, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Header
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = {
                            viewModel.stopDiscovery()
                            onBack()
                        },
                        modifier = Modifier
                            .tvFocusHighlight(
                                accentColor = ReceiverBlue,
                                shape = CircleShape,
                                idleBorderWidth = 0.dp,
                                focusedBorderWidth = 2.5.dp,
                                focusedScale = 1.08f,
                            )
                            .testTag("receiver_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                            tint = MaterialTheme.colorScheme.onBackground,
                        )
                    }
                    Text(
                        text = stringResource(R.string.receiver_title),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onBackground,
                        modifier = Modifier.weight(1f),
                    )
                    if (hasLocalNetPerm) {
                        IconButton(
                            onClick = { viewModel.refreshDiscovery() },
                            modifier = Modifier
                                .tvFocusHighlight(
                                    accentColor = LiveCyan,
                                    shape = CircleShape,
                                    idleBorderWidth = 0.dp,
                                    focusedBorderWidth = 2.dp,
                                )
                                .testTag("receiver_header_rescan_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.cd_rescan),
                                tint = LiveCyan,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }
                    Icon(
                        imageVector = Icons.Rounded.ConnectedTv,
                        contentDescription = stringResource(R.string.cd_receiver_icon),
                        tint = ReceiverBlue,
                        modifier = Modifier.size(26.dp),
                    )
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

                if (senders.isEmpty()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, ReceiverBlue.copy(alpha = 0.4f)),
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(68.dp)
                                    .clip(CircleShape)
                                    .background(ReceiverBlue.copy(alpha = 0.14f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                CircularProgressIndicator(
                                    color = LiveCyan,
                                    strokeWidth = 3.dp,
                                    modifier = Modifier.size(68.dp),
                                )
                                Icon(
                                    imageVector = Icons.Rounded.Radar,
                                    contentDescription = null,
                                    tint = ReceiverBlue,
                                    modifier = Modifier.size(30.dp),
                                )
                            }

                            Text(
                                text = stringResource(R.string.receiver_searching_title),
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.testTag("receiver_searching_text"),
                            )

                            OutlinedButton(
                                onClick = { viewModel.refreshDiscovery() },
                                enabled = hasLocalNetPerm,
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, ReceiverBlue.copy(alpha = 0.6f)),
                                modifier = Modifier
                                    .focusRequester(rescanFocusRequester)
                                    .tvFocusHighlight(
                                        accentColor = LiveCyan,
                                        shape = RoundedCornerShape(14.dp),
                                        idleBorderWidth = 0.dp,
                                        focusedBorderWidth = 2.5.dp,
                                        focusedScale = 1.04f,
                                    )
                                    .testTag("receiver_rescan_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = null,
                                    tint = ReceiverBlue,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(modifier = Modifier.size(8.dp))
                                Text(
                                    text = stringResource(R.string.receiver_rescan_btn),
                                    color = ReceiverBlue,
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            }
                        }
                    }
                } else {
                    // Found devices
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, LiveCyan.copy(alpha = 0.35f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                PulsingDot(color = LiveCyan, isPulsing = true)
                                Text(
                                    text = stringResource(R.string.receiver_found_devices_label),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = LiveCyan,
                                )
                            }

                            senders.forEach { sender ->
                                DiscoveredSenderRow(
                                    sender = sender,
                                    isSelected = selectedSender?.ip == sender.ip,
                                    onSelect = { viewModel.selectSender(sender) },
                                )
                            }
                        }
                    }

                    // PIN-ONLY Card
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(24.dp),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, SignalAmber.copy(alpha = 0.45f)),
                    ) {
                        Column(
                            modifier = Modifier.padding(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Lock,
                                    contentDescription = null,
                                    tint = SignalAmber,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = stringResource(R.string.receiver_pin_prompt_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }

                            OutlinedTextField(
                                value = formState.pinText,
                                onValueChange = { viewModel.updatePin(it) },
                                singleLine = true,
                                label = { Text(stringResource(R.string.receiver_pin_label)) },
                                placeholder = { Text("0000") },
                                keyboardOptions = KeyboardOptions(
                                    keyboardType = KeyboardType.Number,
                                    imeAction = ImeAction.Done,
                                ),
                                keyboardActions = KeyboardActions(
                                    onDone = { triggerConnect() },
                                ),
                                shape = RoundedCornerShape(16.dp),
                                textStyle = MaterialTheme.typography.headlineMedium.copy(
                                    fontFamily = JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 10.sp,
                                    textAlign = TextAlign.Center,
                                    color = SignalAmber,
                                ),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedBorderColor = SignalAmber,
                                    unfocusedBorderColor = MaterialTheme.colorScheme.outline,
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = 280.dp)
                                    .focusRequester(pinFocusRequester)
                                    .testTag("receiver_pin_input"),
                            )
                        }
                    }

                    // Connect CTA
                    Button(
                        onClick = triggerConnect,
                        enabled = selectedSender != null && !selectedSender.isBusy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp)
                            .tvFocusHighlight(
                                accentColor = LiveCyan,
                                shape = RoundedCornerShape(18.dp),
                                idleBorderWidth = 0.dp,
                                focusedBorderWidth = 3.dp,
                                focusedScale = 1.025f,
                            )
                            .testTag("receiver_connect_button"),
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = ReceiverBlue,
                            contentColor = PureBlack,
                        ),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Lock,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                        Spacer(modifier = Modifier.size(10.dp))
                        Text(
                            text = stringResource(R.string.receiver_connect_btn),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }

                val activeError = formState.permissionError
                    ?: formState.formError
                    ?: if (streamState.phase == ReceiverPhase.ERROR) streamState.errorMessage else null
                AnimatedVisibility(visible = activeError != null) {
                    activeError?.let { ErrorBanner(message = it) }
                }
            }
        }
    }
}

@Composable
private fun DiscoveredSenderRow(
    sender: DiscoveredSender,
    isSelected: Boolean,
    onSelect: () -> Unit,
) {
    val accent = when {
        sender.isBusy -> SignalAmber
        isSelected -> LiveCyan
        else -> ReceiverBlue
    }
    val rowShape = RoundedCornerShape(16.dp)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .tvFocusHighlight(
                accentColor = accent,
                shape = rowShape,
                idleBorderColor = if (isSelected) accent.copy(alpha = 0.7f) else MaterialTheme.colorScheme.outline,
                idleBorderWidth = if (isSelected) 1.5.dp else 1.dp,
                focusedBorderWidth = 2.5.dp,
                focusedScale = 1.015f,
            )
            .clip(rowShape)
            .clickable(role = Role.RadioButton, onClick = onSelect)
            .testTag("receiver_sender_item_${sender.ip}"),
        shape = rowShape,
        color = if (isSelected) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(accent.copy(alpha = 0.18f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Smartphone,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(22.dp),
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = sender.deviceName,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = stringResource(
                        if (sender.isBusy) R.string.receiver_device_busy else R.string.receiver_device_ready,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = accent,
                )
            }

            PulsingDot(color = accent, isPulsing = isSelected && !sender.isBusy)
        }
    }
}

/**
 * Exact integer-pixel aspect-ratio centering inside a FrameLayout so SurfaceView
 * never shifts or sticks off-center on Android TV hardware composers during rotation.
 */
private fun applyCenteredVideoLayout(
    container: FrameLayout,
    surfaceView: SurfaceView,
    videoWidth: Int,
    videoHeight: Int,
) {
    val cw = container.width
    val ch = container.height
    if (cw <= 0 || ch <= 0) return

    val vw = if (videoWidth > 0) videoWidth else 9
    val vh = if (videoHeight > 0) videoHeight else 16
    val videoAspect = (vw.toFloat() / vh.toFloat()).coerceIn(0.25f, 4.0f)
    val containerAspect = cw.toFloat() / ch.toFloat()

    val fitW: Int
    val fitH: Int
    if (containerAspect > videoAspect) {
        fitH = ch
        fitW = (ch * videoAspect).roundToInt().coerceIn(1, cw)
    } else {
        fitW = cw
        fitH = (cw / videoAspect).roundToInt().coerceIn(1, ch)
    }

    surfaceView.translationX = 0f
    surfaceView.translationY = 0f

    if (videoWidth > 0 && videoHeight > 0) {
        val prevTag = surfaceView.tag as? Pair<*, *>
        if (prevTag?.first != videoWidth || prevTag.second != videoHeight) {
            surfaceView.tag = Pair(videoWidth, videoHeight)
            surfaceView.holder.setFixedSize(videoWidth, videoHeight)
        }
    }

    val lp = surfaceView.layoutParams as? FrameLayout.LayoutParams
    if (lp == null || lp.width != fitW || lp.height != fitH || lp.gravity != Gravity.CENTER) {
        surfaceView.layoutParams = FrameLayout.LayoutParams(fitW, fitH, Gravity.CENTER)
        container.requestLayout()
    }
}

@Composable
private fun ReceiverFullscreenPlayer(
    isTv: Boolean,
    streamState: ReceiverState,
    showStats: Boolean,
    showControls: Boolean,
    onToggleStats: () -> Unit,
    onToggleControls: () -> Unit,
    onSurfaceReady: (android.view.Surface) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val tapInteraction = remember { MutableInteractionSource() }
    val rootFocusRequester = remember { FocusRequester() }
    val controlsVisible = showControls || streamState.phase != ReceiverPhase.STREAMING

    LaunchedEffect(Unit) {
        try {
            rootFocusRequester.requestFocus()
        } catch (_: IllegalStateException) {
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(PureBlack)
            .focusRequester(rootFocusRequester)
            .focusable()
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) {
                    when (event.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_CENTER,
                        KeyEvent.KEYCODE_ENTER,
                        KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                            onToggleControls()
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_UP,
                        KeyEvent.KEYCODE_DPAD_DOWN,
                        KeyEvent.KEYCODE_INFO,
                        KeyEvent.KEYCODE_MENU -> {
                            onToggleStats()
                            true
                        }

                        KeyEvent.KEYCODE_MEDIA_STOP -> {
                            onDisconnect()
                            true
                        }

                        else -> false
                    }
                } else {
                    false
                }
            }
            .clickable(
                interactionSource = tapInteraction,
                indication = null,
                onClick = onToggleControls,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // Keep a single full-bleed FrameLayout + Gravity.CENTER SurfaceView so both portrait
        // and landscape stay dead-center across rotations on phones and Android TV boxes.
        val latestW by androidx.compose.runtime.rememberUpdatedState(streamState.videoWidth)
        val latestH by androidx.compose.runtime.rememberUpdatedState(streamState.videoHeight)

        AndroidView(
            modifier = Modifier
                .fillMaxSize()
                .testTag("receiver_surface_view"),
            factory = { ctx ->
                val container = FrameLayout(ctx).apply {
                    setBackgroundColor(Color.BLACK)
                }
                val sv = SurfaceView(ctx).apply {
                    keepScreenOn = true
                    isFocusable = false
                    isFocusableInTouchMode = false
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(holder: SurfaceHolder) {
                            onSurfaceReady(holder.surface)
                        }

                        override fun surfaceChanged(
                            holder: SurfaceHolder,
                            format: Int,
                            width: Int,
                            height: Int,
                        ) {
                        }

                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                            onSurfaceDestroyed()
                        }
                    })
                }
                container.addView(
                    sv,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        Gravity.CENTER,
                    ),
                )
                container.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    (v as? FrameLayout)?.let { fl ->
                        (fl.getChildAt(0) as? SurfaceView)?.let { childSv ->
                            applyCenteredVideoLayout(fl, childSv, latestW, latestH)
                        }
                    }
                }
                container
            },
            update = { container ->
                val sv = container.getChildAt(0) as? SurfaceView ?: return@AndroidView
                sv.keepScreenOn = true
                // Trigger re-center immediately whenever video dimensions or rotationSeq change
                applyCenteredVideoLayout(container, sv, streamState.videoWidth, streamState.videoHeight)
            },
        )

        // Loading indicator before first rendered frame
        AnimatedVisibility(
            visible = streamState.phase != ReceiverPhase.STREAMING,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = PureBlack.copy(alpha = 0.78f),
                border = BorderStroke(1.dp, ReceiverBlue.copy(alpha = 0.45f)),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    CircularProgressIndicator(
                        color = LiveCyan,
                        modifier = Modifier.size(34.dp),
                        strokeWidth = 3.dp,
                    )
                    Text(
                        text = stringResource(
                            if (streamState.phase == ReceiverPhase.CONNECTING) {
                                R.string.receiver_connecting
                            } else {
                                R.string.receiver_waiting_frame
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onBackground,
                    )
                }
            }
        }

        // Overlay HUD (device badge + stats toggle + stats panel ALL hide/show together on tap!)
        val overlayPadding = if (isTv) 28.dp else 14.dp
        AnimatedVisibility(
            visible = controlsVisible,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(overlayPadding),
            ) {
                // Top-left device name + disconnect button
                Surface(
                    shape = CircleShape,
                    color = PureBlack.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
                    modifier = Modifier.align(Alignment.TopStart),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 14.dp, end = 4.dp),
                    ) {
                        PulsingDot(
                            color = if (streamState.phase == ReceiverPhase.STREAMING) LiveCyan else SignalAmber,
                            isPulsing = true,
                        )
                        Spacer(modifier = Modifier.size(8.dp))
                        Text(
                            text = streamState.hostName.ifBlank { streamState.hostIp },
                            fontFamily = JetBrainsMonoFontFamily,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                        )
                        IconButton(
                            onClick = onDisconnect,
                            modifier = Modifier
                                .tvFocusHighlight(
                                    accentColor = AlertCoral,
                                    shape = CircleShape,
                                    idleBorderWidth = 0.dp,
                                    focusedBorderWidth = 2.dp,
                                )
                                .testTag("receiver_disconnect_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = stringResource(R.string.cd_disconnect),
                                tint = AlertCoral,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }

                // Top-right stats button + collapsible stats panel (now hides/shows on tap with device badge!)
                Column(
                    modifier = Modifier.align(Alignment.TopEnd),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = PureBlack.copy(alpha = 0.72f),
                        border = BorderStroke(
                            1.dp,
                            if (showStats) LiveCyan.copy(alpha = 0.6f) else MaterialTheme.colorScheme.outline,
                        ),
                    ) {
                        IconButton(
                            onClick = onToggleStats,
                            modifier = Modifier
                                .tvFocusHighlight(
                                    accentColor = LiveCyan,
                                    shape = CircleShape,
                                    idleBorderWidth = 0.dp,
                                    focusedBorderWidth = 2.dp,
                                )
                                .testTag("receiver_stats_toggle_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.BarChart,
                                contentDescription = stringResource(R.string.cd_toggle_stats),
                                tint = if (showStats) LiveCyan else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                    }

                    AnimatedVisibility(
                        visible = showStats,
                        enter = fadeIn(),
                        exit = fadeOut(),
                    ) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = PureBlack.copy(alpha = 0.75f),
                            border = BorderStroke(1.dp, LiveCyan.copy(alpha = 0.35f)),
                            modifier = Modifier.testTag("receiver_stats_panel"),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                StatLine(
                                    label = "FPS",
                                    value = String.format(Locale.US, "%.0f", streamState.fps),
                                    color = LiveCyan,
                                )
                                StatLine(
                                    label = "HIZ",
                                    value = String.format(Locale.US, "%.1f Mbps", streamState.mbps),
                                    color = ReceiverBlue,
                                )
                                StatLine(
                                    label = "PING",
                                    value = if (streamState.pingMs > 0) "${streamState.pingMs} ms" else "—",
                                    color = when {
                                        streamState.pingMs <= 0 -> InkMuted
                                        streamState.pingMs < 20 -> LiveCyan
                                        streamState.pingMs < 50 -> SignalAmber
                                        else -> AlertCoral
                                    },
                                )
                                StatLine(
                                    label = "GECİKME",
                                    value = if (streamState.latencyMs > 0) "${streamState.latencyMs} ms" else "—",
                                    color = when {
                                        streamState.latencyMs <= 0 -> InkMuted
                                        streamState.latencyMs < 50 -> LiveCyan
                                        streamState.latencyMs < 100 -> SignalAmber
                                        else -> AlertCoral
                                    },
                                )
                                StatLine(
                                    label = "BOYUT",
                                    value = streamState.resolutionLabel,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (streamState.droppedFrames > 0) {
                                    StatLine(
                                        label = "ATILAN",
                                        value = streamState.droppedFrames.toString(),
                                        color = SignalAmber,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatLine(
    label: String,
    value: String,
    color: androidx.compose.ui.graphics.Color,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontFamily = JetBrainsMonoFontFamily,
            style = MaterialTheme.typography.labelSmall,
            color = InkMuted,
        )
        Text(
            text = value,
            fontFamily = JetBrainsMonoFontFamily,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.labelSmall,
            color = color,
        )
    }
}
