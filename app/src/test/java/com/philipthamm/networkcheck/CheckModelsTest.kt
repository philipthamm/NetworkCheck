package com.philipthamm.networkcheck

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CheckModelsTest {
    @Test
    fun acceptsDnsNamesAndValidTcpEndpoints() {
        assertEquals("xn--bcher-kva.example", dnsName(" bücher.example "))
        assertEquals("host.example.", dnsName("host.example."))
        assertNull(dnsName("https://host.example"))
        assertEquals(Endpoint.Tcp("2001:db8::1", 443), tcpEndpoint("[2001:db8::1]", "443"))
        assertEquals(Endpoint.Tcp("host.example", 1), tcpEndpoint("host.example", "1"))
        assertNull(tcpEndpoint("2001:db8::oops", "443"))
        assertNull(tcpEndpoint("host.example", "0"))
        assertNull(tcpEndpoint("host.example", "65536"))
    }

    @Test
    fun healthUrlsRejectAuthenticationAndExtraUrlComponents() {
        assertEquals("http://[2001:db8::1]:8080/health",
            httpEndpoint("http://[2001:db8::1]:8080/health")?.summary)
        listOf(
            "ftp://host.example/health",
            "https://identity@host.example/health",
            "https://host.example/health?example=value",
            "https://host.example/health#example",
            "https://host.example:0/health",
            "https://host.example:/health",
            "https:///health",
        ).forEach { assertNull(it, httpEndpoint(it)) }
    }

    @Test
    fun validatesAdvertisedTcpTypes() {
        assertEquals("_http._tcp", advertisedType(" _HTTP._tcp. "))
        assertNull(advertisedType("_http._udp"))
        assertNull(advertisedType("_http._tcp.local."))
    }

    @Test
    fun combinesIndependentCheckStatuses() {
        val pass = Result(Status.PASS, "erfolgreich")
        val fail = Result(Status.FAIL, "Zeitlimit")
        val skip = Result(Status.SKIPPED, "übersprungen")
        assertEquals(Status.PASS, internetResult(fail, pass).status)
        assertEquals(Status.FAIL, internetResult(fail, fail).status)
        assertEquals(Status.SKIPPED, homeResult(emptyList()).status)
        assertEquals(Status.PASS, homeResult(listOf(pass, pass)).status)
        assertEquals(Status.FAIL, homeResult(listOf(fail, fail)).status)
        assertEquals(Status.WARNING, homeResult(listOf(pass, fail)).status)
        assertEquals(Status.PASS, dnsV6Result(pass, skip).status)
        assertEquals(Status.WARNING, dnsV6Result(pass, fail).status)
        assertEquals(Status.FAIL, dnsV6Result(fail, pass).status)
    }
}
