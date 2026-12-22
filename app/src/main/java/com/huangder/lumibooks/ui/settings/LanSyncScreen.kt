package com.huangder.lumibooks.ui.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.huangder.lumibooks.R
import com.huangder.lumibooks.data.sync.lan.LanPeer
import com.huangder.lumibooks.data.sync.lan.LanServerState
import com.huangder.lumibooks.data.sync.lan.LanSyncDirection
import com.huangder.lumibooks.data.sync.lan.LanSyncState
import com.huangder.lumibooks.ui.components.GroupedRowDivider
import com.huangder.lumibooks.ui.components.LiquidGlassButton
import com.huangder.lumibooks.ui.components.LumiSegmentedControl
import com.huangder.lumibooks.ui.components.LumiTextField
import com.huangder.lumibooks.ui.components.RequestLocalNetworkPermission
import com.huangder.lumibooks.ui.components.lumiGroupedSurface
import com.huangder.lumibooks.ui.icons.AppIcons
import com.huangder.lumibooks.ui.icons.ControlIcon
import com.huangder.lumibooks.ui.theme.AppColors
import com.huangder.lumibooks.ui.theme.AppRadius
import com.huangder.lumibooks.ui.theme.AppRoundedCornerShape
import com.huangder.lumibooks.ui.theme.AppSpace
import com.huangder.lumibooks.ui.theme.AppType
import java.util.Locale

internal const val LAN_SYNC_CATEGORY = "lan_sync"

