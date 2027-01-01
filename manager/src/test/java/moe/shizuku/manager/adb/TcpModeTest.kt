package moe.shizuku.manager.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TcpModeTest {
    @Test
    fun validPortsUseTheFullTcpRange() {
        assertTrue(TcpMode.isValidPort(1))
        assertTrue(TcpMode.isValidPort(5555))
        assertTrue(TcpMode.isValidPort(65535))
        assertFalse(TcpMode.isValidPort(-1))
        assertFalse(TcpMode.isValidPort(0))
        assertFalse(TcpMode.isValidPort(65536))
    }

    @Test
    fun sourceCandidatesPreferLastPortAndNeverUseTheTarget() {
        assertEquals(
            listOf(37123, 45678),
            TcpMode.sourcePortCandidates(lastPort = 37123, systemPort = 45678),
        )
        assertEquals(
            listOf(37123),
            TcpMode.sourcePortCandidates(lastPort = 37123, systemPort = 37123),
        )
        assertEquals(
            listOf(45678),
            TcpMode.sourcePortCandidates(lastPort = TcpMode.DEFAULT_PORT, systemPort = 45678),
        )
        assertEquals(
            emptyList<Int>(),
            TcpMode.sourcePortCandidates(lastPort = 0, systemPort = TcpMode.DEFAULT_PORT),
        )
    }

    @Test
    fun tcp5555IsUsedOnlyWhenEnabledAndEndpointIsReady() {
        assertTrue(TcpRoutePolicy.shouldUseTcp5555(tcpModeEnabled = true, endpoint5555Ready = true))
        assertFalse(TcpRoutePolicy.shouldUseTcp5555(tcpModeEnabled = false, endpoint5555Ready = true))
        assertFalse(TcpRoutePolicy.shouldUseTcp5555(tcpModeEnabled = true, endpoint5555Ready = false))
        assertFalse(TcpRoutePolicy.shouldUseTcp5555(tcpModeEnabled = false, endpoint5555Ready = false))
    }

    @Test
    fun targetPortFallsBackToOriginalWhenEitherConditionIsMissing() {
        val originalPort = 37123
        assertEquals(TcpMode.DEFAULT_PORT, TcpRoutePolicy.targetPort(originalPort, true, true))
        assertEquals(originalPort, TcpRoutePolicy.targetPort(originalPort, false, true))
        assertEquals(originalPort, TcpRoutePolicy.targetPort(originalPort, true, false))
        assertEquals(originalPort, TcpRoutePolicy.targetPort(originalPort, false, false))
    }
}
