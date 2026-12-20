package com.swiftremote.app

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** Streams phone microphone PCM to an active Android TV Remote v2 voice session. */
internal object VoiceStreamer {
    private const val SAMPLE_RATE = 8_000
    private const val CHUNK_BYTES = 8_192 // Protocol minimum; 16-bit mono PCM.
    private val running = AtomicBoolean(false)

    fun stop() { running.set(false) }

    fun stream(session: RemoteSession, onStatus: (String) -> Unit) {
        check(session.supportsVoice) { "This TV session does not support voice input" }
        check(running.compareAndSet(false, true)) { "Voice input is already running" }
        var recorder: AudioRecord? = null
        var voiceId: Int? = null
        try {
            val activeVoiceId = session.startVoice()
            voiceId = activeVoiceId
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IOException("This phone does not support 8 kHz microphone capture")
            val audio = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuffer, CHUNK_BYTES * 2))
                .build()
            recorder = audio
            check(audio.state == AudioRecord.STATE_INITIALIZED) { "Microphone could not be initialized" }
            audio.startRecording()
            onStatus("Listening… release to finish")

            val chunk = ByteArray(CHUNK_BYTES)
            while (running.get()) {
                var filled = 0
                while (filled < chunk.size && running.get()) {
                    val count = audio.read(chunk, filled, chunk.size - filled, AudioRecord.READ_BLOCKING)
                    if (count < 0) throw IOException("Microphone read failed ($count)")
                    filled += count
                }
                if (filled == chunk.size) {
                    session.sendVoiceChunk(activeVoiceId, chunk.copyOf())
                } else if (filled > 0) {
                    // Pad the final partial block to the protocol's 8 KB minimum.
                    val finalChunk = ByteArray(CHUNK_BYTES)
                    chunk.copyInto(finalChunk, endIndex = filled)
                    session.sendVoiceChunk(activeVoiceId, finalChunk)
                }
            }
        } finally {
            running.set(false)
            runCatching { recorder?.stop() }
            recorder?.release()
            voiceId?.let { runCatching { session.endVoice(it) } }
            onStatus("Voice session ended")
        }
    }
}
