package com.carlog.analytics

import com.carlog.model.BrezzaConfig
import com.carlog.model.DrivingEventRecord
import com.carlog.model.FullTripStats
import com.carlog.model.GpsSample
import com.carlog.model.ImuSample
import com.carlog.model.SamplePoint

data class TripAnalysisResult(
    val stats: FullTripStats,
    val events: List<DrivingEventRecord>,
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
            ),
            events = allEvents,
        )
    }
}
