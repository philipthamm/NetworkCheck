package com.philipthamm.networkcheck

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Record
import org.xbill.DNS.Section
import org.xbill.DNS.Type

class DnsPacketTest {
    @Test
    fun requiresReplyToMatchRequest() {
        val query = DnsPacket.query()
        val response = Message(query.header.id).apply {
            header.setFlag(Flags.QR.toInt())
            addRecord(query.question, Section.QUESTION)
        }
        assertNotNull(DnsPacket.response(response.toWire(), query))
        assertNull(DnsPacket.response(query.toWire(), query))
        assertNull(DnsPacket.response(byteArrayOf(1, 2), query))

        response.header.id = (query.header.id + 1) and 0xffff
        assertNull(DnsPacket.response(response.toWire(), query))

        response.header.id = query.header.id
        response.removeAllRecords(Section.QUESTION)
        response.addRecord(Record.newRecord(Name.fromString("other.example."), Type.AAAA, DClass.IN),
            Section.QUESTION)
        assertNull(DnsPacket.response(response.toWire(), query))
    }
}
