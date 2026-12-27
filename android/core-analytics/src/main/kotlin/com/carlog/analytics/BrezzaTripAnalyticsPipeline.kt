package com.carlog.analytics

import com.carlog.model.BrezzaConfig
import com.carlog.model.DrivingEventRecord
import com.carlog.model.FullTripStats
import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import com.carlog.model.SamplePoint
import com.carlog.model.TripRouteTrace

data class TripAnalysisResult(
    val stats: FullTripStats,
    val events: List<DrivingEventRecord>,
    val routeTrace: TripRouteTrace = TripRouteTrace(emptyList()),
)

/**
 * End-to-end pure JVM post-trip analytics orchestrator for the 2016 Vitara Brezza ZDi+.
 */
object BrezzaTripAnalyticsPipeline {
    fun analyzeTrip(
        samples: List<SamplePoint>,
        gpsSamples: List<GpsSample> = emptyList(),
        imuSamples: List<ImuSample> = emptyList(),
        config: BrezzaConfig = BrezzaConfig(),
        fuelCoeffs: CalibratedFuelCoeffs? = null,
        priorGearRatios: List<Double>? = null,
        obdDistanceFactor: Double = 1.0,
        preCrankRestingV: Double? = null,
        preCrankMinV: Double? = null,
    ): TripAnalysisResult {
        val grid = SeriesMath.resampleToGrid(samples, gpsSamples, imuSamples, dtS = 0.25)
        val hasObdTelemetry = samples.any {
            it.pid == "rpm" || it.pid == "speed_kmh" || it.pid == "engine_load_pct"
        }

        val core = TripSummaryAndTerrainAnalyzer.analyze(grid, obdDistanceFactor)

        val fuelOut = DieselFuelAndAirAnalyzer.analyze(
            grid = grid,
            settings = config.fuelSettings,
            coeffs = fuelCoeffs,
            distanceKm = core.distanceKm,
        )

        val drivetrainOut = ManualDrivetrainAndCruiseAnalyzer.analyze(
            grid = grid,
            cfg = config.behaviour,
            fuelRateLph = fuelOut.rateLphAtStep,
            priorRatios = priorGearRatios,
        )

        val (healthSnap, healthEvents) = DdisHealthAndDriftAnalyzer.extractSnapshot(
            grid = grid,
            gears = drivetrainOut.gearAtStep,
            normPedal = drivetrainOut.normalizedPedal,
            brezzaCfg = config,
            preCrankRestingV = preCrankRestingV,
            preCrankMinV = preCrankMinV,
        )

        val extraEvents = fuelOut.events + drivetrainOut.events + healthEvents
        val (allEvents, behaviourSummary) = BehaviourAndVirtualDynoAnalyzer.analyzeBehaviour(
            grid = grid,
            cfg = config.behaviour,
            normPedal = drivetrainOut.normalizedPedal,
            extraEvents = extraEvents,
            distanceKm = core.distanceKm,
            durationS = core.durationS,
            idleS = core.idleS,
        )

        val dynoSummary = BehaviourAndVirtualDynoAnalyzer.analyzeVirtualDyno(
            grid = grid,
            gears = drivetrainOut.gearAtStep,
            normPedal = drivetrainOut.normalizedPedal,
            brezzaCfg = config,
        )

        val routeTrace = TripRouteBuilder.buildRouteTrace(
            grid = grid,
            gpsSamples = gpsSamples,
            fuelRateLph = fuelOut.rateLphAtStep,
            gearAtStep = drivetrainOut.gearAtStep,
            events = allEvents,
            hasObdTelemetry = hasObdTelemetry,
        )
        val routePreview = TripRouteBuilder.buildRoutePreview(routeTrace)

        val updatedFactor = if (core.distanceSource == "gps_fused" && core.rawObdDistanceKm >= 2.0) {
            (core.distanceKm / core.rawObdDistanceKm).coerceIn(0.85, 1.15)
        } else {
            obdDistanceFactor
        }

        return TripAnalysisResult(
            stats = FullTripStats(
                trip = core,
                behaviour = behaviourSummary,
                drivetrain = drivetrainOut.summary,
                fuel = fuelOut.summary,
                engineHealth = healthSnap,
                virtualDyno = dynoSummary,
                distanceCorrectionFactor = SeriesMath.round3(updatedFactor),
                routePreview = routePreview,
            ),
            events = allEvents,
            routeTrace = routeTrace,
        )
    }

    /**
     * Fast on-demand route fusion for TripDetailScreen without running health drift or dyno passes.
     */
    fun buildRouteTraceForTrip(
        samples: List<SamplePoint>,
        gpsSamples: List<GpsSample>,
        events: List<DrivingEventRecord> = emptyList(),
        config: BrezzaConfig = BrezzaConfig(),
        fuelCoeffs: CalibratedFuelCoeffs? = null,
        priorGearRatios: List<Double>? = null,
        maxPoints: Int = 800,
    ): TripRouteTrace {
        if (gpsSamples.isEmpty()) return TripRouteTrace(emptyList())
        val hasObdTelemetry = samples.any {
            it.pid == "rpm" || it.pid == "speed_kmh" || it.pid == "engine_load_pct"
        }
        val grid = SeriesMath.resampleToGrid(samples, gpsSamples, emptyList(), dtS = 0.25)
        val fuelRateLph: DoubleArray
        val gearAtStep: IntArray
        if (hasObdTelemetry) {
            val core = TripSummaryAndTerrainAnalyzer.analyze(grid, 1.0)
            val fuelOut = DieselFuelAndAirAnalyzer.analyze(
                grid = grid,
                settings = config.fuelSettings,
                coeffs = fuelCoeffs,
                distanceKm = core.distanceKm,
            )
            val drivetrainOut = ManualDrivetrainAndCruiseAnalyzer.analyze(
                grid = grid,
                cfg = config.behaviour,
                fuelRateLph = fuelOut.rateLphAtStep,
                priorRatios = priorGearRatios,
            )
            fuelRateLph = fuelOut.rateLphAtStep
            gearAtStep = drivetrainOut.gearAtStep
        } else {
            fuelRateLph = DoubleArray(grid.size)
            gearAtStep = IntArray(grid.size)
        }
        return TripRouteBuilder.buildRouteTrace(
            grid = grid,
            gpsSamples = gpsSamples,
            fuelRateLph = fuelRateLph,
            gearAtStep = gearAtStep,
            events = events,
            hasObdTelemetry = hasObdTelemetry,
            maxPoints = maxPoints,
        )
    }
}
