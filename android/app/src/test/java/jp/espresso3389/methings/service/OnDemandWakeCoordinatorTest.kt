package jp.espresso3389.methings.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class OnDemandWakeCoordinatorTest {

    @Test
    fun fastPathSkipsLaunchAndReturnWhenAlreadyHealthy() {
        val launched = AtomicInteger(0)
        val returned = AtomicInteger(0)
        val coord = OnDemandWakeCoordinator(sleepMs = {})

        val ok = coord.wakeIfNeeded(
            maxWaitMs = 5_000L,
            isHealthy = { true },
            trySilentWake = { launched.incrementAndGet(); true },
            launchForeground = { launched.incrementAndGet(); true },
            returnToMeThings = { returned.incrementAndGet() },
        )

        assertTrue(ok)
        assertEquals(0, launched.get())
        assertEquals(0, returned.get())
    }

    @Test
    fun silentWakeAvoidsForegroundFlash() {
        val fgLaunched = AtomicInteger(0)
        val returned = AtomicInteger(0)
        val coord = OnDemandWakeCoordinator(sleepMs = {})

        val ok = coord.wakeIfNeeded(
            maxWaitMs = 5_000L,
            isHealthy = { false },
            trySilentWake = { true },
            launchForeground = { fgLaunched.incrementAndGet(); true },
            returnToMeThings = { returned.incrementAndGet() },
        )

        assertTrue(ok)
        assertEquals(0, fgLaunched.get())
        assertEquals(0, returned.get())
    }

    @Test
    fun foregroundLaunchPollsUntilHealthyThenReturnsToMeThings() {
        var now = 1_000L
        val healthChecks = AtomicInteger(0)
        val fgLaunches = AtomicInteger(0)
        val afterHooks = AtomicInteger(0)
        val returns = AtomicInteger(0)
        val coord = OnDemandWakeCoordinator(
            pollIntervalMs = 500L,
            nowMs = { now },
            sleepMs = { dt -> now += dt },
        )

        val ok = coord.wakeIfNeeded(
            maxWaitMs = 10_000L,
            isHealthy = {
                // False on fast-path, pre-check, and first 2 polls; healthy on 5th check
                healthChecks.incrementAndGet() >= 5
            },
            launchForeground = { fgLaunches.incrementAndGet(); true },
            afterForegroundLaunch = { afterHooks.incrementAndGet() },
            returnToMeThings = { returns.incrementAndGet() },
        )

        assertTrue(ok)
        assertEquals(1, fgLaunches.get())
        assertEquals(1, afterHooks.get())
        assertEquals(1, returns.get())
    }

    @Test
    fun timeoutStillReturnsToMeThingsAndEnforcesCooldown() {
        var now = 10_000L
        val fgLaunches = AtomicInteger(0)
        val returns = AtomicInteger(0)
        val coord = OnDemandWakeCoordinator(
            failureCooldownMs = 8_000L,
            pollIntervalMs = 500L,
            nowMs = { now },
            sleepMs = { dt -> now += dt },
        )

        val first = coord.wakeIfNeeded(
            maxWaitMs = 1_500L,
            isHealthy = { false },
            launchForeground = { fgLaunches.incrementAndGet(); true },
            returnToMeThings = { returns.incrementAndGet() },
        )
        assertFalse(first)
        assertEquals(1, fgLaunches.get())
        assertEquals(1, returns.get())

        // Immediate retry within 8s cooldown must not flash foreground again
        now += 2_000L
        val second = coord.wakeIfNeeded(
            maxWaitMs = 1_500L,
            isHealthy = { false },
            launchForeground = { fgLaunches.incrementAndGet(); true },
            returnToMeThings = { returns.incrementAndGet() },
        )
        assertFalse(second)
        assertEquals(1, fgLaunches.get())

        // After cooldown expires, a fresh wake attempt is allowed
        now += 7_000L
        val third = coord.wakeIfNeeded(
            maxWaitMs = 1_500L,
            isHealthy = { false },
            launchForeground = { fgLaunches.incrementAndGet(); true },
            returnToMeThings = { returns.incrementAndGet() },
        )
        assertFalse(third)
        assertEquals(2, fgLaunches.get())
        assertEquals(2, returns.get())
    }

    @Test
    fun concurrentCallersCoalesceIntoSingleForegroundWake() {
        val fgLaunches = AtomicInteger(0)
        val returns = AtomicInteger(0)
        val inLaunch = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val healthy = AtomicBoolean(false)
        val coord = OnDemandWakeCoordinator(pollIntervalMs = 20L)

        val pool = Executors.newFixedThreadPool(3)
        try {
            val f1 = pool.submit(Callable {
                coord.wakeIfNeeded(
                    maxWaitMs = 2_000L,
                    isHealthy = { healthy.get() },
                    launchForeground = {
                        fgLaunches.incrementAndGet()
                        inLaunch.countDown()
                        allowFinish.await()
                        healthy.set(true)
                        true
                    },
                    returnToMeThings = { returns.incrementAndGet() },
                )
            })
            inLaunch.await()

            val f2 = pool.submit(Callable {
                coord.wakeIfNeeded(
                    maxWaitMs = 2_000L,
                    isHealthy = { healthy.get() },
                    launchForeground = { fgLaunches.incrementAndGet(); true },
                    returnToMeThings = { returns.incrementAndGet() },
                )
            })
            val f3 = pool.submit(Callable {
                coord.wakeIfNeeded(
                    maxWaitMs = 2_000L,
                    isHealthy = { healthy.get() },
                    launchForeground = { fgLaunches.incrementAndGet(); true },
                    returnToMeThings = { returns.incrementAndGet() },
                )
            })
            Thread.sleep(60L)
            allowFinish.countDown()

            assertTrue(f1.get())
            assertTrue(f2.get())
            assertTrue(f3.get())
            assertEquals(1, fgLaunches.get())
            assertEquals(1, returns.get())
        } finally {
            pool.shutdownNow()
        }
    }
}
