// SPDX-License-Identifier: GPL-3.0-or-later
// Copyright (C) 2025-2026 DiscMount contributors

@file:Suppress("UnsafeOptInUsageError")

package dev.discmount.app

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import dev.discmount.core.DiscFile

/**
 * Media3 DataSource que lee directamente desde DiscFile.
 * No necesita copiar el contenido del disco al almacenamiento interno.
 */
class DiscDataSource(private val file: DiscFile) : BaseDataSource(false) {

    private var uri: Uri? = null
    private var pos = 0L
    private var remaining = 0L
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)

        if (dataSpec.position < 0L || dataSpec.position > file.size) {
            uri = null
            throw DataSourceException(
                PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
            )
        }

        pos = dataSpec.position

        val available = file.size - pos
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
            available
        } else {
            if (dataSpec.length < 0L) {
                uri = null
                throw DataSourceException(
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
                )
            }
            minOf(dataSpec.length, available)
        }

        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (!opened || remaining <= 0L) return C.RESULT_END_OF_INPUT

        val requested = minOf(length.toLong(), remaining).toInt()
        val n = file.read(pos, buffer, offset, requested)

        if (n <= 0) return C.RESULT_END_OF_INPUT

        pos += n
        remaining -= n
        bytesTransferred(n)

        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        uri = null

        if (opened) {
            opened = false
            transferEnded()
        }
    }
}

/**
 * Detecta características de vídeo en paquetes MPEG-TS y Blu-ray M2TS.
 *
 * Detecta:
 * - HEVC SPS.
 * - Dolby Vision RPU.
 * - HDR10+ mediante mensaje SEI ITU-T T.35.
 *
 * El análisis conserva los últimos bytes de cada PID para reconocer
 * start code y cabeceras NAL divididas entre paquetes.
 */
class StreamProbe {

    @Volatile
    var hdr10Plus = false
        private set

    private val spsPids = HashSet<Int>()
    private val rpuPids = HashSet<Int>()
    private val tails = HashMap<Int, ByteArray>()

    private var stride = 0
    private var syncMod = 0

    /** 192 = Blu-ray M2TS, 188 = MPEG-TS, 0 = desconocido. */
    val packetSize: Int
        get() = stride

    val dolbyVision: Boolean
        get() = spsPids.any { it in rpuPids }

    val dolbyVisionDual: Boolean
        get() = !dolbyVision &&
            rpuPids.any { it !in spsPids }

    @Synchronized
    fun feed(pos: Long, b: ByteArray, off: Int, len: Int) {
        if (len <= 0 || off < 0 || off + len > b.size) return

        if (stride == 0) {
            detectPacketLayout(pos, b, off, len)
            if (stride == 0) return
        }

        val remainder = (pos % stride).toInt()
        val first = ((syncMod - remainder + stride) % stride)
        var i = off + first
        val end = off + len

        while (i + 188 <= end) {
            if ((b[i].toInt() and 0xFF) == 0x47) {
                processPacket(b, i, i + 188)
            }
            i += stride
        }
    }

    /**
     * تشخیص MPEG-TS و Blu-ray M2TS.
     *
     * در TS معمولی، sync byte در ابتدای بسته است.
     * در M2TS چهار بایت header قبل از sync byte قرار دارد.
     */
    private fun detectPacketLayout(
        pos: Long,
        b: ByteArray,
        off: Int,
        len: Int
    ) {
        if (len < 400) return

        val end = off + len
        val limit = minOf(end - 197, off + 384)

        for (i in off until limit) {

            // MPEG-TS: دو sync byte با فاصلهٔ 188 بایت.
            if (
                (b[i].toInt() and 0xFF) == 0x47 &&
                (b[i + 188].toInt() and 0xFF) == 0x47
            ) {
                stride = 188
                syncMod = ((pos + (i - off)) % 188L).toInt()
                return
            }

            // Blu-ray M2TS: چهار بایت header و سپس بستهٔ TS.
            if (
                i + 196 < end &&
                (b[i + 4].toInt() and 0xFF) == 0x47 &&
                (b[i + 196].toInt() and 0xFF) == 0x47
            ) {
                stride = 192
                syncMod = ((pos + (i + 4 - off)) % 192L).toInt()
                return
            }
        }
    }