@Composable
fun LanSyncDetail(
    viewModel: SettingsViewModel,
    requestLocalNetworkPermission: RequestLocalNetworkPermission
) {
    val context = LocalContext.current
    val uiState by viewModel.uiState.collectAsState()
    val serverState by viewModel.lanServerState.collectAsState()
    val syncState by viewModel.lanSyncState.collectAsState()
    val discoveredPeers by viewModel.lanDiscoveredPeers.collectAsState()
    val lastPeer by viewModel.lanLastPeer.collectAsState(initial = "")
    val webdavConfig = uiState.webdavConfig

    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    var endpointInput by rememberSaveable { mutableStateOf("") }
    var pinInput by rememberSaveable { mutableStateOf("") }
    var directionIndex by rememberSaveable { mutableIntStateOf(0) }
    var autoWebdavAfter by rememberSaveable { mutableStateOf(true) }
    var inputError by rememberSaveable { mutableStateOf("") }

    LaunchedEffect(lastPeer) {
        if (endpointInput.isBlank() && lastPeer.isNotBlank()) {
            endpointInput = lastPeer
        }
    }

    DisposableEffect(selectedTab) {
        if (selectedTab == 1) {
            viewModel.startLanDiscovery()
        }
        onDispose {
            if (selectedTab == 1) {
                viewModel.stopLanDiscovery()
            }
        }
    }

    val directions = listOf(
        LanSyncDirection.BIDIRECTIONAL,
        LanSyncDirection.PULL_ONLY,
        LanSyncDirection.PUSH_ONLY
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpace.page, vertical = AppSpace.sm),
        verticalArrangement = Arrangement.spacedBy(AppSpace.md)
    ) {
        // Intro & hybrid recommendation banner
        LanSectionCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = AppIcons.ArrowsLeftRight,
                    contentDescription = null,
                    tint = AppColors.Accent,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(AppSpace.sm))
                Text(
                    text = stringResource(R.string.title_lan_sync),
                    fontSize = AppType.Body,
                    fontWeight = FontWeight.SemiBold,
                    color = AppColors.TextPrimary
                )
            }
            Text(
                text = stringResource(R.string.lan_sync_subtitle),
                fontSize = AppType.Caption,
                color = AppColors.TextSecondary
            )
            if (webdavConfig.enabled) {
                GroupedRowDivider(startInset = 0.dp)
                if (webdavConfig.isHybridLightweightMode) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = AppIcons.CheckCircle,
                            contentDescription = null,
                            tint = AppColors.Accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(AppSpace.xs))
                        Text(
                            text = stringResource(R.string.webdav_hybrid_active_badge),
                            fontSize = AppType.Caption,
                            color = AppColors.Accent
                        )
                    }
                } else {
                    LanOutlineActionButton(
                        label = stringResource(R.string.webdav_hybrid_apply_button),
                        icon = AppIcons.Cloud,
                        onClick = { viewModel.applyHybridWebdavProfile() }
                    )
                }
            }
        }

        // Mode selector: Share This Device vs Connect & Sync
        LumiSegmentedControl(
            labels = listOf(
                stringResource(R.string.lan_sync_tab_host),
                stringResource(R.string.lan_sync_tab_connect)
            ),
            selectedIndex = selectedTab,
            onSelect = { selectedTab = it }
        )

        if (selectedTab == 0) {
            LanHostPanel(
                serverState = serverState,
                onStart = {
                    requestLocalNetworkPermission(
                        "http://192.168.1.1",
                        { viewModel.startLanServer() },
                        viewModel::showWebdavLocalNetworkPermissionRequired
                    )
                },
                onStop = viewModel::stopLanServer,
                onRegeneratePin = viewModel::regenerateLanPin,
                onCopyAddress = { addr ->
                    copyToClipboard(context, addr)
                    Toast.makeText(
                        context,
                        context.getString(R.string.lan_sync_host_copied, addr),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            )
        } else {
            LanConnectPanel(
                peers = discoveredPeers,
                endpointInput = endpointInput,
                onEndpointChange = { endpointInput = it; inputError = "" },
                pinInput = pinInput,
                onPinChange = { pinInput = it.filter(Char::isDigit).take(6); inputError = "" },
                directionIndex = directionIndex,
                onDirectionChange = { directionIndex = it },
                webdavEnabled = webdavConfig.enabled,
                autoWebdavAfter = autoWebdavAfter,
                onAutoWebdavChange = { autoWebdavAfter = it },
                syncState = syncState,
                inputError = inputError,
                onRescan = viewModel::startLanDiscovery,
                onSelectPeer = { peer ->
                    endpointInput = peer.endpoint
                    inputError = ""
                },
                onStartSync = {
                    val parsed = parseLanEndpoint(endpointInput)
                    if (parsed == null) {
                        inputError = context.getString(R.string.lan_sync_invalid_endpoint)
                        return@LanConnectPanel
                    }
                    if (pinInput.length < 4) {
                        inputError = context.getString(R.string.lan_sync_invalid_pin)
                        return@LanConnectPanel
                    }
                    inputError = ""
                    val (host, port) = parsed
                    requestLocalNetworkPermission(
                        "http://$host:$port",
                        {
                            viewModel.startLanSync(
                                host = host,
                                port = port,
                                pin = pinInput,
                                direction = directions[directionIndex],
                                triggerWebdavAfter = autoWebdavAfter
                            )
                        },
                        viewModel::showWebdavLocalNetworkPermissionRequired
                    )
                },
                onCancelSync = viewModel::cancelLanSync
            )
        }

        Spacer(Modifier.height(32.dp))
    }
}

