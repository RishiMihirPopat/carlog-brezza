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
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DirectionsCar
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.LocalGasStation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.core.content.FileProvider
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.carlog.app.service.DriveSessionForegroundService
import com.carlog.app.ui.CarLogViewModel
import com.carlog.app.ui.HealthScreen
import com.carlog.app.ui.LiveDashboardScreen
import com.carlog.app.ui.MileageScreen
import com.carlog.app.ui.SettingsScreen
import com.carlog.app.ui.TripDetailScreen
import com.carlog.app.ui.TripsScreen
import com.carlog.app.ui.theme.CarLogTheme
import java.io.File
import java.util.regex.Pattern

class MainActivity : ComponentActivity() {
    private val viewModel: CarLogViewModel by viewModels()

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

        val initialTripId = intent?.getStringExtra("open_trip_id")

        setContent {
            CarLogTheme {
                val navController = rememberNavController()
                val snackbarHostState = remember { SnackbarHostState() }
                val banner by viewModel.statusBanner.collectAsState()
                val trips by viewModel.trips.collectAsState()
                val mileage by viewModel.mileageState.collectAsState()
                val health by viewModel.healthState.collectAsState()
                val config by viewModel.config.collectAsState()
                val recorder by viewModel.recorderStatus.collectAsState()
                val liveTelemetry by viewModel.liveTelemetry.collectAsState()
                val isDemoRunning by viewModel.isDemoRunning.collectAsState()

                LaunchedEffect(banner) {
                    banner?.let {
                        snackbarHostState.showSnackbar(it)
                        viewModel.clearBanner()
                    }
                }

                LaunchedEffect(initialTripId) {
                    if (!initialTripId.isNullOrBlank()) {
                        navController.navigate("trip/$initialTripId")
                    }
                }

                val backStack by navController.currentBackStackEntryAsState()
                val route = backStack?.destination?.route ?: "trips"

                Scaffold(
                    snackbarHost = { SnackbarHost(snackbarHostState) },
                    bottomBar = {
                        if (!route.startsWith("trip/")) {
                            NavigationBar {
                                NavigationBarItem(
                                    selected = route == "live",
                                    onClick = { navController.navigate("live") { launchSingleTop = true } },
                                    icon = { Icon(Icons.Default.Speed, contentDescription = "Live") },
                                    label = { Text("Live") },
                                )
                                NavigationBarItem(
                                    selected = route == "trips",
                                    onClick = { navController.navigate("trips") { launchSingleTop = true } },
                                    icon = { Icon(Icons.Default.DirectionsCar, contentDescription = "Trips") },
                                    label = { Text("Trips") },
                                )
                                NavigationBarItem(
                                    selected = route == "mileage",
                                    onClick = { navController.navigate("mileage") { launchSingleTop = true } },
                                    icon = { Icon(Icons.Default.LocalGasStation, contentDescription = "Mileage") },
                                    label = { Text("Mileage") },
                                )
                                NavigationBarItem(
                                    selected = route == "health",
                                    onClick = { navController.navigate("health") { launchSingleTop = true } },
                                    icon = { Icon(Icons.Default.HealthAndSafety, contentDescription = "Health") },
                                    label = { Text("Health") },
                                )
                                NavigationBarItem(
                                    selected = route == "settings",
                                    onClick = { navController.navigate("settings") { launchSingleTop = true } },
                                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                                    label = { Text("Settings") },
                                )
                            }
                        }
                    },
                ) { padding ->
                    NavHost(
                        navController = navController,
                        startDestination = "live",
                        modifier = Modifier.padding(padding),
                    ) {
                        composable("live") {
                            LiveDashboardScreen(
                                telemetry = liveTelemetry,
                                recorderStatus = recorder,
                                isDemoRunning = isDemoRunning,
                                onToggleConnect = {
                                    if (recorder.running) {
                                        DriveSessionForegroundService.stop(this@MainActivity)
                                    } else {
                                        DriveSessionForegroundService.start(this@MainActivity)
                                    }
                                },
                                onToggleDemo = viewModel::toggleDemoMode,
                            )
                        }
                        composable("trips") {
                            TripsScreen(
                                trips = trips,
                                recorderStatus = recorder,
                                mileageState = mileage,
                                onTripClick = { tid -> navController.navigate("trip/$tid") },
                            )
                        }
                        composable("trip/{tripId}") { entry ->
                            val tid = entry.arguments?.getString("tripId") ?: return@composable
                            TripDetailScreen(
                                tripId = tid,
                                viewModel = viewModel,
                                onBack = { navController.popBackStack() },
                            )
                        }
                        composable("mileage") {
                            MileageScreen(
                                state = mileage,
                                config = config,
                                onAddFillup = viewModel::addManualFillup,
                                onConfirmPending = viewModel::confirmPendingFillup,
                                onDeleteFillup = viewModel::deleteFillup,
                                onUpdateOdo = viewModel::updateOdometer,
                            )
                        }
                        composable("health") {
                            HealthScreen(
                                state = health,
                                onLogService = viewModel::logServiceDone,
                            )
                        }
                        composable("settings") {
                            SettingsScreen(
                                config = config,
                                recorderStatus = recorder,
                                onToggleAutoConnect = { en -> viewModel.updateConfig { it.copy(autoConnectEnabled = en) } },
                                onToggleUpiFillups = { en -> viewModel.updateConfig { it.copy(upiAutoFillupEnabled = en) } },
                                onUpdatePriceAndMass = { price, mass ->
                                    viewModel.updateConfig {
                                        it.copy(
                                            roadMassKg = mass,
                                            fuelSettings = it.fuelSettings.copy(pricePerLitre = price),
                                        )
                                    }
                                    viewModel.recomputeAll()
                                },
                                onStartStopManual = {
                                    if (recorder.running) {
                                        DriveSessionForegroundService.stop(this@MainActivity)
                                    } else {
                                        DriveSessionForegroundService.start(this@MainActivity)
                                    }
                                },
                                onPairCompanion = { launchCompanionDeviceAssociation(config.adapterName) },
                                onOpenBatterySettings = { openBatteryExemption() },
                                onOpenUpiNotificationAccess = {
                                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                                },
                                onExportZip = { viewModel.exportZip { shareZipFile(it) } },
                                onImportJsonl = { importJsonlLauncher.launch(arrayOf("*/*")) },
                                onImportPythonDb = { importDbLauncher.launch(arrayOf("*/*")) },
                                onRecomputeAll = viewModel::recomputeAll,
                            )
                        }
                    }
                }
            }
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
        startActivity(Intent.createChooser(share, "Share CarLog Brezza Backup"))
    }
}
