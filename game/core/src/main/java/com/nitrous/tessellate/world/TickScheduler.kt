package com.nitrous.tessellate.world

/**
 * Simulation tick scheduler with honest Minecraft-server-style gradual lag throttling (TDD-035c §5).
 *
 * Explicitly separates:
 * - **Simulation ticks** ([currentTps], [tickIntervalSeconds], [totalSimulationTicks]) — throttled under load.
 * - **Real elapsed time** ([realElapsedSeconds]) — wall clock time.
 * - **Rendering frame rate** — independent; callers invoke [consumeTicks] once per frame.
 *
 * Documented cooldown semantics: tick-based gameplay timers (e.g., 20-tick i-frames or damage
 * cooldowns) are integer simulation ticks. At 20 TPS, 20 ticks take 1.0 real second. Under load
 * at the 10 TPS floor, 20 ticks honestly take 2.0 real seconds.
 */
class TickScheduler(
    var targetTps: Int = TARGET_TPS,
    var minTps: Int = MIN_TPS,
    var stepTps: Int = DEFAULT_STEP_TPS,
    var overBudgetThresholdMicros: Long = DEFAULT_OVER_BUDGET_MICROS,
    var enterThrottleTicks: Int = DEFAULT_ENTER_THROTTLE_TICKS,
    var exitThrottleTicks: Int = DEFAULT_EXIT_THROTTLE_TICKS,
    var maxCatchupTicks: Int = MAX_CATCHUP_TICKS
) {
    @Volatile
    var currentTps: Int = targetTps
        private set

    @Volatile
    var totalSimulationTicks: Long = 0L
        private set

    @Volatile
    var realElapsedSeconds: Double = 0.0
        private set

    private var accumulatorSeconds: Double = 0.0
    private var consecutiveOverBudget: Int = 0
    private var consecutiveUnderBudget: Int = 0

    val tickIntervalSeconds: Float
        get() = 1.0f / currentTps.coerceAtLeast(1)

    val isThrottled: Boolean
        get() = currentTps < targetTps

    /**
     * Real-time duration in seconds for an integer tick cooldown (e.g., i-frames) at [currentTps].
     */
    fun realSecondsForTicks(ticks: Int): Double =
        ticks.coerceAtLeast(0).toDouble() / currentTps.coerceAtLeast(1).toDouble()

    /**
     * Advances wall-clock accumulator and returns the integer number of simulation ticks to run
     * this frame (zero allocations, bounded to [MAX_CATCHUP_TICKS]).
     */
    fun consumeTicks(realDeltaSeconds: Float): Int {
        if (!realDeltaSeconds.isFinite() || realDeltaSeconds <= 0f) return 0
        val clampedDelta = realDeltaSeconds.toDouble().coerceAtMost(MAX_FRAME_DELTA_SECONDS)
        realElapsedSeconds += clampedDelta
        accumulatorSeconds += clampedDelta

        val step = 1.0 / currentTps.coerceAtLeast(1).toDouble()
        val limit = maxCatchupTicks.coerceIn(1, 10)
        var ticks = 0
        while (accumulatorSeconds >= step && ticks < limit) {
            accumulatorSeconds -= step
            ticks++
            totalSimulationTicks++
        }
        return ticks
    }

    /**
     * Records a simulation tick duration in microseconds and applies gradual asymmetric hysteresis
     * throttling between [targetTps] (20) and [minTps] (10). Zero allocations.
     */
    fun recordTickCostMicros(costMicros: Long): Int {
        val safeCost = costMicros.coerceAtLeast(0L)
        if (safeCost > overBudgetThresholdMicros) {
            consecutiveOverBudget++
            consecutiveUnderBudget = 0
            if (consecutiveOverBudget >= enterThrottleTicks) {
                consecutiveOverBudget = 0
                if (currentTps > minTps) {
                    currentTps = (currentTps - stepTps).coerceAtLeast(minTps)
                }
            }
        } else {
            consecutiveUnderBudget++
            consecutiveOverBudget = 0
            if (consecutiveUnderBudget >= exitThrottleTicks) {
                consecutiveUnderBudget = 0
                if (currentTps < targetTps) {
                    currentTps = (currentTps + stepTps).coerceAtMost(targetTps)
                }
            }
        }
        return currentTps
    }

    fun reset() {
        currentTps = targetTps
        totalSimulationTicks = 0L
        realElapsedSeconds = 0.0
        accumulatorSeconds = 0.0
        consecutiveOverBudget = 0
        consecutiveUnderBudget = 0
    }

    fun diagnosticsSnapshot(): com.nitrous.tessellate.telemetry.SimulationDiagnosticsSnapshot =
        com.nitrous.tessellate.telemetry.SimulationDiagnosticsSnapshot(
            currentTps = currentTps,
            targetTps = targetTps,
            minTps = minTps,
            isThrottled = isThrottled,
            totalSimulationTicks = totalSimulationTicks,
            catchUpLimit = maxCatchupTicks,
            overBudgetThresholdMicros = overBudgetThresholdMicros
        )

    companion object {
        const val TARGET_TPS: Int = 20
        const val MIN_TPS: Int = 10
        const val BASE_TICK_INTERVAL_SECONDS: Float = 0.05f
        const val DEFAULT_STEP_TPS: Int = 2
        const val DEFAULT_OVER_BUDGET_MICROS: Long = 35_000L // 35 ms budget before gradual throttle
        const val DEFAULT_ENTER_THROTTLE_TICKS: Int = 3
        const val DEFAULT_EXIT_THROTTLE_TICKS: Int = 10
        const val MAX_CATCHUP_TICKS: Int = 4
        const val MAX_FRAME_DELTA_SECONDS: Double = 0.25
    }
}
