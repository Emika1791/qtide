package com.qtide.app.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class RuntimeWarmupTest {
    @Test
    fun `concurrent start shares one initializer`() {
        val warmup = RuntimeWarmup()
        var calls = 0
        val first = warmup.start(listOf { calls++ })
        val second = warmup.start(listOf { calls++ })

        assertEquals(RuntimeWarmup.State.READY, first.get(1, TimeUnit.SECONDS).state)
        assertEquals(RuntimeWarmup.State.READY, second.get(1, TimeUnit.SECONDS).state)
        assertEquals(1, calls)
        warmup.close()
    }

    @Test
    fun `initializer failure is isolated`() {
        val warmup = RuntimeWarmup()
        val result = warmup.start(listOf { error("bridge unavailable") }).get(1, TimeUnit.SECONDS)

        assertEquals(RuntimeWarmup.State.FAILED, result.state)
        assertEquals("IllegalStateException", result.errorType)
        warmup.close()
    }

    @Test
    fun `timeout marks failed and cancels initializer`() {
        val warmup = RuntimeWarmup()
        val future = warmup.start(listOf { Thread.sleep(5_000) })
        assertTrue(!future.isDone)

        val result = warmup.markTimedOut(25)

        assertEquals(RuntimeWarmup.State.FAILED, result.state)
        assertEquals(RuntimeWarmup.State.FAILED, warmup.state)
        warmup.close()
    }
}
