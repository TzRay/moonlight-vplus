package com.limelight.binding.audio

import android.content.Context
import android.os.Build
import com.limelight.LimeLog
import com.limelight.nvstream.av.audio.AudioRenderer
import com.limelight.nvstream.jni.MoonBridge
import java.util.function.BooleanSupplier

/** Connection stop remains effective after handoff. The native revision is only for preparation. */
internal class MatPreparationCancellation(
    private val connectionStopped: BooleanSupplier,
    private val superseded: BooleanSupplier
) : BooleanSupplier {
    @Volatile private var preparing = true

    override fun getAsBoolean() = connectionStopped.asBoolean ||
        (preparing && synchronized(this) { preparing && superseded.asBoolean })

    @Synchronized fun finish(): Boolean {
        preparing = false
        return !connectionStopped.asBoolean && !superseded.asBoolean
    }
}

/** Only authenticated mat-live-v1 carrier cycles enter this sink. */
class MatPassthroughRenderer(private val context: Context, private val compensateDrift: Boolean = false) : AudioRenderer, MatCarrierConsumer {
    @Volatile private var session: MatPlaybackSession? = null
    override fun setup(audioConfiguration: MoonBridge.AudioConfiguration, sampleRate: Int,
                       samplesPerFrame: Int, codec: Int, bitrate: Int): Int {
        if (codec != MoonBridge.AUDIO_CODEC_MAT_LIVE || sampleRate != 48000 || samplesPerFrame != 960) return -1
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            LimeLog.warning("MAT IEC61937 output requires Android 7 or newer")
            return -1
        }
        val connectionCancelled = MoonBridge.matPreparationCancellation()
        val preparation = MoonBridge.getMatAudioPreparationToken()
        val cancelled = MatPreparationCancellation(connectionCancelled) {
            preparation != 0L && MoonBridge.isMatAudioPreparationCancelled(preparation)
        }
        return try {
            val drift = MatLivePauseProbe.createController(compensateDrift)
            val prepared = MatPlaybackSession(MatAudioTrackSink(context, drift), false, cancelled)
            if (!cancelled.finish() || prepared.player().state() != MatCarrierPlayer.State.RUNNING) {
                prepared.close()
                return -1
            }
            prepared.player().setFailureListener(MoonBridge::notifyMatPlaybackFailure)
            session = prepared
            LimeLog.info("MAT live output prepared: logical 48k/960, IEC61937 192k/8ch; awaiting authenticated payload")
            0
        } catch (e: MatCarrierPlayer.CleanupPending) {
            LimeLog.severe("MAT setup blocked by unfinished writer cleanup: " + e.message +
                    " " + e.suppressed.contentToString())
            MatPlaybackSession.CLEANUP_PENDING
        } catch (e: Exception) {
            if (e is InterruptedException && !cancelled.asBoolean) Thread.currentThread().interrupt()
            LimeLog.severe("MAT IEC setup failed: $e")
            -1
        }
    }
    override fun start() {}
    override fun stop() { session?.player()?.requestStop() }
    override fun cleanup() {
        session?.let { current ->
            val player = current.player()
            try { current.close() } finally {
                session = null
                LimeLog.info("MAT IEC final state=${player.state()} received=${player.receivedCycles()} written=${player.writtenCycles()} insertedCycles=${player.insertedCycles()} droppedCycles=${player.droppedCycles()} submittedBytes=${player.submittedBytes()} peakQueue=${player.peakQueue()} maxCopyUs=${player.maxCopyUs()} maxEnqueueUs=${player.maxEnqueueUs()} drained=${player.drained()} error=${player.error()} closeError=${player.closeError()}")
                LimeLog.info("MAT IEC startup: firstPayloadNanos=${player.firstPayloadNanos()} playNanos=${player.playNanos()} firstObservedHeadNanos=${player.firstPlayedNanos()} primedCarrierFrames=${player.primedFrames()}")
            }
        }
    }
    override fun playDecodedAudio(audioData: ShortArray) { error("MAT must not enter PCM callback") }
    override fun playEncodedAudio(audioData: ByteArray, length: Int) { error("MAT must not enter AC3 callback") }
    override fun offerMatCycle(bytes: ByteArray, length: Int, epoch: Long, domain: Long, index: Long, pts48k: Long): Boolean {
        val current = session ?: return false
        val accepted = current.offerMatCycle(bytes, length, epoch, domain, index, pts48k)
        if (accepted && index == 0L) {
            LimeLog.info("MAT IEC first payload wirePrefix=${MatCarrierPlayer.hex(bytes.copyOfRange(8, 20))}; Atmos metadata not verified")
        }
        if (!accepted) LimeLog.severe("MAT IEC cycle rejected: index=$index state=${current.player().state()} error=${current.player().error()}")
        return accepted
    }
    override fun matPlaybackProgress(epoch: Long, domain: Long): Int =
        session?.matPlaybackProgress(epoch, domain) ?: -1
    override fun endMatStream(cycles: Long): Boolean {
        val current = session ?: return false
        val ok = current.endMatStream(cycles)
        LimeLog.info("MAT IEC EOS drained=$ok submittedBytes=${current.player().submittedBytes()} error=${current.player().error()}")
        return ok
    }
}
