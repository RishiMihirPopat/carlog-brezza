package com.carlog.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.net.Uri
import androidx.sqlite.db.SimpleSQLiteQuery
import com.carlog.obd.BrezzaPidRegistry
import com.carlog.obd.JsonlReplayTransport
import com.carlog.obd.ObdFrameParser
import com.carlog.obd.TripLifecycleMachine
import com.carlog.obd.TripLifecycleState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.time.Instant
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * RFC 4180 CSV cell escaping with spreadsheet formula-injection neutralization.
 * Numeric and boolean primitives are preserved verbatim; string values beginning with
 * `=`, `+`, `-`, `@`, `\t`, or `\r` (including after leading whitespace) are prefixed with `'`.
 */
internal fun escapeCsvCell(value: Any?): String {
    if (value == null) return ""
    if (value is Number || value is Boolean) return value.toString()
    val raw = value.toString()
    if (raw.isEmpty()) return ""
    val needsFormulaGuard = raw[0] in CSV_FORMULA_PREFIXES ||
        raw.trimStart(' ', '\t', '\r', '\n').firstOrNull()?.let { it in CSV_STRIPPED_FORMULA_PREFIXES } == true
    val guarded = if (needsFormulaGuard) "'$raw" else raw
    val needsQuotes = guarded.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
    return if (needsQuotes) {
        '"' + guarded.replace("\"", "\"\"") + '"'
    } else {
        guarded
    }
}

private val CSV_FORMULA_PREFIXES = charArrayOf('=', '+', '-', '@', '\t', '\r')
private val CSV_STRIPPED_FORMULA_PREFIXES = charArrayOf('=', '+', '-', '@')

internal fun escapeXmlText(raw: String): String = buildString(raw.length) {
    for (ch in raw) {
        when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&apos;")
            else -> append(ch)
        }
    }
}

/**
 * Generates a standard GPX 1.1 track document for a trip's GPS points with ISO-8601 UTC timestamps,
 * optional elevation, and speed (m/s) extensions.
 */
internal fun buildGpxDocument(
    tripName: String,
    points: List<com.carlog.model.GpsSample>,
): String = buildString {
    appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
    appendLine("""<gpx version="1.1" creator="CarLog Brezza" xmlns="http://www.topografix.com/GPX/1/1">""")
    appendLine("  <trk>")
    appendLine("    <name>${escapeXmlText(tripName)}</name>")
    appendLine("    <trkseg>")
    for (pt in points) {
        if (!pt.lat.isFinite() || !pt.lon.isFinite() || !pt.tSec.isFinite()) continue
        val latStr = String.format(Locale.US, "%.6f", pt.lat)
        val lonStr = String.format(Locale.US, "%.6f", pt.lon)
        appendLine("""      <trkpt lat="$latStr" lon="$lonStr">""")
        pt.altitudeM?.takeIf { it.isFinite() }?.let { alt ->
            appendLine("        <ele>${String.format(Locale.US, "%.1f", alt)}</ele>")
        }
        val iso = Instant.ofEpochMilli((pt.tSec * 1000.0).toLong()).toString()
        appendLine("        <time>$iso</time>")
        pt.speedMps?.takeIf { it.isFinite() && it >= 0.0 }?.let { spd ->
            appendLine("        <extensions><speed>${String.format(Locale.US, "%.2f", spd)}</speed></extensions>")
        }
        appendLine("      </trkpt>")
    }
    appendLine("    </trkseg>")
    appendLine("  </trk>")
    appendLine("</gpx>")
}

/**
 * Handles one-tap ZIP export (consistent SQLite snapshot + CSV + JSON + GPX routes + raw .jsonl) and
 * importing Python CarLog `.jsonl` recordings or `.db` files directly into Room.
 */