    private fun processPacket(
        b: ByteArray,
        start: Int,
        end: Int
    ) {
        if (start + 188 > end) return

        val b1 = b[start + 1].toInt() and 0xFF
        val b2 = b[start + 2].toInt() and 0xFF
        val b3 = b[start + 3].toInt() and 0xFF

        val pid = ((b1 and 0x1F) shl 8) or b2
        val adaptationControl = (b3 ushr 4) and 0x03

        if (adaptationControl == 0 || adaptationControl == 2) return

        var payloadStart = start + 4

        if (adaptationControl == 3) {
            if (payloadStart >= end) return

            val adaptationLength =
                b[payloadStart].toInt() and 0xFF

            payloadStart += 1 + adaptationLength
        }

        if (payloadStart >= end) return

        scanPayload(b, payloadStart, end, pid)
    }

    private fun scanPayload(
        b: ByteArray,
        from: Int,
        to: Int,
        pid: Int
    ) {
        val previous = tails[pid] ?: ByteArray(0)
        val currentLength = to - from

        if (currentLength <= 0) return

        val combined = ByteArray(previous.size + currentLength)

        System.arraycopy(
            previous, 0,
            combined, 0,
            previous.size
        )

        System.arraycopy(
            b, from,
            combined, previous.size,
            currentLength
        )

        scanNalUnits(combined, pid)

        val keep = minOf(6, combined.size)
        tails[pid] = combined.copyOfRange(
            combined.size - keep,
            combined.size
        )
    }

    private fun scanNalUnits(data: ByteArray, pid: Int) {
        var i = 0

        while (i + 4 < data.size) {
            var header = -1

            if (
                data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() &&
                data[i + 2] == 0.toByte() &&
                data[i + 3] == 1.toByte()
            ) {
                header = i + 4
            } else if (
                data[i] == 0.toByte() &&
                data[i + 1] == 0.toByte() &&
                data[i + 2] == 1.toByte()
            ) {
                header = i + 3
            }

            if (header >= 0 && header + 1 < data.size) {
                val firstHeader = data[header].toInt() and 0xFF
                val secondHeader = data[header + 1].toInt() and 0xFF

                val nalType = (firstHeader ushr 1) and 0x3F
                val temporalIdPlus1 = secondHeader and 0x07

                if (temporalIdPlus1 != 0) {
                    when (nalType) {
                        33 -> spsPids.add(pid)
                        62 -> rpuPids.add(pid)
                        39, 40 -> {
                            if (containsHdr10PlusT35(
                                    data,
                                    header + 2
                                )
                            ) {
                                hdr10Plus = true
                            }
                        }
                    }
                }

                i = header + 2
            } else {
                i++
            }
        }
    }

    private fun containsHdr10PlusT35(
        data: ByteArray,
        from: Int
    ): Boolean {
        val marker = byteArrayOf(
            0xB5.toByte(),
            0x00,
            0x3C,
            0x00,
            0x01,
            0x04
        )

        var i = from

        while (i + marker.size <= data.size) {
            var match = true

            for (j in marker.indices) {
                if (data[i + j] != marker[j]) {
                    match = false
                    break
                }
            }

            if (match) return true
            i++
        }

        return false
    }
}

/**
 * Adapta el extractor de Media3 para etiquetar como Dolby Vision
 * los flujos HEVC en los que se ha confirmado RPU en el PID de vídeo.
 */
