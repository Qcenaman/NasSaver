package com.qcenaman.nassaver

import com.qcenaman.nassaver.core.net.TunnelState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelStateTest {
    @Test fun followsTheHelpersLines() {
        var s = TunnelState().after("some log line")
        assertEquals(TunnelState(), s)
        s = s.after("MTS LOGIN https://login.tailscale.com/a/abc123")
        assertEquals("https://login.tailscale.com/a/abc123", s.login)
        assertTrue(s.describe().contains("https://login.tailscale.com/a/abc123"))
        s = s.after("MTS URL https://nassaver.tail1234.ts.net/")
        assertEquals("up", s.status)
        assertEquals("https://nassaver.tail1234.ts.net", s.url)
        assertEquals("", s.login)
        s = s.after("MTS ERROR funnel: not allowed")
        assertEquals("error", s.status)
        assertEquals("error: funnel: not allowed", s.describe())
    }

    @Test fun backoffDoublesAndResetsAfterALongRun() {
        assertEquals(2_000L, TunnelState.nextBackoff(1_000L, 500L))
        assertEquals(8_000L, TunnelState.nextBackoff(4_000L, 500L))
        assertEquals(300_000L, TunnelState.nextBackoff(200_000L, 500L))
        assertEquals(2_000L, TunnelState.nextBackoff(300_000L, 120_000L))
    }
}
