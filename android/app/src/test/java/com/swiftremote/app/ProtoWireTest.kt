package com.swiftremote.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream

class ProtoWireTest {
    @Test fun varintDelimitedFrameRoundTrips() {
        val payload = ByteArray(300) { (it and 0xff).toByte() }
        val frame = ProtoWire.frame(payload)
        assertArrayEquals(payload, ProtoWire.readFrame(ByteArrayInputStream(frame)))
    }

    @Test fun protobufParserReadsNestedBytesAndIntegers() {
        val nested = ProtoWire.concat(ProtoWire.uint(1, 19), ProtoWire.uint(2, 3))
        val parsed = ProtoWire.parse(ProtoWire.concat(ProtoWire.uint(1, 2), ProtoWire.message(10, nested)))
        assertEquals(2L, parsed.first { it.number == 1 }.varint)
        val key = ProtoWire.parse(parsed.first { it.number == 10 }.bytes)
        assertEquals(19L, key.first { it.number == 1 }.varint)
        assertEquals(3L, key.first { it.number == 2 }.varint)
    }

    @Test fun voicePayloadUsesRemoteVoicePayloadFieldAndPcmBytes() {
        val pcm = ByteArray(8192) { (it and 0xff).toByte() }
        val voicePayload = ProtoWire.concat(ProtoWire.uint(1, 42), ProtoWire.bytes(2, pcm))
        val frame = ProtoWire.frame(ProtoWire.message(31, voicePayload))
        val outer = ProtoWire.parse(ProtoWire.readFrame(ByteArrayInputStream(frame)))
        val voice = ProtoWire.parse(outer.single { it.number == 31 }.bytes)
        assertEquals(42L, voice.single { it.number == 1 }.varint)
        assertArrayEquals(pcm, voice.single { it.number == 2 }.bytes)
    }

    @Test fun rejectsTruncatedFrames() {
        assertThrows(Exception::class.java) { ProtoWire.readFrame(ByteArrayInputStream(byteArrayOf(4, 1, 2))) }
    }
}