private class DvExtractor(
    private val delegate: Extractor,
    private val probe: StreamProbe
) : Extractor by delegate {

    override fun init(output: ExtractorOutput) {
        delegate.init(object : ExtractorOutput {

            override fun track(id: Int, type: Int): TrackOutput {
                val track = output.track(id, type)

                return if (type == C.TRACK_TYPE_VIDEO) {
                    DvTrack(track, probe)
                } else {
                    track
                }
            }

            override fun endTracks() {
                output.endTracks()
            }

            override fun seekMap(seekMap: SeekMap) {
                output.seekMap(seekMap)
            }
        })
    }
}

private class DvTrack(
    private val track: TrackOutput,
    private val probe: StreamProbe
) : TrackOutput {

    override fun format(format: Format) {
        if (
            probe.dolbyVision &&
            format.sampleMimeType == MimeTypes.VIDEO_H265
        ) {
            val fps = format.frameRate.takeIf {
                it > 0f && it.isFinite()
            } ?: 30f

            val level = if (format.width >= 3000) {
                when {
                    fps <= 24.1f -> "06"
                    fps <= 30.1f -> "07"
                    fps <= 48.1f -> "08"
                    else -> "09"
                }
            } else if (format.width >= 1900) {
                when {
                    fps <= 24.1f -> "03"
                    fps <= 30.1f -> "04"
                    else -> "05"
                }
            } else {
                "01"
            }

            track.format(
                format.buildUpon()
                    .setSampleMimeType(MimeTypes.VIDEO_DOLBY_VISION)
                    .setCodecs("dvhe.08.$level")
                    .build()
            )
        } else {
            track.format(format)
        }
    }

    override fun sampleData(
        input: DataReader,
        length: Int,
        allowEndOfInput: Boolean,
        sampleDataPart: Int
    ): Int {
        return track.sampleData(
            input,
            length,
            allowEndOfInput,
            sampleDataPart
        )
    }

    override fun sampleData(
        data: ParsableByteArray,
        length: Int,
        sampleDataPart: Int
    ) {
        track.sampleData(data, length, sampleDataPart)
    }

    override fun sampleMetadata(
        timeUs: Long,
        flags: Int,
        size: Int,
        offset: Int,
        cryptoData: TrackOutput.CryptoData?
    ) {
        track.sampleMetadata(
            timeUs,
            flags,
            size,
            offset,
            cryptoData
        )
    }
}

/**
 * Convierte Blu-ray M2TS de paquetes de 192 bytes a TS de 188 bytes.
 */
class M2tsAs188(
    private val inner: DiscFile
) : DiscFile {

    override val size: Long = (inner.size / 192L) * 188L

    private val raw = ByteArray(192 * 64)

    private fun readRaw(pos: Long, len: Int): Int {
        var done = 0

        while (done < len) {
            val n = inner.read(
                pos + done,
                raw,
                done,
                len - done
            )

            if (n <= 0) break

            done += n
        }

        return done
    }

    @Synchronized
    override fun read(
        pos: Long,
        dst: ByteArray,
        off: Int,
        len: Int
    ): Int {
        if (pos < 0L || pos >= size || len <= 0) return -1
        if (off < 0 || off + len > dst.size) return -1

        val wanted = minOf(
            len.toLong(),
            size - pos
        ).toInt()

        var done = 0

        while (done < wanted) {
            val current = pos + done
            val packet = current / 188L
            val inPacket = (current % 188L).toInt()

            val packets = minOf(
                64,
                (inPacket + wanted - done + 187) / 188
            )

            val requestedRaw = packets * 192
            val rawBytes = readRaw(
                packet * 192L,
                requestedRaw
            )

            val completePackets = rawBytes / 192

            if (completePackets <= 0) break

            var skip = inPacket

            for (k in 0 until completePackets) {
                val count = minOf(
                    188 - skip,
                    wanted - done
                )

                System.arraycopy(
                    raw,
                    k * 192 + 4 + skip,
                    dst,
                    off + done,
                    count
                )

                done += count
                skip = 0

                if (done >= wanted) break
            }

            if (completePackets < packets) break
        }

        return if (done == 0) -1 else done
    }

    override fun close() {
        inner.close()
    }
}

