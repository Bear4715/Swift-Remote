package com.swiftremote.app

object NativeCore {
    val available: Boolean
    init {
        available = try { System.loadLibrary("swiftremote_core"); true }
        catch (_: UnsatisfiedLinkError) { false }
    }
    external fun nativeVersion(): String
    /** Returns a varint-delimited Android TV Remote v2 KEY_INJECT message. */
    external fun nativeEncodeKeyInject(keyCode: Int, direction: Int): ByteArray?
}
