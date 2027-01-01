package com.example.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.data.model.WibTime
import com.example.ui.NexusViewModel
import com.example.ui.components.*
import java.io.File
import kotlin.math.roundToInt

@Composable
fun AntiDeleteSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val deleted by viewModel.deletedMessages.collectAsState()
    val edited by viewModel.editedMessages.collectAsState()
    val filters by viewModel.antiDeleteFilters.collectAsState()

    var targetJid by remember(s.antiDeleteTargetJid) { mutableStateOf(s.antiDeleteTargetJid) }
    var editTargetJid by remember(s.antiEditTargetJid) { mutableStateOf(s.antiEditTargetJid) }
    var filterJid by remember { mutableStateOf("") }
    var filterName by remember { mutableStateOf("") }
    var selectedTab by remember { mutableIntStateOf(0) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                SectionHeader(
                    "Anti-Delete & Anti-Edit (WIB)",
                    "Riwayat persisten SQLite (24 jam / maks. 1500 pesan & 160 MB media) lengkap dengan sumber (Status WA, Grup, Chat Pribadi) dan waktu WIB."
                )
                Spacer(Modifier.height(8.dp))
                SwitchSettingRow("Anti-Delete ON/OFF", "Aktifkan deteksi revoke & hapus pesan", s.antiDeleteEnabled, { viewModel.updateSetting("antiDeleteEnabled", it) }, Icons.Outlined.History, "antidelete_master_switch")
                SwitchSettingRow("Anti-Delete Pribadi", "Pantau pesan terhapus chat 1-on-1", s.antiDeletePrivate, { viewModel.updateSetting("antiDeletePrivate", it) })
                SwitchSettingRow("Anti-Delete Grup", "Pantau pesan terhapus di grup", s.antiDeleteGroup, { viewModel.updateSetting("antiDeleteGroup", it) })
                SwitchSettingRow("Simpan Media Tersedia", "Ambil media secara asynchronous bila tersedia", s.antiDeleteSaveMedia, { viewModel.updateSetting("antiDeleteSaveMedia", it) })
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Anti-Edit ON/OFF", "Catat teks asli & riwayat revisi independen dari Anti-Delete", s.antiEditEnabled, { viewModel.updateSetting("antiEditEnabled", it) }, Icons.Outlined.EditNote, "antiedit_master_switch")
                SwitchSettingRow("Anti-Edit Pribadi", "Deteksi edit pada chat 1-on-1", s.antiEditPrivate, { viewModel.updateSetting("antiEditPrivate", it) }, testTag = "antiedit_private_switch")
                SwitchSettingRow("Anti-Edit Grup", "Deteksi edit pada chat grup", s.antiEditGroup, { viewModel.updateSetting("antiEditGroup", it) }, testTag = "antiedit_group_switch")
                SwitchSettingRow("Notifikasi Anti-Edit", "Kirim laporan ANTI EDIT DETECTED otomatis", s.antiEditNotify, { viewModel.updateSetting("antiEditNotify", it) }, testTag = "antiedit_notify_switch")
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = targetJid,
                    onValueChange = {
                        targetJid = it
                        viewModel.updateSetting("antiDeleteTargetJid", it.trim())
                    },
                    label = { Text("Tujuan Anti-Delete (Kosong = WA Tertaut Sendiri)") },
                    placeholder = { Text("6281234567890@s.whatsapp.net") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = editTargetJid,
                    onValueChange = {
                        editTargetJid = it
                        viewModel.updateSetting("antiEditTargetJid", it.trim())
                    },
                    label = { Text("Tujuan Anti-Edit (Kosong = WA Tertaut Sendiri)") },
                    placeholder = { Text("6281234567890@s.whatsapp.net") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                SliderSettingRow("Masa Penyimpanan", "${s.antiDeleteRetentionDays} hari", s.antiDeleteRetentionDays.toFloat(), 1f..30f, onValueChange = { viewModel.updateSetting("antiDeleteRetentionDays", it.roundToInt()) })
                SliderSettingRow("Batas Penyimpanan", "${s.antiDeleteMaxStorageMb} MB", s.antiDeleteMaxStorageMb.toFloat(), 50f..1000f, onValueChange = { viewModel.updateSetting("antiDeleteMaxStorageMb", it.roundToInt()) })
            }
        }

        item {
            NexusCard {
                SectionHeader("Filter Kontak / Grup")
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = filterJid, onValueChange = { filterJid = it }, label = { Text("JID Kontak / Grup") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(value = filterName, onValueChange = { filterName = it }, label = { Text("Nama Label") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { viewModel.addAntiDeleteFilter(filterJid, filterName, "IGNORE"); filterJid = ""; filterName = "" }, modifier = Modifier.weight(1f)) {
                        Text("Abaikan (Ignore)")
                    }
                    FilledTonalButton(onClick = { viewModel.addAntiDeleteFilter(filterJid, filterName, "ALLOW"); filterJid = ""; filterName = "" }, modifier = Modifier.weight(1f)) {
                        Text("Izinkan (Allow)")
                    }
                }
                if (filters.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    filters.forEach { f ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(f.displayName, style = MaterialTheme.typography.bodyMedium)
                                Text("${f.filterMode} • ${f.jid}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { viewModel.removeAntiDeleteFilter(f.jid) }) {
                                Icon(Icons.Outlined.Delete, contentDescription = "Hapus filter")
                            }
                        }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    SectionHeader("Riwayat Tercatat (WIB)")
                    if (deleted.isNotEmpty() || edited.isNotEmpty()) {
                        TextButton(onClick = { viewModel.clearDeletedMessages() }) { Text("Bersihkan") }
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        label = { Text("Terhapus (${deleted.size})") },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tab_deleted_messages")
                    )
                    FilterChip(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        label = { Text("Diedit (${edited.size})") },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("tab_edited_messages")
                    )
                }
            }
        }

        if (selectedTab == 0) {
            if (deleted.isEmpty()) {
                item {
                    NexusCard {
                        EmptyStateView(
                            Icons.Outlined.DeleteSweep,
                            "Belum ada pesan terhapus",
                            "Saat terhubung ke backend WhatsApp, pesan atau status WA yang dihapus pengirim akan tercatat dengan waktu WIB dan dikirim ke WA tertaut Anda."
                        )
                    }
                }
            } else {
                items(deleted, key = { "del_${it.messageId}" }) { msg ->
                    NexusCard {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${msg.senderName} • ${msg.messageType}", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                            Text(msg.deletedAt?.let { WibTime.formatDateTime(it) } ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (msg.textContent.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(msg.textContent, style = MaterialTheme.typography.bodyMedium)
                        }
                        if (msg.caption.isNotBlank()) {
                            Text("Caption: ${msg.caption}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (msg.messageType != "TEXT" && !msg.mediaAvailable) {
                            Text("Media tidak tersedia / sudah tidak dapat diambil.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                        }
                    }
                }
            }
        } else {
            if (edited.isEmpty()) {
                item {
                    NexusCard {
                        EmptyStateView(
                            Icons.Outlined.EditNote,
                            "Belum ada pesan diedit",
                            "Saat kontak mengedit pesan, versi asli dan perubahan terbarunya akan tercatat otomatis lengkap dengan waktu WIB."
                        )
                    }
                }
            } else {
                items(edited, key = { "edit_${it.messageId}" }) { msg ->
                    val origText = msg.originalText.ifBlank { msg.textContent.ifBlank { msg.caption } }.ifBlank { "(tidak ada di cache)" }
                    val prevText = msg.previousText.ifBlank { origText }
                    NexusCard {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("${msg.senderName} • ${msg.messageType} (Rev ${msg.revisionCount.coerceAtLeast(1)})", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                            Text(msg.editedAt?.let { WibTime.formatDateTime(it) } ?: "", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("Asli: $origText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (msg.revisionCount > 1 && prevText != origText) {
                            Text("Sebelumnya: $prevText", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Spacer(Modifier.height(2.dp))
                        Text("Terbaru: ${msg.editedText.ifBlank { "(kosong)" }}", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
fun ViewOnceSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val records by viewModel.viewOnceRecords.collectAsState()
    val selfJid by viewModel.selfJid.collectAsState()
    val voContext = LocalContext.current
    var targetJid by remember(s.viewOnceTargetJid) { mutableStateOf(s.viewOnceTargetJid) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "Auto-Peek & .peek (.vv/.viewonce): ViewOnce yang terdekripsi / lolos PDO resend otomatis diteruskan ke " +
                        (when {
                            s.viewOnceTargetJid.equals("both", true) -> "Owner DM & Chat Asal"
                            s.viewOnceTargetJid.equals("chat", true) || s.viewOnceTargetJid.equals("same", true) -> "Chat Asal"
                            else -> targetJid.ifBlank { selfJid.ifBlank { "WA Tertaut (Owner DM)" } }
                        }) +
                        ". Perintah WA: reply ViewOnce dengan .peek/.vv, .peek auto on|off, .peek dest owner|same|both, .peek watch on|off, atau .ghost edit on|off.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }

        item {
            NexusCard {
                SectionHeader("Pengaturan ViewOnce")
                Spacer(Modifier.height(8.dp))
                SwitchSettingRow("ViewOnce Manager ON/OFF", "Deteksi event ViewOnce & stanza UndecryptableMessage", s.viewOnceEnabled, { viewModel.updateSetting("viewOnceEnabled", it) }, Icons.Outlined.Visibility)
                SwitchSettingRow("Auto-Peek ke Tujuan (.peek auto)", "Minta PDO resend & teruskan media ViewOnce otomatis", s.autoPeekViewOnce, { viewModel.updateSetting("autoPeekViewOnce", it) }, Icons.Outlined.AutoMode, "switch_auto_peek_viewonce")
                SwitchSettingRow("Notifikasi Event", "Laporkan jika server WA mengirim <unavailable type='view_once'/>", s.viewOnceNotify, { viewModel.updateSetting("viewOnceNotify", it) })
                SwitchSettingRow("Watch & Cache Media (.peek watch)", "Simpan cache sementara agar reply .peek dapat memulihkan", s.viewOnceSaveMedia, { viewModel.updateSetting("viewOnceSaveMedia", it) })
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = s.viewOnceTargetJid.isBlank() || s.viewOnceTargetJid.equals("owner", true),
                        onClick = { targetJid = ""; viewModel.updateSetting("viewOnceTargetJid", "") },
                        label = { Text("Owner DM", maxLines = 1) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    )
                    FilterChip(
                        selected = s.viewOnceTargetJid.equals("chat", true) || s.viewOnceTargetJid.equals("same", true),
                        onClick = { targetJid = "chat"; viewModel.updateSetting("viewOnceTargetJid", "chat") },
                        label = { Text("Chat Asal", maxLines = 1) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                    )
                    FilterChip(
                        selected = s.viewOnceTargetJid.equals("both", true),
                        onClick = { targetJid = "both"; viewModel.updateSetting("viewOnceTargetJid", "both") },
                        label = { Text("Keduanya", maxLines = 1) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("viewonce_dest_both_chip")
                    )
                }
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = targetJid,
                    onValueChange = {
                        targetJid = it
                        viewModel.updateSetting("viewOnceTargetJid", it.trim())
                    },
                    label = { Text("Tujuan Media (Kosong=Owner, 'chat'=Asal, 'both'=Keduanya)") },
                    placeholder = { Text(selfJid.ifBlank { "6281234567890@s.whatsapp.net" }) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                SliderSettingRow("Batas Ukuran Media", "${s.viewOnceMaxSizeMb} MB", s.viewOnceMaxSizeMb.toFloat(), 5f..50f, onValueChange = { viewModel.updateSetting("viewOnceMaxSizeMb", it.roundToInt()) })
                SliderSettingRow("Masa Penyimpanan", "${s.viewOnceRetentionDays} hari", s.viewOnceRetentionDays.toFloat(), 1f..14f, onValueChange = { viewModel.updateSetting("viewOnceRetentionDays", it.roundToInt()) })
            }
        }

        item {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                SectionHeader("Log Metadata ViewOnce (${records.size})")
                if (records.isNotEmpty()) {
                    TextButton(onClick = { viewModel.clearViewOnceRecords() }) { Text("Bersihkan") }
                }
            }
        }

        if (records.isEmpty()) {
            item {
                NexusCard {
                    EmptyStateView(Icons.Outlined.VisibilityOff, "Belum ada event ViewOnce", "Metadata event akan muncul saat modul aktif dan backend menerima pesan.")
                }
            }
        } else {
            items(records, key = { it.messageId }) { rec ->
                val cachedFile = rec.localPath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0L }
                val canPreviewImage = cachedFile != null && (rec.mediaType.equals("IMAGE", true) || rec.mediaType.equals("STICKER", true) || rec.mimeType.startsWith("image/", true))
                NexusCard {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("${rec.senderName} • ${rec.mediaType} (${rec.status})", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                        Text(WibTime.formatDateTime(rec.timestamp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(rec.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (rec.failureReason.isNotBlank() && cachedFile == null) {
                        Spacer(Modifier.height(4.dp))
                        Text("Alasan: ${rec.failureReason}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                    }
                    if (cachedFile != null) {
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Cache lokal siap: ${formatBytes(cachedFile.length())} • ${rec.mimeType.ifBlank { rec.mediaType }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary
                        )
                        if (canPreviewImage) {
                            Spacer(Modifier.height(8.dp))
                            AsyncImage(
                                model = cachedFile,
                                contentDescription = "Pratinjau media ViewOnce dari ${rec.senderName}",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(170.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { viewModel.fetchViewOnceFromBackendCache(rec) },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("vo_fetch_${rec.messageId.take(12)}")
                        ) {
                            Icon(Icons.Outlined.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(if (cachedFile != null) "Refresh" else "Ambil Cache", maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = { viewModel.sendViewOnceToWhatsApp(rec, "self") },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("vo_send_${rec.messageId.take(12)}")
                        ) {
                            Icon(Icons.Outlined.SendToMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Kirim WA", maxLines = 1)
                        }
                        if (cachedFile != null) {
                            IconButton(
                                onClick = {
                                    val shareMime = rec.mimeType.ifBlank {
                                        when (rec.mediaType.uppercase()) {
                                            "VIDEO" -> "video/mp4"
                                            "AUDIO" -> "audio/ogg"
                                            else -> "image/jpeg"
                                        }
                                    }
                                    viewModel.shareMediaFile(voContext, cachedFile.absolutePath, shareMime)
                                },
                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).testTag("vo_share_${rec.messageId.take(12)}")
                            ) {
                                Icon(Icons.Outlined.Share, contentDescription = "Bagikan / Simpan media ViewOnce")
                            }
                        }
                    }
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
fun DownloaderSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val busy by viewModel.downloadBusy.collectAsState()
    val progress by viewModel.downloadProgress.collectAsState()
    val result by viewModel.downloadResult.collectAsState()
    var testUrl by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                SectionHeader("Uji Downloader Legal", "URL media langsung diunduh lokal dengan proteksi SSRF; platform sosial didelegasikan ke provider backend tanpa melewati DRM/auth.")
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = testUrl,
                    onValueChange = { testUrl = it },
                    label = { Text("URL Media") },
                    placeholder = { Text("https://example.com/sample.png") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("downloader_url_input")
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { viewModel.testDownloadUrl(testUrl) },
                    enabled = !busy && testUrl.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("downloader_fetch_button")
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (busy) "Mengunduh..." else "Deteksi & Unduh")
                }
                if (busy) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                }
                if (!result.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(result.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.secondary)
                }
            }
        }

        item {
            NexusCard {
                SectionHeader("Batas & Platform")
                Spacer(Modifier.height(6.dp))
                SliderSettingRow("Batas Ukuran Unduhan", "${s.downloaderMaxSizeMb} MB", s.downloaderMaxSizeMb.toFloat(), 5f..200f, onValueChange = { viewModel.updateSetting("downloaderMaxSizeMb", it.roundToInt()) })
                SliderSettingRow("Timeout", "${s.downloaderTimeoutSec} detik", s.downloaderTimeoutSec.toFloat(), 10f..120f, onValueChange = { viewModel.updateSetting("downloaderTimeoutSec", it.roundToInt()) })
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("YouTube", ".yt / .play / .yta / .ytv", s.dlYoutube, { viewModel.updateSetting("dlYoutube", it) })
                SwitchSettingRow("TikTok", ".tiktok", s.dlTiktok, { viewModel.updateSetting("dlTiktok", it) })
                SwitchSettingRow("Instagram", ".instagram", s.dlInstagram, { viewModel.updateSetting("dlInstagram", it) })
                SwitchSettingRow("Facebook", ".facebook", s.dlFacebook, { viewModel.updateSetting("dlFacebook", it) })
                SwitchSettingRow("X / Twitter", ".twitter", s.dlTwitter, { viewModel.updateSetting("dlTwitter", it) })
                SwitchSettingRow("Reddit", ".reddit", s.dlReddit, { viewModel.updateSetting("dlReddit", it) })
                SwitchSettingRow("Pinterest", ".pinterest", s.dlPinterest, { viewModel.updateSetting("dlPinterest", it) })
                SwitchSettingRow("Direct Media URL", ".dl <url langsung>", s.dlDirectUrl, { viewModel.updateSetting("dlDirectUrl", it) })
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}