/** Estado HDR que realmente se está entregando a la pantalla. */
class HdrState(
    val format: String,
    val dvIgnored: Boolean
)

class ExoEngine(
    private val ctx: Context,
    surface: SurfaceView,
    private val cb: Callback,
    private val avoidDv: Boolean = false
) {

    interface Callback {
        fun onReady()
        fun onEnded()
        fun onError(message: String)
        fun onVideoSize(
            width: Int,
            height: Int,
            pixelRatio: Float
        )
    }

    private var file: DiscFile? = null
    private var readyNotified = false

    @Volatile
    var hasPlayableAudio = true
        private set

    @Volatile
    private var released = false

    private val player: ExoPlayer

    @Volatile
    private var probe = StreamProbe()

    private val main = Handler(Looper.getMainLooper())

    private val dvDecoder: Boolean = runCatching {
        MediaCodecUtil.getDecoderInfos(
            MimeTypes.VIDEO_DOLBY_VISION,
            false,
            false
        ).isNotEmpty()
    }.getOrDefault(false)

    init {
        val renderers = DefaultRenderersFactory(ctx)
            .setExtensionRendererMode(
                DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
            )
            .setEnableDecoderFallback(true)
            .forceEnableMediaCodecAsynchronousQueueing()
            .setMediaCodecSelector(
                MediaCodecSelector { mime, secure, tunneling ->
                    if (
                        avoidDv &&
                        mime == MimeTypes.VIDEO_DOLBY_VISION
                    ) {
                        emptyList()
                    } else {
                        MediaCodecSelector.DEFAULT.getDecoderInfos(
                            mime,
                            secure,
                            tunneling
                        )
                    }
                }
            )

        val memMb = (
            ctx.getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager
            )?.memoryClass ?: 192

        val bufMb = (memMb / 4).coerceIn(24, 96)

        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,
                45_000,
                1_500,
                3_000
            )
            .setTargetBufferBytes(bufMb * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(0, false)
            .build()

        player = ExoPlayer.Builder(ctx, renderers)
            .setLoadControl(load)
            .build()

        player.setAudioAttributes(
            AudioAttributes.DEFAULT,
            true
        )

        player.setVideoSurfaceView(surface)

        player.addListener(object : Player.Listener {

            override fun onPlaybackStateChanged(state: Int) {
                when (state) {
                    Player.STATE_READY -> {
                        if (!readyNotified) {
                            readyNotified = true
                            cb.onReady()
                        }
                    }

                    Player.STATE_ENDED -> cb.onEnded()
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val sb = StringBuilder(error.errorCodeName)

                var t: Throwable? = error.cause
                var depth = 0

                while (t != null && depth < 4) {
                    sb.append('\n')
                        .append(t.javaClass.simpleName)
                        .append(
                            t.message?.let { ": $it" } ?: ""
                        )

                    t.stackTrace
                        .take(if (depth == 0) 4 else 1)
                        .forEach {
                            sb.append("\n   @ ")
                                .append(
                                    it.className.substringAfterLast('.')
                                )
                                .append('.')
                                .append(it.methodName)
                                .append(':')
                                .append(it.lineNumber)
                        }

                    t = t.cause
                    depth++
                }

                android.util.Log.e(
                    "DiscMountExo",
                    "Playback error",
                    error
                )

                cb.onError(sb.toString())
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                cb.onVideoSize(
                    videoSize.width,
                    videoSize.height,
                    videoSize.pixelWidthHeightRatio
                )
            }

            override fun onTracksChanged(tracks: Tracks) {
                val audio = tracks.groups.filter {
                    it.type == C.TRACK_TYPE_AUDIO
                }

                hasPlayableAudio = audio.any {
                    it.isSupported
                }
            }
        })
    }

    fun start(f: DiscFile, startMs: Long) {
        if (released) {
            runCatching { f.close() }
            return
        }

        file = f
        readyNotified = false

        Thread {
            val p = StreamProbe()

            try {
                val buffer = ByteArray(1 shl 20)
                var position = 0L

                while (
                    position < 8L * 1024 * 1024 &&
                    position < f.size &&
                    !released
                ) {
                    val n = f.read(
                        position,
                        buffer,
                        0,
                        minOf(
                            buffer.size.toLong(),
                            f.size - position
                        ).toInt()
                    )

                    if (n <= 0) break

                    p.feed(position, buffer, 0, n)
                    position += n
                }
            } catch (e: Exception) {
                android.util.Log.w(
                    "DiscMountExo",
                    "Stream probe stopped",
                    e
                )
            }

            main.post {
                if (!released && file === f) {
                    begin(f, startMs, p)
                }
            }
        }.apply {
            name = "DiscMount-StreamProbe"
            isDaemon = true
            start()
        }
    }

    private fun begin(
        f: DiscFile,
        startMs: Long,
        p: StreamProbe
    ) {
        if (released || file !== f) return

        probe = p

        val base = DefaultExtractorsFactory()
            .setTsExtractorFlags(
                DefaultTsPayloadReaderFactory.FLAG_ENABLE_HDMV_DTS_AUDIO_STREAMS or
                    DefaultTsPayloadReaderFactory.FLAG_IGNORE_SPLICE_INFO_STREAM
            )

        val extractors = androidx.media3.extractor.ExtractorsFactory {
            base.createExtractors().map { extractor ->
                if (!avoidDv && dvDecoder) {
                    DvExtractor(extractor, p)
                } else {
                    extractor
                }
            }.toTypedArray()
        }

        val sourceFile: DiscFile =
            if (p.packetSize == 192) {
                M2tsAs188(f)
            } else {
                f
            }

        val factory = DataSource.Factory {
            DiscDataSource(sourceFile)
        }

        val source = ProgressiveMediaSource.Factory(
            factory,
            extractors
        ).createMediaSource(
            MediaItem.fromUri(
                Uri.parse("disc://video")
            )
        )

        player.setMediaSource(
            source,
            if (startMs > 0L) startMs else C.TIME_UNSET
        )

        player.prepare()
        player.playWhenReady = true
    }

    val isPlaying: Boolean
        get() = player.playWhenReady &&
            player.playbackState != Player.STATE_ENDED

    val time: Long
        get() = player.currentPosition

    val length: Long
        get() = player.duration.takeIf {
            it != C.TIME_UNSET
        } ?: 0L

    fun play() {
        if (!released) player.playWhenReady = true
    }

    fun pause() {
        if (!released) player.playWhenReady = false
    }

    fun seekTo(ms: Long) {
        if (!released) {
            player.seekTo(ms.coerceAtLeast(0L))
        }
    }

    private fun label(format: Format): String {
        val lang = format.language?.takeIf {
            it != "und"
        }

        val codec = format.sampleMimeType
            ?.substringAfter('/')
            ?.uppercase()

        val channels = format.channelCount
            .takeIf { it > 0 }
            ?.let { "${it}ch" }

        return listOfNotNull(
            lang,
            codec,
            channels
        ).joinToString(" ").ifEmpty {
            format.id ?: "?"
        }
    }

    class AudioChoice(
        val label: String,
        val supported: Boolean,
        val selected: Boolean
    )

    private fun audioGroups() =
        player.currentTracks.groups.filter {
            it.type == C.TRACK_TYPE_AUDIO
        }

    fun audioChoices(): List<AudioChoice> {
        return audioGroups().map {
            AudioChoice(
                label(it.getTrackFormat(0)),
                it.isSupported,
                it.isSelected
            )
        }
    }

    fun selectAudio(index: Int) {
        val group = audioGroups().getOrNull(index) ?: return
        if (!group.isSupported || released) return

        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .setOverrideForType(
                    TrackSelectionOverride(
                        group.mediaTrackGroup,
                        0
                    )
                )
                .build()
    }

    fun setSpeed(speed: Float) {
        if (!released) player.setPlaybackSpeed(speed)
    }

    /** Pasa a la siguiente pista de audio reproducible. */
    fun cycleAudio(): String? {
        if (released) return null

        val groups = player.currentTracks.groups.filter {
            it.type == C.TRACK_TYPE_AUDIO && it.isSupported
        }

        if (groups.isEmpty()) return null

        val current = groups.indexOfFirst {
            it.isSelected
        }

        val next = groups[
            (current + 1) % groups.size
        ]

        player.trackSelectionParameters =
            player.trackSelectionParameters
                .buildUpon()
                .setOverrideForType(
                    TrackSelectionOverride(
                        next.mediaTrackGroup,
                        0
                    )
                )
                .build()

        return label(next.getTrackFormat(0))
    }

    /** Formatos HDR detectados. */
    fun available(): List<String> {
        val video = player.videoFormat
        val output = ArrayList<String>()

        if (
            probe.dolbyVision ||
            probe.dolbyVisionDual ||
            video?.sampleMimeType?.contains(
                "dolby",
                true
            ) == true
        ) {
            output += "Dolby Vision"
        }

        if (probe.hdr10Plus) {
            output += "HDR10+"
        }

        when (video?.colorInfo?.colorTransfer) {
            C.COLOR_TRANSFER_ST2084 -> output += "HDR10"
            C.COLOR_TRANSFER_HLG -> output += "HLG"
        }

        if (
            output.isEmpty() &&
            (probe.dolbyVision || probe.hdr10Plus)
        ) {
            output += "HDR10"
        }

        return if (output.isEmpty()) {
            listOf("SDR")
        } else {
            output.distinct()
        }
    }

    /** Formato HDR realmente entregado a la pantalla. */
    fun hdrState(display: List<String>): HdrState {
        val video = player.videoFormat

        val mimeDv = video?.sampleMimeType?.contains(
            "dolby",
            true
        ) == true

        val dvActive = mimeDv &&
            !avoidDv &&
            dvDecoder

        val transfer = video?.colorInfo?.colorTransfer

        val format = when {
            dvActive -> "Dolby Vision"

            transfer == C.COLOR_TRANSFER_ST2084 ||
                mimeDv ||
                probe.hdr10Plus ||
                probe.dolbyVision -> {
                if (
                    probe.hdr10Plus &&
                    "HDR10+" in display
                ) {
                    "HDR10+"
                } else {
                    "HDR10"
                }
            }

            transfer == C.COLOR_TRANSFER_HLG -> "HLG"

            else -> "SDR"
        }

        val dvIgnored = (
            probe.dolbyVision ||
                probe.dolbyVisionDual ||
                mimeDv
            ) && !dvActive

        return HdrState(format, dvIgnored)
    }

    /** آیا در حال حاضر مسیر دیکودر Dolby Vision فعال است؟ */
    val dolbyVisionActive: Boolean
        get() {
            return !released &&
                !avoidDv &&
                dvDecoder &&
                player.videoFormat?.sampleMimeType?.contains(
                    "dolby",
                    true
                ) == true
        }

    val frameRate: Float
        get() = player.videoFormat?.frameRate?.takeIf {
            it > 0f
        } ?: 0f

    /** خلاصهٔ مشخصات تصویر. */
    fun describe(display: List<String> = emptyList()): String {
        val video = player.videoFormat ?: return "Media3"

        val codec = video.sampleMimeType
            ?.substringAfter('/')
            ?.uppercase() ?: "?"

        val fps = if (video.frameRate > 0f) {
            " · %.3f fps".format(video.frameRate)
        } else {
            ""
        }

        return "Media3 · ${video.width}x${video.height} · " +
            "$codec$fps · ${hdrState(display).format}"
    }

    fun release() {
        if (released) return

        released = true

        runCatching {
            player.stop()
        }

        runCatching {
            player.clearVideoSurface()
        }

        runCatching {
            player.release()
        }

        runCatching {
            file?.close()
        }

        file = null
    }
}
