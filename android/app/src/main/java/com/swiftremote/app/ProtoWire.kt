package com.swiftremote.app

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream

/** Minimal protobuf wire codec. It only implements the wire types used by Android TV Remote v2. */
internal data class ProtoField(val number: Int, val wire: Int, val varint: Long = 0, val bytes: ByteArray = byteArrayOf())

internal object ProtoWire {
    fun varint(value: Long): ByteArray {
        var n = value
        val out = ArrayList<Byte>(10)
        while ((n and -128L) != 0L) {
            out += ((n and 0x7f) or 0x80).toByte()
            n = n ushr 7
        }
        out += n.toByte()
        return out.toByteArray()
    }

    fun uint(field: Int, value: Long): ByteArray = concat(varint((field shl 3).toLong()), varint(value))
    fun bytes(field: Int, value: ByteArray): ByteArray = concat(varint(((field shl 3) or 2).toLong()), varint(value.size.toLong()), value)
    fun string(field: Int, value: String): ByteArray = bytes(field, value.toByteArray(Charsets.UTF_8))
    fun message(field: Int, value: ByteArray): ByteArray = bytes(field, value)
    fun concat(vararg parts: ByteArray): ByteArray {
        val size = parts.sumOf { it.size }
        val result = ByteArray(size)
        var offset = 0
        parts.forEach { it.copyInto(result, offset); offset += it.size }
        return result
    }

    fun frame(payload: ByteArray): ByteArray = concat(varint(payload.size.toLong()), payload)
    fun writeFrame(output: OutputStream, payload: ByteArray) {
        output.write(frame(payload)); output.flush()
    }

    fun readFrame(input: InputStream, maxBytes: Int = 1 shl 20): ByteArray {
        var length = 0L
        var shift = 0
        while (shift < 35) {
            val b = input.read()
            if (b < 0) throw EOFException("TV closed the connection")
            length = length or ((b and 0x7f).toLong() shl shift)
            if ((b and 0x80) == 0) break
            shift += 7
        }
        if (shift >= 35 || length < 0 || length > maxBytes) throw IllegalStateException("Invalid protobuf frame length: $length")
        val data = ByteArray(length.toInt())
        var offset = 0
        while (offset < data.size) {
            val count = input.read(data, offset, data.size - offset)
            if (count < 0) throw EOFException("Incomplete protobuf frame")
            offset += count
        }
        return data
    }

    fun parse(data: ByteArray): List<ProtoField> {
        val fields = ArrayList<ProtoField>()
        var p = 0
        while (p < data.size) {
            val (tag, next) = readVarint(data, p); p = next
            val number = (tag ushr 3).toInt()
            val wire = (tag and 7).toInt()
            if (number == 0) throw IllegalArgumentException("Invalid protobuf field 0")
            when (wire) {
                0 -> { val (v, end) = readVarint(data, p); p = end; fields += ProtoField(number, wire, v) }
                1 -> { if (p + 8 > data.size) throw IllegalArgumentException("Truncated fixed64"); p += 8; fields += ProtoField(number, wire) }
                2 -> {
                    val (size, end) = readVarint(data, p); p = end
                    if (size > Int.MAX_VALUE || p + size.toInt() > data.size) throw IllegalArgumentException("Truncated bytes field")
                    val value = data.copyOfRange(p, p + size.toInt()); p += size.toInt()
                    fields += ProtoField(number, wire, bytes = value)
                }
                5 -> { if (p + 4 > data.size) throw IllegalArgumentException("Truncated fixed32"); p += 4; fields += ProtoField(number, wire) }
                else -> throw IllegalArgumentException("Unsupported protobuf wire type $wire")
            }
        }
        return fields
    }

    private fun readVarint(data: ByteArray, start: Int): Pair<Long, Int> {
        var result = 0L
        var shift = 0
        var p = start
        while (p < data.size && shift < 64) {
            val b = data[p++].toInt() and 0xff
            result = result or ((b and 0x7f).toLong() shl shift)
            if ((b and 0x80) == 0) return result to p
            shift += 7
        }
        throw IllegalArgumentException("Malformed protobuf varint")
    }
}
