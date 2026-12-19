package jp.espresso3389.methings.service

import java.util.concurrent.CountDownLatch

/**
 * Single-flight on-demand wake coordinator for Android Linux backends (AVF Linux Terminal / Termux).
 *
 * Guarantees:
 * - Fast path returns immediately when backend is already healthy.
 * - Concurrent callers coalesce into a single foreground launch + health-poll sequence.
 * - Silent background wake (e.g. Termux RUN_COMMAND) is attempted before any foreground switch.
 * - Once healthy (or on timeout), control returns to me.things so the user is never stranded.
 * - Brief failure cooldown prevents rapid foreground flickering when the device is PIN-locked.
 */
class OnDemandWakeCoordinator(
    private val failureCooldownMs: Long = 8_000L,
    private val pollIntervalMs: Long = 500L,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val lock = Any()
    private var inFlightLatch: CountDownLatch? = null
    @Volatile private var lastFlightResult: Boolean = false
    @Volatile private var lastFailureAtMs: Long = 0L

    fun resetCooldown() {
        lastFailureAtMs = 0L
    }

    fun wakeIfNeeded(
        maxWaitMs: Long,
        isHealthy: () -> Boolean,
        trySilentWake: (() -> Boolean)? = null,
        launchForeground: () -> Boolean,
        afterForegroundLaunch: (() -> Unit)? = null,
        returnToMeThings: () -> Unit,
    ): Boolean {
        if (runCatching { isHealthy() }.getOrDefault(false)) {
            return true
        }

        val myLatch: CountDownLatch
        val joinLatch: CountDownLatch?
        synchronized(lock) {
            val existing = inFlightLatch
            if (existing != null) {
                joinLatch = existing
                myLatch = existing
            } else {
                val now = nowMs()
                if (lastFailureAtMs > 0L && now - lastFailureAtMs < failureCooldownMs) {
                    return false
                }
                val created = CountDownLatch(1)
                inFlightLatch = created
                myLatch = created
                joinLatch = null
            }
        }

        if (joinLatch != null) {
            runCatching { joinLatch.await() }
            return lastFlightResult
        }

        var woke = false
        var launchedForeground = false
        try {
            if (runCatching { isHealthy() }.getOrDefault(false)) {
                woke = true
                return true
            }

            if (trySilentWake != null && runCatching { trySilentWake() }.getOrDefault(false)) {
                woke = true
                return true
            }

            launchedForeground = runCatching { launchForeground() }.getOrDefault(false)
            if (!launchedForeground) {
                lastFailureAtMs = nowMs()
                return false
            }

            runCatching { afterForegroundLaunch?.invoke() }

            val deadline = nowMs() + maxWaitMs.coerceAtLeast(pollIntervalMs)
            while (true) {
                if (runCatching { isHealthy() }.getOrDefault(false)) {
                    woke = true
                    break
                }
                if (nowMs() >= deadline) break
                val remaining = (deadline - nowMs()).coerceAtLeast(1L)
                runCatching { sleepMs(minOf(pollIntervalMs, remaining)) }
            }

            if (!woke) {
                lastFailureAtMs = nowMs()
            } else {
                lastFailureAtMs = 0L
            }
            return woke
        } finally {
            if (launchedForeground) {
                runCatching { returnToMeThings() }
            }
            lastFlightResult = woke
            synchronized(lock) {
                inFlightLatch = null
            }
            myLatch.countDown()
        }
    }
}