class BackupExportManager(
    private val context: Context,
    private val database: CarLogDatabase,
    private val repo: CarLogRepository,
) {
    private val dao: CarLogDao = database.dao()
    private val json = Json { prettyPrint = true; encodeDefaults = true }

    suspend fun buildExportZip(): File = withContext(Dispatchers.IO) {
        val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
        val stamp = Instant.now().toString().replace(":", "-").substringBefore(".")
        val zipFile = File(exportDir, "carlog_brezza_export_$stamp.zip")
        val tmpZip = File(exportDir, ".carlog_brezza_export_$stamp.zip.tmp")
        val dbSnapshot = File(exportDir, ".snapshot_$stamp.db")

        val trips = dao.getTripsAsc()
        val statsMap = dao.getAllTripStats().associate { it.tripId to repo.parseStats(it.statsJson) }
        val fillups = dao.getFillupsAsc()
        val health = dao.getHealthSnapshotsAsc()

        try {
            val hasDbSnapshot = createConsistentDbSnapshot(dbSnapshot)

            ZipOutputStream(BufferedOutputStream(FileOutputStream(tmpZip))).use { zos ->
                // 1. Consistent SQLite database snapshot (VACUUM INTO or checkpointed fallback)
                if (hasDbSnapshot && dbSnapshot.exists()) {
                    zos.putNextEntry(ZipEntry("carlog_brezza.db"))
                    dbSnapshot.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }

                // 2. trips.csv
                val tripsCsv = buildString {
                    appendLine("id,started_at,ended_at,status,distance_km,fuel_l,km_per_l,drive_type,terrain,eco_score,cruise_km")
                    for (tr in trips) {
                        val st = statsMap[tr.id]
                        appendLine(
                            listOf(
                                tr.id, tr.startedAt, tr.endedAt, tr.status,
                                tr.distanceKm, tr.fuelLEst, st?.fuel?.kmPerL,
                                tr.driveType, tr.terrainTag, tr.ecoScore, tr.cruiseDistanceKm,
                            ).joinToString(",", transform = ::escapeCsvCell)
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
                                f.id, f.t, f.odometerKm, f.odometerSource, f.litres,
                                f.amountInr, f.pricePerLitre, f.fullTank, f.status, f.source,
                                f.merchant,
                            ).joinToString(",", transform = ::escapeCsvCell)
                        )
                    }
                }
                writeTextEntry(zos, "fillups.csv", fillupsCsv)

                // 5. health_snapshots.csv
                val healthCsv = buildString {
                    appendLine("id,trip_id,t,metric,value")
                    for (h in health) {
                        appendLine(
                            listOf(h.id, h.tripId, h.t, h.metric, h.value)
                                .joinToString(",", transform = ::escapeCsvCell)
                        )
                    }
                }
                writeTextEntry(zos, "health_snapshots.csv", healthCsv)

                // 6. Export GPX 1.1 route tracks for trips with GPS points
                for (tr in trips) {
                    val gpsRows = dao.getGpsForTrip(tr.id)
                    if (gpsRows.size >= 2) {
                        val gpx = buildGpxDocument(
                            tripName = "Brezza Trip ${tr.startedAt.take(16).replace('T', ' ')}",
                            points = gpsRows.map {
                                com.carlog.model.GpsSample(it.t, it.lat, it.lon, it.speedMps, it.altitudeM, it.accuracyM)
                            },
                        )
                        writeTextEntry(zos, "routes/trip_${tr.id.take(8)}.gpx", gpx)
                    }
                }

                // 7. Include recent non-empty raw .jsonl capture files (if any)
                val rawDir = File(context.filesDir, "raw")
                rawDir.listFiles { f -> f.extension == "jsonl" && f.length() > 0L }
                    ?.sortedByDescending { it.lastModified() }
                    ?.take(10)
                    ?.forEach { raw ->
                        zos.putNextEntry(ZipEntry("raw/${raw.name}"))
                        raw.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
            }

            if (!tmpZip.renameTo(zipFile)) {
                tmpZip.copyTo(zipFile, overwrite = true)
                tmpZip.delete()
            }
            pruneOldExports(exportDir, keepCount = 3)
            zipFile
        } catch (t: Throwable) {
            tmpZip.delete()
            throw t
        } finally {
            dbSnapshot.delete()
        }
    }

    private suspend fun createConsistentDbSnapshot(destFile: File): Boolean {
        if (destFile.exists()) destFile.delete()
        val vacuumed = try {
            database.openHelper.writableDatabase.execSQL(
                "VACUUM INTO ?",
                arrayOf(destFile.absolutePath),
            )
            destFile.exists() && destFile.length() > 0L
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
        if (vacuumed) return true

        // Fallback for older Android API 29 SQLite (< 3.27) lacking VACUUM INTO
        try {
            dao.checkpoint(SimpleSQLiteQuery("PRAGMA wal_checkpoint(TRUNCATE)"))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            // Proceed with best-effort copy
        }
        val dbFile = context.getDatabasePath(CarLogDatabase.DB_NAME)
        if (!dbFile.exists()) return false
        dbFile.copyTo(destFile, overwrite = true)
        return destFile.exists() && destFile.length() > 0L
    }

    private fun pruneOldExports(exportDir: File, keepCount: Int) {
        val zips = exportDir.listFiles { f -> f.isFile && f.name.endsWith(".zip") }
            ?.sortedByDescending { it.lastModified() }
            ?: return
        zips.drop(keepCount).forEach { it.delete() }
    }

    /**
     * Streams a raw `.jsonl` session recorded by either the Python CLI or Android CarLog
     * line-by-line through the suspending TripLifecycleMachine (no OOM or runBlocking).
     */
    suspend fun importJsonlUri(uri: Uri): Int = withContext(Dispatchers.IO) {
        context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
            importJsonlSequence(reader.lineSequence())
        } ?: 0
    }

    suspend fun importJsonlLines(lines: List<String>): Int = importJsonlSequence(lines.asSequence())

    private suspend fun importJsonlSequence(lines: Sequence<String>): Int {
        val finalized = linkedSetOf<String>()
        val sm = TripLifecycleMachine(
            endGraceSeconds = repo.endGraceSeconds(),
            onTripStarted = { t, restV, crankV ->
                repo.startOrContinueTrip(t, restV, crankV, isGpsOnly = false).tripId
            },
            onSamplesBuffered = { tid, pts ->
                repo.appendSamples(tid, pts)
            },
            onTripFinalized = { tid, endSec, status ->
                repo.markTripFinished(tid, endSec, status)
                repo.analyzeAndPersistTrip(tid)
                finalized.add(tid)
            },
        )
        sm.onConnected()

        var lastT: Double? = null
        for (line in lines) {
            kotlin.coroutines.coroutineContext.ensureActive()
            val rec = JsonlReplayTransport.parseLineOrNull(line) ?: continue
            lastT = rec.t
            val cmd = rec.cmd.trim().uppercase(Locale.US).replace(" ", "")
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
        val finalT = lastT
        if (finalT != null && sm.state != TripLifecycleState.DISCONNECTED) {
            sm.onDisconnected(finalT)
        }
        return finalized.size
    }

    /**
     * Imports historical trips, samples, odometer readings, and fill-ups from a Python `carlog.db`.
     */
    suspend fun importPythonSqliteUri(uri: Uri): Int = withContext(Dispatchers.IO) {
        val tmp = File(context.cacheDir, "import_python_${System.currentTimeMillis()}.db")
        try {
            val copiedBytes = context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output -> copyBounded(input, output, MAX_IMPORT_SQLITE_BYTES) }
            } ?: return@withContext 0
            if (copiedBytes <= 0L) return@withContext 0

            val pyDb = try {
                SQLiteDatabase.openDatabase(tmp.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            } catch (e: SQLiteException) {
                throw IllegalArgumentException("Selected file is not a valid SQLite database", e)
            }

            val vehicle = repo.ensureDefaultVehicle()
            var importedTrips = 0

            pyDb.use { db ->
                val tables = readTableNames(db)
                if ("trips" !in tables || "samples" !in tables) {
                    throw IllegalArgumentException("SQLite file is missing required CarLog tables (trips, samples)")
                }

                // Import odometer readings
                if ("odometer_readings" in tables) {
                    val odoRows = mutableListOf<OdometerReadingEntity>()
                    db.rawQuery("SELECT t, odometer_km FROM odometer_readings", null).use { c ->
                        while (c.moveToNext()) {
                            val t = c.getString(0) ?: continue
                            val km = c.getDouble(1)
                            if (km.isFinite() && km > 0.0) {
                                odoRows.add(OdometerReadingEntity(repo.newId(), vehicle.id, t, km, t, t))
                            }
                        }
                    }
                    if (odoRows.isNotEmpty()) {
                        repo.runInTransaction {
                            for (o in odoRows) dao.insertOdometerReading(o)
                        }
                    }
                }

                // Import fillups
                if ("fillups" in tables) {
                    val fillupRows = mutableListOf<FillupEntity>()
                    db.rawQuery(
                        "SELECT t, odometer_km, odometer_source, litres, amount, price_per_litre, full_tank, status, source, notes FROM fillups",
                        null,
                    ).use { c ->
                        while (c.moveToNext()) {
                            val t = c.getString(0) ?: continue
                            val odo = if (c.isNull(1)) null else c.getDouble(1)
                            val litres = c.getDouble(3)
                            val price = c.getDouble(5)
                            val amt = if (c.isNull(4)) litres * price else c.getDouble(4)
                            if (!litres.isFinite() || litres <= 0.0) continue
                            fillupRows.add(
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
                    if (fillupRows.isNotEmpty()) {
                        repo.runInTransaction {
                            for (f in fillupRows) dao.upsertFillup(f)
                        }
                    }
                }

                // Import trips + samples atomically per trip and recompute full ZDi+ stats
                db.rawQuery("SELECT id, started_at, ended_at, status FROM trips ORDER BY started_at ASC", null).use { tc ->
                    while (tc.moveToNext()) {
                        ensureActive()
                        val oldTid = tc.getString(0) ?: continue
                        if (dao.getTrip(oldTid) != null) continue
                        val stIso = tc.getString(1) ?: continue
                        val endIso = if (tc.isNull(2)) null else tc.getString(2)
                        val status = tc.getString(3) ?: "complete"
                        val tripEntity = TripEntity(
                            id = oldTid, vehicleId = vehicle.id, startedAt = stIso, endedAt = endIso,
                            status = status, distanceKm = null, fuelLEst = null, fuelMethod = null,
                            odoStartEst = null, driveType = null, terrainTag = null, ecoScore = null,
                            cruiseDistanceKm = null, createdAt = stIso, updatedAt = stIso,
                        )
                        val sampleBatch = mutableListOf<SampleEntity>()
                        db.rawQuery("SELECT t, pid, value FROM samples WHERE trip_id = ? ORDER BY t ASC", arrayOf(oldTid)).use { sc ->
                            while (sc.moveToNext()) {
                                val pid = sc.getString(1) ?: continue
                                sampleBatch.add(SampleEntity(tripId = oldTid, t = sc.getDouble(0), pid = pid, value = sc.getDouble(2)))
                            }
                        }
                        repo.runInTransaction {
                            dao.upsertTrip(tripEntity)
                            if (sampleBatch.isNotEmpty()) dao.insertSamples(sampleBatch)
                        }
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

    private fun readTableNames(db: SQLiteDatabase): Set<String> {
        val names = mutableSetOf<String>()
        db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table'", null).use { c ->
            while (c.moveToNext()) {
                c.getString(0)?.let(names::add)
            }
        }
        return names
    }

    private fun copyBounded(input: java.io.InputStream, output: java.io.OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) {
                throw IllegalArgumentException("Import file exceeds maximum allowed size (${maxBytes / (1024 * 1024)} MB)")
            }
            output.write(buffer, 0, read)
        }
        return total
    }

    private fun writeTextEntry(zos: ZipOutputStream, name: String, content: String) {
        zos.putNextEntry(ZipEntry(name))
        zos.write(content.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    companion object {
        private const val MAX_IMPORT_SQLITE_BYTES = 256L * 1024L * 1024L
    }
}
