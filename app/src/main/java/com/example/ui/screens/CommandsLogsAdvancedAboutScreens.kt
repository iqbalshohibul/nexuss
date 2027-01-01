package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.data.model.CommandCatalog
import com.example.data.model.WibTime
import com.example.ui.NexusViewModel
import com.example.ui.components.*
import kotlin.math.roundToInt

@Composable
fun CommandListScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val stats by viewModel.commandStats.collectAsState()
    val consoleOutput by viewModel.consoleOutput.collectAsState()
    val statMap = remember(stats) { stats.associateBy { it.command } }

    var search by remember { mutableStateOf("") }
    var selectedCategory by remember { mutableStateOf("Semua") }
    var consoleCmd by remember { mutableStateOf("${s.prefix}status") }

    val categories = remember { listOf("Semua") + CommandCatalog.all.map { it.category }.distinct() }
    val filtered = remember(search, selectedCategory) {
        CommandCatalog.all.filter { cmd ->
            val catOk = selectedCategory == "Semua" || cmd.category == selectedCategory
            val q = search.trim().lowercase()
            val qOk = q.isEmpty() || cmd.name.contains(q) || cmd.description.lowercase().contains(q) || cmd.aliases.any { it.contains(q) }
            catOk && qOk
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Local Command Router Console
        item {
            NexusCard {
                SectionHeader("Console Command Router", "Jalankan handler command asli secara lokal (.menu, .ping, .status, .settings, .ttp, .ai)")
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = consoleCmd,
                        onValueChange = { consoleCmd = it },
                        label = { Text("Perintah") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("command_console_input")
                    )
                    Button(
                        onClick = { viewModel.runConsoleCommand(consoleCmd) },
                        enabled = consoleCmd.isNotBlank(),
                        modifier = Modifier.height(54.dp).testTag("command_console_run")
                    ) {
                        Text("Run")
                    }
                }
                if (!consoleOutput.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            consoleOutput.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
            }
        }

        item {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                placeholder = { Text("Cari ${CommandCatalog.all.size} command...") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        item {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                items(categories) { cat ->
                    FilterChip(
                        selected = selectedCategory == cat,
                        onClick = { selectedCategory = cat },
                        label = { Text(cat) }
                    )
                }
            }
        }

        items(filtered, key = { it.name }) { cmd ->
            val st = statMap[cmd.name]
            NexusCard(contentPadding = PaddingValues(14.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${s.prefix}${cmd.name}" + if (cmd.aliases.isNotEmpty()) " (${cmd.aliases.joinToString { "${s.prefix}$it" }})" else "",
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(cmd.permission, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(cmd.description, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(4.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Penggunaan: ${cmd.usage}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (st != null) {
                        Text("OK:${st.successCount} ERR:${st.errorCount} (${st.avgLatencyMs}ms)", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
fun ActivityLogsScreen(viewModel: NexusViewModel) {
    val logs by viewModel.recentLogs.collectAsState()
    val jobs by viewModel.recentJobs.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var levelFilter by remember { mutableStateOf("ALL") }
    var pendingErrorsOnly by remember { mutableStateOf(true) }

    val saveLogLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) {
            viewModel.saveLogsToUri(uri, errorsOnly = pendingErrorsOnly)
        }
    }

    val errorCount = remember(logs) { logs.count { it.level == "ERROR" || it.level == "WARN" } }
    val filteredLogs = remember(logs, levelFilter) {
        when (levelFilter) {
            "ALL" -> logs
            "BACKEND" -> logs.filter { it.module.equals("BACKEND", ignoreCase = true) }
            else -> logs.filter { it.level == levelFilter }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = tab) {
            Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Logs (${logs.size})") })
            Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Jobs (${jobs.size})") })
        }

        if (tab == 0) {
            // Download / Share diagnostic error log bar
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = {
                        pendingErrorsOnly = true
                        saveLogLauncher.launch("nexus_error_log_${System.currentTimeMillis()}.txt")
                    },
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("download_error_log_button")
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Log Error ($errorCount)")
                }
                FilledTonalButton(
                    onClick = {
                        pendingErrorsOnly = false
                        saveLogLauncher.launch("nexus_full_log_${System.currentTimeMillis()}.txt")
                    },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("download_all_log_button")
                ) {
                    Icon(Icons.Outlined.SaveAlt, contentDescription = "Download semua log", modifier = Modifier.size(18.dp))
                }
                FilledTonalButton(
                    onClick = { viewModel.shareLogsFile(context, errorsOnly = errorCount > 0) },
                    modifier = Modifier.heightIn(min = 48.dp).testTag("share_log_button")
                ) {
                    Icon(Icons.Outlined.Share, contentDescription = "Bagikan log", modifier = Modifier.size(18.dp))
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.weight(1f)) {
                    items(listOf("ALL", "BACKEND", "INFO", "WARN", "ERROR", "SECURITY")) { lvl ->
                        FilterChip(selected = levelFilter == lvl, onClick = { levelFilter = lvl }, label = { Text(lvl) })
                    }
                }
                IconButton(onClick = { viewModel.clearLogs() }) {
                    Icon(Icons.Outlined.DeleteSweep, contentDescription = "Bersihkan log")
                }
            }

            if (filteredLogs.isEmpty()) {
                EmptyStateView(Icons.Outlined.ReceiptLong, "Belum ada log", "Semua log otomatis menyamarkan API key, token, dan nomor telepon.")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(filteredLogs, key = { it.id }) { log ->
                        val color = when (log.level) {
                            "ERROR" -> MaterialTheme.colorScheme.error
                            "WARN" -> MaterialTheme.colorScheme.tertiary
                            "SECURITY" -> MaterialTheme.colorScheme.secondary
                            else -> MaterialTheme.colorScheme.primary
                        }
                        NexusCard(contentPadding = PaddingValues(12.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("[${log.level}] ${log.module}", style = MaterialTheme.typography.labelMedium, color = color)
                                Text(WibTime.formatTime(log.timestamp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(log.message, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    item { Spacer(Modifier.height(12.dp)) }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Riwayat Worker & Antrean", style = MaterialTheme.typography.titleSmall)
                TextButton(onClick = { viewModel.clearJobs() }) { Text("Bersihkan") }
            }
            if (jobs.isEmpty()) {
                EmptyStateView(Icons.Outlined.WorkHistory, "Belum ada job tercatat", "Pekerjaan command & media akan tampil di sini beserta durasinya.")
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(jobs, key = { it.jobId }) { job ->
                        NexusCard(contentPadding = PaddingValues(12.dp)) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text("${job.jobType} • ${job.title}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                                Text("${job.status} (${job.durationMs}ms)", style = MaterialTheme.typography.labelSmall, color = if (job.status == "SUCCESS") MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                            }
                            Text(WibTime.formatDateTime(job.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (job.outputInfo.isNotBlank()) {
                                Text(job.outputInfo, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (job.errorMessage.isNotBlank()) {
                                Text(job.errorMessage, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    item { Spacer(Modifier.height(12.dp)) }
                }
            }
        }
    }
}

@Composable
fun AdvancedSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val telemetry by viewModel.telemetry.collectAsState()
    val headroom = remember(telemetry.maxRamMb) { viewModel.getDeviceHeadroomSummary() }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                SectionHeader("Kapasitas RAM & CPU", "largeHeap Android aktif & batas memori Go backend disesuaikan otomatis dengan RAM HP.")
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        headroom,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }

        item {
            NexusCard {
                SectionHeader("Worker Pool & Antrean", "Perubahan kapasitas diterapkan penuh pada restart service berikutnya.")
                Spacer(Modifier.height(8.dp))
                SliderSettingRow("Command Worker Pool", "${s.commandWorkers} worker", s.commandWorkers.toFloat(), 1f..10f, steps = 8, onValueChange = { viewModel.updateSetting("commandWorkers", it.roundToInt()) })
                SliderSettingRow("Media Worker Pool", "${s.mediaWorkers} worker", s.mediaWorkers.toFloat(), 1f..4f, steps = 2, onValueChange = { viewModel.updateSetting("mediaWorkers", it.roundToInt()) })
                SliderSettingRow("Kapasitas Queue", "${s.queueCapacity} job", s.queueCapacity.toFloat(), 32f..512f, onValueChange = { viewModel.updateSetting("queueCapacity", it.roundToInt()) })
                SliderSettingRow("Maks Retry Job", "${s.maxRetries}x", s.maxRetries.toFloat(), 0f..3f, steps = 2, onValueChange = { viewModel.updateSetting("maxRetries", it.roundToInt()) })
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Tema Gelap (Obsidian)", "Nonaktifkan untuk tema terang Slate & Emerald", s.darkTheme, { viewModel.updateSetting("darkTheme", it) }, Icons.Outlined.DarkMode)
            }
        }

        item {
            NexusCard {
                SectionHeader("Pemeliharaan & Database SQLite")
                Spacer(Modifier.height(8.dp))
                Text("Ukuran cache sementara: ${formatBytes(telemetry.cacheSizeBytes)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { viewModel.cleanupTempCache() },
                        modifier = Modifier.weight(1f).testTag("cleanup_cache_button")
                    ) {
                        Icon(Icons.Outlined.CleaningServices, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Cleanup")
                    }
                    FilledTonalButton(
                        onClick = { viewModel.exportBackup() },
                        modifier = Modifier.weight(1f).testTag("export_backup_button")
                    ) {
                        Icon(Icons.Outlined.Backup, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Backup JSON")
                    }
                }
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = { viewModel.resetAllSettings() },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)
                ) {
                    Text("Reset Semua Pengaturan ke Default")
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
fun AboutScreen() {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                Text("NEXUS WHATSAPP BOT", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                Text("v1.0.0 • Generasi Baru Multi-Device", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(10.dp))
                Text(
                    "Arsitektur modular memisahkan aplikasi kontrol Android (Kotlin, Jetpack Compose, Room SQLite, Keystore AES-256-GCM, Sticker Lab MediaMetadataRetriever/Animated WebP) dengan companion backend Go (whatsmeow Multi-Device + SQLite + FFmpeg) agar ringan, stabil, dan tidak freeze saat memproses video.",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }

        item {
            NexusCard {
                SectionHeader("Keunggulan vs Benchmark (Al-Jin Bot)")
                Spacer(Modifier.height(8.dp))
                val points = listOf(
                    "Pairing nomor telepon (+62) sebagai alur utama — tanpa wajib QR Code.",
                    "Adaptive FPS Controller otomatis + validasi RIFF/ANIM untuk sticker <= 1 MB.",
                    "Dual output video bersuara: Animated WebP + MP4 sinkron.",
                    "Event Dispatcher terpisah (CMD worker pool vs Media worker pool) + back-pressure.",
                    "Anti-Delete metadata-first sebelum unduhan media asynchronous.",
                    "API key & token dienkripsi AES-256-GCM di Android Keystore + sanitasi log otomatis."
                )
                points.forEach { pt ->
                    Text("• $pt", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(vertical = 3.dp))
                }
            }
        }

        item {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("Peringatan Risiko & Kebijakan", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)
                    Text(
                        "Penggunaan library WhatsApp Multi-Device tidak resmi (seperti whatsmeow/Baileys) memiliki risiko pembatasan atau pemblokiran akun oleh WhatsApp. Gunakan secara bijak, hormati privasi pengguna, patuhi ketentuan layanan, dan hindari spam.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}
