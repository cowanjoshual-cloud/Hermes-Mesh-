package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Forum
import androidx.compose.material.icons.filled.SmartToy
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.credentials.CredentialManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ai.JarvisOrchestrator
import com.example.ai.JarvisVoiceEngine
import com.example.auth.authStateFlow
import com.example.auth.signOutUser
import com.example.data.cloud.CloudMeshRepository
import com.example.firebase.configureAppCheck
import com.example.model.LiveBlueprintState
import com.example.model.TailnetSettings
import com.example.model.ThreadMode
import com.example.service.HermesMeshService
import androidx.compose.runtime.saveable.rememberSaveable
import com.example.ui.MeshViewModel
import com.example.ui.PrivateRoomViewModel
import com.example.ui.screens.AgentManagerScreen
import com.example.ui.screens.AuthSplashScreen
import com.example.ui.screens.ForgeScreen
import com.example.ui.screens.PrivateRoomScreen
import com.example.ui.screens.RoomScreen
import com.example.ui.screens.TailnetSheet
import com.example.ui.theme.HermesMeshTheme
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

@Serializable
data object RoomRoute

@Serializable
data object AgentManagerRoute

@Serializable
data object ForgeRoute

private data class TopLevelDestination<T : Any>(
    val key: String,
    val route: T,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

class MainActivity : ComponentActivity() {

    override fun onStart() {
        super.onStart()
        HermesMeshApp.isAppInForeground = true
        (application as HermesMeshApp).tailscaleMonitor.refresh()
    }

    override fun onStop() {
        HermesMeshApp.isAppInForeground = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Configure Firebase App Check BEFORE Firebase AI Logic or Firestore initialization
        configureAppCheck(this, intent)
        enableEdgeToEdge()
        setContent {
            val privateRoom: PrivateRoomViewModel = viewModel()
            var showPrivateRoom by rememberSaveable {
                mutableStateOf(BuildConfig.PRIVATE_ROOM_ONLY || privateRoom.state.value.address.isNotBlank())
            }
            if (showPrivateRoom) {
                HermesMeshTheme(blueprint = LiveBlueprintState()) {
                    PrivateRoomScreen(
                        privateRoom,
                        onOpenWorkspace = if (BuildConfig.PRIVATE_ROOM_ONLY) null else ({ showPrivateRoom = false })
                    )
                }
                return@setContent
            }
            BackHandler(enabled = privateRoom.state.value.address.isNotBlank()) { showPrivateRoom = true }
            val app = application as HermesMeshApp
            val currentUser by Firebase.auth.authStateFlow()
                .collectAsStateWithLifecycle(initialValue = Firebase.auth.currentUser)
            val localSettings by app.repository.settings.collectAsStateWithLifecycle(initialValue = TailnetSettings())
            val coroutineScope = rememberCoroutineScope()
            var activeBlueprint by remember { mutableStateOf(LiveBlueprintState()) }

            HermesMeshTheme(blueprint = activeBlueprint) {
                val activeUser = currentUser
                if (activeUser == null || !localSettings.setupCompleted) {
                    AuthSplashScreen(
                        currentUser = activeUser,
                        initialOperatorName = localSettings.operatorName,
                        onOpenPrivateRoom = { showPrivateRoom = true },
                        onConfirmAndBoot = { confirmedName, _ ->
                            app.repository.updateSettings {
                                it.copy(
                                    operatorName = confirmedName,
                                    setupCompleted = true
                                )
                            }
                        }
                    )
                } else {
                    key(activeUser.uid) {
                        val db = remember(app) {
                            FirebaseFirestore.getInstance(app.getString(R.string.firestore_database_id))
                        }
                        val cloudRepo = remember(db) { CloudMeshRepository(db) }
                        val orchestrator = remember { JarvisOrchestrator() }
                        val voiceEngine = remember(app) { JarvisVoiceEngine(app) }
                        val credentialManager = remember(app) { CredentialManager.create(app) }

                        val factory = remember(activeUser.uid) {
                            object : ViewModelProvider.Factory {
                                @Suppress("UNCHECKED_CAST")
                                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                                    return MeshViewModel(
                                        currentUserId = activeUser.uid,
                                        meshRepository = app.repository,
                                        cloudRepository = cloudRepo,
                                        jarvisOrchestrator = orchestrator,
                                        voiceEngine = voiceEngine,
                                        onStartService = { HermesMeshService.start(app) },
                                        onStopService = { HermesMeshService.stop(app) }
                                    ) as T
                                }
                            }
                        }

                        val meshViewModel: MeshViewModel = viewModel(
                            key = activeUser.uid,
                            factory = factory
                        )

                        HermesMeshRoot(
                            viewModel = meshViewModel,
                            userEmail = activeUser.email,
                            onOpenPrivateRoom = { showPrivateRoom = true },
                            onBlueprintChanged = { activeBlueprint = it },
                            onSignOut = {
                                signOutUser(
                                    credentialManager = credentialManager,
                                    scope = coroutineScope,
                                    onSignOutComplete = {
                                        app.repository.updateSettings { it.copy(setupCompleted = false) }
                                    }
                                )
                            }
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HermesMeshRoot(
    viewModel: MeshViewModel,
    userEmail: String?,
    onBlueprintChanged: (LiveBlueprintState) -> Unit,
    onOpenPrivateRoom: () -> Unit,
    onSignOut: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    var showTailnetSheet by remember { mutableStateOf(false) }

    LaunchedEffect(state.blueprint) {
        onBlueprintChanged(state.blueprint)
    }

    LaunchedEffect(state.cloudError) {
        val err = state.cloudError
        if (!err.isNullOrBlank()) {
            snackbarHostState.showSnackbar(err)
            viewModel.clearCloudError()
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            coroutineScope.launch {
                snackbarHostState.showSnackbar("Enable notifications in settings for reply alerts")
            }
        }
    }

    val requestNotificationsIfNeeded: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val status = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            )
            if (status != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(state.settings.backgroundServiceEnabled) {
        if (state.settings.backgroundServiceEnabled) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            HermesMeshService.start(context)
        }
    }

    val allDestinations = remember {
        mapOf(
            "MESH" to TopLevelDestination(
                key = "MESH",
                route = RoomRoute,
                labelRes = R.string.nav_chat,
                selectedIcon = Icons.Filled.Forum,
                unselectedIcon = Icons.Outlined.Forum,
                testTag = "nav_chat"
            ),
            "NODES" to TopLevelDestination(
                key = "NODES",
                route = AgentManagerRoute,
                labelRes = R.string.nav_agents,
                selectedIcon = Icons.Filled.SmartToy,
                unselectedIcon = Icons.Outlined.SmartToy,
                testTag = "nav_agents"
            ),
            "FORGE" to TopLevelDestination(
                key = "FORGE",
                route = ForgeRoute,
                labelRes = R.string.nav_forge,
                selectedIcon = Icons.Filled.AutoFixHigh,
                unselectedIcon = Icons.Outlined.AutoFixHigh,
                testTag = "nav_forge"
            )
        )
    }

    val orderedDestinations = remember(state.blueprint.tabOrder) {
        val ordered = state.blueprint.tabOrder.mapNotNull { allDestinations[it.uppercase()] }
        val remaining = allDestinations.values.filter { d -> ordered.none { it.key == d.key } }
        (ordered + remaining)
    }

    val navBackStackEntry by navController.currentBackStackEntryAsState()
    val currentDestination = navBackStackEntry?.destination

    val navigateToTopLevel: (Any) -> Unit = { targetRoute ->
        navController.navigate(targetRoute) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    val showToast: (String) -> Unit = { msg ->
        coroutineScope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(msg)
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val useRail = maxWidth >= 600.dp
        val isImeVisible = WindowInsets.isImeVisible

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail && !isImeVisible) {
                    NavigationBar(
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        orderedDestinations.forEach { dest ->
                            val selected = currentDestination?.hasRoute(dest.route::class) == true
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateToTopLevel(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer
                                ),
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surface,
                        modifier = Modifier.fillMaxHeight()
                    ) {
                        orderedDestinations.forEach { dest ->
                            val selected = currentDestination?.hasRoute(dest.route::class) == true
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateToTopLevel(dest.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                        contentDescription = stringResource(dest.labelRes)
                                    )
                                },
                                label = { Text(stringResource(dest.labelRes)) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = MaterialTheme.colorScheme.primary,
                                    selectedTextColor = MaterialTheme.colorScheme.primary,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer
                                ),
                                modifier = Modifier.testTag(dest.testTag)
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Box(modifier = Modifier.weight(1f)) {
                        NavHost(
                            navController = navController,
                            startDestination = RoomRoute
                        ) {
                            composable<RoomRoute> {
                                RoomScreen(
                                    state = state,
                                    onSelectThread = viewModel::selectThread,
                                    onToggleTarget = viewModel::toggleTargetSelection,
                                    onCreateConversation = viewModel::createNewConversation,
                                    onToggleThreadPaused = viewModel::toggleThreadPaused,
                                    onDeleteThread = viewModel::deleteThread,
                                    onSendMessage = viewModel::sendMessage,
                                    onStartVoiceCommand = viewModel::startVoiceCommand,
                                    onStopVoiceCommand = viewModel::stopVoiceCommand,
                                    onStopSpeaking = { viewModel.voiceEngine.stopSpeaking() },
                                    onRescanDiscovery = { viewModel.runJarvisAutoDiscovery(speakProgress = false) },
                                    onRunWidget = viewModel::runDynamicWidget,
                                    onOpenSettings = { showTailnetSheet = true },
                                    onShowToast = showToast
                                )
                            }

                            composable<AgentManagerRoute> {
                                AgentManagerScreen(
                                    state = state,
                                    onAddHermes = viewModel::addHermesToNextSlot,
                                    onSaveSlot = viewModel::saveAgentSlot,
                                    onClearSlot = viewModel::clearAgentSlot,
                                    onMessageAgent = { nickname ->
                                        viewModel.createNewConversation(
                                            title = "Chat with $nickname",
                                            mode = ThreadMode.MULTI_SELECT,
                                            participants = listOf(nickname),
                                            autoRelayTurns = 0
                                        )
                                        navigateToTopLevel(RoomRoute)
                                    },
                                    onAutoFind = {
                                        viewModel.runJarvisAutoDiscovery(speakProgress = false)
                                        showToast("Scanning for computers…")
                                    },
                                    onImportTailscalePeers = { rawText, apiKey ->
                                        viewModel.importTailscaleStatusOrIps(rawText, apiKey) { count ->
                                            if (count > 0) {
                                                showToast("Added $count computer(s)")
                                            }
                                        }
                                    },
                                    onOpenTailscaleApp = viewModel::openTailscaleApp,
                                    buildBridgeCommand = viewModel::buildBridgeCommand,
                                    buildOneLineInstaller = viewModel::buildOneLineInstallerCommand,
                                    onShowToast = showToast
                                )
                            }

                            composable<ForgeRoute> {
                                ForgeScreen(
                                    state = state,
                                    onAskJarvisReshape = { prompt -> viewModel.askJarvis(prompt, speakResult = true) },
                                    onApplyPreset = viewModel::applyPresetTheme,
                                    onApplyPatch = viewModel::applyPatchAndSave,
                                    onRollback = viewModel::rollbackBlueprint,
                                    onUpdateDensity = viewModel::updateLayoutDensity,
                                    onAddRule = { spec -> viewModel.saveRuleSpec(spec) },
                                    onToggleRule = viewModel::toggleRuleEnabled,
                                    onDeleteRule = viewModel::deleteRule,
                                    onAddWidget = viewModel::saveWidget,
                                    onRunWidget = { widget ->
                                        viewModel.runDynamicWidget(widget)
                                        showToast("Ran ${widget.title}")
                                    },
                                    onDeleteWidget = viewModel::deleteWidget,
                                    onOpenSettings = { showTailnetSheet = true },
                                    onSelectVoice = viewModel::setJarvisVoice,
                                    onTestVoice = viewModel::testJarvisVoice,
                                    onToggleJarvisAutonomous = viewModel::setJarvisAutonomousMode
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (showTailnetSheet) {
        TailnetSheet(
            state = state,
            userEmail = userEmail,
            onDismiss = { showTailnetSheet = false },
            onOpenTailscaleApp = viewModel::openTailscaleApp,
            onOpenPrivateRoom = {
                showTailnetSheet = false
                onOpenPrivateRoom()
            },
            onAutoFindRoom = {
                viewModel.runJarvisAutoDiscovery()
                showToast("Jarvis scanning Tailnet & LAN…")
            },
            onSaveSettings = viewModel::updateTailnetSettings,
            onRequestNotificationPermission = requestNotificationsIfNeeded,
            onToggleVoice = viewModel::toggleVoiceEnabled,
            onSelectVoice = viewModel::setJarvisVoice,
            onTestVoice = viewModel::testJarvisVoice,
            onSaveTailscaleApiKey = viewModel::saveTailscaleApiKeyAndRescan,
            onSignOut = {
                showTailnetSheet = false
                onSignOut()
            },
            buildOneLineInstaller = viewModel::buildOneLineInstallerCommand,
            onShowToast = showToast
        )
    }
}
