package had.engine

/** Conservative reservation counts the full requested duration even if output is cancelled early. */
class DriveBudget {
    private data class Burst(val endMs: Long, val durationMs: Int)

    private val bursts = ArrayDeque<Burst>()
    private var nextStartMs = 0L

    fun reserve(nowMs: Long, durationMs: Int): Boolean {
        require(durationMs in 1..MAX_BURST_MS)
        while (bursts.firstOrNull()?.let { nowMs - it.endMs >= WINDOW_MS } == true) {
            bursts.removeFirst()
        }
        if (nowMs < nextStartMs || bursts.sumOf { it.durationMs } + durationMs > WINDOW_BUDGET_MS) {
            return false
        }
        val end = nowMs + durationMs
        bursts.addLast(Burst(end, durationMs))
        nextStartMs = end + COOLDOWN_MS
        return true
    }

    companion object {
        const val MAX_LEVEL = 0.20f
        const val MAX_BURST_MS = 440
        const val COOLDOWN_MS = 350L
        const val WINDOW_MS = 30_000L
        const val WINDOW_BUDGET_MS = 4_400
        const val MAX_SESSION_MS = 14_000L
    }
}
