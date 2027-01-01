package tv.orbit.shield

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.math.sqrt

private const val RATE = 16_000
private const val FRAME = RATE / 50 // 20 ms, mono
private const val WAIT_FRAMES = 7 * 50
private const val TALK_FRAMES = 10 * 50

// The voice controller owns the permission prompt and cancels capture on pause.
@SuppressLint("MissingPermission")
internal suspend fun captureAgentVoice(onReady: () -> Unit, onSpeech: () -> Unit): FloatArray =
    withContext(Dispatchers.IO) {
        val mono = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val minimum = AudioRecord.getMinBufferSize(RATE, mono, pcm)
        check(minimum > 0)
        val samples = ShortArray((WAIT_FRAMES + TALK_FRAMES) * FRAME)
        val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, mono, pcm,
            maxOf(minimum, RATE / 2)) // At least 250 ms of PCM16 to tolerate scheduling jitter.
        try {
            check(mic.state == AudioRecord.STATE_INITIALIZED)
            ensureActive()
            mic.startRecording()
            check(mic.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            withContext(Dispatchers.Main.immediate) { onReady() }
            val end = SystemClock.elapsedRealtime() + 19_000
            var noise = 32.0
            var voiced = 0
            var first = -1
            var last = -1
            var offset = 0
            for (frame in 0 until samples.size / FRAME) {
                val until = (frame + 1) * FRAME
                val deadline = minOf(end, SystemClock.elapsedRealtime() + 1_000)
                while (offset < until) {
                    ensureActive()
                    check(SystemClock.elapsedRealtime() < deadline)
                    val n = mic.read(samples, offset, until - offset, AudioRecord.READ_NON_BLOCKING)
                    check(n >= 0)
                    if (n == 0) delay(10) else offset += n
                }
                val level = frameLevel(samples, until - FRAME)
                if (first < 0) {
                    if (level > maxOf(120.0, noise * 2.8)) {
                        // Require 80 ms of sustained energy to ignore remote clicks.
                        if (++voiced == 4) {
                            first = frame - 3
                            last = frame
                            withContext(Dispatchers.Main.immediate) { onSpeech() }
                        }
                    } else {
                        voiced = 0
                        noise += (level - noise) * 0.08
                    }
                    if (first < 0 && frame + 1 == WAIT_FRAMES) break
                } else if (level > maxOf(70.0, noise * 1.7)) {
                    voiced++
                    last = frame
                } else if (frame - last >= 45) {
                    if (voiced < 7) break
                    // Include weak consonants before onset and after the last voiced frame.
                    val start = maxOf(0, first - 15) * FRAME
                    return@withContext FloatArray((last + 16) * FRAME - start) { samples[start + it] / 32768f }
                }
                // Never submit a prefix if speech continued past the capture limit.
                if (first >= 0 && frame - first >= TALK_FRAMES) break
            }
            FloatArray(0)
        } finally {
            samples.fill(0)
            runCatching { mic.stop() }
            mic.release()
        }
    }

// RMS after removing DC offset. Square in Double to avoid overflow on loud speech.
private fun frameLevel(samples: ShortArray, offset: Int): Double {
    var sum = 0.0
    var squares = 0.0
    for (i in offset until offset + FRAME) {
        val sample = samples[i].toDouble()
        sum += sample
        squares += sample * sample
    }
    val mean = sum / FRAME
    return sqrt(maxOf(0.0, squares / FRAME - mean * mean))
}
