package dev.openmotion.console

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.SystemClock
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/**
 * All sound is synthesized at startup: no audio files, no licensing questions. Effects are short
 * static AudioTracks fired from a background thread (never blocks rendering); music is a generated
 * loop streamed by [Music], whose playback position is the rhythm game's clock.
 */
class Audio {
    enum class Sfx { SLICE, POP, HIT, MISS, BOMB, BLOCK, TICK, GO, SELECT, BACK, FANFARE }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "audio-sfx") }
    private val voices = HashMap<Sfx, Array<AudioTrack>>()
    private val nextVoice = HashMap<Sfx, Int>()
    @Volatile var enabled = true

    init {
        worker.execute {
            for (s in Sfx.values()) {
                val pcm = Synth.effect(s)
                val tracks = runCatching { Array(VOICES) { staticTrack(pcm) } }
                    .onFailure { AppLog.w("Sound $s unavailable", it) }
                    .getOrNull() ?: continue
                synchronized(voices) {
                    voices[s] = tracks
                    nextVoice[s] = 0
                }
            }
        }
    }

    fun play(s: Sfx) {
        if (!enabled) return
        worker.execute {
            val track = synchronized(voices) {
                val v = voices[s] ?: return@execute
                val i = nextVoice[s] ?: 0
                nextVoice[s] = (i + 1) % v.size
                v[i]
            }
            runCatching {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                track.reloadStaticData()
                track.play()
            }
        }
    }

    fun release() {
        worker.execute {
            synchronized(voices) {
                voices.values.forEach { v -> v.forEach { runCatching { it.release() } } }
                voices.clear()
            }
        }
        worker.shutdown()
    }

    private fun staticTrack(pcm: ShortArray): AudioTrack {
        val track = AudioTrack.Builder()
            .setAudioAttributes(ATTRS)
            .setAudioFormat(FORMAT)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build()
        track.write(pcm, 0, pcm.size)
        return track
    }

    companion object {
        const val RATE = 22050
        private const val VOICES = 3
        val ATTRS: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val FORMAT: AudioFormat = AudioFormat.Builder()
            .setSampleRate(RATE)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()
    }
}

/**
 * Generated music loop at [bpm]. [position] is seconds of audio actually consumed by the device,
 * so game events can be scheduled on the beat. Falls back to a wall clock if audio output fails.
 */
class Music(val bpm: Int, seed: Int) {
    private val loop: ShortArray = Synth.song(bpm, seed)
    private var track: AudioTrack? = null
    private var writer: Thread? = null
    @Volatile private var running = false
    @Volatile private var paused = false
    private val stamp = AudioTimestamp()
    private var clock = 0.0
    private var clockNanos = 0L
    private var lastCheckNanos = 0L
    private var resumedNanos = 0L
    private var lastHead = -1.0
    private var headMovedNanos = 0L
    private var stalled = false

    val beatSeconds: Float get() = 60f / bpm

