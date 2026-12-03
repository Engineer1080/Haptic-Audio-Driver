package had.engine

import org.junit.Assert.*
import org.junit.Test

class DriveBudgetTest {
    @Test fun enforcesCooldownAndRollingDriveTime() {
        val budget = DriveBudget()
        val burst = DriveBudget.MAX_BURST_MS
        val interval = burst + DriveBudget.COOLDOWN_MS
        assertTrue(budget.reserve(0, burst))
        assertFalse(budget.reserve(interval - 1, burst))
        for (index in 1 until DriveBudget.WINDOW_BUDGET_MS / burst) {
            assertTrue(budget.reserve(index * interval, burst))
        }
        assertFalse(budget.reserve(10 * interval, burst))
        assertFalse(budget.reserve(DriveBudget.WINDOW_MS + burst - 1, burst))
        assertTrue(budget.reserve(DriveBudget.WINDOW_MS + burst, burst))
    }

    @Test fun rejectsOversizeBursts() {
        assertThrows(IllegalArgumentException::class.java) {
            DriveBudget().reserve(0, DriveBudget.MAX_BURST_MS + 1)
        }
    }
}
