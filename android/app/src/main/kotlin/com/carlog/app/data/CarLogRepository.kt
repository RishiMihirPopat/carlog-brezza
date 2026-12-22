package com.carlog.app.data

import com.carlog.analytics.BrezzaTripAnalyticsPipeline
import com.carlog.analytics.CalibratedFuelCoeffs
import com.carlog.analytics.CalibrationWindow
import com.carlog.analytics.DieselFuelAndAirAnalyzer
import com.carlog.analytics.TripAnalysisResult
import com.carlog.model.BrezzaConfig
import com.carlog.model.FillupRecord
import com.carlog.model.FullTripStats
import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import com.carlog.model.MaintenanceStatusItem
import com.carlog.model.SamplePoint
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

class CarLogRepository(
    private val dao: CarLogDao,
    private val configStore: ConfigStore,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    companion object {
        private val DEFAULT_BREZZA_SERVICE = listOf(
            Triple("Engine oil + oil filter", 10000.0, 365),
            Triple("Air filter clean / replace", 20000.0, 730),
            Triple("Diesel fuel filter", 20000.0, 730),
            Triple("Engine coolant", 40000.0, 730),
            Triple("Brake & clutch fluid", 40000.0, 730),
            Triple("EGR & intake inspection (1.3 DDiS)", 50000.0, null),
        )
    }

    fun newId(): String = UUID.randomUUID().toString()
    fun nowIso(epochSec: Double? = null): String =
        if (epochSec == null) Instant.now().toString() else Instant.ofEpochMilli((epochSec * 1000.0).toLong()).toString()

    suspend fun ensureDefaultVehicle(calibrationId: String? = null): VehicleEntity {
        val cfg = configStore.current()
        val existing = dao.getDefaultVehicle()
        val now = nowIso()
        val vehicle = if (existing != null) {
            existing.copy(
                name = cfg.vehicleName,
                calibrationId = calibrationId ?: existing.calibrationId,
                tankLitres = cfg.tankLitres,
                updatedAt = now,
            )
        } else {
            VehicleEntity(
                id = newId(),
                name = cfg.vehicleName,
                calibrationId = calibrationId ?: "33920-82P0*0",
                fuel = cfg.fuel,
                transmission = cfg.transmission,
                engineCc = cfg.engineCc,
                tankLitres = cfg.tankLitres,
                createdAt = now,
                updatedAt = now,
            )
        }
        dao.upsertVehicle(vehicle)

        if (dao.getMaintenance().isEmpty()) {
            for ((item, ivKm, ivDays) in DEFAULT_BREZZA_SERVICE) {
                dao.upsertMaintenance(
                    MaintenanceEntity(
                        id = newId(),
                        vehicleId = vehicle.id,
                        item = item,
                        intervalKm = ivKm,
                        intervalDays = ivDays,
                        lastDoneKm = null,
                        lastDoneAt = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
        }
        return vehicle
    }

    suspend fun startTrip(
        startedAtSec: Double,
        restingBatteryV: Double?,
        crankMinV: Double?,
    ): String {
        val vehicle = ensureDefaultVehicle()
        val tid = newId()
        val startedIso = nowIso(startedAtSec)
        val odoEst = estimateCurrentOdometerKm(atIso = startedIso)
        dao.upsertTrip(
            TripEntity(
                id = tid,
                vehicleId = vehicle.id,
                startedAt = startedIso,
                endedAt = null,
                status = "active",
                distanceKm = null,
                fuelLEst = null,
                fuelMethod = null,
                odoStartEst = odoEst,
                driveType = null,
                terrainTag = null,
                ecoScore = null,
                cruiseDistanceKm = null,
                createdAt = startedIso,
                updatedAt = startedIso,
            )
        )
        val preSnaps = mutableListOf<HealthSnapshotEntity>()
        restingBatteryV?.let {
            preSnaps.add(HealthSnapshotEntity(newId(), vehicle.id, tid, startedIso, "resting_battery_v", it, startedIso, startedIso))
        }
        crankMinV?.let {
            preSnaps.add(HealthSnapshotEntity(newId(), vehicle.id, tid, startedIso, "crank_min_v", it, startedIso, startedIso))
        }
        if (preSnaps.isNotEmpty()) dao.insertHealthSnapshots(preSnaps)
        return tid
    }

    suspend fun appendSamples(tripId: String, samples: List<SamplePoint>) {
        if (samples.isEmpty()) return
        dao.insertSamples(samples.map { SampleEntity(tripId = tripId, t = it.tSec, pid = it.pid, value = it.value) })
    }

    suspend fun appendGps(tripId: String, points: List<GpsSample>) {
        if (points.isEmpty()) return
        dao.insertGpsPoints(
            points.map {
                GpsPointEntity(tripId = tripId, t = it.tSec, lat = it.lat, lon = it.lon, speedMps = it.speedMps, altitudeM = it.altitudeM, accuracyM = it.accuracyM)
            }
        )
    }

    suspend fun appendImu(tripId: String, points: List<ImuSample>) {
        if (points.isEmpty()) return
        dao.insertImuSamples(
            points.map {
                ImuSampleEntity(tripId = tripId, t = it.tSec, linAx = it.linAx, linAy = it.linAy, linAz = it.linAz, gravX = it.gravX, gravY = it.gravY, gravZ = it.gravZ, gyroNormRadS = it.gyroNormRadS)
            }
        )
    }

    suspend fun markTripFinished(tripId: String, endedAtSec: Double, status: String) {
        val existing = dao.getTrip(tripId) ?: return
        val endedIso = nowIso(endedAtSec)
        dao.upsertTrip(existing.copy(endedAt = endedIso, status = status, updatedAt = nowIso()))
        configStore.recordLastEngineStopMillis((endedAtSec * 1000.0).toLong())
    }

    suspend fun analyzeAndPersistTrip(tripId: String): TripAnalysisResult? {
        val trip = dao.getTrip(tripId) ?: return null
        val cfg = configStore.current()
        val rawSamples = dao.getSamplesForTrip(tripId).map { SamplePoint(it.t, it.pid, it.value) }
        val gpsSamples = dao.getGpsForTrip(tripId).map { GpsSample(it.t, it.lat, it.lon, it.speedMps, it.altitudeM, it.accuracyM) }
        val imuSamples = dao.getImuForTrip(tripId).map { ImuSample(it.t, it.linAx, it.linAy, it.linAz, it.gravX, it.gravY, it.gravZ, it.gyroNormRadS) }

        val priorHealth = dao.getHealthForTrip(tripId).associate { it.metric to it.value }
        val fuelCoeffs = computeFuelCalibration(cfg)
        val priorRatios = latestLearnedGearRatios(excludeTripId = tripId)

        val result = BrezzaTripAnalyticsPipeline.analyzeTrip(
            samples = rawSamples,
            gpsSamples = gpsSamples,
            imuSamples = imuSamples,
            config = cfg,
            fuelCoeffs = fuelCoeffs,
            priorGearRatios = priorRatios,
            preCrankRestingV = priorHealth["resting_battery_v"],
            preCrankMinV = priorHealth["crank_min_v"],
        )

        val now = nowIso()
        val snapTime = trip.endedAt ?: trip.startedAt
        dao.deleteEventsForTrip(tripId)
        dao.insertEvents(
            result.events.map { ev ->
                EventEntity(
                    id = newId(),
                    tripId = tripId,
                    tStart = ev.tStart,
                    tEnd = ev.tEnd,
                    type = ev.type,
                    severity = ev.severity,
                    detailsJson = json.encodeToString(ev.details),
                    createdAt = now,
                    updatedAt = now,
                )
            }
        )

        dao.deleteHealthForTrip(tripId)
        val metricMap = result.stats.engineHealth.toMetricMap()
        dao.insertHealthSnapshots(
            metricMap.map { (m, v) ->
                HealthSnapshotEntity(newId(), trip.vehicleId, tripId, snapTime, m, v, now, now)
            }
        )

        dao.upsertTripStats(
            TripStatsEntity(
                tripId = tripId,
                statsJson = json.encodeToString(result.stats),
                algoVersion = result.stats.algoVersion,
                updatedAt = now,
            )
        )

        val odoStart = trip.odoStartEst ?: estimateCurrentOdometerKm(atIso = trip.startedAt)
        dao.upsertTrip(
            trip.copy(
                distanceKm = result.stats.trip.distanceKm,
                fuelLEst = result.stats.fuel.fuelLitres,
                fuelMethod = result.stats.fuel.fuelMethod,
                odoStartEst = odoStart,
                driveType = result.stats.trip.driveType,
                terrainTag = result.stats.trip.terrainTag,
                ecoScore = result.stats.behaviour.ecoScore,
                cruiseDistanceKm = result.stats.drivetrain.cruiseDistanceKm,
                updatedAt = now,
            )
        )

        return result
    }

    suspend fun recomputeAllTrips(): Int {
        val trips = dao.getTripsAsc()
        var count = 0
        for (t in trips) {
            analyzeAndPersistTrip(t.id)
            count++
        }
        return count
    }

    suspend fun estimateCurrentOdometerKm(atIso: String? = null): Double? {
        val anchors = mutableListOf<Pair<String, Double>>()
        for (r in dao.getOdometerReadingsAsc()) anchors.add(r.t to r.odometerKm)
        for (f in dao.getFillupsAsc()) {
            if (f.status == "confirmed" && f.odometerSource == "entered" && f.odometerKm != null) {
                anchors.add(f.t to f.odometerKm)
            }
        }
        if (anchors.isEmpty()) return null
        anchors.sortBy { it.first }
        val (anchorT, anchorOdo) = if (atIso != null) {
            anchors.lastOrNull { it.first <= atIso } ?: anchors.first()
        } else {
            anchors.last()
        }
        val addedKm = dao.getTripsAsc()
            .filter { it.startedAt > anchorT && (atIso == null || it.startedAt <= atIso) }
            .sumOf { it.distanceKm ?: 0.0 }
        return kotlin.math.round((anchorOdo + addedKm) * 10.0) / 10.0
    }

    suspend fun addOdometerReading(odometerKm: Double) {
        val vehicle = ensureDefaultVehicle()
        val now = nowIso()
        dao.insertOdometerReading(OdometerReadingEntity(newId(), vehicle.id, now, odometerKm, now, now))
    }

    suspend fun addFillup(
        amountInr: Double?,
        litres: Double?,
        pricePerLitre: Double?,
        odometerKm: Double?,
        fullTank: Boolean,
        status: String = "confirmed",
        source: String = "manual",
        merchant: String? = null,
        notes: String? = null,
        timestampIso: String? = null,
    ): FillupEntity {
        val vehicle = ensureDefaultVehicle()
        val cfg = configStore.current()
        val unitPrice = pricePerLitre ?: cfg.fuelSettings.pricePerLitre
        val calcLitres = litres ?: ((amountInr ?: 0.0) / unitPrice)
        val calcAmount = amountInr ?: (calcLitres * unitPrice)
        val ts = timestampIso ?: nowIso()
        val odoVal = odometerKm ?: estimateCurrentOdometerKm(atIso = ts)
        val odoSrc = if (odometerKm != null) "entered" else "estimated"
        if (odometerKm != null) {
            dao.insertOdometerReading(OdometerReadingEntity(newId(), vehicle.id, ts, odometerKm, ts, ts))
        }
        val entity = FillupEntity(
            id = newId(),
            vehicleId = vehicle.id,
            t = ts,
            odometerKm = odoVal,
            odometerSource = odoSrc,
            litres = kotlin.math.round(calcLitres * 100.0) / 100.0,
            amountInr = kotlin.math.round(calcAmount * 100.0) / 100.0,
            pricePerLitre = unitPrice,
            fullTank = fullTank,
            status = status,
            source = source,
            merchant = merchant,
            notes = notes,
            createdAt = ts,
            updatedAt = ts,
        )
        dao.upsertFillup(entity)
        if (status == "confirmed") {
            merchant?.let { configStore.saveKnownFuelMerchant(it) }
            recomputeAllTrips()
        }
        return entity
    }

    suspend fun confirmFillup(fillupId: String, fullTank: Boolean) {
        val existing = dao.getFillup(fillupId) ?: return
        dao.upsertFillup(existing.copy(fullTank = fullTank, status = "confirmed", updatedAt = nowIso()))
        existing.merchant?.let { configStore.saveKnownFuelMerchant(it) }
        recomputeAllTrips()
    }

    suspend fun deleteFillup(fillupId: String) {
        dao.deleteFillup(fillupId)
        recomputeAllTrips()
    }

    suspend fun logServiceCompleted(item: String, doneKm: Double?, intervalKm: Double? = null, intervalDays: Int? = null) {
        val vehicle = ensureDefaultVehicle()
        val now = nowIso()
        val kmVal = doneKm ?: estimateCurrentOdometerKm()
        if (doneKm != null) addOdometerReading(doneKm)
        val existing = dao.getMaintenance().firstOrNull { it.item.equals(item.trim(), ignoreCase = true) }
        dao.upsertMaintenance(
            if (existing != null) {
                existing.copy(
                    lastDoneKm = kmVal,
                    lastDoneAt = now,
                    intervalKm = intervalKm ?: existing.intervalKm,
                    intervalDays = intervalDays ?: existing.intervalDays,
                    updatedAt = now,
                )
            } else {
                MaintenanceEntity(
                    id = newId(),
                    vehicleId = vehicle.id,
                    item = item.trim(),
                    intervalKm = intervalKm,
                    intervalDays = intervalDays,
                    lastDoneKm = kmVal,
                    lastDoneAt = now,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        )
    }

    suspend fun upsertDtc(code: String, kind: String, description: String): Boolean {
        val vehicle = ensureDefaultVehicle()
        val now = nowIso()
        val existing = dao.findActiveDtc(code, kind)
        return if (existing != null) {
            dao.upsertDtc(existing.copy(lastSeen = now, updatedAt = now))
            false
        } else {
            dao.upsertDtc(DtcLogEntity(newId(), vehicle.id, code, kind, now, now, null, description, now, now))
            true
        }
    }

    fun parseStats(statsJson: String?): FullTripStats? =
        if (statsJson.isNullOrBlank()) null else runCatching { json.decodeFromString<FullTripStats>(statsJson) }.getOrNull()

    private suspend fun computeFuelCalibration(cfg: BrezzaConfig): CalibratedFuelCoeffs {
        val confirmed = dao.getFillupsAsc().filter { it.status == "confirmed" }
        if (confirmed.size < 2) {
            return CalibratedFuelCoeffs(cfg.fuelSettings.cLoadSeed, cfg.fuelSettings.cIdleSeed, false, 0)
        }
        val tripsAsc = dao.getTripsAsc()
        val statsMap = dao.getAllTripStats().associate { it.tripId to parseStats(it.statsJson) }
        val windows = mutableListOf<CalibrationWindow>()

        var anchor = 0
        while (anchor < confirmed.size - 1) {
            val tStart = confirmed[anchor].t
            val anchorFull = confirmed[anchor].fullTank
            var accumL = 0.0
            var closed: Int? = null
            for (j in (anchor + 1) until confirmed.size) {
                accumL += confirmed[j].litres
                if ((anchorFull && confirmed[j].fullTank) || accumL >= 2.5 * cfg.tankLitres) {
                    closed = j
                    break
                }
            }
            if (closed == null) break
            val tEnd = confirmed[closed].t
            var xLoad = 0.0
            var xIdle = 0.0
            for (tr in tripsAsc) {
                if (tr.startedAt > tStart && tr.startedAt <= tEnd) {
                    val st = statsMap[tr.id] ?: continue
                    xLoad += st.fuel.loadRpmHours
                    xIdle += st.fuel.runningHours
                }
            }
            if (xLoad > 0.0 && xIdle > 0.0 && accumL > 1.0) {
                windows.add(CalibrationWindow(accumL, xLoad, xIdle))
            }
            anchor = closed
        }
        return DieselFuelAndAirAnalyzer.calibrateCoefficients(windows, cfg.fuelSettings)
    }

    private suspend fun latestLearnedGearRatios(excludeTripId: String): List<Double>? {
        val statsMap = dao.getAllTripStats().associateBy { it.tripId }
        for (tr in dao.getTripsAsc().asReversed()) {
            if (tr.id == excludeTripId) continue
            val st = parseStats(statsMap[tr.id]?.statsJson) ?: continue
            val map = st.drivetrain.gearRatiosKmhPer1000Rpm
            if (map.size == 5) return (1..5).mapNotNull { map[it.toString()] }
        }
        return null
    }
}

fun FillupEntity.toModel(): FillupRecord = FillupRecord(
    id = id, vehicleId = vehicleId, timestampIso = t, odometerKm = odometerKm,
    odometerSource = odometerSource, litres = litres, amountInr = amountInr,
    pricePerLitre = pricePerLitre, fullTank = fullTank, status = status,
    source = source, merchant = merchant, notes = notes,
)

fun MaintenanceEntity.toModel(): MaintenanceStatusItem = MaintenanceStatusItem(
    id = id, item = item, intervalKm = intervalKm, intervalDays = intervalDays,
    lastDoneKm = lastDoneKm, lastDoneAtIso = lastDoneAt, kmRemaining = null,
    daysRemaining = null, status = "unknown",
)
