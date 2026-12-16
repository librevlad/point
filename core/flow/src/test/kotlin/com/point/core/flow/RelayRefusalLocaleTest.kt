package com.point.core.flow

import com.point.core.model.Lang
import org.junit.Assert.*
import org.junit.Test

class RelayRefusalLocaleTest {
    @Test fun knownRefusalsUseLocalLanguageAndUnknownRetainsDetail() {
        val previous = System.getProperty(Lang.PROPERTY)
        try {
            val server = "Server storage is full; try again later."
            for (lang in Lang.entries) {
                System.setProperty(Lang.PROPERTY, lang.tag)
                val full = pcRefusalText(PcUnreachable.SERVER_FULL, server)
                val busy = pcRefusalText(PcUnreachable.SERVER_BUSY, server)
                val big = pcRefusalText(PcUnreachable.TOO_BIG, server)
                assertEquals(pcUnreachableText(PcUnreachable.SERVER_FULL), full)
                assertNotEquals(server, full)
                assertNotEquals(full, busy)
                assertNotEquals(full, big)
                assertNotEquals(server, serverRefusedDrop(server, 507))
                assertTrue(serverRefusedDrop(server, 507).contains(full))
                assertTrue(serverRefusedDrop(server, 503).contains(busy))
                assertNotEquals(serverRefusedDrop(server, 507), serverRefusedDrop(server, 413))
                assertEquals(server, pcRefusalText(PcUnreachable.SERVER_REFUSED, server))
                assertTrue(serverRefusedDrop(server, 403).contains(server))
            }
        } finally {
            if (previous == null) System.clearProperty(Lang.PROPERTY)
            else System.setProperty(Lang.PROPERTY, previous)
        }
    }
}
