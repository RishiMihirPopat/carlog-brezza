package com.carlog.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.sqlite.db.SimpleSQLiteQuery
import com.carlog.obd.AdaptiveKwpPoller
import com.carlog.obd.BrezzaPidRegistry
import com.carlog.obd.JsonlReplayTransport
import com.carlog.obd.Kwp2000ElmDriver
import com.carlog.obd.ObdFrameParser
import com.carlog.obd.ReplayExhaustedException
import com.carlog.obd.TripLifecycleMachine
import com.carlog.obd.TripLifecycleState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Handles one-tap ZIP export (SQLite DB + CSV + JSON + raw .jsonl) and importing Python
 * CarLog `.jsonl` recordings or `.db` files directly into Room.
 */
class BackupExportManager(
    private val context: Context,
    private val dao: CarLogDao,
    private val repo: CarLogRepository,
) {
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    suspend fun buildExportZip(): File = withContext(Dispatchers.IO) {
        // Flush WAL into main SQLite file so the exported .db is 100% self-contained
        runCatching { dao.checkpoint(SimpleSQLiteQuery("PRAGMA wal_checkpoint(FULL)")) }

        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val stamp = Instant.now().toString().replace(":", "-").substringBefore(".")
        val zipFile = File(exportDir, "carlog_brezza_export_$stamp.zip")

        val trips = dao.getTripsAsc()
        val statsMap = dao.getAllTripStats().associate { it.tripId to repo.parseStats(it.statsJson) }
        val fillups = dao.getFillupsAsc()
        val health = dao.getHealthSnapshotsAsc()

        ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile))).use { zos ->
            // 1. Checkpointed SQLite database
            val dbFile = context.getDatabasePath(CarLogDatabase.DB_NAME)
            if (dbFile.exists()) {
                zos.putNextEntry(ZipEntry("carlog_brezza.db"))
                dbFile.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }

            // 2. trips.csv
            val tripsCsv = buildString {
                appendLine("id,started_at,ended_at,status,distance_km,fuel_l,km_per_l,drive_type,terrain,eco_score,cruise_km")
                for (tr in trips) {
                    val st = statsMap[tr.id]
                    appendLine(
                        listOf(
                            tr.id, tr.startedAt, tr.endedAt ?: "", tr.status,
                            tr.distanceKm ?: "", tr.fuelLEst ?: "", st?.fuel?.kmPerL ?: "",
                            tr.driveType ?: "", tr.terrainTag ?: "", tr.ecoScore ?: "", tr.cruiseDistanceKm ?: "",
                        ).joinToString(",")
                    )
                }
            }
            writeTextEntry(zos, "trips.csv", tripsCsv)

            // 3. trips_full.json
            val fullList = trips.mapNotNull { statsMap[it.id] }
            writeTextEntry(zos, "trips_full.json", json.encodeToString(fullList))

            // 4. fillups.csv
            val fillupsCsv = buildString {
                appendLine("id,t,odometer_km,odometer_source,litres,amount_inr,price_per_litre,full_tank,status,source,merchant")
                for (f in fillups) {
                    appendLine(
                        listOf(
                            f.id, f.t, f.odometerKm ?: "", f.odometerSource, f.litres,
                            f.amountInr, f.pricePerLitre, f.fullTank, f.status, f.source,
                            (f.merchant ?: "").replace(",", " "),
                        ).joinToString(",")
                    )
                }
            }
            writeTextEntry(zos, "fillups.csv", fillupsCsv)

            // 5. health_snapshots.csv
            val healthCsv = buildString {
                appendLine("id,trip_id,t,metric,value")
                for (h in health) {
                    appendLine("${h.id},${h.tripId ?: ""},${h.t},${h.metric},${h.value}")
                }
            }
            writeTextEntry(zos, "health_snapshots.csv", healthCsv)

            // 6. Include recent non-empty raw .jsonl capture files (if any)
            val rawDir = File(context.filesDir, "raw")
            rawDir.listFiles { f -> f.extension == "jsonl" && f.length() > 0L }?.sortedByDescending { it.lastModified() }?.take(10)?.forEach { raw ->
                zos.putNextEntry(ZipEntry("raw/${raw.name}"))
                raw.inputStream().use { it.copyTo(zos) }
                zos.closeEntry()
            }
        }
        zipFile
    }

    /**
     * Imports a raw `.jsonl` session recorded by either the Python CLI or Android CarLog
     * by replaying every decoded Mode 01 & ATRV record through the TripLifecycleMachine.
     */
    suspend fun importJsonlUri(uri: Uri): Int = withContext(Dispatchers.IO) {
        val lines = context.contentResolver.openInputStream(uri)?.bufferedReader()?.readLines()
            ?: return@withContext 0
        importJsonlLines(lines)
    }

    suspend fun importJsonlLines(lines: List<String>): Int {
        val replay = JsonlReplayTransport(lines)
        val records = replay.allRecords
        if (records.isEmpty()) return 0

        val finalized = mutableListOf<String>()
        val sm = TripLifecycleMachine(
            endGraceSeconds = 90.0,
            onTripStarted = { t, restV, crankV ->
                runBlocking { repo.startTrip(t, restV, crankV) }
            },
            onSamplesBuffered = { tid, pts ->
                runBlocking { repo.appendSamples(tid, pts) }
            },
            onTripFinalized = { tid, endSec, status ->
                runBlocking {
                    repo.markTripFinished(tid, endSec, status)
                    repo.analyzeAndPersistTrip(tid)
                }
                finalized.add(tid)
            },
        )
        sm.onConnected()

        var lastT = records.first().t
        for (rec in records) {
            lastT = rec.t
            val cmd = rec.cmd.trim().uppercase().replace(" ", "")
            val pts = mutableListOf<com.carlog.model.SamplePoint>()
            if (cmd == "ATRV") {
                BrezzaPidRegistry.parseAtrvVoltage(rec.resp)?.let { v ->
                    pts.add(com.carlog.model.SamplePoint(rec.t, "battery_v", v))
                }
            } else if (cmd.startsWith("01") && cmd.length >= 4 && cmd !in setOf("0100", "0120", "0140", "0101", "0141")) {
                for (payload in ObdFrameParser.parsePayloads(rec.resp)) {
                    for ((k, v) in ObdFrameParser.decodeMode01Payload(payload)) {
                        pts.add(com.carlog.model.SamplePoint(rec.t, k, v))
                    }
                }
            }
            if (pts.isNotEmpty() || cmd == "010C") {
                sm.step(rec.t, pts)
            }
        }
        if (sm.state != TripLifecycleState.DISCONNECTED) {
            sm.onDisconnected(lastT)
        }
        return finalized.size
    }

    /**
     * Imports historical trips, samples, odometer readings, and fill-ups from a Python `carlog.db`.
     */
    suspend fun importPythonSqliteUri(uri: Uri): Int = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "import_python_${System.currentTimeMillis()}.db")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            } ?: return@withContext 0

            val pyDb = SQLiteDatabase.openDatabase(tmp.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            val vehicle = repo.ensureDefaultVehicle()
            var importedTrips = 0

            pyDb.use { db ->
                // Import odometer readings
                runCatching {
                    db.rawQuery("SELECT t, odometer_km FROM odometer_readings", null).use { c ->
                        while (c.moveToNext()) {
                            val t = c.getString(0)
                            val km = c.getDouble(1)
                            dao.insertOdometerReading(OdometerReadingEntity(repo.newId(), vehicle.id, t, km, t, t))
                        }
                    }
                }
                // Import fillups
                runCatching {
                    db.rawQuery("SELECT t, odometer_km, odometer_source, litres, amount, price_per_litre, full_tank, status, source, notes FROM fillups", null).use { c ->
                        while (c.moveToNext()) {
                            val t = c.getString(0)
                            val odo = if (c.isNull(1)) null else c.getDouble(1)
                            val litres = c.getDouble(3)
                            val price = c.getDouble(5)
                            val amt = if (c.isNull(4)) litres * price else c.getDouble(4)
                            dao.upsertFillup(
                                FillupEntity(
                                    id = repo.newId(), vehicleId = vehicle.id, t = t,
                                    odometerKm = odo, odometerSource = c.getString(2) ?: "estimated",
                                    litres = litres, amountInr = amt, pricePerLitre = price,
                                    fullTank = c.getInt(6) == 1, status = c.getString(7) ?: "confirmed",
                                    source = c.getString(8) ?: "manual", merchant = null,
                                    notes = c.getString(9), createdAt = t, updatedAt = t,
                                )
                            )
                        }
                    }
                }
                // Import trips + samples and recompute full ZDi+ stats
                db.rawQuery("SELECT id, started_at, ended_at, status FROM trips ORDER BY started_at ASC", null).use { tc ->
                    while (tc.moveToNext()) {
                        val oldTid = tc.getString(0)
                        if (dao.getTrip(oldTid) != null) continue
                        val stIso = tc.getString(1)
                        val endIso = if (tc.isNull(2)) null else tc.getString(2)
                        val status = tc.getString(3) ?: "complete"
                        dao.upsertTrip(
                            TripEntity(
                                id = oldTid, vehicleId = vehicle.id, startedAt = stIso, endedAt = endIso,
                                status = status, distanceKm = null, fuelLEst = null, fuelMethod = null,
                                odoStartEst = null, driveType = null, terrainTag = null, ecoScore = null,
                                cruiseDistanceKm = null, createdAt = stIso, updatedAt = stIso,
                            )
                        )
                        val sampleBatch = mutableListOf<SampleEntity>()
                        db.rawQuery("SELECT t, pid, value FROM samples WHERE trip_id = ? ORDER BY t ASC", arrayOf(oldTid)).use { sc ->
                            while (sc.moveToNext()) {
                                sampleBatch.add(SampleEntity(tripId = oldTid, t = sc.getDouble(0), pid = sc.getString(1), value = sc.getDouble(2)))
                            }
                        }
                        if (sampleBatch.isNotEmpty()) dao.insertSamples(sampleBatch)
                        repo.analyzeAndPersistTrip(oldTid)
                        importedTrips++
                    }
                }
            }
            importedTrips
        } finally {
            tmp.delete()
        }
    }

    private fun writeTextEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }
}
