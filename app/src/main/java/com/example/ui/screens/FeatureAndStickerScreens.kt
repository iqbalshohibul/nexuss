package com.example.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.ui.NexusViewModel
import com.example.ui.components.*
import java.io.File
import kotlin.math.roundToInt

@Composable
fun FeatureSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    var prefixInput by remember(s.prefix) { mutableStateOf(s.prefix) }
    var ownerInput by remember(s.ownerNumber) { mutableStateOf(s.ownerNumber) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            NexusCard {
                SectionHeader("Sakelar Master Modul", "Setiap switch tersimpan permanen di SQLite dan menghentikan/mengaktifkan engine secara nyata.")
                Spacer(Modifier.height(8.dp))
                SwitchSettingRow("Bot Aktif (Master Switch)", "Hentikan atau jalankan pemrosesan command", s.botEnabled, { viewModel.updateSetting("botEnabled", it) }, Icons.Outlined.PowerSettingsNew, "switch_bot_master")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Izinkan Command Self-Chat / Owner", "Jalankan command yang dikirim dari nomor akun bot sendiri", s.allowSelfChatCommands, { viewModel.updateSetting("allowSelfChatCommands", it) }, Icons.Outlined.AdminPanelSettings, "switch_self_chat")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Sticker Engine", "Aktifkan .s, .sticker, .circle, .ttp, .meme", s.stickerEnabled, { viewModel.updateSetting("stickerEnabled", it) }, Icons.Outlined.AutoAwesome, "switch_sticker")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Auto Sticker", "Deteksi otomatis gambar/video masuk tanpa prefix", s.autoSticker, { viewModel.updateSetting("autoSticker", it) }, Icons.Outlined.Bolt, "switch_auto_sticker")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Anti-Delete / Ghost Mode", "Catat metadata & deteksi revoke pesan", s.antiDeleteEnabled, { viewModel.updateSetting("antiDeleteEnabled", it) }, Icons.Outlined.History, "switch_antidelete")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Anti-Edit (Pesan Diedit)", "Simpan pesan asli & laporkan jika pengirim mengedit chat", s.antiEditEnabled, { viewModel.updateSetting("antiEditEnabled", it) }, Icons.Outlined.EditNote, "switch_antiedit")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("ViewOnce Manager", "Catat metadata & auto-peek ViewOnce secara sah", s.viewOnceEnabled, { viewModel.updateSetting("viewOnceEnabled", it) }, Icons.Outlined.Visibility, "switch_viewonce")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Downloader Engine", "Unduh URL media legal & provider backend", s.downloaderEnabled, { viewModel.updateSetting("downloaderEnabled", it) }, Icons.Outlined.Download, "switch_downloader")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Group Management", "Moderasi anti-link, spam, flood & welcome", s.groupEnabled, { viewModel.updateSetting("groupEnabled", it) }, Icons.Outlined.Groups, "switch_group")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("AI Assistant", "Aktifkan .ai, .gemini, .chat, .tr", s.aiEnabled, { viewModel.updateSetting("aiEnabled", it) }, Icons.Outlined.Psychology, "switch_ai")
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SwitchSettingRow("Auto-Reconnect", "Sambung ulang otomatis dengan exponential backoff", s.autoReconnect, { viewModel.updateSetting("autoReconnect", it) }, Icons.Outlined.Sync)
            }
        }

        item {
            NexusCard {
                SectionHeader("Identitas & Rate Limit")
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = prefixInput,
                    onValueChange = {
                        prefixInput = it.take(3)
                        if (it.isNotBlank()) viewModel.updateSetting("prefix", it.take(3))
                    },
                    label = { Text("Prefix Command") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = ownerInput,
                    onValueChange = {
                        ownerInput = it
                        viewModel.updateSetting("ownerNumber", it.trim())
                    },
                    label = { Text("Nomor Owner (+62...)") },
                    placeholder = { Text("+6281234567890") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                SliderSettingRow(
                    title = "Rate Limit Command / Menit",
                    valueLabel = "${s.commandRateLimitPerMin} cmd/m",
                    value = s.commandRateLimitPerMin.toFloat(),
                    range = 5f..60f,
                    onValueChange = { viewModel.updateSetting("commandRateLimitPerMin", it.roundToInt()) }
                )
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}

@Composable
fun StickerSettingsScreen(viewModel: NexusViewModel) {
    val s by viewModel.settings.collectAsState()
    val busy by viewModel.stickerBusy.collectAsState()
    val sending by viewModel.stickerSending.collectAsState()
    val result by viewModel.stickerResult.collectAsState()
    val customAudioLabel by viewModel.customAudioLabel.collectAsState()
    val selectedEmoji by viewModel.selectedStickerEmoji.collectAsState()
    val videoPresets by viewModel.videoPresets.collectAsState()
    val selectedPresetId by viewModel.selectedPresetId.collectAsState()
    val selfJid by viewModel.selfJid.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current

    var packName by remember(s.stickerPackName) { mutableStateOf(s.stickerPackName) }
    var author by remember(s.stickerAuthor) { mutableStateOf(s.stickerAuthor) }
    var ttpText by remember { mutableStateOf("NEXUS BOT") }
    var circleCrop by remember { mutableStateOf(false) }
    var targetContact by remember { mutableStateOf("") }
    var includeCompanionAudio by remember { mutableStateOf(true) }
    var nativeSoundSticker by remember { mutableStateOf(true) }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.processImageUriToSticker(uri, circleCrop = circleCrop)
    }
    val videoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.processVideoUriToSticker(uri, mode = s.stickerOutputMode)
    }
    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) viewModel.setCustomAudioUri(uri)
    }

    val previewBanner = if (LocalInspectionMode.current) painterResource(R.drawable.img_sticker_lab) else null
    val modes = listOf("AUTO", "MUTE", "AUDIO", "MP4", "SPLIT", "QUALITY")
    val emojiOptions = listOf("🔊", "😂", "🔥", "🎵", "😎")

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            Surface(
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                AsyncImage(
                    model = R.drawable.img_sticker_lab,
                    contentDescription = stringResource(R.string.cd_sticker_banner),
                    placeholder = previewBanner,
                    error = previewBanner,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(145.dp)
                )
            }
        }

        // Interactive LIVE Sound Sticker Lab (oktanon/stickers-audio workflow)
        item {
            NexusCard {
                SectionHeader(
                    "Sound Sticker Lab (WebP + Ogg/Opus)",
                    "Otomatis meng-encode audio video ke Ogg/Opus (MediaCodec + Concentus fallback) & EXIF sound-sha256 untuk dashboard maupun perintah .stiker / .s."
                )
                Spacer(Modifier.height(10.dp))
                SwitchSettingRow(
                    title = "Crop Lingkaran (.circle)",
                    description = "Terapkan mask lingkaran transparan untuk foto",
                    checked = circleCrop,
                    onCheckedChange = { circleCrop = it }
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { audioPicker.launch("audio/*") },
                        enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pick_custom_audio_button")
                    ) {
                        Icon(Icons.Outlined.AudioFile, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (customAudioLabel.isBlank()) "Pasang Audio Opsional" else customAudioLabel, maxLines = 1)
                    }
                    if (customAudioLabel.isNotBlank()) {
                        IconButton(onClick = { viewModel.setCustomAudioUri(null) }) {
                            Icon(Icons.Outlined.Close, contentDescription = "Hapus audio terpilih")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Emoji:", style = MaterialTheme.typography.labelMedium)
                    emojiOptions.forEach { emo ->
                        FilterChip(
                            selected = selectedEmoji == emo,
                            onClick = { viewModel.setStickerEmoji(emo) },
                            label = { Text(emo) },
                            modifier = Modifier.heightIn(min = 48.dp)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = {
                            imagePicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        enabled = !busy,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pick_image_sticker_button")
                    ) {
                        Icon(Icons.Outlined.Image, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pilih Foto")
                    }
                    Button(
                        onClick = {
                            videoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
                        },
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pick_video_sticker_button")
                    ) {
                        Icon(Icons.Outlined.VideoFile, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Pilih Video")
                    }
                }

                if (videoPresets.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(
                        "Options Map (Resolusi × FPS)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Spacer(Modifier.height(6.dp))
                    videoPresets.chunked(2).forEach { pair ->
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { opt ->
                                val tag = if (opt.recommended) " ★" else ""
                                FilterChip(
                                    selected = selectedPresetId == opt.id,
                                    onClick = { viewModel.reencodeVideoWithPreset(opt.id, s.stickerOutputMode) },
                                    enabled = !busy,
                                    label = { Text("${opt.label} (~${opt.estimatedKb}KB)$tag", maxLines = 1) },
                                    modifier = Modifier.weight(1f).heightIn(min = 48.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = ttpText,
                        onValueChange = { ttpText = it.take(40) },
                        label = { Text("Teks .ttp") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    FilledTonalButton(
                        onClick = { viewModel.generateTextSticker(ttpText) },
                        enabled = !busy && ttpText.isNotBlank(),
                        modifier = Modifier.height(54.dp)
                    ) {
                        Text("Buat")
                    }
                }

                if (busy) {
                    Spacer(Modifier.height(12.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(4.dp))
                    Text("Mengonversi frame WebP + audio Ogg/Opus...", style = MaterialTheme.typography.labelSmall)
                }

                if (result != null) {
                    val r = result!!
                    Spacer(Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = if (r.success) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        else MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                if (r.success) "Hasil Encoding WebP Valid" else "Encoding Gagal",
                                style = MaterialTheme.typography.titleSmall,
                                color = if (r.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                            if (r.webpPath != null && File(r.webpPath).exists()) {
                                AsyncImage(
                                    model = File(r.webpPath),
                                    contentDescription = "Pratinjau sticker WebP",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.size(120.dp).align(Alignment.CenterHorizontally)
                                )
                            }
                            Text(
                                "WebP: ${formatBytes(r.webpSizeBytes)} | ${r.frameCount}f @ ${r.appliedFps}fps | ${r.appliedDimension}px | Q${r.appliedQuality} | Durasi ${r.durationMs / 1000}d",
                                style = MaterialTheme.typography.labelSmall
                            )
                            if (r.audioPath != null && File(r.audioPath).exists()) {
                                val audExt = File(r.audioPath).extension.uppercase()
                                val totalBytes = r.webpSizeBytes + r.audioSizeBytes
                                Text(
                                    "Audio ($audExt • ${r.audioDurationSec}d): ${formatBytes(r.audioSizeBytes)} | Total: ${formatBytes(totalBytes)} / 1 MB ${if (!r.soundSha256.isNullOrBlank()) "• EXIF sound-sha256 OK" else ""}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.secondary
                                )
                            }
                            if (r.mp4Path != null) {
                                Text("Output MP4 bersuara: ${formatBytes(r.mp4SizeBytes)}", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.secondary)
                            }
                            if (r.retriedWithLighterParams) {
                                Text("Adaptive retry otomatis aktif agar muat ≤ 1 MB.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                            }
                            if (!r.warning.isNullOrBlank()) {
                                Text(r.warning, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.tertiary)
                            }
                            if (!r.error.isNullOrBlank()) {
                                Text(r.error, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }

                            if (r.success && r.webpPath != null) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Text(
                                    "Kirim / Export Stiker ke WhatsApp",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                if (r.audioPath != null && File(r.audioPath).exists()) {
                                    SwitchSettingRow(
                                        title = "Sertakan Audio",
                                        description = "Aktifkan suara pada stiker ini",
                                        checked = includeCompanionAudio,
                                        onCheckedChange = { includeCompanionAudio = it },
                                        testTag = "switch_include_companion_audio"
                                    )
                                    if (includeCompanionAudio && r.audioMimeType?.contains("ogg") == true) {
                                        SwitchSettingRow(
                                            title = "Sound Sticker Asli WhatsApp (134/1/26)",
                                            description = "Kirim 1 gelembung stiker bersuara asli; matikan untuk Voice Note terpisah",
                                            checked = nativeSoundSticker,
                                            onCheckedChange = { nativeSoundSticker = it },
                                            testTag = "switch_native_sound_sticker"
                                        )
                                    }
                                }
                                Button(
                                    onClick = {
                                        viewModel.sendStickerToWhatsApp(
                                            r,
                                            "self",
                                            includeAudio = includeCompanionAudio,
                                            nativeSoundSticker = nativeSoundSticker
                                        )
                                    },
                                    enabled = !sending,
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("send_sticker_self_button")
                                ) {
                                    Icon(Icons.Outlined.SendToMobile, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        if (sending) "Mengirim..."
                                        else "Kirim ke WA Tertaut" + if (selfJid.isNotBlank()) " (${selfJid.substringBefore("@")})" else ""
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedTextField(
                                        value = targetContact,
                                        onValueChange = { targetContact = it },
                                        label = { Text("Nomor / JID Tujuan") },
                                        placeholder = { Text("08123456789 / 628...@s.whatsapp.net") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f).testTag("sticker_target_contact_input")
                                    )
                                    FilledTonalButton(
                                        onClick = {
                                            viewModel.sendStickerToWhatsApp(
                                                r,
                                                targetContact,
                                                includeAudio = includeCompanionAudio,
                                                nativeSoundSticker = nativeSoundSticker
                                            )
                                        },
                                        enabled = !sending && targetContact.isNotBlank(),
                                        modifier = Modifier.height(54.dp).testTag("send_sticker_contact_button")
                                    ) {
                                        Icon(Icons.Outlined.Send, contentDescription = "Kirim ke kontak WA")
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    OutlinedButton(
                                        onClick = { viewModel.shareMediaFile(context, r.webpPath, "image/webp") },
                                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("share_sticker_webp_button")
                                    ) {
                                        Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Export WebP")
                                    }
                                    if (r.audioPath != null && File(r.audioPath).exists()) {
                                        OutlinedButton(
                                            onClick = {
                                                viewModel.shareMediaFile(
                                                    context,
                                                    r.audioPath,
                                                    r.audioMimeType ?: "audio/ogg"
                                                )
                                            },
                                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("share_sticker_audio_button")
                                        ) {
                                            Icon(Icons.Outlined.GraphicEq, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Share Audio")
                                        }
                                    } else if (r.mp4Path != null && File(r.mp4Path).exists()) {
                                        OutlinedButton(
                                            onClick = { viewModel.sendMp4ToWhatsApp(r, targetContact.ifBlank { "self" }) },
                                            enabled = !sending,
                                            modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("send_mp4_wa_button")
                                        ) {
                                            Icon(Icons.Outlined.Videocam, contentDescription = null, modifier = Modifier.size(18.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Kirim MP4")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Sticker Engine Parameters
        item {
            NexusCard {
                SectionHeader("Adaptive FPS Controller & Metadata")
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(
                    value = packName,
                    onValueChange = {
                        packName = it
                        viewModel.updateSetting("stickerPackName", it.trim())
                    },
                    label = { Text("Pack Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = author,
                    onValueChange = {
                        author = it
                        viewModel.updateSetting("stickerAuthor", it.trim())
                    },
                    label = { Text("Author") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                Text("Mode Output Video (.s)", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    modes.take(3).forEach { mode ->
                        FilterChip(
                            selected = s.stickerOutputMode == mode,
                            onClick = { viewModel.updateSetting("stickerOutputMode", mode) },
                            label = { Text(mode) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    modes.drop(3).forEach { mode ->
                        FilterChip(
                            selected = s.stickerOutputMode == mode,
                            onClick = { viewModel.updateSetting("stickerOutputMode", mode) },
                            label = { Text(mode) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                SliderSettingRow(
                    title = "Target WebP Mendekati (~1 MB)",
                    valueLabel = "${s.stickerTargetKb} KB",
                    value = s.stickerTargetKb.toFloat(),
                    range = 200f..4096f,
                    onValueChange = { viewModel.updateSetting("stickerTargetKb", it.roundToInt()) }
                )
                SliderSettingRow(
                    title = "Batas Toleransi WebP (FPS-Adaptif)",
                    valueLabel = "${s.stickerMaxKb} KB",
                    value = s.stickerMaxKb.toFloat(),
                    range = 400f..5120f,
                    onValueChange = { viewModel.updateSetting("stickerMaxKb", it.roundToInt()) }
                )
                SliderSettingRow(
                    title = "Potong Durasi Video Maksimal",
                    valueLabel = "${s.stickerMaxDurationSec} detik",
                    value = s.stickerMaxDurationSec.toFloat(),
                    range = 2f..120f,
                    onValueChange = { viewModel.updateSetting("stickerMaxDurationSec", it.roundToInt()) }
                )
                SliderSettingRow(
                    title = "Batas FPS Maksimal",
                    valueLabel = "${s.stickerMaxFps} fps",
                    value = s.stickerMaxFps.toFloat(),
                    range = 1f..30f,
                    onValueChange = { viewModel.updateSetting("stickerMaxFps", it.roundToInt()) }
                )
                SliderSettingRow(
                    title = "Kualitas Kompresi WebP",
                    valueLabel = "Q${s.stickerWebpQuality}",
                    value = s.stickerWebpQuality.toFloat(),
                    range = 20f..100f,
                    onValueChange = { viewModel.updateSetting("stickerWebpQuality", it.roundToInt()) }
                )
                Spacer(Modifier.height(6.dp))
                SwitchSettingRow(
                    title = "Sertakan Audio Ogg/Opus",
                    description = "Output utama tetap WebP animasi; audio video selalu di-encode ke Ogg/Opus (.ogg) untuk Sound Sticker bersuara",
                    checked = s.stickerIncludeAudioOpus,
                    onCheckedChange = { viewModel.updateSetting("stickerIncludeAudioOpus", it) }
                )
                SwitchSettingRow(
                    title = "Auto-Retry 1× Parameter Lebih Ringan",
                    description = "Coba ulang otomatis bila encoding gagal lalu bersihkan file sementara",
                    checked = s.stickerAutoRetry,
                    onCheckedChange = { viewModel.updateSetting("stickerAutoRetry", it) }
                )
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}
