package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.model.BotDestination
import com.example.security.configureAppCheck
import com.example.service.BotForegroundService
import com.example.ui.NexusViewModel
import com.example.ui.screens.*
import com.example.ui.theme.NexusTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureAppCheck(this, intent)
        enableEdgeToEdge()
        try {
            BotForegroundService.start(this)
        } catch (_: Exception) {
            // Android 12+ background start restrictions handled gracefully
        }
        setContent {
            val vm: NexusViewModel = viewModel()
            val settings by vm.settings.collectAsState()
            NexusTheme(darkTheme = settings.darkTheme) {
                NexusRootApp(viewModel = vm)
            }
        }
    }
}

private fun destinationIcon(dest: BotDestination): ImageVector = when (dest) {
    BotDestination.DASHBOARD -> Icons.Outlined.Dashboard
    BotDestination.CONNECTION -> Icons.Outlined.PhonelinkLock
    BotDestination.FEATURES -> Icons.Outlined.Tune
    BotDestination.STICKER -> Icons.Outlined.AutoAwesome
    BotDestination.ANTI_DELETE -> Icons.Outlined.History
    BotDestination.VIEW_ONCE -> Icons.Outlined.Visibility
    BotDestination.DOWNLOADER -> Icons.Outlined.Download
    BotDestination.GROUPS -> Icons.Outlined.Groups
    BotDestination.AI -> Icons.Outlined.Psychology
    BotDestination.COMMANDS -> Icons.Outlined.Terminal
    BotDestination.LOGS -> Icons.Outlined.ReceiptLong
    BotDestination.ADVANCED -> Icons.Outlined.Settings
    BotDestination.ABOUT -> Icons.Outlined.Info
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NexusRootApp(viewModel: NexusViewModel) {
    var current by remember { mutableStateOf(BotDestination.DASHBOARD) }
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val banner by viewModel.banner.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(banner) {
        val currentBanner = banner ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(currentBanner.text)
        viewModel.dismissBanner()
    }

    // Back gesture / button navigates secondary screens cleanly back to Dashboard
    BackHandler(enabled = current != BotDestination.DASHBOARD || drawerState.isOpen) {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else {
            current = BotDestination.DASHBOARD
        }
    }

    val primaryTabs = remember {
        listOf(
            BotDestination.DASHBOARD,
            BotDestination.CONNECTION,
            BotDestination.STICKER,
            BotDestination.COMMANDS,
            BotDestination.LOGS
        )
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isExpanded = maxWidth >= 840.dp

        ModalNavigationDrawer(
            drawerState = drawerState,
            drawerContent = {
                ModalDrawerSheet(modifier = Modifier.widthIn(max = 300.dp)) {
                    Column(
                        modifier = Modifier
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 16.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) {
                            Text("NEXUS BOT", style = MaterialTheme.typography.headlineSmall, color = MaterialTheme.colorScheme.primary)
                            Text("Multi-Device Command Center", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                        BotDestination.entries.forEach { dest ->
                            NavigationDrawerItem(
                                label = { Text(dest.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                selected = current == dest,
                                icon = { Icon(destinationIcon(dest), contentDescription = null) },
                                onClick = {
                                    current = dest
                                    scope.launch { drawerState.close() }
                                },
                                modifier = Modifier
                                    .padding(NavigationDrawerItemDefaults.ItemPadding)
                                    .testTag("drawer_item_${dest.name.lowercase()}")
                            )
                        }
                    }
                }
            }
        ) {
            Scaffold(
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text(current.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    current.subtitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        },
                        navigationIcon = {
                            if (current == BotDestination.DASHBOARD) {
                                IconButton(
                                    onClick = { scope.launch { drawerState.open() } },
                                    modifier = Modifier.testTag("open_drawer_button")
                                ) {
                                    Icon(Icons.Filled.Menu, contentDescription = stringResource(R.string.cd_open_menu))
                                }
                            } else {
                                IconButton(
                                    onClick = { current = BotDestination.DASHBOARD },
                                    modifier = Modifier.testTag("navigate_back_button")
                                ) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.cd_navigate_back))
                                }
                            }
                        },
                        actions = {
                            IconButton(onClick = { scope.launch { drawerState.open() } }) {
                                Icon(Icons.Outlined.GridView, contentDescription = "Semua halaman")
                            }
                        }
                    )
                },
                bottomBar = {
                    if (!isExpanded) {
                        NavigationBar {
                            primaryTabs.forEach { tab ->
                                NavigationBarItem(
                                    selected = current == tab,
                                    onClick = { current = tab },
                                    icon = { Icon(destinationIcon(tab), contentDescription = tab.title) },
                                    label = { Text(tab.title.substringBefore(" "), maxLines = 1) },
                                    modifier = Modifier.testTag("bottom_nav_${tab.name.lowercase()}")
                                )
                            }
                        }
                    }
                },
                snackbarHost = { SnackbarHost(snackbarHostState) }
            ) { innerPadding ->
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                ) {
                    if (isExpanded) {
                        NavigationRail(modifier = Modifier.fillMaxHeight()) {
                            primaryTabs.forEach { tab ->
                                NavigationRailItem(
                                    selected = current == tab,
                                    onClick = { current = tab },
                                    icon = { Icon(destinationIcon(tab), contentDescription = tab.title) },
                                    label = { Text(tab.title.substringBefore(" "), maxLines = 1) }
                                )
                            }
                        }
                    }

                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.TopCenter
                    ) {
                        Box(modifier = Modifier.fillMaxSize().widthIn(max = 840.dp)) {
                            when (current) {
                                BotDestination.DASHBOARD -> DashboardScreen(viewModel) { current = it }
                                BotDestination.CONNECTION -> ConnectionScreen(viewModel)
                                BotDestination.FEATURES -> FeatureSettingsScreen(viewModel)
                                BotDestination.STICKER -> StickerSettingsScreen(viewModel)
                                BotDestination.ANTI_DELETE -> AntiDeleteSettingsScreen(viewModel)
                                BotDestination.VIEW_ONCE -> ViewOnceSettingsScreen(viewModel)
                                BotDestination.DOWNLOADER -> DownloaderSettingsScreen(viewModel)
                                BotDestination.GROUPS -> GroupManagementScreen(viewModel)
                                BotDestination.AI -> AiSettingsScreen(viewModel)
                                BotDestination.COMMANDS -> CommandListScreen(viewModel)
                                BotDestination.LOGS -> ActivityLogsScreen(viewModel)
                                BotDestination.ADVANCED -> AdvancedSettingsScreen(viewModel)
                                BotDestination.ABOUT -> AboutScreen()
                            }
                        }
                    }
                }
            }
        }
    }
}
