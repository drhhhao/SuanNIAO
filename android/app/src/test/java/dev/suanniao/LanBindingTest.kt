package dev.suanniao

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanBindingTest {
    @Test
    fun tryOrderPlacesLastAddrFirstWithoutDuplicates() {
        val withLast = LanBinding("pc-1", "书房电脑", listOf("10.0.0.1", "192.168.1.5"), 47820, "fp", "phone-1", "sealed", "192.168.1.5")
        assertEquals(listOf("192.168.1.5", "10.0.0.1"), withLast.tryOrder())

        val withoutLast = withLast.copy(lastAddr = null)
        assertEquals(listOf("10.0.0.1", "192.168.1.5"), withoutLast.tryOrder())

        val extraLast = withLast.copy(lastAddr = "172.16.0.2")
        assertEquals(listOf("172.16.0.2", "10.0.0.1", "192.168.1.5"), extraLast.tryOrder())
    }

    @Test
    fun jsonRoundTripAndRejectsIncompleteOrMalformedPayloads() {
        val b = LanBinding("pc-1", "书房电脑", listOf("10.0.0.1", "192.168.1.5"), 47820, "fp", "phone-1", "sealed", "192.168.1.5")
        assertEquals(b, LanBinding.fromJson(b.toJson()))

        assertNull(LanBinding.fromJson(JSONObject("""{"pc":"pc-1","addrs":["10.0.0.1"],"port":0,"fp":"fp","phone":"p","token":"t"}""")))
        assertNull(LanBinding.fromJson(JSONObject("""{"pc":"pc-1","addrs":["10.0.0.1"],"port":70000,"fp":"fp","phone":"p","token":"t"}""")))
        assertNull(LanBinding.fromJson(JSONObject("""{"pc":"pc-1","addrs":[],"port":47820,"fp":"fp","phone":"p","token":"t"}""")))
        assertNull(LanBinding.fromJson(JSONObject("""{"pc":"","addrs":["10.0.0.1"],"port":47820,"fp":"fp","phone":"p","token":"t"}""")))
        assertNull(LanBinding.fromJson(JSONObject("""{"pc":"pc-1","addrs":["10.0.0.1"],"port":47820,"fp":"","phone":"p","token":"t"}""")))
        assertNull(LanBinding.fromJson(JSONObject("""{"pc":"pc-1","addrs":["10.0.0.1"],"port":47820,"fp":"fp","phone":"p","token":""}""")))
    }
}