@Composable
private fun LanHostPanel(
    serverState: LanServerState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRegeneratePin: () -> Unit,
    onCopyAddress: (String) -> Unit
) {
    LanSectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = AppIcons.DeviceMobile,
                contentDescription = null,
                tint = if (serverState is LanServerState.Running) AppColors.Accent else AppColors.TextSecondary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(AppSpace.sm))
            Text(
                text = stringResource(R.string.lan_sync_host_title),
                fontSize = AppType.Body,
                fontWeight = FontWeight.Medium,
                color = AppColors.TextPrimary,
                modifier = Modifier.weight(1f)
            )
            if (serverState is LanServerState.Starting) {
                CircularProgressIndicator(
                    color = AppColors.Accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(18.dp)
                )
            }
        }

        when (serverState) {
            LanServerState.Stopped -> {
                Text(
                    text = stringResource(R.string.lan_sync_host_stopped),
                    fontSize = AppType.Caption,
                    color = AppColors.TextSecondary
                )
            }
            LanServerState.Starting -> {
                Text(
                    text = stringResource(R.string.lan_sync_host_starting),
                    fontSize = AppType.Caption,
                    color = AppColors.TextSecondary
                )
            }
            is LanServerState.Error -> {
                Text(
                    text = serverState.message,
                    fontSize = AppType.Caption,
                    color = MaterialTheme.colorScheme.error
                )
            }
            is LanServerState.Running -> {
                Text(
                    text = stringResource(R.string.lan_sync_host_running, serverState.localBookCount),
                    fontSize = AppType.Caption,
                    color = AppColors.Accent
                )
                GroupedRowDivider(startInset = 0.dp)
                Text(
                    text = stringResource(R.string.lan_sync_host_pin_label),
                    fontSize = AppType.Caption,
                    color = AppColors.TextSecondary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = serverState.pin.chunked(3).joinToString(" "),
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        color = AppColors.Accent,
                        letterSpacing = 3.sp
                    )
                    LanOutlineActionButton(
                        label = stringResource(R.string.lan_sync_host_pin_refresh),
                        icon = AppIcons.ArrowClockwise,
                        onClick = onRegeneratePin
                    )
                }

                GroupedRowDivider(startInset = 0.dp)
                Text(
                    text = stringResource(R.string.lan_sync_host_address_label),
                    fontSize = AppType.Caption,
                    color = AppColors.TextSecondary
                )
                if (serverState.addresses.isEmpty()) {
                    Text(
                        text = stringResource(R.string.lan_sync_host_no_wifi),
                        fontSize = AppType.Caption,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    serverState.addresses.forEach { ip ->
                        val endpoint = "$ip:${serverState.port}"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(AppRoundedCornerShape(AppRadius.sm))
                                .background(AppColors.BgGray)
                                .clickable { onCopyAddress(endpoint) }
                                .padding(horizontal = AppSpace.md, vertical = AppSpace.sm),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = endpoint,
                                fontSize = AppType.BodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = AppColors.TextPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = AppIcons.Link,
                                contentDescription = null,
                                tint = AppColors.TextSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                serverState.connectedPeerName?.let { peer ->
                    Text(
                        text = stringResource(R.string.lan_sync_host_connected_peer, peer),
                        fontSize = AppType.Caption,
                        color = AppColors.TextSecondary
                    )
                }
                serverState.transferStatus?.let { status ->
                    Text(
                        text = status,
                        fontSize = AppType.Caption,
                        color = AppColors.Accent
                    )
                }
            }
        }
    }

    val isRunning = serverState is LanServerState.Running
    LiquidGlassButton(
        onClick = if (isRunning) onStop else onStart,
        enabled = serverState !is LanServerState.Starting,
        tintedColor = if (isRunning) AppColors.Destructive else AppColors.Accent,
        shape = AppRoundedCornerShape(25.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
    ) {
        Text(
            text = stringResource(if (isRunning) R.string.lan_sync_host_stop else R.string.lan_sync_host_start),
            fontSize = AppType.BodySmall,
            fontWeight = FontWeight.SemiBold,
            color = Color.White
        )
    }
}

@Composable
private fun LanConnectPanel(
    peers: List<LanPeer>,
    endpointInput: String,
    onEndpointChange: (String) -> Unit,
    pinInput: String,
    onPinChange: (String) -> Unit,
    directionIndex: Int,
    onDirectionChange: (Int) -> Unit,
    webdavEnabled: Boolean,
    autoWebdavAfter: Boolean,
    onAutoWebdavChange: (Boolean) -> Unit,
    syncState: LanSyncState,
    inputError: String,
    onRescan: () -> Unit,
    onSelectPeer: (LanPeer) -> Unit,
    onStartSync: () -> Unit,
    onCancelSync: () -> Unit
) {
    // Discovered devices card
    LanSectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = stringResource(R.string.lan_sync_discovered_title),
                fontSize = AppType.BodySmall,
                fontWeight = FontWeight.SemiBold,
                color = AppColors.TextPrimary
            )
            Text(
                text = stringResource(R.string.lan_sync_rescan),
                fontSize = AppType.Caption,
                color = AppColors.Accent,
                modifier = Modifier
                    .clickable(onClick = onRescan)
                    .padding(horizontal = AppSpace.xs, vertical = 2.dp)
            )
        }
        if (peers.isEmpty()) {
            Text(
                text = stringResource(R.string.lan_sync_discovered_empty),
                fontSize = AppType.Caption,
                color = AppColors.TextSecondary
            )
        } else {
            peers.forEachIndexed { index, peer ->
                if (index > 0) GroupedRowDivider(startInset = 0.dp)
                val selected = endpointInput.trim() == peer.endpoint
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(AppRoundedCornerShape(AppRadius.sm))
                        .background(if (selected) AppColors.Accent.copy(alpha = 0.12f) else Color.Transparent)
                        .clickable { onSelectPeer(peer) }
                        .padding(horizontal = AppSpace.sm, vertical = AppSpace.sm),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = AppIcons.DeviceMobile,
                        contentDescription = null,
                        tint = if (selected) AppColors.Accent else AppColors.TextSecondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(AppSpace.sm))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = peer.deviceName,
                            fontSize = AppType.BodySmall,
                            fontWeight = FontWeight.Medium,
                            color = AppColors.TextPrimary
                        )
                        Text(
                            text = peer.endpoint,
                            fontSize = AppType.Caption,
                            fontFamily = FontFamily.Monospace,
                            color = AppColors.TextSecondary
                        )
                    }
                    if (selected) {
                        Icon(
                            imageVector = AppIcons.CheckCircle,
                            contentDescription = null,
                            tint = AppColors.Accent,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }

    // Connection & direction settings
    LanSectionCard {
        Text(
            text = stringResource(R.string.lan_sync_direction_label),
            fontSize = AppType.BodySmall,
            color = AppColors.TextSecondary
        )
        LumiSegmentedControl(
            labels = listOf(
                stringResource(R.string.lan_sync_direction_bidirectional),
                stringResource(R.string.lan_sync_direction_pull),
                stringResource(R.string.lan_sync_direction_push)
            ),
            selectedIndex = directionIndex,
            onSelect = onDirectionChange
        )

        Spacer(Modifier.height(AppSpace.xs))
        LumiTextField(
            value = endpointInput,
            onValueChange = onEndpointChange,
            label = { Text(stringResource(R.string.lan_sync_endpoint_label)) },
            placeholder = { Text(stringResource(R.string.lan_sync_endpoint_hint)) },
            singleLine = true,
            shape = AppRoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )
        LumiTextField(
            value = pinInput,
            onValueChange = onPinChange,
            label = { Text(stringResource(R.string.lan_sync_pin_input_label)) },
            placeholder = { Text(stringResource(R.string.lan_sync_pin_input_hint)) },
            singleLine = true,
            shape = AppRoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth()
        )

        if (webdavEnabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .toggleable(
                        value = autoWebdavAfter,
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        role = Role.Checkbox,
                        onValueChange = onAutoWebdavChange
                    )
                    .padding(vertical = AppSpace.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(22.dp)
                        .clip(CircleShape)
                        .background(if (autoWebdavAfter) AppColors.Accent else Color.Transparent)
                        .then(
                            if (autoWebdavAfter) Modifier else Modifier.border(
                                width = 1.5.dp,
                                color = AppColors.TextSecondary,
                                shape = CircleShape
                            )
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    if (autoWebdavAfter) {
                        Icon(
                            imageVector = AppIcons.Check,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                Spacer(Modifier.width(AppSpace.md))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.lan_sync_auto_webdav_title),
                        fontSize = AppType.BodySmall,
                        color = AppColors.TextPrimary
                    )
                    Text(
                        text = stringResource(R.string.lan_sync_auto_webdav_desc),
                        fontSize = AppType.Caption,
                        color = AppColors.TextSecondary
                    )
                }
            }
        }

        if (inputError.isNotBlank()) {
            Text(
                text = inputError,
                fontSize = AppType.Caption,
                color = MaterialTheme.colorScheme.error
            )
        }
    }

    // Live sync status / result
    when (syncState) {
        LanSyncState.Idle -> Unit
        LanSyncState.Connecting -> {
            LanSectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        color = AppColors.Accent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(AppSpace.sm))
                    Text(
                        text = stringResource(R.string.lan_sync_connecting),
                        fontSize = AppType.BodySmall,
                        color = AppColors.TextSecondary
                    )
                }
            }
        }
        is LanSyncState.Running -> {
            LanSectionCard {
                Text(
                    text = stringResource(
                        R.string.lan_sync_progress,
                        syncState.currentTitle,
                        syncState.done,
                        syncState.total,
                        formatLanBytes(syncState.bytesTransferred)
                    ),
                    fontSize = AppType.Caption,
                    color = AppColors.TextPrimary
                )
                val fraction = syncState.fraction
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        color = AppColors.Accent,
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(
                        color = AppColors.Accent,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
        is LanSyncState.Succeeded -> {
            LanSectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = AppIcons.CheckCircle,
                        contentDescription = null,
                        tint = AppColors.Accent,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(AppSpace.sm))
                    Text(
                        text = syncState.summary,
                        fontSize = AppType.Caption,
                        color = AppColors.TextPrimary
                    )
                }
            }
        }
        is LanSyncState.Failed -> {
            LanSectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = AppIcons.Warning,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(AppSpace.sm))
                    Text(
                        text = syncState.message,
                        fontSize = AppType.Caption,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }

    val isActive = syncState is LanSyncState.Connecting || syncState is LanSyncState.Running
    LiquidGlassButton(
        onClick = if (isActive) onCancelSync else onStartSync,
        tintedColor = if (isActive) AppColors.Destructive else AppColors.Accent,
        shape = AppRoundedCornerShape(25.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 50.dp)
    ) {
        Text(
            text = stringResource(if (isActive) R.string.lan_sync_cancel_button else R.string.lan_sync_start_button),
            fontSize = AppType.BodySmall,
            fontWeight = FontWeight.SemiBold,
            color = Color.White
        )
    }
}

