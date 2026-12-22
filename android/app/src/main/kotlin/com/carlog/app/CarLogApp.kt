package com.carlog.app

import android.app.Application
import com.carlog.app.data.BackupExportManager
import com.carlog.app.data.CarLogDatabase
import com.carlog.app.data.CarLogRepository
import com.carlog.app.data.ConfigStore
import com.carlog.app.service.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class CarLogApp : Application() {
    lateinit var database: CarLogDatabase
        private set
    lateinit var configStore: ConfigStore
        private set
    lateinit var repository: CarLogRepository
        private set
    lateinit var backupManager: BackupExportManager
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannels(this)
        database = CarLogDatabase.getInstance(this)
        configStore = ConfigStore(this)
        repository = CarLogRepository(database.dao(), configStore)
        backupManager = BackupExportManager(this, database.dao(), repository)

        appScope.launch {
            repository.ensureDefaultVehicle()
        }
    }
}
