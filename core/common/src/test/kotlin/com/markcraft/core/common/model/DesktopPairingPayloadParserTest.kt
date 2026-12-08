package com.markcraft.core.common.model

import com.markcraft.core.common.constants.DesktopConstants
import com.markcraft.core.common.result.AppError
import com.markcraft.core.common.result.AppResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopPairingPayloadParserTest {

    @Test
    fun `parse parses unified JSON pairing payload from SPEC_DELTA_V2`() {
        val json = """
            {
              "server_id": "srv_4060ti_01",
              "server_name": "DESKTOP-4060TI",
              "ips": ["192.168.1.50", "10.0.0.12"],
              "port": 8765,
              "pairing_code": "482910",
              "expires_at": 1796634600
            }
        """.trimIndent()

        val result = DesktopPairingPayloadParser.parse(json)
        assertTrue(result is AppResult.Success)
        val payload = result.getOrNull()!!
        assertEquals("srv_4060ti_01", payload.serverId)
        assertEquals("DESKTOP-4060TI", payload.serverName)
        assertEquals(listOf("192.168.1.50", "10.0.0.12"), payload.ips)
        assertEquals(8765, payload.port)
        assertEquals("482910", payload.pairingCode)
        assertEquals(1796634600L, payload.expiresAt)
    }

    @Test
    fun `parse parses markcraft pair deep link URI`() {
        val uri = "markcraft://pair?server_id=srv_01&server_name=My+RTX+PC&ips=192.168.1.50,192.168.50.8&port=8765&pairing_code=123456&expires_at=1800000000"

        val result = DesktopPairingPayloadParser.parse(uri)
        assertTrue(result is AppResult.Success)
        val payload = result.getOrNull()!!
        assertEquals("srv_01", payload.serverId)
        assertEquals("My RTX PC", payload.serverName)
        assertEquals(listOf("192.168.1.50", "192.168.50.8"), payload.ips)
        assertEquals(DesktopConstants.DEFAULT_PORT, payload.port)
        assertEquals("123456", payload.pairingCode)
    }

    @Test
    fun `buildManual validates IP, port range, and pairing code`() {
        assertTrue(DesktopPairingPayloadParser.buildManual("", 8765, "123456").errorOrNull() is AppError.InvalidInput)
        assertTrue(DesktopPairingPayloadParser.buildManual("192.168.1.50", 99999, "123456").errorOrNull() is AppError.InvalidInput)
        assertTrue(DesktopPairingPayloadParser.buildManual("192.168.1.50", 8765, "").errorOrNull() is AppError.InvalidInput)

        val ok = DesktopPairingPayloadParser.buildManual("192.168.1.50", 8765, "654321")
        assertTrue(ok is AppResult.Success)
        assertEquals(listOf("192.168.1.50"), ok.getOrNull()!!.ips)
    }

    @Test
    fun `strict JSON parser rejects malformed JSON and non-LAN public IPs (M-1, L-2)`() {
        val malformed = """{"server_id":"srv","ips":["192.168.1.50"],"pairing_code":"123456" trailing}"""
        assertTrue(DesktopPairingPayloadParser.parseJson(malformed).errorOrNull() is AppError.InvalidInput)

        val publicIp = """{"server_id":"srv","ips":["8.8.8.8"],"port":8765,"pairing_code":"123456"}"""
        assertTrue(DesktopPairingPayloadParser.parseJson(publicIp).errorOrNull() is AppError.InvalidInput)

        assertTrue(DesktopNetworkUtils.isAllowedLanHost("192.168.1.50"))
        assertTrue(DesktopNetworkUtils.isAllowedLanHost("10.0.0.5"))
        assertTrue(DesktopNetworkUtils.isAllowedLanHost("172.20.0.1"))
        assertTrue(DesktopNetworkUtils.isAllowedLanHost("fe80::1"))
        assertTrue(DesktopNetworkUtils.isAllowedLanHost("fe80::1%wlan0"))
        assertTrue(!DesktopNetworkUtils.isAllowedLanHost("8.8.8.8"))
        assertEquals("http://[fe80::1]:8765", DesktopNetworkUtils.formatHttpBaseUrl("fe80::1", 8765))
        assertEquals("http://[fe80::1]:8765", DesktopNetworkUtils.formatHttpBaseUrl("fe80::1%wlan0", 8765))
        assertEquals("http://192.168.1.50:8765", DesktopNetworkUtils.formatHttpBaseUrl("192.168.1.50", 8765))
    }
}
