package com.carlog.app

import android.Manifest
import android.annotation.SuppressLint
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.carlog.app.service.DriveSessionForegroundService
import com.carlog.app.service.RecordingMode
import com.carlog.app.ui.CarLogViewModel
import com.carlog.app.ui.HealthAndMileageScreen
import com.carlog.app.ui.HomeScreen
import com.carlog.app.ui.LiveDashboardScreen
import com.carlog.app.ui.SettingsScreen
import com.carlog.app.ui.TripDetailScreen
import com.carlog.app.ui.TripDetailUiState
import com.carlog.app.ui.theme.BgCanvas
import com.carlog.app.ui.theme.BgCard
import com.carlog.app.ui.theme.BgCardAlt
import com.carlog.app.ui.theme.CarLogTheme
import com.carlog.app.ui.theme.TextMuted
import com.carlog.app.ui.theme.TextPrimary
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.regex.Pattern

class MainActivity : ComponentActivity() {
    private val viewModel: CarLogViewModel by viewModels()
    private val pendingTripDeepLink = MutableStateFlow<String?>(null)

    private val permissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ -> }

    private val companionLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { _ ->
        startObservingObdPresenceIfAssociated()
    }

    private val importJsonlLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { viewModel.importJsonl(it) } }

    private val importDbLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let { viewModel.importPythonDb(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestCorePermissions()
        startObservingObdPresenceIfAssociated()
        consumeTripDeepLink(intent)

        setContent {
            CarLogTheme {
                val navController = rememberNavController()
                val snackbarHostState = remember { SnackbarHostState() }
                val banner by viewModel.statusBanner.collectAsStateWithLifecycle()
                val deepLinkTripId by pendingTripDeepLink.collectAsStateWithLifecycle()
                var insightsSubTab by rememberSaveable { mutableIntStateOf(0) }

                LaunchedEffect(banner) {
                    banner?.let {
                        snackbarHostState.showSnackbar(it)
                        viewModel.clearBanner()
                    }
                }

                val openTrip: (String) -> Unit = remember(navController) {
                    { tid ->
                        navController.navigate("trip/${Uri.encode(tid)}") {
                            launchSingleTop = true
                        }
                    }
                }

                LaunchedEffect(deepLinkTripId) {
                    val tid = deepLinkTripId
                    if (!tid.isNullOrBlank()) {
                        pendingTripDeepLink.value = null
                        openTrip(tid)
                    }
                }

                val backStack by navController.currentBackStackEntryAsState()
                val route = backStack?.destination?.route ?: "home"

                val navigateTab: (String) -> Unit = remember(navController) {
                    { targetRoute ->
                        navController.navigate(targetRoute) {
                            popUpTo(navController.graph.findStartDestination().id) {
                                saveState = true
                            }
                            launchSingleTop = true
                            restoreState = true
                        }
                    }
                }

                val toggleObdRecorder: () -> Unit = remember(viewModel) {
                    {
                        val rec = viewModel.recorderStatus.value
                        if (rec.running && rec.mode == RecordingMode.OBD_AND_GPS) {
                            DriveSessionForegroundService.stop(this@MainActivity)
                        } else {
                            DriveSessionForegroundService.start(this@MainActivity)
                        }
                    }
                }

                val toggleGpsDrive: () -> Unit = remember(viewModel) {
                    {
                        val rec = viewModel.recorderStatus.value
                        if (rec.running && rec.mode == RecordingMode.GPS_ONLY) {
                            DriveSessionForegroundService.stop(this@MainActivity)
                        } else {
                            DriveSessionForegroundService.startGpsOnly(this@MainActivity)
                        }
                    }
                }

                val navItemColors = NavigationBarItemDefaults.colors(
                    selectedIconColor = TextPrimary,
                    selectedTextColor = TextPrimary,
                    indicatorColor = BgCardAlt,
                    unselectedIconColor = TextMuted,
                    unselectedTextColor = TextMuted,
                )

                Scaffold(
                    containerColor = BgCanvas,
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        if (!route.startsWith("trip/")) {
                            NavigationBar(
                                containerColor = BgCard,
                                tonalElevation = 0.dp,
                                modifier = Modifier.height(80.dp),
                            ) {
                                NavigationBarItem(
                                    selected = route == "home",
                                    onClick = { navigateTab("home") },
                                    colors = navItemColors,
                                    icon = { Icon(Icons.Default.Home, contentDescription = stringResource(R.string.nav_home)) },
                                    label = {
                                        Text(
                                            stringResource(R.string.nav_home),
                                            fontSize = 12.sp,
                                            fontWeight = if (route == "home") FontWeight.Bold else FontWeight.Medium,
                                        )
                                    },
                                )
                                NavigationBarItem(
                                    selected = route == "live",
                                    onClick = { navigateTab("live") },
                                    colors = navItemColors,
                                    icon = { Icon(Icons.Default.Speed, contentDescription = stringResource(R.string.nav_live)) },
                                    label = {
                                        Text(
                                            stringResource(R.string.nav_live),
                                            fontSize = 12.sp,
                                            fontWeight = if (route == "live") FontWeight.Bold else FontWeight.Medium,
                                        )
                                    },
                                )
                                NavigationBarItem(
                                    selected = route == "insights",
                                    onClick = { navigateTab("insights") },
                                    colors = navItemColors,
                                    icon = { Icon(Icons.Default.DirectionsCar, contentDescription = stringResource(R.string.nav_insights)) },
                                    label = {
                                        Text(
                                            stringResource(R.string.nav_insights),
                                            fontSize = 12.sp,
                                            fontWeight = if (route == "insights") FontWeight.Bold else FontWeight.Medium,
                                        )
                                    },
                                )
                                NavigationBarItem(
                                    selected = route == "settings",
                                    onClick = { navigateTab("settings") },
                                    colors = navItemColors,
                                    icon = { Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.nav_settings)) },
                                    label = {
                                        Text(
                                            stringResource(R.string.nav_settings),
                                            fontSize = 12.sp,
                                            fontWeight = if (route == "settings") FontWeight.Bold else FontWeight.Medium,
                                        )
                                    },
                                )
                            }
                        }
                    },
                ) { padding ->
                    NavHost(
                        navController = navController,
                        startDestination = "home",
                        modifier = Modifier.padding(padding),
                    ) {
                        composable("home") {
                            val home by viewModel.homeState.collectAsStateWithLifecycle()
                            val recorder by viewModel.recorderStatus.collectAsStateWithLifecycle()
                            HomeScreen(
                                state = home,
                                recorderStatus = recorder,
                                onTripClick = openTrip,
                                onStartStopObd = toggleObdRecorder,
                                onStartStopGpsDrive = toggleGpsDrive,
                                onOpenMileageTab = {
                                    insightsSubTab = 0
                                    navigateTab("insights")
                                },
                                onOpenHealthTab = {
                                    insightsSubTab = 1
                                    navigateTab("insights")
                                },
                                onConfirmPendingFillup = viewModel::confirmPendingFillup,
                                onDeleteFillup = viewModel::deleteFillup,
                                onCreateSampleGpsTrip = {
                                    viewModel.createSampleGpsTrip { tid -> openTrip(tid) }
                                },
                            )
                        }
                        composable("live") {
                            // Scoped here so 4 Hz live telemetry updates never recompose other tabs or Scaffold
                            val liveTelemetry by viewModel.liveTelemetry.collectAsStateWithLifecycle()
                            val liveRoutePoints by viewModel.liveRoutePoints.collectAsStateWithLifecycle()
                            val recorder by viewModel.recorderStatus.collectAsStateWithLifecycle()
                            val isDemoRunning by viewModel.isDemoRunning.collectAsStateWithLifecycle()
                            LiveDashboardScreen(
                                telemetry = liveTelemetry,
                                liveRoutePoints = liveRoutePoints,
                                recorderStatus = recorder,
                                isDemoRunning = isDemoRunning,
                                onToggleConnect = toggleObdRecorder,
                                onToggleGpsDrive = toggleGpsDrive,
                                onToggleDemo = viewModel::toggleDemoMode,
                            )
                        }
                        composable("insights") {
                            val mileage by viewModel.mileageState.collectAsStateWithLifecycle()
                            val health by viewModel.healthState.collectAsStateWithLifecycle()
                            val config by viewModel.config.collectAsStateWithLifecycle()
                            HealthAndMileageScreen(
                                mileageState = mileage,
                                healthState = health,
                                config = config,
                                selectedSubTab = insightsSubTab,
                                onSelectSubTab = { insightsSubTab = it },
                                onAddFillup = viewModel::addManualFillup,
                                onConfirmPending = viewModel::confirmPendingFillup,
                                onDeleteFillup = viewModel::deleteFillup,
                                onUpdateOdo = viewModel::updateOdometer,
                                onLogService = viewModel::logServiceDone,
                            )
                        }
                        composable("trip/{tripId}") { entry ->
                            val tid = entry.arguments?.getString("tripId")?.let(Uri::decode) ?: return@composable
                            val detailState by remember(tid) {
                                viewModel.observeTripDetail(tid)
                            }.collectAsStateWithLifecycle(initialValue = TripDetailUiState())
                            val config by viewModel.config.collectAsStateWithLifecycle()
                            TripDetailScreen(
                                tripId = tid,
                                state = detailState,
                                mapTileMode = config.mapTileMode,
                                onBack = { navController.popBackStack() },
                            )
                        }
                        composable("settings") {
                            val config by viewModel.config.collectAsStateWithLifecycle()
                            val recorder by viewModel.recorderStatus.collectAsStateWithLifecycle()
                            val cacheMb by viewModel.mapCacheSizeMb.collectAsStateWithLifecycle()
                            LaunchedEffect(Unit) {
                                viewModel.refreshMapCacheSize()
                            }
                            SettingsScreen(
                                config = config,
                                recorderStatus = recorder,
                                mapCacheSizeMb = cacheMb,
                                onToggleAutoConnect = { en -> viewModel.updateConfig { it.copy(autoConnectEnabled = en) } },
                                onSelectContinuationWindowSeconds = { sec ->
                                    viewModel.updateConfig { it.copy(tripContinuationWindowSeconds = sec) }
                                },
                                onToggleGpsLogging = { en -> viewModel.updateConfig { it.copy(gpsLoggingEnabled = en) } },
                                onSelectMapTileMode = { mode -> viewModel.updateConfig { it.copy(mapTileMode = mode) } },
                                onClearMapCache = viewModel::clearMapTileCache,
                                onToggleUpiFillups = { en -> viewModel.updateConfig { it.copy(upiAutoFillupEnabled = en) } },
                                onUpdatePriceAndMass = { price, mass ->
                                    viewModel.updateConfig {
                                        it.copy(
                                            roadMassKg = mass,
                                            fuelSettings = it.fuelSettings.copy(pricePerLitre = price),
                                        )
                                    }
                                    viewModel.recomputeAll(consolidate = false)
                                },
                                onStartStopManual = toggleObdRecorder,
                                onPairCompanion = { launchCompanionDeviceAssociation(config.adapterName) },
                                onOpenBatterySettings = { openBatteryExemption() },
                                onOpenUpiNotificationAccess = {
                                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                },
                                onExportZip = { viewModel.exportZip { shareZipFile(it) } },
                                onImportJsonl = { importJsonlLauncher.launch(arrayOf("*/*")) },
                                onImportPythonDb = { importDbLauncher.launch(arrayOf("*/*")) },
                                onCreateSampleGpsTrip = {
                                    viewModel.createSampleGpsTrip { tid -> openTrip(tid) }
                                },
                                onRecomputeAll = { viewModel.recomputeAll(consolidate = true) },
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeTripDeepLink(intent)
    }

    private fun consumeTripDeepLink(intent: Intent?) {
        val tripId = intent?.getStringExtra("open_trip_id")
        if (!tripId.isNullOrBlank()) {
            pendingTripDeepLink.value = tripId
            intent.removeExtra("open_trip_id")
        }
    }

    private fun requestCorePermissions() {
        val perms = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_CONNECT)
            perms.add(Manifest.permission.BLUETOOTH_SCAN)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        permissionsLauncher.launch(perms.toTypedArray())
    }

    private fun launchCompanionDeviceAssociation(deviceName: String) {
        val cdm = getSystemService(CompanionDeviceManager::class.java) ?: return
        val filter = BluetoothDeviceFilter.Builder()
            .setNamePattern(Pattern.compile(".*${Pattern.quote(deviceName)}.*|.*OBD.*", Pattern.CASE_INSENSITIVE))
            .build()
        val req = AssociationRequest.Builder().addDeviceFilter(filter).build()
        cdm.associate(
            req,
            object : CompanionDeviceManager.Callback() {
                @Deprecated("Compatibility callback")
                override fun onDeviceFound(chooserLauncher: IntentSender) {
                    companionLauncher.launch(IntentSenderRequest.Builder(chooserLauncher).build())
                }

                override fun onAssociationPending(intentSender: IntentSender) {
                    companionLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                }

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    startObservingObdPresenceIfAssociated()
                }

                override fun onFailure(error: CharSequence?) = Unit
            },
            null,
        )
    }

    @SuppressLint("MissingPermission")
    private fun startObservingObdPresenceIfAssociated() {
        if (Build.VERSION.SDK_INT < 31) return
        val cdm = getSystemService(CompanionDeviceManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 33) {
            for (assoc in cdm.myAssociations) {
                assoc.deviceMacAddress?.toString()?.let { mac ->
                    runCatching { cdm.startObservingDevicePresence(mac) }
                }
            }
        } else {
            @Suppress("DEPRECATION")
            for (mac in cdm.associations) {
                runCatching { cdm.startObservingDevicePresence(mac) }
            }
        }
    }

    @SuppressLint("BatteryLife")
    private fun openBatteryExemption() {
        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }
    }

    private fun shareZipFile(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(share, getString(R.string.share_backup_title)))
    }
}