    /** Plays from the top. [muted] keeps the beat clock running silently. */
    fun start(muted: Boolean) {
        stop()
        running = true
        paused = false
        clock = 0.0
        clockNanos = SystemClock.elapsedRealtimeNanos()
        resumedNanos = clockNanos
        lastCheckNanos = 0L
        lastHead = -1.0
        stalled = false
        val t = runCatching {
            val min = AudioTrack.getMinBufferSize(Audio.RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioTrack.Builder()
                .setAudioAttributes(Audio.ATTRS)
                .setAudioFormat(Audio.FORMAT)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, 4096) * 2)
                .build()
        }.onFailure { AppLog.w("Music output unavailable; using a silent clock", it) }.getOrNull()
        track = t ?: return
        if (muted) t.setVolume(0f)
        t.play()
        writer = Thread({
            var pos = 0
            val chunk = 1024
            while (running) {
                val n = minOf(chunk, loop.size - pos)
                val written = runCatching { t.write(loop, pos, n) }.getOrDefault(-1)
                if (written < 0) break
                // A paused track accepts nothing: wait instead of spinning.
                if (written == 0) Thread.sleep(10)
                pos += written
                if (pos >= loop.size) pos = 0
            }
        }, "music").also {
            it.priority = Thread.MAX_PRIORITY
            it.start()
        }
    }

    /**
     * Seconds of music heard since [start], excluding pauses. Runs on the system clock and is nudged
     * toward what the audio device reports: raw playback positions move in coarse steps, which would
     * make blocks stutter. Never goes backward. Call from one thread.
     */
    fun position(): Float {
        val now = SystemClock.elapsedRealtimeNanos()
        if (paused) return clock.toFloat()
        val advanced = clock + (now - clockNanos) / 1e9
        clockNanos = now
        val t = track
        if (t == null) {
            clock = advanced
            return clock.toFloat()
        }
        val head = (t.playbackHeadPosition.toLong() and 0xffffffffL) / Audio.RATE.toDouble()
        if (head != lastHead) {
            lastHead = head
            headMovedNanos = now
        } else if (!stalled && now - maxOf(headMovedNanos, resumedNanos) > STALL_NANOS) {
            // Output never started or died: play on without it rather than freeze the game.
            AppLog.w("Music output stalled; keeping the beat on the system clock")
            stalled = true
        }
        if (stalled) {
            clock = advanced
            return clock.toFloat()
        }
        // Output still warming up.
        if (head <= 0.0) return clock.toFloat()
        var next = advanced
        if (now - lastCheckNanos > CHECK_NANOS) {
            lastCheckNanos = now
            // Timestamps include the output device's own delay, but ones from before a resume are stale.
            // They use System.nanoTime(), which is not the clock used here, so only their age is comparable.
            val stamped = t.getTimestamp(stamp) && stamp.framePosition > 0
            val age = System.nanoTime() - stamp.nanoTime
            val heard = if (stamped && age in 0 until now - resumedNanos) stamp.framePosition / Audio.RATE.toDouble() + age / 1e9 else head
            val error = heard - advanced
            next = if (abs(error) > SNAP_S) heard else advanced + error * NUDGE
        }
        clock = maxOf(clock, next)
        return clock.toFloat()
    }

    fun setPaused(value: Boolean) {
        if (value == paused) return
        if (value) position()
        paused = value
        clockNanos = SystemClock.elapsedRealtimeNanos()
        resumedNanos = clockNanos
        track?.let { t -> runCatching { if (value) t.pause() else t.play() } }
    }

    fun stop() {
        running = false
        val t = track
        track = null
        if (t != null) {
            runCatching { t.pause(); t.flush(); t.stop() }
            writer?.join(300)
            runCatching { t.release() }
        }
        writer = null
    }

    private companion object {
        const val CHECK_NANOS = 200_000_000L
        const val STALL_NANOS = 1_000_000_000L
        const val SNAP_S = 0.15
        const val NUDGE = 0.25
    }
}

/** Tiny synthesizer: effects and a 4-chord loop with drums, bass and an arpeggio. */
object Synth {
    private const val R = Audio.RATE

    fun effect(s: Audio.Sfx): ShortArray = when (s) {
        Audio.Sfx.SLICE -> render(0.16f) { t, rnd -> noise(rnd) * env(t, 0.003f, 0.12f) * 0.55f + sweep(t, 1800f, 600f) * env(t, 0.002f, 0.08f) * 0.25f }
        Audio.Sfx.POP -> render(0.14f) { t, _ -> sweep(t, 500f, 1400f) * env(t, 0.002f, 0.1f) * 0.6f }
        Audio.Sfx.HIT -> render(0.18f) { t, rnd -> (tone(t, 880f) * 0.4f + tone(t, 1320f) * 0.25f) * env(t, 0.002f, 0.15f) + noise(rnd) * env(t, 0.001f, 0.03f) * 0.3f }
        Audio.Sfx.MISS -> render(0.25f) { t, _ -> sweep(t, 220f, 90f) * env(t, 0.005f, 0.22f) * 0.55f }
        Audio.Sfx.BOMB -> render(0.45f) { t, rnd -> noise(rnd) * env(t, 0.002f, 0.4f) * 0.6f + sweep(t, 120f, 40f) * env(t, 0.002f, 0.4f) * 0.6f }
        Audio.Sfx.BLOCK -> render(0.22f) { t, rnd -> sweep(t, 160f, 70f) * env(t, 0.001f, 0.18f) * 0.8f + noise(rnd) * env(t, 0.001f, 0.05f) * 0.4f }
        Audio.Sfx.TICK -> render(0.09f) { t, _ -> tone(t, 1000f) * env(t, 0.001f, 0.07f) * 0.45f }
        Audio.Sfx.GO -> render(0.35f) { t, _ -> (tone(t, 1046f) + tone(t, 1568f) * 0.6f) * env(t, 0.002f, 0.3f) * 0.4f }
        Audio.Sfx.SELECT -> render(0.08f) { t, _ -> tone(t, 1400f) * env(t, 0.001f, 0.06f) * 0.35f }
        Audio.Sfx.BACK -> render(0.08f) { t, _ -> tone(t, 700f) * env(t, 0.001f, 0.06f) * 0.35f }
        Audio.Sfx.FANFARE -> render(0.9f) { t, _ ->
            val f = when { t < 0.15f -> 523f; t < 0.3f -> 659f; t < 0.45f -> 784f; else -> 1046f }
            (tone(t, f) * 0.35f + tone(t, f * 2f) * 0.1f) * env(t, 0.005f, 0.85f)
        }
    }