@Composable
private fun LanSectionCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .lumiGroupedSurface()
            .padding(AppSpace.md),
        verticalArrangement = Arrangement.spacedBy(AppSpace.sm),
        content = content
    )
}

@Composable
private fun LanOutlineActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(AppRoundedCornerShape(AppRadius.sm))
            .background(AppColors.Accent.copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(horizontal = AppSpace.md, vertical = AppSpace.xs + 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        ControlIcon(
            imageVector = icon,
            contentDescription = null,
            tint = AppColors.Accent,
            modifier = Modifier.size(16.dp)
        )
        Spacer(Modifier.width(AppSpace.xs))
        Text(
            text = label,
            fontSize = AppType.Caption,
            fontWeight = FontWeight.Medium,
            color = AppColors.Accent
        )
    }
}

internal fun parseLanEndpoint(raw: String): Pair<String, Int>? {
    val cleaned = raw.trim()
        .removePrefix("http://")
        .removePrefix("https://")
        .substringBefore('/')
        .trim()
    if (cleaned.isBlank()) return null
    val colon = cleaned.lastIndexOf(':')
    if (colon <= 0 || colon == cleaned.lastIndex) return null
    val host = cleaned.substring(0, colon).trim().removePrefix("[").removeSuffix("]")
    val port = cleaned.substring(colon + 1).trim().toIntOrNull() ?: return null
    if (host.isBlank() || port !in 1..65535) return null
    return host to port
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("LumiBooks LAN", text))
}

private fun formatLanBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "%.1f KB".format(Locale.US, bytes / 1024.0)
    else -> "$bytes B"
}
