package com.carlog.app.data

import androidx.room.withTransaction
import com.carlog.analytics.BrezzaTripAnalyticsPipeline
import com.carlog.analytics.CalibratedFuelCoeffs
import com.carlog.analytics.DieselFuelAndAirAnalyzer
import com.carlog.analytics.TripAnalysisResult
import com.carlog.model.BrezzaConfig
import com.carlog.model.FillupRecord
import com.carlog.model.FullTripStats
import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import com.carlog.model.MaintenanceStatusItem
import com.carlog.model.SamplePoint
import com.carlog.obd.TripContinuationPolicy
import com.carlog.obd.TripMergeCandidate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

data class RecomputeTripsResult(
    val recomputedCount: Int,
    val mergedTripsCount: Int = 0,
)

data class TripStartResult(
    val tripId: String,
    val resumed: Boolean,
    val priorDistanceKm: Double = 0.0,
    val priorFuelLitres: Double = 0.0,
    val priorDurationS: Double = 0.0,
    val priorGpsPoints: Int = 0,
)

class CarLogRepository(
    private val database: CarLogDatabase,
    private val configStore: ConfigStore,
) {
    private val dao: CarLogDao = database.dao()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    suspend fun <R> runInTransaction(block: suspend () -> R): R = database.withTransaction(block)

    fun endGraceSeconds(): Double = configStore.current().endGraceSeconds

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

    private fun parseIsoSecondsOrNull(iso: String?): Double? =
        if (iso.isNullOrBlank()) null else runCatching { Instant.parse(iso).toEpochMilli() / 1000.0 }.getOrNull()

    suspend fun ensureDefaultVehicle(calibrationId: String? = null): VehicleEntity = database.withTransaction {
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
        vehicle
    }

    suspend fun startOrContinueTrip(
        startedAtSec: Double,
        restingBatteryV: Double?,
        crankMinV: Double?,
        isGpsOnly: Boolean = false,
        allowContinuation: Boolean = true,
    ): TripStartResult {
        var recoveredOrphanId: String? = null
        val startResult = database.withTransaction {
            val vehicle = ensureDefaultVehicle()
            val cfg = configStore.current()
            val windowS = if (allowContinuation) cfg.tripContinuationWindowSeconds else 0.0
            val latest = dao.getLatestTrip()
            if (latest != null && latest.vehicleId == vehicle.id) {
                val prevEndedAtSec = parseIsoSecondsOrNull(latest.endedAt)
                    ?: listOfNotNull(
                        dao.getMaxSampleTimeForTrip(latest.id),
                        dao.getMaxGpsTimeForTrip(latest.id),
                    ).maxOrNull()
                    ?: parseIsoSecondsOrNull(latest.startedAt)
                val prevWasGpsOnly = if (latest.fuelMethod != null) {
                    latest.fuelMethod == "gps_only_no_obd"
                } else {
                    dao.getSampleCountForTrip(latest.id) == 0 && dao.getGpsCountForTrip(latest.id) > 0
                }

                if (windowS > 0.0 &&
                    prevEndedAtSec != null &&
                    TripContinuationPolicy.shouldContinueTrip(
                        previousEndedAtSec = prevEndedAtSec,
                        newStartedAtSec = startedAtSec,
                        continuationWindowSeconds = windowS,
                        previousWasGpsOnly = prevWasGpsOnly,
                        newIsGpsOnly = isGpsOnly,
                    )
                ) {
                    val now = nowIso()
                    dao.upsertTrip(latest.copy(endedAt = null, status = "active", updatedAt = now))
                    val existingMetrics = dao.getHealthForTrip(latest.id).map { it.metric }.toSet()
                    val startedIso = nowIso(startedAtSec)
                    val preSnaps = mutableListOf<HealthSnapshotEntity>()
                    if (restingBatteryV != null && "resting_battery_v" !in existingMetrics) {
                        preSnaps.add(HealthSnapshotEntity(newId(), vehicle.id, latest.id, startedIso, "resting_battery_v", restingBatteryV, startedIso, startedIso))
                    }
                    if (crankMinV != null && "crank_min_v" !in existingMetrics) {
                        preSnaps.add(HealthSnapshotEntity(newId(), vehicle.id, latest.id, startedIso, "crank_min_v", crankMinV, startedIso, startedIso))
                    }
                    if (preSnaps.isNotEmpty()) dao.insertHealthSnapshots(preSnaps)

                    val priorStats = parseStats(dao.getTripStats(latest.id)?.statsJson)
                    val priorGpsCount = if (isGpsOnly) dao.getGpsCountForTrip(latest.id) else 0
                    return@withTransaction TripStartResult(
                        tripId = latest.id,
                        resumed = true,
                        priorDistanceKm = latest.distanceKm ?: priorStats?.trip?.distanceKm ?: 0.0,
                        priorFuelLitres = latest.fuelLEst ?: priorStats?.fuel?.fuelLitres ?: 0.0,
                        priorDurationS = priorStats?.trip?.durationS ?: 0.0,
                        priorGpsPoints = priorGpsCount,
                    )
                } else if (latest.status == "active" && prevEndedAtSec != null) {
                    dao.upsertTrip(
                        latest.copy(
                            endedAt = nowIso(prevEndedAtSec),
                            status = "interrupted",
                            updatedAt = nowIso(),
                        )
                    )
                    recoveredOrphanId = latest.id
                }
            }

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
            TripStartResult(tripId = tid, resumed = false)
        }
        recoveredOrphanId?.let { orphanId ->
            runCatching { analyzeAndPersistTrip(orphanId) }
        }
        return startResult
    }

    suspend fun startTrip(
        startedAtSec: Double,
        restingBatteryV: Double?,
        crankMinV: Double?,
        isGpsOnly: Boolean = false,
        allowContinuation: Boolean = true,
    ): String = startOrContinueTrip(
        startedAtSec = startedAtSec,
        restingBatteryV = restingBatteryV,
        crankMinV = crankMinV,
        isGpsOnly = isGpsOnly,
        allowContinuation = allowContinuation,
    ).tripId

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

    suspend fun analyzeAndPersistTrip(
        tripId: String,
        precomputedFuelCoeffs: CalibratedFuelCoeffs? = null,
        precomputedPriorRatios: List<Double>? = null,
        priorRatiosProvided: Boolean = false,
        precomputedOdoAnchors: List<Pair<String, Double>>? = null,
        precomputedTripsAsc: List<TripEntity>? = null,
    ): TripAnalysisResult? {
        val trip = dao.getTrip(tripId) ?: return null
        val cfg = configStore.current()
        val rawSamples = dao.getSamplesForTrip(tripId).map { SamplePoint(it.t, it.pid, it.value) }
        val gpsSamples = dao.getGpsForTrip(tripId).map { GpsSample(it.t, it.lat, it.lon, it.speedMps, it.altitudeM, it.accuracyM) }
        val imuSamples = dao.getImuForTrip(tripId).map { ImuSample(it.t, it.linAx, it.linAy, it.linAz, it.gravX, it.gravY, it.gravZ, it.gyroNormRadS) }

        val priorHealth = dao.getHealthForTrip(tripId).associate { it.metric to it.value }
        val fuelCoeffs = precomputedFuelCoeffs ?: computeFuelCalibration(cfg)
        val priorRatios = if (priorRatiosProvided) precomputedPriorRatios else latestLearnedGearRatios(excludeTripId = tripId)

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
        val eventEntities = result.events.map { ev ->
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
        val healthEntities = result.stats.engineHealth.toMetricMap().map { (m, v) ->
            HealthSnapshotEntity(newId(), trip.vehicleId, tripId, snapTime, m, v, now, now)
        }
        val statsEntity = TripStatsEntity(
            tripId = tripId,
            statsJson = json.encodeToString(result.stats),
            algoVersion = result.stats.algoVersion,
            updatedAt = now,
        )
        val odoStart = trip.odoStartEst ?: estimateCurrentOdometerKm(
            atIso = trip.startedAt,
            precomputedAnchors = precomputedOdoAnchors,
            precomputedTripsAsc = precomputedTripsAsc,
        )
        val updatedTrip = trip.copy(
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

        database.withTransaction {
            dao.deleteEventsForTrip(tripId)
            dao.insertEvents(eventEntities)
            dao.deleteHealthForTrip(tripId)
            dao.insertHealthSnapshots(healthEntities)
            dao.upsertTripStats(statsEntity)
            dao.upsertTrip(updatedTrip)
        }

        return result
    }

    suspend fun analyzeTripPreview(tripId: String): TripAnalysisResult? {
        dao.getTrip(tripId) ?: return null
        val cfg = configStore.current()
        val rawSamples = dao.getSamplesForTrip(tripId).map { SamplePoint(it.t, it.pid, it.value) }
        val gpsSamples = dao.getGpsForTrip(tripId).map { GpsSample(it.t, it.lat, it.lon, it.speedMps, it.altitudeM, it.accuracyM) }
        val imuSamples = dao.getImuForTrip(tripId).map { ImuSample(it.t, it.linAx, it.linAy, it.linAz, it.gravX, it.gravY, it.gravZ, it.gyroNormRadS) }
        if (rawSamples.isEmpty() && gpsSamples.isEmpty()) return null
        val priorHealth = dao.getHealthForTrip(tripId).associate { it.metric to it.value }
        val fuelCoeffs = runCatching { computeFuelCalibration(cfg) }.getOrNull()
        val priorRatios = runCatching { latestLearnedGearRatios(excludeTripId = tripId) }.getOrNull()
        return BrezzaTripAnalyticsPipeline.analyzeTrip(
            samples = rawSamples,
            gpsSamples = gpsSamples,
            imuSamples = imuSamples,
            config = cfg,
            fuelCoeffs = fuelCoeffs,
            priorGearRatios = priorRatios,
            preCrankRestingV = priorHealth["resting_battery_v"],
            preCrankMinV = priorHealth["crank_min_v"],
        )
    }

    suspend fun ensureTripAnalyzed(tripId: String): TripAnalysisResult? {
        if (dao.getTripStats(tripId) != null) return null
        val trip = dao.getTrip(tripId) ?: return null
        return if (trip.status != "active") {
            analyzeAndPersistTrip(tripId)
        } else {
            analyzeTripPreview(tripId)
        }
    }

    private suspend fun consolidateTripsByContinuationWindow(windowS: Double): Pair<Int, List<String>> {
        if (!windowS.isFinite() || windowS <= 0.0) return 0 to emptyList()
        val tripsAsc = dao.getTripsAsc()
        if (tripsAsc.size < 2) return 0 to emptyList()

        val tripById = tripsAsc.associateBy { it.id }
        val candidates = tripsAsc.mapNotNull { tr ->
            val startedAtSec = parseIsoSecondsOrNull(tr.startedAt) ?: return@mapNotNull null
            val endedAtSec = parseIsoSecondsOrNull(tr.endedAt)
                ?: listOfNotNull(
                    dao.getMaxSampleTimeForTrip(tr.id),
                    dao.getMaxGpsTimeForTrip(tr.id),
                ).maxOrNull()
                ?: startedAtSec
            val isGpsOnly = if (tr.fuelMethod != null) {
                tr.fuelMethod == "gps_only_no_obd"
            } else {
                dao.getSampleCountForTrip(tr.id) == 0 && dao.getGpsCountForTrip(tr.id) > 0
            }
            TripMergeCandidate(
                id = tr.id,
                vehicleId = tr.vehicleId,
                startedAtSec = startedAtSec,
                endedAtSec = endedAtSec,
                status = tr.status,
                isGpsOnly = isGpsOnly,
            )
        }
        val groups = TripContinuationPolicy.planMerges(candidates, windowS)
        if (groups.isEmpty()) return 0 to emptyList()

        database.withTransaction {
            val now = nowIso()
            for (group in groups) {
                val targetMetrics = dao.getHealthForTrip(group.targetId).map { it.metric }.toMutableSet()
                for (sourceId in group.sourceIds) {
                    dao.reassignSamplesTrip(sourceId, group.targetId)
                    dao.reassignGpsPointsTrip(sourceId, group.targetId)
                    dao.reassignImuSamplesTrip(sourceId, group.targetId)
                    val sourceSnaps = dao.getHealthForTrip(sourceId)
                    for (snap in sourceSnaps) {
                        if (snap.metric in setOf("resting_battery_v", "crank_min_v") && snap.metric !in targetMetrics) {
                            dao.reassignHealthSnapshotTrip(snap.id, group.targetId)
                            targetMetrics.add(snap.metric)
                        }
                    }
                    dao.deleteTrip(sourceId)
                }
                val lastSource = tripById[group.sourceIds.last()]
                val lastSourceEndIso = lastSource?.endedAt
                val lastSourceEndSec = parseIsoSecondsOrNull(lastSourceEndIso)
                val mergedEndedAtIso = if (
                    lastSourceEndIso != null &&
                    lastSourceEndSec != null &&
                    kotlin.math.abs(lastSourceEndSec - group.mergedEndedAtSec) < 0.001
                ) {
                    lastSourceEndIso
                } else {
                    nowIso(group.mergedEndedAtSec)
                }
                dao.updateTripBounds(group.targetId, mergedEndedAtIso, group.mergedStatus, now)
            }
        }
        return groups.sumOf { it.sourceIds.size } to groups.map { it.targetId }
    }

    suspend fun recomputeAllTrips(consolidateByWindow: Boolean = true): RecomputeTripsResult {
        val cfg = configStore.current()
        val (mergedCount, mergedTargetIds) = if (consolidateByWindow) {
            consolidateTripsByContinuationWindow(cfg.tripContinuationWindowSeconds)
        } else {
            0 to emptyList()
        }

        // Refresh newly merged trips with seed fuel coeffs first so calibration windows
        // reflect combined distance, loadRpmHours, and runningHours.
        if (mergedTargetIds.isNotEmpty()) {
            val seedCoeffs = CalibratedFuelCoeffs(
                cLoad = cfg.fuelSettings.cLoadSeed,
                cIdle = cfg.fuelSettings.cIdleSeed,
                calibrated = false,
                windowsUsed = 0,
            )
            for (tid in mergedTargetIds) {
                analyzeAndPersistTrip(
                    tripId = tid,
                    precomputedFuelCoeffs = seedCoeffs,
                    precomputedPriorRatios = null,
                    priorRatiosProvided = true,
                )
            }
        }

        val trips = dao.getTripsAsc().toMutableList()
        if (trips.isEmpty()) return RecomputeTripsResult(recomputedCount = 0, mergedTripsCount = mergedCount)

        val fillupsAsc = dao.getFillupsAsc()
        val odoReadingsAsc = dao.getOdometerReadingsAsc()
        val statsMap = dao.getAllTripStats().associate { it.tripId to parseStats(it.statsJson) }
        val fuelCoeffs = computeFuelCalibration(cfg, trips, fillupsAsc, statsMap)
        val anchors = buildOdometerAnchors(odoReadingsAsc, fillupsAsc)

        var rollingRatios: List<Double>? = null
        var count = 0
        for (i in trips.indices) {
            val t = trips[i]
            val result = analyzeAndPersistTrip(
                tripId = t.id,
                precomputedFuelCoeffs = fuelCoeffs,
                precomputedPriorRatios = rollingRatios,
                priorRatiosProvided = true,
                precomputedOdoAnchors = anchors,
                precomputedTripsAsc = trips,
            )
            if (result != null) {
                trips[i] = t.copy(distanceKm = result.stats.trip.distanceKm)
                val map = result.stats.drivetrain.gearRatiosKmhPer1000Rpm
                if (map.size == 5) {
                    val learned = (1..5).mapNotNull { map[it.toString()] }
                    if (learned.size == 5) rollingRatios = learned
                }
            }
            count++
        }
        return RecomputeTripsResult(recomputedCount = count, mergedTripsCount = mergedCount)
    }

    suspend fun getCalibratedFuelCoeffs(): CalibratedFuelCoeffs =
        computeFuelCalibration(configStore.current())

    suspend fun getLatestLearnedGearRatios(excludeTripId: String? = null): List<Double>? =
        latestLearnedGearRatios(excludeTripId = excludeTripId ?: "")

    private fun buildOdometerAnchors(
        readingsAsc: List<OdometerReadingEntity>,
        fillupsAsc: List<FillupEntity>,
    ): List<Pair<String, Double>> {
        val anchors = mutableListOf<Pair<String, Double>>()
        for (r in readingsAsc) anchors.add(r.t to r.odometerKm)
        for (f in fillupsAsc) {
            if (f.status == "confirmed" && f.odometerSource == "entered" && f.odometerKm != null) {
                anchors.add(f.t to f.odometerKm)
            }
        }
        anchors.sortBy { it.first }
        return anchors
    }

    suspend fun estimateCurrentOdometerKm(
        atIso: String? = null,
        precomputedAnchors: List<Pair<String, Double>>? = null,
        precomputedTripsAsc: List<TripEntity>? = null,
    ): Double? {
        val anchors = precomputedAnchors ?: buildOdometerAnchors(
            dao.getOdometerReadingsAsc(),
            dao.getFillupsAsc(),
        )
        if (anchors.isEmpty()) return null
        val (anchorT, anchorOdo) = if (atIso != null) {
            anchors.lastOrNull { it.first <= atIso } ?: anchors.first()
        } else {
            anchors.last()
        }
        val tripsAsc = precomputedTripsAsc ?: dao.getTripsAsc()
        val addedKm = tripsAsc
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
        val fallbackPrice = cfg.fuelSettings.pricePerLitre.takeIf { it.isFinite() && it > 0.0 } ?: 104.0
        var unitPrice = pricePerLitre?.takeIf { it.isFinite() && it > 0.0 } ?: fallbackPrice
        val validAmount = amountInr?.takeIf { it.isFinite() && it > 0.0 }
        val validLitres = litres?.takeIf { it.isFinite() && it > 0.0 }
        require(validAmount != null || validLitres != null) {
            "Fill-up requires a positive amount or positive litres"
        }
        val calcLitres = validLitres ?: (validAmount!! / unitPrice)
        val calcAmount = validAmount ?: (calcLitres * unitPrice)
        if (validAmount != null && validLitres != null) {
            unitPrice = kotlin.math.round((calcAmount / calcLitres) * 100.0) / 100.0
        }
        val ts = timestampIso ?: nowIso()
        val validOdo = odometerKm?.takeIf { it.isFinite() && it >= 0.0 }
        val odoVal = validOdo ?: estimateCurrentOdometerKm(atIso = ts)
        val odoSrc = if (validOdo != null) "entered" else "estimated"
        val entity = database.withTransaction {
            if (validOdo != null) {
                dao.insertOdometerReading(OdometerReadingEntity(newId(), vehicle.id, ts, validOdo, ts, ts))
            }
            val row = FillupEntity(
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
            dao.upsertFillup(row)
            row
        }
        if (status == "confirmed") {
            merchant?.let { configStore.saveKnownFuelMerchant(it) }
            recomputeAllTrips(consolidateByWindow = false)
        }
        return entity
    }

    suspend fun confirmFillup(fillupId: String, fullTank: Boolean) {
        val existing = dao.getFillup(fillupId) ?: return
        dao.upsertFillup(existing.copy(fullTank = fullTank, status = "confirmed", updatedAt = nowIso()))
        existing.merchant?.let { configStore.saveKnownFuelMerchant(it) }
        recomputeAllTrips(consolidateByWindow = false)
    }

    suspend fun deleteFillup(fillupId: String) {
        dao.deleteFillup(fillupId)
        recomputeAllTrips(consolidateByWindow = false)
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

    /**
     * Builds the high-resolution per-point GPS+OBD route trace on demand for TripDetailScreen.
     */
    suspend fun buildTripRouteTrace(tripId: String): com.carlog.model.TripRouteTrace {
        val gpsSamples = dao.getGpsForTrip(tripId).map {
            GpsSample(it.t, it.lat, it.lon, it.speedMps, it.altitudeM, it.accuracyM)
        }
        if (gpsSamples.isEmpty()) return com.carlog.model.TripRouteTrace(emptyList())
        val rawSamples = dao.getSamplesForTrip(tripId).map { SamplePoint(it.t, it.pid, it.value) }
        val events = dao.getEventsForTrip(tripId).map { ev ->
            val details = runCatching { json.decodeFromString<Map<String, String>>(ev.detailsJson) }.getOrDefault(emptyMap())
            com.carlog.model.DrivingEventRecord(ev.type, ev.tStart, ev.tEnd, ev.severity, details)
        }
        val cfg = configStore.current()
        val fuelCoeffs = runCatching { computeFuelCalibration(cfg) }.getOrNull()
        val priorRatios = runCatching { latestLearnedGearRatios(excludeTripId = tripId) }.getOrNull()
        return BrezzaTripAnalyticsPipeline.buildRouteTraceForTrip(
            samples = rawSamples,
            gpsSamples = gpsSamples,
            events = events,
            config = cfg,
            fuelCoeffs = fuelCoeffs,
            priorGearRatios = priorRatios,
        )
    }

    /**
     * Creates a realistic ~8.4 km Hyderabad city-to-ORR sample Brezza ZDi+ trip with full 14-PID
     * OBD telemetry + 1 Hz GPS coordinates so the interactive route map can be explored immediately.
     */
    suspend fun saveDemoTripWithGps(): String {
        val nowSec = System.currentTimeMillis() / 1000.0
        val durationS = 720 // 12 minutes
        val startSec = nowSec - durationS - 60.0
        val tid = startTrip(startSec, restingBatteryV = 12.6, crankMinV = 10.4, allowContinuation = false)

        // Realistic Hyderabad route waypoints (Jubilee Hills -> Road No. 45 -> Durgam Cheruvu -> Hitech City -> Gachibowli)
        val waypoints = listOf(
            Triple(17.4316, 78.4071, 558.0),
            Triple(17.4342, 78.3992, 552.0),
            Triple(17.4328, 78.3905, 540.0),
            Triple(17.4295, 78.3854, 535.0),
            Triple(17.4335, 78.3788, 544.0),
            Triple(17.4418, 78.3772, 554.0),
            Triple(17.4485, 78.3724, 562.0),
            Triple(17.4452, 78.3612, 556.0),
            Triple(17.4398, 78.3536, 548.0),
        )
        val gpsList = ArrayList<GpsSample>(durationS)
        val obdList = ArrayList<SamplePoint>(durationS * 10)
        val segs = waypoints.size - 1

        for (step in 0..durationS) {
            val frac = step.toDouble() / durationS.toDouble()
            val segPos = frac * segs
            val segIdx = segPos.toInt().coerceIn(0, segs - 1)
            val localT = segPos - segIdx
            val p0 = waypoints[segIdx]
            val p1 = waypoints[segIdx + 1]
            val lat = p0.first + (p1.first - p0.first) * localT
            val lon = p0.second + (p1.second - p0.second) * localT
            val alt = p0.third + (p1.third - p0.third) * localT
            val t = startSec + step

            // Multi-phase Brezza 1.3 DDiS profile: city warm-up, arterial cruise, DFCO coast, ORR cruise, brake stop
            val speedKmh: Double
            val rpm: Double
            val loadPct: Double
            val pedalPct: Double
            val boostKpa: Double
            when {
                step < 25 -> { // Warm idle & pull-off
                    speedKmh = (step * 1.1).coerceAtMost(24.0)
                    rpm = 780.0 + step * 40.0
                    loadPct = 28.0 + step * 0.8
                    pedalPct = 15.0 + step * 0.7
                    boostKpa = 4.0 + step * 0.6
                }
                step in 260..280 -> { // DFCO downhill coast across Durgam Cheruvu approach
                    speedKmh = 62.0 - (step - 260) * 1.1
                    rpm = 1950.0 - (step - 260) * 28.0
                    loadPct = 0.8
                    pedalPct = 14.9
                    boostKpa = 2.0
                }
                step in 360..540 -> { // Smooth 5th gear ZDi+ cruise ~78-84 km/h
                    val wave = kotlin.math.sin((step - 360) * 0.08) * 3.0
                    speedKmh = 80.0 + wave
                    rpm = (speedKmh / 41.5) * 1000.0
                    loadPct = 44.0 + wave * 2.0
                    pedalPct = 14.9 // cruise control foot off pedal
                    boostKpa = 48.0 + wave * 3.0
                }
                step in 541..555 -> { // Traffic slow-down
                    speedKmh = (78.0 - (step - 540) * 4.5).coerceAtLeast(8.0)
                    rpm = (1900.0 - (step - 540) * 70.0).coerceAtLeast(820.0)
                    loadPct = 12.0
                    pedalPct = 15.0
                    boostKpa = 4.0
                }
                step > durationS - 20 -> { // Parking & cooldown idle
                    speedKmh = ((durationS - step) * 1.4).coerceAtMost(20.0)
                    rpm = if (speedKmh < 2.0) 760.0 else 1250.0
                    loadPct = 21.0
                    pedalPct = 14.9
                    boostKpa = 2.0
                }
                else -> { // Urban arterial 3rd/4th gear drive
                    val wave = kotlin.math.sin(step * 0.06)
                    speedKmh = (44.0 + wave * 16.0).coerceAtLeast(14.0)
                    val gearRatio = if (speedKmh > 46.0) 32.1 else 21.8
                    rpm = (speedKmh / gearRatio) * 1000.0
                    loadPct = (46.0 + wave * 20.0).coerceIn(18.0, 82.0)
                    pedalPct = 16.0 + loadPct * 0.45
                    boostKpa = (22.0 + wave * 26.0).coerceAtLeast(4.0)
                }
            }
            val baro = 95.8
            val mapKpa = baro + boostKpa
            val coolantC = (64.0 + (step / 240.0) * 24.0).coerceAtMost(88.5)
            val railKpa = 28000.0 + (loadPct / 100.0) * 95000.0
            val maf = 7.5 + (rpm / 1000.0) * (mapKpa / 95.0) * 8.2
            val egrCmd = if (loadPct < 60.0) 32.0 else 6.0

            gpsList.add(
                GpsSample(
                    tSec = t,
                    lat = lat,
                    lon = lon,
                    speedMps = speedKmh / 3.6,
                    altitudeM = alt,
                    accuracyM = 5.5f,
                )
            )
            obdList.add(SamplePoint(t, "rpm", rpm))
            obdList.add(SamplePoint(t, "speed_kmh", speedKmh))
            obdList.add(SamplePoint(t, "engine_load_pct", loadPct))
            obdList.add(SamplePoint(t, "pedal_pct", pedalPct))
            obdList.add(SamplePoint(t, "pedal_e_pct", pedalPct / 2.0))
            obdList.add(SamplePoint(t, "map_kpa", mapKpa))
            obdList.add(SamplePoint(t, "baro_kpa", baro))
            obdList.add(SamplePoint(t, "rail_pressure_kpa", railKpa))
            obdList.add(SamplePoint(t, "maf_gps", maf))
            obdList.add(SamplePoint(t, "egr_cmd_pct", egrCmd))
            if (step % 4 == 0) {
                obdList.add(SamplePoint(t, "coolant_c", coolantC))
                obdList.add(SamplePoint(t, "iat_c", 31.0 + (step % 5) * 0.4))
                obdList.add(SamplePoint(t, "battery_v", 14.15))
                obdList.add(SamplePoint(t, "ecu_voltage_v", 14.22))
            }
        }

        database.withTransaction {
            appendSamples(tid, obdList)
            appendGps(tid, gpsList)
        }
        markTripFinished(tid, startSec + durationS, "complete")
        analyzeAndPersistTrip(tid)
        return tid
    }

    private suspend fun computeFuelCalibration(
        cfg: BrezzaConfig,
        preloadedTripsAsc: List<TripEntity>? = null,
        preloadedFillupsAsc: List<FillupEntity>? = null,
        preloadedStatsMap: Map<String, FullTripStats?>? = null,
    ): CalibratedFuelCoeffs {
        val allFillups = preloadedFillupsAsc ?: dao.getFillupsAsc()
        val confirmed = allFillups.filter { it.status == "confirmed" }.map { it.toModel() }
        if (confirmed.size < 2) {
            return CalibratedFuelCoeffs(cfg.fuelSettings.cLoadSeed, cfg.fuelSettings.cIdleSeed, false, 0)
        }
        val tripsAsc = preloadedTripsAsc ?: dao.getTripsAsc()
        val statsMap = preloadedStatsMap ?: dao.getAllTripStats().associate { it.tripId to parseStats(it.statsJson) }
        val tripInputs = tripsAsc.mapNotNull { tr ->
            val st = statsMap[tr.id] ?: return@mapNotNull null
            if (st.fuel.fuelMethod == "gps_only_no_obd") return@mapNotNull null
            DieselFuelAndAirAnalyzer.TripCalibrationInput(
                startedAtIso = tr.startedAt,
                distanceKm = tr.distanceKm ?: st.trip.distanceKm,
                loadRpmHours = st.fuel.loadRpmHours,
                runningHours = st.fuel.runningHours,
            )
        }
        val windows = DieselFuelAndAirAnalyzer.buildCalibrationWindows(
            tripsAsc = tripInputs,
            confirmedFillupsAsc = confirmed,
            tankLitres = cfg.tankLitres,
        )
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