    /** 8 bars in A minor (Am, F, C, G) x 2. */
    fun song(bpm: Int, seed: Int): ShortArray {
        val beat = 60f / bpm
        val bars = 8
        val length = (bars * 4 * beat * R).toInt()
        val out = FloatArray(length)
        val rnd = Random(seed)
        val roots = floatArrayOf(110f, 87.31f, 130.81f, 98f) // A2, F2, C3, G2
        val scale = floatArrayOf(440f, 523.25f, 587.33f, 659.25f, 783.99f, 880f) // A minor pentatonic
        val arp = IntArray(16) { rnd.nextInt(scale.size) }

        fun add(start: Float, dur: Float, gen: (Float) -> Float) {
            val s0 = (start * R).toInt()
            val n = (dur * R).toInt()
            for (i in 0 until n) {
                val idx = s0 + i
                if (idx >= length) break
                out[idx] += gen(i / R.toFloat())
            }
        }

        val noiseRnd = Random(seed + 1)
        for (bar in 0 until bars) {
            val root = roots[bar % 4]
            for (b in 0 until 4) {
                val t = (bar * 4 + b) * beat
                add(t, 0.3f) { x -> sweep(x, 130f, 45f) * env(x, 0.001f, 0.28f) * 0.9f } // kick
                if (b == 1 || b == 3) add(t, 0.22f) { x -> (noise(noiseRnd) * 0.5f + tone(x, 190f) * 0.25f) * env(x, 0.001f, 0.18f) }
                for (h in 0 until 2) add(t + h * beat / 2f, 0.05f) { x -> hat(noiseRnd) * env(x, 0.0005f, 0.04f) * 0.18f }
                for (e in 0 until 2) {
                    val f = if (e == 1 && b % 2 == 1) root * 2f else root
                    add(t + e * beat / 2f, beat / 2f * 0.9f) { x -> square(x, f) * env(x, 0.004f, beat / 2f) * 0.16f }
                }
                for (q in 0 until 4) {
                    val note = scale[arp[(b * 4 + q + bar) % arp.size]]
                    add(t + q * beat / 4f, beat / 4f) { x -> triangle(x, note) * env(x, 0.003f, beat / 4f * 0.9f) * 0.07f }
                }
            }
        }
        val pcm = ShortArray(length)
        for (i in 0 until length) pcm[i] = (softClip(out[i]) * 30000f).toInt().toShort()
        return pcm
    }

    private inline fun render(seconds: Float, gen: (Float, Random) -> Float): ShortArray {
        val n = (seconds * R).toInt()
        val rnd = Random(n)
        return ShortArray(n) { i -> (softClip(gen(i / R.toFloat(), rnd)) * 30000f).toInt().toShort() }
    }

    private fun env(t: Float, attack: Float, decay: Float): Float =
        if (t < attack) t / attack else exp(-(t - attack) * 5f / decay)

    private fun tone(t: Float, f: Float) = sin(2.0 * PI * f * t).toFloat()

    /** Exponential frequency glide from [f0] to [f1] over 0.2 s (phase-continuous). */
    private fun sweep(t: Float, f0: Float, f1: Float): Float {
        val k = 0.2f
        val ratio = f1 / f0
        val phase = if (t < k) {
            f0 * k * (Math.pow(ratio.toDouble(), (t / k).toDouble()) - 1.0) / Math.log(ratio.toDouble())
        } else {
            f0 * k * (ratio - 1.0) / Math.log(ratio.toDouble()) + f1 * (t - k)
        }
        return sin(2.0 * PI * phase).toFloat()
    }

    private fun square(t: Float, f: Float) = if ((t * f) % 1f < 0.5f) 1f else -1f
    private fun triangle(t: Float, f: Float): Float {
        val p = (t * f) % 1f
        return if (p < 0.5f) 4f * p - 1f else 3f - 4f * p
    }
    private fun noise(r: Random) = r.nextFloat() * 2f - 1f
    private var hatPrev = 0f
    private fun hat(r: Random): Float {
        val n = noise(r)
        val v = n - hatPrev
        hatPrev = n
        return v
    }
    private fun softClip(x: Float) = if (x > 1f) 1f else if (x < -1f) -1f else x - x * x * x / 3f * 0.5f
}
