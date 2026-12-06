package com.philipthamm.networkcheck

import org.xbill.DNS.DClass
import org.xbill.DNS.Flags
import org.xbill.DNS.Message
import org.xbill.DNS.Name
import org.xbill.DNS.Opcode
import org.xbill.DNS.Record
import org.xbill.DNS.Type
import java.io.IOException

internal object DnsPacket {
    fun query(): Message = Message.newQuery(
        Record.newRecord(Name.fromString("$DEFAULT_DNS_NAME."), Type.AAAA, DClass.IN)
    )

    fun response(bytes: ByteArray, request: Message): Message? {
        val reply = try {
            Message(bytes)
        } catch (_: IOException) {
            return null
        }
        val question = reply.question ?: return null
        val expected = request.question
        return reply.takeIf {
            it.header.id == request.header.id && it.header.getFlag(Flags.QR.toInt()) &&
                it.header.opcode == Opcode.QUERY && question.name == expected.name &&
                question.type == expected.type && question.dClass == expected.dClass
        }
    }
}
