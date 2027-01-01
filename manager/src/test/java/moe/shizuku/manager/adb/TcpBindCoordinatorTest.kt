package moe.shizuku.manager.adb

import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpBindCoordinatorTest {
    private val target = TcpMode.DEFAULT_PORT

    @Test
    fun alreadyBoundShortCircuitsWithoutSendingCommand() = runBlocking {
        var commandSent = false
        val coordinator = TcpBindCoordinator(
            port = target,
            probeAdb = { true },
            sendTcpip = { _, _ -> commandSent = true },
            awaitRetry = { error("Already bound should not wait") },
        )

        assertEquals(
            TcpBindResult.Bound(target, alreadyBound = true),
            coordinator.bind(sourcePort = 37123),
        )
        assertFalse(commandSent)
    }

    @Test
    fun sendsTcpipAndWaitsUntilTargetAnswers() = runBlocking {
        var probeCount = 0
        var sent: Pair<Int, Int>? = null
        val waits = mutableListOf<Long>()
        val coordinator = TcpBindCoordinator(
            port = target,
            probeAdb = {
                probeCount++
                probeCount >= 3
            },
            sendTcpip = { source, destination -> sent = source to destination },
            awaitRetry = { waits += it },
        )

        assertEquals(TcpBindResult.Bound(target), coordinator.bind(sourcePort = 37123))
        assertEquals(37123 to target, sent)
        assertEquals(listOf(250L), waits)
        assertEquals(3, probeCount)
    }

    @Test
    fun droppedCommandSocketStillSucceedsWhenTargetComesUp() = runBlocking {
        val dropped = IOException("adbd restarted")
        var probeCount = 0
        val coordinator = TcpBindCoordinator(
            port = target,
            probeAdb = {
                probeCount++
                probeCount >= 2
            },
            sendTcpip = { _, _ -> throw dropped },
            awaitRetry = {},
        )

        assertEquals(TcpBindResult.Bound(target), coordinator.bind(sourcePort = 37123))
        assertEquals(2, probeCount)
    }

    @Test
    fun commandFailureIsReportedWhenTargetNeverBecomesReady() = runBlocking {
        val dropped = IOException("adbd restarted")
        val waits = mutableListOf<Long>()
        val coordinator = TcpBindCoordinator(
            port = target,
            probeAdb = { false },
            sendTcpip = { _, _ -> throw dropped },
            awaitRetry = { waits += it },
            maxAttempts = 3,
            retryDelayMs = 10,
        )

        val result = coordinator.bind(sourcePort = 37123)
        assertTrue(result is TcpBindResult.Failed)
        result as TcpBindResult.Failed
        assertEquals(TcpBindFailure.TARGET_NOT_READY, result.reason)
        assertSame(dropped, result.cause)
        assertEquals(listOf(10L, 10L), waits)
    }

    @Test
    fun timeoutWithoutCommandExceptionStillReportsTargetNotReady() = runBlocking {
        val coordinator = TcpBindCoordinator(
            port = target,
            probeAdb = { false },
            sendTcpip = { _, _ -> },
            awaitRetry = {},
            maxAttempts = 1,
        )

        val result = coordinator.bind(sourcePort = 37123)
        assertTrue(result is TcpBindResult.Failed)
        result as TcpBindResult.Failed
        assertEquals(TcpBindFailure.TARGET_NOT_READY, result.reason)
        assertNull(result.cause)
    }

    @Test
    fun invalidSourcePortsNeverSendACommand() = runBlocking {
        for (source in listOf(-1, 0, target, 70000)) {
            var commandSent = false
            val coordinator = TcpBindCoordinator(
                port = target,
                probeAdb = { false },
                sendTcpip = { _, _ -> commandSent = true },
                awaitRetry = { error("Invalid source should not wait") },
            )

            assertEquals(
                TcpBindResult.Failed(TcpBindFailure.INVALID_SOURCE_PORT),
                coordinator.bind(sourcePort = source),
            )
            assertFalse("Unexpected command for source $source", commandSent)
        }
    }
}
