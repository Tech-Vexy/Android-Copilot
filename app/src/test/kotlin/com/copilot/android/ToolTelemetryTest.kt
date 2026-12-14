package com.copilot.android

import com.copilot.android.agent.device.ToolTelemetry
import com.copilot.android.data.db.ToolStatDao
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Test

class ToolTelemetryTest {

    @Test
    fun `record upserts aggregated stat to dao`() = runTest {
        val dao = mockk<ToolStatDao> {
            coEvery { getAll() } returns flowOf(emptyList())
            coEvery { upsert(any()) } returns Unit
        }
        val telemetry = ToolTelemetry(dao)

        telemetry.record("setVolume", success = true, durationMs = 12)
        telemetry.record("setVolume", success = false, durationMs = 30)

        coVerify(timeout = 2000) {
            dao.upsert(match {
                it.toolName == "setVolume" &&
                    it.successes == 1 &&
                    it.failures == 1 &&
                    it.lastSucceeded == false &&
                    it.lastDurationMs == 30L
            })
        }
    }

    @Test
    fun `stats expose success rate`() {
        val telemetry = ToolTelemetry()
        telemetry.record("pressBack", success = true, durationMs = 5)
        telemetry.record("pressBack", success = true, durationMs = 5)
        telemetry.record("pressBack", success = false, durationMs = 5)

        val stat = telemetry.stats.value.getValue("pressBack")
        org.junit.Assert.assertEquals(3, stat.total)
        org.junit.Assert.assertEquals(2f / 3f, stat.successRate, 0.001f)
    }
}
