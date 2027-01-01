package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.R
import com.example.data.model.BackendMode
import com.example.data.model.ConnectionStatus
import com.example.data.model.EmbeddedProcessStatus
import com.example.data.model.WibTime
import com.example.security.SecurityUtils
import com.example.ui.NexusViewModel
import com.example.ui.components.*

@Composable
fun ConnectionScreen(viewModel: NexusViewModel) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val session by viewModel.session.collectAsState()
    val status by viewModel.connectionStatus.collectAsState()
    val embeddedStatus by viewModel.embeddedStatus.collectAsState()
    val embeddedError by viewModel.embeddedError.collectAsState()
    val restartCount by viewModel.embeddedRestartCount.collectAsState()
    val pairingCode by viewModel.pairingCode.collectAsState()
    val connectedJid by viewModel.connectedJid.collectAsState()
    val lastError by viewModel.lastConnectionError.collectAsState()
    val isPairing by viewModel.isPairingLoading.collectAsState()
    val hasToken by viewModel.hasBackendToken.collectAsState()

    val backendMode = remember(settings.backendMode) { BackendMode.fromRaw(settings.backendMode) }
    val binaryBundled = remember { viewModel.isEmbeddedBinaryBundled() }

    var phoneInput by remember(session.phoneNumber) { mutableStateOf(session.phoneNumber) }
    var backendUrl by remember(session.backendUrl) { mutableStateOf(session.backendUrl.ifBlank { "http://127.0.0.1:8765" }) }
    var tokenInput by remember { mutableStateOf("") }

    val phoneCheck = remember(phoneInput) {
        if (phoneInput.isBlank()) null else SecurityUtils.validateAndNormalizePhone(phoneInput)
    }
    val previewPainter = if (LocalInspectionMode.current) painterResource(R.drawable.img_pairing_guide) else null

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
                    model = R.drawable.img_pairing_guide,
                    contentDescription = stringResource(R.string.cd_pairing_banner),
                    placeholder = previewPainter,
                    error = previewPainter,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxWidth().height(150.dp)
                )
            }
        }

        // Connection Status + Backend Mode Selector
        item {
            NexusCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Status Koneksi WhatsApp", style = MaterialTheme.typography.titleSmall)
                        if (connectedJid.isNotBlank() && status == ConnectionStatus.CONNECTED) {
                            Text(
                                "JID: $connectedJid",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (session.lastConnectedAt > 0L) {
                            Text(
                                "Terakhir terhubung: ${WibTime.formatDateTime(session.lastConnectedAt)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    StatusPill(status = status)
                }

                Spacer(Modifier.height(14.dp))
                Text("Mode Backend", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = backendMode == BackendMode.EMBEDDED,
                        onClick = { viewModel.setBackendMode(BackendMode.EMBEDDED) },
                        label = { Text("Embedded (Tanpa Termux)") },
                        leadingIcon = { Icon(Icons.Outlined.Memory, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f).testTag("mode_embedded_chip")
                    )
                    FilterChip(
                        selected = backendMode == BackendMode.EXTERNAL,
                        onClick = { viewModel.setBackendMode(BackendMode.EXTERNAL) },
                        label = { Text("External (Termux/VPS)") },
                        leadingIcon = { Icon(Icons.Outlined.Cloud, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f).testTag("mode_external_chip")
                    )
                }

                if (backendMode == BackendMode.EMBEDDED) {
                    Spacer(Modifier.height(10.dp))
                    val badgeColor = when (embeddedStatus) {
                        EmbeddedProcessStatus.RUNNING -> MaterialTheme.colorScheme.primary
                        EmbeddedProcessStatus.STARTING -> MaterialTheme.colorScheme.secondary
                        EmbeddedProcessStatus.UNAVAILABLE -> MaterialTheme.colorScheme.tertiary
                        EmbeddedProcessStatus.ERROR -> MaterialTheme.colorScheme.error
                        EmbeddedProcessStatus.STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = badgeColor.copy(alpha = 0.14f),
                        border = BorderStroke(1.dp, badgeColor.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        "Engine Embedded (libnexusbackend.so)",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                    Text(
                                        if (binaryBundled) "Loopback: http://127.0.0.1:8765 • Restart: $restartCount"
                                        else "Binary belum dibundel dalam preview APK ini",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Surface(
                                    shape = RoundedCornerShape(8.dp),
                                    color = badgeColor.copy(alpha = 0.22f)
                                ) {
                                    Text(
                                        embeddedStatus.label,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = badgeColor,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                            if (!embeddedError.isNullOrBlank()) {
                                Text(
                                    embeddedError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = badgeColor
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                                FilledTonalButton(
                                    onClick = { viewModel.startEmbeddedBackend() },
                                    enabled = embeddedStatus != EmbeddedProcessStatus.RUNNING && embeddedStatus != EmbeddedProcessStatus.STARTING,
                                    modifier = Modifier.weight(1f).testTag("embedded_start_button")
                                ) {
                                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Start")
                                }
                                OutlinedButton(
                                    onClick = { viewModel.stopEmbeddedBackend() },
                                    enabled = embeddedStatus == EmbeddedProcessStatus.RUNNING || embeddedStatus == EmbeddedProcessStatus.STARTING,
                                    modifier = Modifier.weight(1f).testTag("embedded_stop_button")
                                ) {
                                    Icon(Icons.Outlined.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Stop")
                                }
                                OutlinedButton(
                                    onClick = { viewModel.checkBackendHealth("http://127.0.0.1:8765") },
                                    modifier = Modifier.testTag("backend_health_button")
                                ) {
                                    Icon(Icons.Outlined.MonitorHeart, contentDescription = "Health Check", modifier = Modifier.size(16.dp))
                                }
                            }
                        }
                    }
                }

                if (!lastError.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = lastError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(12.dp)
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("Profil Companion WhatsApp (Sesi Tertaut)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.companionProfile == "SAFARI_MACOS",
                        onClick = { viewModel.setCompanionProfile("SAFARI_MACOS") },
                        label = { Text("Safari (macOS) ★") },
                        leadingIcon = { Icon(Icons.Outlined.LaptopMac, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("profile_safari_macos_chip")
                    )
                    FilterChip(
                        selected = settings.companionProfile == "CHROME_ANDROID",
                        onClick = { viewModel.setCompanionProfile("CHROME_ANDROID") },
                        label = { Text("Chrome (Android)") },
                        leadingIcon = { Icon(Icons.Outlined.PhoneAndroid, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("profile_chrome_android_chip")
                    )
                }
                Spacer(Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = settings.companionProfile == "WINDOWS",
                        onClick = { viewModel.setCompanionProfile("WINDOWS") },
                        label = { Text("Windows Desktop") },
                        leadingIcon = { Icon(Icons.Outlined.DesktopWindows, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("profile_windows_chip")
                    )
                    FilterChip(
                        selected = settings.companionProfile == "ANDROID",
                        onClick = { viewModel.setCompanionProfile("ANDROID") },
                        label = { Text("Android Native") },
                        leadingIcon = { Icon(Icons.Outlined.PhonelinkSetup, contentDescription = null, modifier = Modifier.size(16.dp)) },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("profile_android_chip")
                    )
                }
                Text(
                    "Rekomendasi ViewOnce / Anti-Edit (gaya Al-Jin): pilih Safari (macOS) atau Chrome (Android), tekan Reset Sesi, lalu pairing ulang.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        // Phone Number Pairing Form (Primary Method - NO QR required!)
        item {
            NexusCard {
                SectionHeader(
                    "Pairing Nomor Telepon (Wajib)",
                    "Tanpa kode pairing palsu. Kode diambil langsung dari WhatsApp Multi-Device via engine Go whatsmeow."
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = phoneInput,
                    onValueChange = { phoneInput = it },
                    label = { Text("Nomor WhatsApp (+62...)") },
                    placeholder = { Text("+6281234567890") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Phone),
                    isError = phoneCheck != null && !phoneCheck.isValid,
                    supportingText = {
                        when {
                            phoneCheck == null -> Text("Mendukung format +62 atau 08xx (dikonversi otomatis ke 628xx).")
                            phoneCheck.isValid -> Text("Format valid: ${phoneCheck.formattedDisplay}", color = MaterialTheme.colorScheme.primary)
                            else -> Text(phoneCheck.errorMessage.orEmpty(), color = MaterialTheme.colorScheme.error)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("phone_number_input")
                )

                if (backendMode == BackendMode.EXTERNAL) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = backendUrl,
                        onValueChange = { backendUrl = it },
                        label = { Text("URL Backend External (Opsional)") },
                        placeholder = { Text("http://127.0.0.1:8765 atau https://bot.domain.com") },
                        singleLine = true,
                        supportingText = { Text("HTTP hanya diizinkan ke 127.0.0.1/localhost. Gunakan HTTPS untuk VPS remote.") },
                        modifier = Modifier.fillMaxWidth().testTag("backend_url_input")
                    )

                    Spacer(Modifier.height(8.dp))
                    SecretInputField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = "Bearer Token Backend (Opsional)",
                        placeholder = "Masukkan token autentikasi backend",
                        isConfigured = hasToken
                    )
                    if (tokenInput.isNotBlank()) {
                        Spacer(Modifier.height(6.dp))
                        TextButton(onClick = {
                            viewModel.saveBackendToken(tokenInput)
                            tokenInput = ""
                        }) {
                            Text("Simpan Token Terenkripsi")
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = { viewModel.checkBackendHealth(backendUrl) }) {
                        Icon(Icons.Outlined.MonitorHeart, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Tes Koneksi /health")
                    }
                } else {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Autentikasi token loopback dibuat & dienkripsi otomatis di Android Keystore. Tidak perlu mengisi URL atau token manual.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = {
                        val effectiveUrl = if (backendMode == BackendMode.EMBEDDED) "http://127.0.0.1:8765" else backendUrl
                        viewModel.saveBackendUrl(effectiveUrl)
                        viewModel.requestPairing(phoneInput, effectiveUrl)
                    },
                    enabled = !isPairing && phoneCheck?.isValid == true,
                    modifier = Modifier.fillMaxWidth().height(50.dp).testTag("request_pairing_button")
                ) {
                    if (isPairing) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Meminta Pairing Code...")
                    } else {
                        Icon(Icons.Outlined.PhonelinkLock, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Connect & Minta Pairing Code")
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        onClick = { viewModel.reconnect() },
                        modifier = Modifier.weight(1f).testTag("connection_reconnect_button")
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reconnect")
                    }
                    OutlinedButton(
                        onClick = { viewModel.disconnect() },
                        modifier = Modifier.weight(1f).testTag("connection_disconnect_button")
                    ) {
                        Icon(Icons.Outlined.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Disconnect")
                    }
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = { viewModel.logoutSession() },
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("connection_logout_button")
                ) {
                    Icon(Icons.Outlined.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Reset Sesi & Ganti Perangkat Tertaut")
                }
            }
        }

        // Pairing Code Display Card
        if (pairingCode.isNotBlank()) {
            item {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(18.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                "KODE PAIRING WHATSAPP",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = pairingCode,
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 4.sp
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        IconButton(onClick = {
                            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cb.setPrimaryClip(ClipData.newPlainText("Pairing Code", pairingCode))
                        }) {
                            Icon(
                                Icons.Outlined.ContentCopy,
                                contentDescription = stringResource(R.string.cd_copy_code),
                                tint = MaterialTheme.colorScheme.tertiary
                            )
                        }
                    }
                }
            }
        }

        // Step-by-step instructions (Standalone Single-APK default)
        item {
            NexusCard {
                SectionHeader(
                    if (backendMode == BackendMode.EMBEDDED) "Langkah Pairing Standalone (Tanpa Termux)"
                    else "Langkah Pairing Mode External (Opsional)"
                )
                Spacer(Modifier.height(10.dp))
                val steps = if (backendMode == BackendMode.EMBEDDED) {
                    listOf(
                        "1. Engine backend Go otomatis berjalan dari dalam APK saat mode Embedded aktif.",
                        "2. Pastikan status engine menunjukkan RUNNING (lihat tab Logs → filter BACKEND bila error).",
                        "3. Masukkan nomor WhatsApp lengkap (+62...) lalu tekan Connect & Minta Pairing Code.",
                        "4. Buka WhatsApp di HP > Setelan > Perangkat Tertaut > Tautkan dengan nomor telepon.",
                        "5. Masukkan 8 karakter kode pairing yang tampil di aplikasi.",
                        "6. Sesi tersimpan aman di penyimpanan internal aplikasi (nexus_wa.db)."
                    )
                } else {
                    listOf(
                        "1. Gunakan mode ini hanya jika Anda menjalankan backend di VPS/Docker/Termux terpisah.",
                        "2. Isi URL Backend (HTTPS untuk VPS, http://127.0.0.1:8765 untuk lokal) dan Bearer Token bila aktif.",
                        "3. Tekan Tes Koneksi /health untuk memastikan server aktif.",
                        "4. Masukkan nomor WhatsApp (+62...) lalu tekan Connect & Minta Pairing Code.",
                        "5. Masukkan 8 karakter kode pairing di WhatsApp > Perangkat Tertaut."
                    )
                }
                steps.forEach { step ->
                    Text(
                        step,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 3.dp)
                    )
                }
            }
        }
        item { Spacer(Modifier.height(12.dp)) }
    }
}
