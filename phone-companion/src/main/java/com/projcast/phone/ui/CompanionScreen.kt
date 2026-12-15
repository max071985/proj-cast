package com.projcast.phone.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Cast
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Forward10
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Replay10
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Tv
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import com.projcast.phone.data.ConfigPayload
import com.projcast.phone.data.ConnectionStatus
import com.projcast.phone.data.PhoneReleaseUpdater
import com.projcast.phone.data.PhoneUpdateCheckResult
import com.projcast.phone.data.PlaybackState
import com.projcast.phone.data.ProjectorClient
import com.projcast.phone.data.ProjectorTls
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CompanionScreen(client: ProjectorClient) {
    val projectorIp by client.projectorIp.collectAsState()
    val connStatus by client.connectionStatus.collectAsState()
    val pairingRequired by client.pairingRequired.collectAsState()
    val pendingCertFingerprint by client.pendingCertFingerprint.collectAsState()
    val pendingCertIp by client.pendingCertIp.collectAsState()
    val pendingPairPayload by client.pendingPairPayload.collectAsState()
    val isPairing by client.isPairing.collectAsState()
    val pendingShareTarget by client.pendingShareTarget.collectAsState()
    val state by client.playbackState.collectAsState()
    val volumePercent by client.uiVolumePercent.collectAsState()
    val favorites by client.favorites.collectAsState()
    val config by client.config.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val context = LocalContext.current
    val appVersionLabel = remember(context) {
        val pkgInfo = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    context.packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0)
            }
        }.getOrNull()
        val ver = pkgInfo?.versionName ?: "?"
        val code = pkgInfo?.let { PackageInfoCompat.getLongVersionCode(it) } ?: 0L
        "v$ver ($code)"
    }
    var showSettingsSheet by remember { mutableStateOf(false) }
    var showAddFavoriteDialog by remember { mutableStateOf(false) }
    var showQrScanner by remember { mutableStateOf(false) }
    var showPowerOffConfirmDialog by remember { mutableStateOf(false) }
    var streamInput by remember { mutableStateOf("") }
    var updateBusyLabel by remember { mutableStateOf<String?>(null) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            showQrScanner = true
        } else {
            coroutineScope.launch {
                snackbarHostState.showSnackbar(
                    "Camera permission is required to scan the QR code — or enter the pairing code manually."
                )
            }
        }
    }

    fun openQrScanner() {
        val granted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            showQrScanner = true
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    fun triggerAppUpdateCheck() {
        if (updateBusyLabel != null) return
        coroutineScope.launch {
            updateBusyLabel = "Checking..."
            try {
                when (val res = PhoneReleaseUpdater.checkLatestRelease(context)) {
                    is PhoneUpdateCheckResult.UpToDate -> {
                        snackbarHostState.showSnackbar("Already up to date (${res.currentVersion})")
                    }
                    is PhoneUpdateCheckResult.Error -> {
                        snackbarHostState.showSnackbar("Update check failed: ${res.message}")
                    }
                    is PhoneUpdateCheckResult.UpdateAvailable -> {
                        if (!context.packageManager.canRequestPackageInstalls()) {
                            PhoneReleaseUpdater.openUnknownAppSourcesSettings(context)
                            snackbarHostState.showSnackbar(
                                "Update ${res.latestTag} found — allow Install unknown apps, then tap Check for Updates again"
                            )
                        } else {
                            updateBusyLabel = "Downloading..."
                            val dl = PhoneReleaseUpdater.downloadAndVerifyUpdate(context, res)
                            if (dl.success && dl.file != null) {
                                snackbarHostState.showSnackbar("Installing ${res.latestTag}...")
                                PhoneReleaseUpdater.triggerInstall(context, dl.file)
                            } else {
                                snackbarHostState.showSnackbar(
                                    "Update failed: ${dl.error ?: "Unknown error"}"
                                )
                            }
                        }
                    }
                }
            } finally {
                updateBusyLabel = null
            }
        }
    }

    LaunchedEffect(Unit) {
        client.snackbarMessage.collect { msg ->
            snackbarHostState.showSnackbar(msg)
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "ProjCast",
                            fontWeight = FontWeight.Bold
                        )
                        ConnectionPill(
                            status = connStatus,
                            ip = projectorIp,
                            onClick = {
                                if (connStatus == ConnectionStatus.OFFLINE) {
                                    client.discoverAndConnect()
                                } else {
                                    showSettingsSheet = true
                                }
                            }
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { showSettingsSheet = true }) {
                        Icon(Icons.Rounded.Settings, contentDescription = "Settings")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                if (pairingRequired) {
                    PairingOnboardingScreen(
                        projectorIp = projectorIp,
                        connStatus = connStatus,
                        certFingerprint = pendingCertFingerprint,
                        certIp = pendingCertIp,
                        isPairing = isPairing,
                        updateBusyLabel = updateBusyLabel,
                        onScanQr = { openQrScanner() },
                        onScanLan = { client.discoverAndConnect() },
                        onPairManual = { ip, pin -> client.pairWithIpAndPin(ip, pin) },
                        onCheckForUpdates = { triggerAppUpdateCheck() }
                    )
                } else {
                    if (state.autoOffRemainingSeconds > 0 || state.autoOffPoweringOff) {
                        AutoOffCountdownBanner(
                            remainingSeconds = state.autoOffRemainingSeconds,
                            totalSeconds = state.autoOffTotalSeconds,
                            reason = state.autoOffReason,
                            isPoweringOff = state.autoOffPoweringOff,
                            onCancel = { client.sendControl("cancel_auto_off") }
                        )
                    }

                    NowPlayingCard(
                        state = state,
                        volumePercent = volumePercent,
                        connected = connStatus == ConnectionStatus.CONNECTED,
                        onControl = { action, value -> client.sendControl(action, value) },
                        onVolumeDrag = { client.onVolumeDrag(it) },
                        onVolumeCommit = { client.onVolumeCommit(it) }
                    )

                    ProjectorPowerCard(
                        state = state,
                        connected = connStatus == ConnectionStatus.CONNECTED,
                        onToggleAutoOff = { enabled ->
                            client.sendControl("auto_off", if (enabled) 1L else 0L)
                        },
                        onSelectGraceSeconds = { sec ->
                            client.sendControl("auto_off_grace", sec.toLong())
                        },
                        onRequestManualPowerOff = {
                            if (!state.autoOffReady) {
                                coroutineScope.launch {
                                    snackbarHostState.showSnackbar(
                                        "Enable 'ProjCast Power Control' in TV Accessibility settings first"
                                    )
                                }
                            } else {
                                showPowerOffConfirmDialog = true
                            }
                        }
                    )

                    CastStreamCard(
                        input = streamInput,
                        onInputChange = { streamInput = it },
                        onCast = {
                            if (streamInput.isNotBlank()) {
                                client.queueOrPlay(streamInput)
                                streamInput = ""
                            }
                        }
                    )

                    FavoritesCard(
                        favorites = favorites,
                        onPlayFavorite = { channel -> client.queueOrPlay("twitch:$channel") },
                        onRemoveFavorite = { channel -> client.removeFavorite(channel) },
                        onOpenAddDialog = { showAddFavoriteDialog = true }
                    )
                }

                Spacer(modifier = Modifier.height(24.dp))
            }

            Text(
                text = appVersionLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }

    if (showAddFavoriteDialog) {
        AddFavoriteDialog(
            onDismiss = { showAddFavoriteDialog = false },
            onAdd = { channel ->
                client.addFavorite(channel)
                showAddFavoriteDialog = false
            }
        )
    }

    if (pendingShareTarget != null) {
        val rawTarget = pendingShareTarget.orEmpty()
        val parsedHost = rawTarget.toHttpUrlOrNull()?.host
            ?: runCatching { java.net.URI(rawTarget).host }.getOrNull()
        AlertDialog(
            onDismissRequest = { client.dismissSharedTarget() },
            title = { Text("Cast to Projector?") },
            text = {
                val hostLine = if (!parsedHost.isNullOrBlank()) "Host: $parsedHost\n" else ""
                Text(
                    "Send to ${projectorIp ?: "projector"}:\n$hostLine$rawTarget",
                    maxLines = 5,
                    overflow = TextOverflow.Ellipsis
                )
            },
            confirmButton = {
                Button(onClick = { client.confirmSharedTarget() }) {
                    Text("Cast")
                }
            },
            dismissButton = {
                TextButton(onClick = { client.dismissSharedTarget() }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (pendingPairPayload != null) {
        val payload = pendingPairPayload!!
        val fpText = payload.certFingerprint?.let { ProjectorTls.formatShortFingerprint(it) }
            ?: "Unpinned (TOFU on connect)"
        val replaceNote = if (!pairingRequired) "\nThis will replace your currently paired projector." else ""
        AlertDialog(
            onDismissRequest = { client.dismissExternalPairPayload() },
            title = { Text("Pair with Projector?") },
            text = {
                Text(
                    "An external link requested pairing with:\n" +
                        "IP: ${payload.ip}:${payload.port}\n" +
                        "SPKI: $fpText$replaceNote"
                )
            },
            confirmButton = {
                Button(onClick = { client.confirmExternalPairPayload() }) {
                    Text("Pair")
                }
            },
            dismissButton = {
                TextButton(onClick = { client.dismissExternalPairPayload() }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showQrScanner) {
        QrScannerOverlay(
            onDismiss = { showQrScanner = false },
            onQrScanned = { payload ->
                showQrScanner = false
                client.pairWithQr(payload)
            }
        )
    }

    if (showPowerOffConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showPowerOffConfirmDialog = false },
            title = { Text("Turn Off Projector?") },
            text = {
                Text(
                    "This will shut down the projector completely. You will need the projector remote or physical power button to turn it back on."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showPowerOffConfirmDialog = false
                        client.sendControl("power_off")
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Power Off")
                }
            },
            dismissButton = {
                TextButton(onClick = { showPowerOffConfirmDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showSettingsSheet) {
        SettingsBottomSheet(
            currentIp = projectorIp.orEmpty(),
            pairingRequired = pairingRequired,
            config = config,
            appVersionLabel = appVersionLabel,
            updateBusyLabel = updateBusyLabel,
            onDismiss = { showSettingsSheet = false },
            onScanQr = {
                showSettingsSheet = false
                openQrScanner()
            },
            onScanLan = {
                client.discoverAndConnect()
                showSettingsSheet = false
            },
            onConnectManualIp = { ip ->
                client.setManualIp(ip)
            },
            onPairWithPin = { pin ->
                client.pairWithPin(pin)
            },
            onUnpair = {
                client.unpair()
            },
            onCheckForUpdates = { triggerAppUpdateCheck() },
            onSaveConfig = { updated ->
                client.saveConfig(updated)
            }
        )
    }
}

@Composable
private fun ConnectionPill(
    status: ConnectionStatus,
    ip: String?,
    onClick: () -> Unit
) {
    val (dotColor, label) = when (status) {
        ConnectionStatus.CONNECTED -> Color(0xFF22C55E) to (ip ?: "Connected")
        ConnectionStatus.SEARCHING -> Color(0xFFF59E0B) to "Searching..."
        ConnectionStatus.OFFLINE -> Color(0xFFEF4444) to "Offline · Tap"
    }

    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier
            .clip(CircleShape)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (status == ConnectionStatus.SEARCHING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(10.dp),
                    strokeWidth = 2.dp,
                    color = dotColor
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
            }
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
        }
    }
}

@Composable
private fun NowPlayingCard(
    state: PlaybackState,
    volumePercent: Int,
    connected: Boolean,
    onControl: (String, Long?) -> Unit,
    onVolumeDrag: (Int) -> Unit,
    onVolumeCommit: (Int) -> Unit
) {
    val isIdle = state.status == PlaybackState.STATUS_IDLE
    var isDraggingVol by remember { mutableStateOf(false) }
    var dragVolFloat by remember { mutableFloatStateOf(volumePercent.toFloat()) }
    val displayedVolFloat = if (isDraggingVol) dragVolFloat else volumePercent.toFloat()

    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (isIdle) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                        modifier = Modifier.size(44.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Rounded.Tv,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                        }
                    }
                    Column {
                        Text(
                            text = if (connected) "Projector Ready" else "Waiting for Projector",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = "Pick a Twitch channel below or Share from the Twitch app",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (state.isLive) {
                            Surface(
                                shape = CircleShape,
                                color = Color(0xFFDC2626)
                            ) {
                                Text(
                                    text = "LIVE",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.surfaceContainerHigh
                        ) {
                            Text(
                                text = state.status,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            )
                        }
                    }

                    FilterChip(
                        selected = true,
                        onClick = {
                            val next = if (state.maxHeight <= 720) 1080L else 720L
                            onControl("quality", next)
                        },
                        label = { Text("${state.maxHeight}p") }
                    )
                }

                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = state.title.ifBlank { "Playing Stream" },
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (state.subtitle.isNotBlank()) {
                        Text(
                            text = state.subtitle,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                if (!state.error.isNullOrBlank()) {
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = state.error,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                if (!state.isLive && state.durationMs > 0L) {
                    var seekSlider by remember(state.positionMs) {
                        mutableFloatStateOf(state.positionMs.toFloat())
                    }
                    var isSeeking by remember { mutableStateOf(false) }

                    Column {
                        Slider(
                            value = if (isSeeking) seekSlider else state.positionMs.toFloat(),
                            onValueChange = {
                                isSeeking = true
                                seekSlider = it
                            },
                            onValueChangeFinished = {
                                isSeeking = false
                                onControl("seek", seekSlider.toLong())
                            },
                            valueRange = 0f..state.durationMs.toFloat().coerceAtLeast(1f)
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = formatDuration(
                                    if (isSeeking) seekSlider.toLong() else state.positionMs
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = formatDuration(state.durationMs),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.isLive) {
                        FilledTonalIconButton(
                            onClick = { onControl("refresh", null) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Refresh Stream")
                        }
                    } else {
                        FilledTonalIconButton(
                            onClick = { onControl("seek_by", -10_000L) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Rounded.Replay10, contentDescription = "Back 10s")
                        }
                    }

                    FilledIconButton(
                        onClick = { onControl("toggle", null) },
                        modifier = Modifier.size(62.dp)
                    ) {
                        Icon(
                            imageVector = if (state.status == PlaybackState.STATUS_PLAYING) {
                                Icons.Rounded.Pause
                            } else {
                                Icons.Rounded.PlayArrow
                            },
                            contentDescription = "Play or Pause",
                            modifier = Modifier.size(32.dp)
                        )
                    }

                    if (state.isLive) {
                        FilledTonalIconButton(
                            onClick = { onControl("live", null) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Rounded.LiveTv, contentDescription = "Jump to Live")
                        }
                    } else {
                        FilledTonalIconButton(
                            onClick = { onControl("seek_by", 10_000L) },
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.Rounded.Forward10, contentDescription = "Forward 10s")
                        }
                    }

                    FilledTonalIconButton(
                        onClick = { onControl("stop", null) },
                        colors = IconButtonDefaults.filledTonalIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.18f),
                            contentColor = MaterialTheme.colorScheme.error
                        ),
                        modifier = Modifier.size(48.dp)
                    ) {
                        Icon(Icons.Rounded.Stop, contentDescription = "Stop")
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    Icons.AutoMirrored.Rounded.VolumeUp,
                    contentDescription = "Projector Volume",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Slider(
                    value = displayedVolFloat,
                    onValueChange = { next ->
                        isDraggingVol = true
                        dragVolFloat = next
                        onVolumeDrag(next.roundToInt())
                    },
                    onValueChangeFinished = {
                        val committed = dragVolFloat.roundToInt()
                        isDraggingVol = false
                        onVolumeCommit(committed)
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${displayedVolFloat.roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.width(40.dp)
                )
            }
        }
    }
}

@Composable
private fun CastStreamCard(
    input: String,
    onInputChange: (String) -> Unit,
    onCast: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    val focusManager = LocalFocusManager.current

    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Cast Twitch or Stream URL",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )

            OutlinedTextField(
                value = input,
                onValueChange = onInputChange,
                singleLine = true,
                placeholder = { Text("Channel name, twitch.tv/..., or .m3u8 URL") },
                trailingIcon = {
                    Row {
                        if (input.isNotEmpty()) {
                            IconButton(onClick = { onInputChange("") }) {
                                Icon(Icons.Rounded.Close, contentDescription = "Clear")
                            }
                        } else {
                            IconButton(onClick = {
                                val clip = clipboard.getText()?.text?.trim().orEmpty()
                                if (clip.isNotEmpty()) onInputChange(clip)
                            }) {
                                Icon(Icons.Rounded.ContentPaste, contentDescription = "Paste")
                            }
                        }
                    }
                },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    focusManager.clearFocus()
                    onCast()
                }),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = {
                    focusManager.clearFocus()
                    onCast()
                },
                enabled = input.isNotBlank(),
                shape = RoundedCornerShape(14.dp),
                contentPadding = PaddingValues(vertical = 14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.Cast, contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text("Cast to Projector", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FavoritesCard(
    favorites: List<String>,
    onPlayFavorite: (String) -> Unit,
    onRemoveFavorite: (String) -> Unit,
    onOpenAddDialog: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Favorite Twitch Channels",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                FilledTonalButton(
                    onClick = onOpenAddDialog,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Add")
                }
            }

            if (favorites.isEmpty()) {
                Text(
                    text = "Save your go-to Twitch streamers for 1-tap casting.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    for (channel in favorites) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.65f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onPlayFavorite(channel) }
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
                            ) {
                                Text(
                                    text = channel,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                IconButton(
                                    onClick = { onRemoveFavorite(channel) },
                                    modifier = Modifier.size(30.dp)
                                ) {
                                    Icon(
                                        Icons.Rounded.Close,
                                        contentDescription = "Remove $channel",
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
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
private fun AddFavoriteDialog(
    onDismiss: () -> Unit,
    onAdd: (String) -> Unit
) {
    var channelText by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add Favorite Channel") },
        text = {
            OutlinedTextField(
                value = channelText,
                onValueChange = { channelText = it },
                singleLine = true,
                placeholder = { Text("Twitch username or URL (e.g. shroud)") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = {
                    if (channelText.isNotBlank()) onAdd(channelText)
                }),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(
                onClick = { onAdd(channelText) },
                enabled = channelText.isNotBlank()
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun PairingOnboardingScreen(
    projectorIp: String?,
    connStatus: ConnectionStatus,
    certFingerprint: String?,
    certIp: String?,
    isPairing: Boolean,
    updateBusyLabel: String?,
    onScanQr: () -> Unit,
    onScanLan: () -> Unit,
    onPairManual: (String, String) -> Unit,
    onCheckForUpdates: () -> Unit
) {
    var ipText by remember(projectorIp) { mutableStateOf(projectorIp.orEmpty()) }
    var pinText by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            modifier = Modifier.size(64.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = Icons.Rounded.Tv,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.size(34.dp)
                )
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 12.dp)
        ) {
            Text(
                text = "Connect to Your Projector",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Open ProjCast on your projector, then scan its QR code or enter the pairing code below.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        // Primary Card: In-App QR Scanner
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onScanQr,
                    enabled = !isPairing,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(vertical = 15.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    if (isPairing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Pairing...", fontWeight = FontWeight.SemiBold)
                    } else {
                        Icon(
                            imageVector = Icons.Rounded.QrCodeScanner,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text("Scan Projector QR Code", fontWeight = FontWeight.SemiBold)
                    }
                }
                Text(
                    text = "Pairs directly inside this app over encrypted LAN — no browser needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Secondary Card: Discovery Status & Manual Pairing
        Card(
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainer
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        when {
                            connStatus == ConnectionStatus.SEARCHING -> {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(14.dp),
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    text = "Searching local Wi-Fi for projector...",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                            !projectorIp.isNullOrBlank() -> {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFF22C55E))
                                )
                                Text(
                                    text = "Found projector at $projectorIp",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                            else -> {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(Color(0xFFF59E0B))
                                )
                                Text(
                                    text = "Projector not found automatically",
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }

                    if (connStatus != ConnectionStatus.SEARCHING) {
                        FilledTonalButton(
                            onClick = onScanLan,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Scan LAN")
                        }
                    }
                }

                if (!certFingerprint.isNullOrBlank() && ipText.trim() == certIp) {
                    Text(
                        text = "SPKI: ${ProjectorTls.formatShortFingerprint(certFingerprint)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                OutlinedTextField(
                    value = ipText,
                    onValueChange = { ipText = it },
                    label = { Text("Projector IP Address") },
                    placeholder = { Text("10.0.0.33") },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedTextField(
                    value = pinText,
                    onValueChange = {
                        pinText = it.uppercase().filter { ch -> ch.isLetterOrDigit() || ch == '-' }.take(9)
                    },
                    label = { Text("8-Character Pairing Code") },
                    placeholder = { Text("XXXX-XXXX") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = {
                        focusManager.clearFocus()
                        if (!isPairing && ipText.isNotBlank() && pinText.count { it.isLetterOrDigit() } == 8) {
                            onPairManual(ipText, pinText)
                        }
                    }),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                )

                FilledTonalButton(
                    onClick = {
                        focusManager.clearFocus()
                        onPairManual(ipText, pinText)
                    },
                    enabled = !isPairing && ipText.isNotBlank() && pinText.count { it.isLetterOrDigit() } == 8,
                    shape = RoundedCornerShape(14.dp),
                    contentPadding = PaddingValues(vertical = 13.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Pair with Code", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Text(
            text = "Make sure your phone and projector are on the same Wi-Fi network.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        TextButton(
            onClick = onCheckForUpdates,
            enabled = updateBusyLabel == null
        ) {
            Text(updateBusyLabel ?: "Check for App Updates")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsBottomSheet(
    currentIp: String,
    pairingRequired: Boolean,
    config: ConfigPayload?,
    appVersionLabel: String,
    updateBusyLabel: String?,
    onDismiss: () -> Unit,
    onScanQr: () -> Unit,
    onScanLan: () -> Unit,
    onConnectManualIp: (String) -> Unit,
    onPairWithPin: (String) -> Unit,
    onUnpair: () -> Unit,
    onCheckForUpdates: () -> Unit,
    onSaveConfig: (ConfigPayload) -> Unit
) {
    var ipText by remember(currentIp) { mutableStateOf(currentIp) }
    var pinText by remember { mutableStateOf("") }
    var maxHeight by remember(config) { mutableIntStateOf(config?.maxHeight ?: 1080) }
    var clientId by remember(config) { mutableStateOf(config?.twitchClientId.orEmpty()) }
    var sha256 by remember(config) { mutableStateOf(config?.twitchSha256Hash.orEmpty()) }
    var showAdvanced by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Projector & Stream Settings",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = appVersionLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            OutlinedTextField(
                value = ipText,
                onValueChange = { ipText = it },
                label = { Text("Projector IP Address") },
                placeholder = { Text("10.0.0.33") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    onClick = onScanLan,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Auto-Scan LAN")
                }
                Button(
                    onClick = { onConnectManualIp(ipText) },
                    enabled = ipText.isNotBlank(),
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Connect IP")
                }
            }

            if (pairingRequired) {
                FilledTonalButton(
                    onClick = onScanQr,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        imageVector = Icons.Rounded.QrCodeScanner,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Scan QR to Pair")
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = pinText,
                        onValueChange = {
                            pinText = it.uppercase().filter { ch -> ch.isLetterOrDigit() || ch == '-' }.take(9)
                        },
                        label = { Text("8-char Pairing Code") },
                        placeholder = { Text("XXXX-XXXX") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { onPairWithPin(pinText) },
                        enabled = pinText.count { it.isLetterOrDigit() } == 8
                    ) {
                        Text("Pair")
                    }
                }
            } else {
                OutlinedButton(
                    onClick = onUnpair,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Unpair Projector")
                }
            }

            if (config != null) {
                Text(
                    text = "Max Stream Quality",
                    style = MaterialTheme.typography.labelLarge
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FilterChip(
                        selected = maxHeight == 1080,
                        onClick = { maxHeight = 1080 },
                        label = { Text("1080p") }
                    )
                    FilterChip(
                        selected = maxHeight <= 720,
                        onClick = { maxHeight = 720 },
                        label = { Text("720p (Low RAM)") }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvanced = !showAdvanced }
                        .padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Advanced Twitch GQL Config",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Icon(
                        imageVector = if (showAdvanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = null
                    )
                }

                AnimatedVisibility(visible = showAdvanced) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = clientId,
                            onValueChange = { clientId = it },
                            label = { Text("Twitch Client-ID") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = sha256,
                            onValueChange = { sha256 = it },
                            label = { Text("Persisted Query SHA-256") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                Button(
                    onClick = {
                        onSaveConfig(
                            ConfigPayload(
                                maxHeight = maxHeight,
                                twitchClientId = clientId,
                                twitchSha256Hash = sha256
                            )
                        )
                        onDismiss()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors()
                ) {
                    Text("Save Stream Settings")
                }
            }

            OutlinedButton(
                onClick = onCheckForUpdates,
                enabled = updateBusyLabel == null,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(updateBusyLabel ?: "Check for Updates")
            }
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val hrs = totalSec / 3600L
    val mins = (totalSec % 3600L) / 60L
    val secs = totalSec % 60L
    return if (hrs > 0L) {
        String.format(java.util.Locale.US, "%d:%02d:%02d", hrs, mins, secs)
    } else {
        String.format(java.util.Locale.US, "%02d:%02d", mins, secs)
    }
}

@Composable
private fun AutoOffCountdownBanner(
    remainingSeconds: Int,
    totalSeconds: Int,
    reason: String?,
    isPoweringOff: Boolean,
    onCancel: () -> Unit
) {
    val progress = if (totalSeconds > 0 && remainingSeconds > 0) {
        (remainingSeconds.toFloat() / totalSeconds.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = if (remainingSeconds > 0) {
                    "Turning projector off in ${remainingSeconds}s"
                } else if (isPoweringOff) {
                    "Powering off projector..."
                } else {
                    "Turning projector off..."
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            if (!reason.isNullOrBlank()) {
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f)
                )
            }
            LinearProgressIndicator(
                progress = { progress },
                color = MaterialTheme.colorScheme.error,
                trackColor = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.2f),
                modifier = Modifier.fillMaxWidth()
            )
            Button(
                onClick = onCancel,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.onSurface
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Cancel Power Off", fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProjectorPowerCard(
    state: PlaybackState,
    connected: Boolean,
    onToggleAutoOff: (Boolean) -> Unit,
    onSelectGraceSeconds: (Int) -> Unit,
    onRequestManualPowerOff: () -> Unit
) {
    val graceOptions = remember {
        listOf(
            30 to "30s",
            60 to "1m",
            120 to "2m",
            300 to "5m"
        )
    }
    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.PowerSettingsNew,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Column {
                        Text(
                            text = "Auto Power Off",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = if (state.autoOffReady) {
                                "Turn off projector when stream stops"
                            } else {
                                "Enable 'ProjCast Power Control' in TV Accessibility settings"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = if (state.autoOffReady) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                MaterialTheme.colorScheme.error
                            }
                        )
                    }
                }
                Switch(
                    checked = state.autoOffEnabled,
                    onCheckedChange = onToggleAutoOff,
                    enabled = connected
                )
            }

            AnimatedVisibility(visible = state.autoOffEnabled) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "Grace period before power off",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for ((sec, label) in graceOptions) {
                            FilterChip(
                                selected = state.autoOffGraceSeconds == sec,
                                onClick = { onSelectGraceSeconds(sec) },
                                enabled = connected,
                                label = { Text(label) }
                            )
                        }
                    }
                }
            }

            if (!state.autoOffError.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.error.copy(alpha = 0.14f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = state.autoOffError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            OutlinedButton(
                onClick = onRequestManualPowerOff,
                enabled = connected,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Rounded.PowerSettingsNew,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Power Off Projector",
                    color = MaterialTheme.colorScheme.error,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}
