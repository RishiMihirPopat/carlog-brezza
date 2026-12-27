package com.carlog.app

import android.app.Application
import android.util.Log
import com.carlog.app.data.BackupExportManager
import com.carlog.app.data.CarLogDatabase
import com.carlog.app.data.CarLogRepository
import com.carlog.app.data.ConfigStore
import com.carlog.app.service.NotificationHelper
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import java.io.File

class CarLogApp : Application() {
    lateinit var database: CarLogDatabase
        private set
    lateinit var configStore: ConfigStore
        private set
    lateinit var repository: CarLogRepository
        private set
    lateinit var backupManager: BackupExportManager
        private set

    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        Log.e("CarLogApp", "Unhandled coroutine exception", throwable)
    }

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    override fun onCreate() {
        super.onCreate()
        configureOsmdroid()
        NotificationHelper.ensureChannels(this)
        database = CarLogDatabase.getInstance(this)
        configStore = ConfigStore(this)
        repository = CarLogRepository(database, configStore)
        backupManager = BackupExportManager(this, database, repository)

        appScope.launch {
            repository.ensureDefaultVehicle()
        }
    }

    private fun configureOsmdroid() {
        runCatching {
            val osmBase = File(cacheDir, "osmdroid").apply { mkdirs() }
            val tileCache = File(osmBase, "tiles").apply { mkdirs() }
            val cfg = Configuration.getInstance()
            cfg.userAgentValue = "$packageName/1.0 (CarLog Brezza)"
            cfg.osmdroidBasePath = osmBase
            cfg.osmdroidTileCache = tileCache
            cfg.tileFileSystemCacheMaxBytes = 150L * 1024L * 1024L
            cfg.tileFileSystemCacheTrimBytes = 120L * 1024L * 1024L
        }
    }
}
