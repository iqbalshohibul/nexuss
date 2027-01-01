package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.model.BotDestination
import com.example.data.model.ConnectionStatus
import com.example.ui.NexusViewModel
import com.example.ui.components.*

@Composable
fun DashboardScreen(
    viewModel: NexusViewModel,
    onNavigate: (BotDestination) -> Unit
) {
    val settings by viewModel.settings.collectAsState()
    val session by viewModel.session.collectAsState()
    val status by viewModel.connectionStatus.collectAsState()
    val pairingCode by viewModel.pairingCode.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val cmdOk by viewModel.totalCommandSuccess.collectAsState()
    val cmdErr by viewModel.totalCommandError.collectAsState()
    val deletedCount by viewModel.deletedMessagesCount.collectAsState()
    val editedCount by viewModel.editedMessagesCount.collectAsState()

    val heroPreview = if (LocalInspectionMode.current) painterResource(R.drawable.img_nexus_hero) else null

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Hero Command Banner
        item {
            Surface(
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(modifier = Modifier.fillMaxWidth().heightIn(min = 176.dp)) {
                    AsyncImage(
                        model = R.drawable.img_nexus_hero,
                        contentDescription = stringResource(R.string.cd_hero_banner),
                        placeholder = heroPreview,
                        error = heroPreview,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize()
                    )
                    Box(
                        modifier = Modifier
                            .matchParentSize()
                            .background(
                                Brush.horizontalGradient(
                                    colors = listOf(
                                        MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                                        MaterialTheme.colorScheme.background.copy(alpha = 0.68f),
                                        Color.Transparent
                                    )
                                )
                            )
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(18.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            StatusPill(status = status)
                            Switch(
                                checked = settings.botEnabled,
                                onCheckedChange = { viewModel.updateSetting("botEnabled", it) },
                                modifier = Modifier.testTag("dashboard_bot_toggle")
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        Text(
                            text = "NEXUS WHATSAPP BOT",
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = if (session.phoneNumber.isNotBlank()) {
                                "Nomor: ${session.phoneNumber} • Bot ${if (settings.botEnabled) "AKTIF" else "NONAKTIF"}"
                            } else {
                                "Multi-Device • Pairing nomor telepon • Bot ${if (settings.botEnabled) "AKTIF" else "NONAKTIF"}"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        if (pairingCode.isNotBlank()) {
                            Spacer(Modifier.height(10.dp))
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.tertiaryContainer
                            ) {
                                Text(
                                    text = "PAIRING CODE: $pairingCode",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                                )
                            }
                        }

                        Spacer(Modifier.height(14.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(
                                onClick = { onNavigate(BotDestination.CONNECTION) },
                                modifier = Modifier.testTag("dashboard_connect_button")
                            ) {
                                Icon(
                                    imageVector = if (status == ConnectionStatus.CONNECTED) Icons.Filled.Link else Icons.Filled.PhonelinkSetup,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(if (status == ConnectionStatus.CONNECTED) "Kelola" else "Connect")
                            }
                            if (status == ConnectionStatus.CONNECTED || status == ConnectionStatus.PAIRING || status == ConnectionStatus.RECONNECTING) {
                                OutlinedButton(
                                    onClick = { viewModel.disconnect() },
                                    modifier = Modifier.testTag("dashboard_disconnect_button")
                                ) {
                                    Text("Disconnect")
                                }
                            } else {
                                OutlinedButton(
                                    onClick = { viewModel.reconnect() },
                                    modifier = Modifier.testTag("dashboard_reconnect_button")
                                ) {
                                    Text("Reconnect")
                                }
                            }
                        }
                    }
                }
            }
        }

        // Core KPIs (2x2 Grid)
        item {
            SectionHeader("Telemetri Langsung", "Metrik runtime & SQLite diperbarui real-time")
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricTile(
                    label = "Uptime Bot",
                    value = formatUptime(telemetry.uptimeMs),
                    icon = Icons.Outlined.Schedule,
                    subtitle = "Prefix: ${settings.prefix}",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Pesan Diproses",
                    value = telemetry.messagesProcessed.toString(),
                    icon = Icons.Outlined.Forum,
                    accent = MaterialTheme.colorScheme.secondary,
                    subtitle = "Hapus: $deletedCount • Edit: $editedCount",
                    modifier = Modifier.weight(1f)
                )
            }
        }
        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricTile(
                    label = "Command Sukses",
                    value = cmdOk.toString(),
                    icon = Icons.Outlined.CheckCircle,
                    accent = MaterialTheme.colorScheme.primary,
                    subtitle = "Router aktif",
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    label = "Total Error",
                    value = cmdErr.toString(),
                    icon = Icons.Outlined.ErrorOutline,
                    accent = if (cmdErr > 0) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    subtitle = "Log ter-sanitasi",
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Resource & Worker Pool Telemetry Card
        item {
            NexusCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Resource & Worker Pool", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Cache: ${formatBytes(telemetry.cacheSizeBytes)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(Modifier.height(12.dp))
                val ramRatio = (telemetry.usedRamMb.toFloat() / telemetry.maxRamMb.coerceAtLeast(1L)).coerceIn(0f, 1f)
                TelemetryBar("RAM JVM", "${telemetry.usedRamMb} / ${telemetry.maxRamMb} MB", ramRatio, MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(10.dp))
                TelemetryBar("CPU Estimasi", "${"%.1f".format(telemetry.cpuPercent)}%", (telemetry.cpuPercent / 100f).coerceIn(0f, 1f), MaterialTheme.colorScheme.secondary)
                Spacer(Modifier.height(14.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    WorkerBadge(
                        title = "CMD Workers",
                        active = "${telemetry.activeCommandWorkers}/${telemetry.commandWorkersTotal}",
                        queue = "Antrean: ${telemetry.commandQueueDepth}",
                        modifier = Modifier.weight(1f)
                    )
                    WorkerBadge(
                        title = "Media Workers",
                        active = "${telemetry.activeMediaWorkers}/${telemetry.mediaWorkersTotal}",
                        queue = "Antrean: ${telemetry.mediaQueueDepth}",
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // Quick Module Access (All 13 screens accessible cleanly!)
        item {
            SectionHeader("Modul NEXUS", "Semua sakelar terhubung ke database SQLite & engine")
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                QuickModuleRow(
                    "Sticker Engine & Lab",
                    "Adaptive FPS ≤ 1 MB • Foto/Video ke WebP & MP4",
                    Icons.Outlined.AutoAwesome,
                    settings.stickerEnabled
                ) { onNavigate(BotDestination.STICKER) }
                QuickModuleRow(
                    "Anti-Delete & Anti-Edit",
                    "$deletedCount dihapus • $editedCount diedit (WIB)",
                    Icons.Outlined.History,
                    settings.antiDeleteEnabled || settings.antiEditEnabled
                ) { onNavigate(BotDestination.ANTI_DELETE) }
                QuickModuleRow(
                    "ViewOnce Manager",
                    "Privasi & log metadata sekali lihat",
                    Icons.Outlined.Visibility,
                    settings.viewOnceEnabled
                ) { onNavigate(BotDestination.VIEW_ONCE) }
                QuickModuleRow(
                    "Downloader Engine",
                    "Deteksi URL & batas ${settings.downloaderMaxSizeMb} MB",
                    Icons.Outlined.Download,
                    settings.downloaderEnabled
                ) { onNavigate(BotDestination.DOWNLOADER) }
                QuickModuleRow(
                    "Manajemen Grup",
                    "Anti-link, anti-spam, welcome & admin checks",
                    Icons.Outlined.Groups,
                    settings.groupEnabled
                ) { onNavigate(BotDestination.GROUPS) }
                QuickModuleRow(
                    "AI Assistant",
                    "Provider: ${settings.aiProvider} • Memory ${settings.aiMemoryMessages} msg",
                    Icons.Outlined.Psychology,
                    settings.aiEnabled
                ) { onNavigate(BotDestination.AI) }
                QuickModuleRow(
                    "Pengaturan Fitur",
                    "Sakelar master, prefix, owner & rate limit",
                    Icons.Outlined.Tune,
                    settings.botEnabled
                ) { onNavigate(BotDestination.FEATURES) }
                QuickModuleRow(
                    "Daftar Command & Console",
                    "50+ perintah nyata + statistik latensi",
                    Icons.Outlined.Terminal,
                    true
                ) { onNavigate(BotDestination.COMMANDS) }
                QuickModuleRow(
                    "Activity Logs & Jobs",
                    "Audit aktivitas ter-sanitasi & riwayat worker",
                    Icons.Outlined.ReceiptLong,
                    true
                ) { onNavigate(BotDestination.LOGS) }
                QuickModuleRow(
                    "Advanced & Tentang",
                    "Worker pool, cleanup cache, backup & risiko",
                    Icons.Outlined.Settings,
                    true
                ) { onNavigate(BotDestination.ADVANCED) }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
private fun TelemetryBar(label: String, value: String, progress: Float, color: Color) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
        }
        Spacer(Modifier.height(5.dp))
        LinearProgressIndicator(
            progress = { progress },
            color = color,
            trackColor = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(RoundedCornerShape(99.dp))
        )
    }
}

@Composable
private fun WorkerBadge(title: String, active: String, queue: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant
    ) {
        Column(modifier = Modifier.padding(10.dp)) {
            Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(2.dp))
            Text(active, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(queue, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun QuickModuleRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit
) {
    NexusCard(onClick = onClick, contentPadding = PaddingValues(14.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(
                        if (enabled) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceVariant
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp)
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
