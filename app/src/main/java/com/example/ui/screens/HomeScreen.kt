package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.ConnectedTv
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.ui.components.StudioBackground
import com.example.ui.components.rememberIsTv
import com.example.ui.components.tvFocusHighlight
import com.example.ui.theme.LiveCyan
import com.example.ui.theme.ReceiverBlue

@Composable
fun HomeScreen(
    isSenderActive: Boolean,
    onSelectSender: () -> Unit,
    onSelectReceiver: () -> Unit,
) {
    val isTv = rememberIsTv()
    val receiverFocusRequester = remember { FocusRequester() }
    val senderFocusRequester = remember { FocusRequester() }

    LaunchedEffect(isTv) {
        if (isTv) {
            try {
                receiverFocusRequester.requestFocus()
            } catch (_: IllegalStateException) {
            }
        }
    }

    StudioBackground {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
            contentAlignment = Alignment.Center,
        ) {
            val useWideLayout = isTv || maxWidth >= 700.dp
            val hPad = if (isTv) 48.dp else 24.dp

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = if (useWideLayout) 920.dp else 560.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = hPad, vertical = 28.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    shadowElevation = 12.dp,
                    modifier = Modifier.size(if (useWideLayout) 78.dp else 88.dp),
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_mirror_launcher_1798392331431),
                        contentDescription = stringResource(R.string.app_name),
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = stringResource(R.string.app_name),
                    style = MaterialTheme.typography.displayLarge,
                    color = MaterialTheme.colorScheme.onBackground,
                    textAlign = TextAlign.Center,
                )

                Spacer(modifier = Modifier.height(if (useWideLayout) 36.dp else 40.dp))

                val receiverCard: @Composable (Modifier) -> Unit = { mod ->
                    ModeActionCard(
                        title = stringResource(R.string.home_btn_receiver_title),
                        icon = Icons.Rounded.ConnectedTv,
                        iconContentDesc = stringResource(R.string.cd_receiver_icon),
                        accentColor = ReceiverBlue,
                        badgeText = "ALICI",
                        onClick = onSelectReceiver,
                        modifier = mod
                            .focusRequester(receiverFocusRequester)
                            .testTag("home_receiver_button"),
                    )
                }

                val senderCard: @Composable (Modifier) -> Unit = { mod ->
                    ModeActionCard(
                        title = stringResource(R.string.home_btn_sender_title),
                        icon = Icons.Rounded.Cast,
                        iconContentDesc = stringResource(R.string.cd_sender_icon),
                        accentColor = LiveCyan,
                        badgeText = if (isSenderActive) "CANLI" else "GÖNDEREN",
                        onClick = onSelectSender,
                        modifier = mod
                            .focusRequester(senderFocusRequester)
                            .testTag("home_sender_button"),
                    )
                }

                if (useWideLayout) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp),
                    ) {
                        receiverCard(Modifier.weight(1f))
                        senderCard(Modifier.weight(1f))
                    }
                } else {
                    senderCard(Modifier.fillMaxWidth())
                    Spacer(modifier = Modifier.height(18.dp))
                    receiverCard(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ModeActionCard(
    title: String,
    icon: ImageVector,
    iconContentDesc: String,
    accentColor: Color,
    badgeText: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cardShape = RoundedCornerShape(24.dp)
    Surface(
        modifier = modifier
            .tvFocusHighlight(
                accentColor = accentColor,
                shape = cardShape,
                idleBorderColor = accentColor.copy(alpha = 0.42f),
                idleBorderWidth = 1.2.dp,
                focusedBorderWidth = 3.dp,
                focusedScale = 1.035f,
            )
            .clip(cardShape)
            .clickable(role = Role.Button, onClick = onClick),
        shape = cardShape,
        color = MaterialTheme.colorScheme.surface,
        shadowElevation = 6.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.14f),
                            Color.Transparent,
                        ),
                    ),
                )
                .padding(24.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(18.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Box(
                        modifier = Modifier
                            .size(58.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(accentColor.copy(alpha = 0.18f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = iconContentDesc,
                            tint = accentColor,
                            modifier = Modifier.size(30.dp),
                        )
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = accentColor.copy(alpha = 0.16f),
                        ) {
                            Text(
                                text = badgeText,
                                style = MaterialTheme.typography.labelSmall,
                                color = accentColor,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Text(
                    text = title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
}
