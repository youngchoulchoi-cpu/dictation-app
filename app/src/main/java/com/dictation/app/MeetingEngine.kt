package com.dictation.app

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.abs

/** 회의 녹음 → 휴대폰 안에서 화자 분리 + 한국어 인식 (인터넷 불필요) */
class MeetingEngine(private val ctx: Context, private val emit: (String, String) -> Unit) {
    private val sr = 16000
    private val pcm = File(ctx.cacheDir, "meeting.pcm")
    @Volatile private var recording = false
    @Volatile var busy = false
        private set
    private var recThread: Thread? = null
    private var asr: OfflineRecognizer? = null

    val isRecording get() = recording

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (recording || busy) return false
        val min = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(min, sr * 2))
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); return false }
        recording = true
        r.startRecording()
        recThread = thread(name = "meet-rec") {
            val buf = ShortArray(1600)
            val bb = ByteBuffer.allocate(3200).order(ByteOrder.LITTLE_ENDIAN)
            var total = 0L
            var lastSec = -1L
            FileOutputStream(pcm).buffered(1 shl 16).use { out ->
                while (recording) {
                    val n = r.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    bb.clear()
                    var peak = 0
                    for (i in 0 until n) {
                        bb.putShort(buf[i])
                        val a = abs(buf[i].toInt())
                        if (a > peak) peak = a
                    }
                    out.write(bb.array(), 0, n * 2)
                    total += n
                    emit("level", String.format("%.3f", peak / 32768f))
                    val sec = total / sr
                    if (sec != lastSec) { lastSec = sec; emit("time", sec.toString()) }
                    if (sec >= 60 * 60) { recording = false; emit("limit", "") }
                }
            }
            r.stop()
            r.release()
        }
        return true
    }

    /** speakers: 0 = 자동, 그 외 = 사람 수 */
    fun stop(speakers: Int) {
        if (!recording && recThread == null) return
        recording = false
        busy = true
        thread(name = "meet-proc") {
            try {
                recThread?.join()
                recThread = null
                process(speakers)
            } catch (t: Throwable) {
                emit("error", t.message ?: "처리하지 못했어요")
            } finally {
                busy = false
            }
        }
    }

    fun cancel() {
        recording = false
        recThread?.join(1000)
        recThread = null
        pcm.delete()
    }

    private fun process(speakers: Int) {
        val bytes = pcm.readBytes()
        val n = bytes.size / 2
        if (n < sr * 2) { emit("error", "녹음이 너무 짧아요 (2초 이상 녹음해 주세요)"); return }
        val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = FloatArray(n) { sb.get(it) / 32768f }

        progress("사람 구분 모델 준비 중", 2)
        val am = ctx.assets
        val diar = OfflineSpeakerDiarization(
            am, OfflineSpeakerDiarizationConfig(
                segmentation = OfflineSpeakerSegmentationModelConfig(
                    pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(model = "models/seg.onnx"),
                    numThreads = 2,
                ),
                embedding = SpeakerEmbeddingExtractorConfig(model = "models/emb.onnx", numThreads = 2),
                clustering = FastClusteringConfig(
                    numClusters = if (speakers > 0) speakers else -1,
                    threshold = 0.5f,
                ),
                minDurationOn = 0.3f,
                minDurationOff = 0.5f,
            )
        )
        val segs = try {
            diar.processWithCallback(samples, { done: Int, total: Int, _: Long ->
                progress("목소리로 사람 구분 중", 5 + (if (total > 0) done * 45 / total else 0))
                0
            }, 0L)
        } finally {
            diar.release()
        }
        if (segs.isEmpty()) { emit("error", "말소리를 찾지 못했어요"); return }

        // 같은 사람이 이어서 말한 구간은 합치되, 한 덩어리는 25초 이하로
        data class Turn(val spk: Int, var t0: Float, var t1: Float)
        val turns = mutableListOf<Turn>()
        for (s in segs.sortedBy { it.start }) {
            val last = turns.lastOrNull()
            if (last != null && last.spk == s.speaker && s.start - last.t1 < 1.0f && s.end - last.t0 < 25f) {
                last.t1 = maxOf(last.t1, s.end)
            } else if (s.end - s.start > 25f) {
                var t = s.start
                while (t < s.end) { turns.add(Turn(s.speaker, t, minOf(s.end, t + 20f))); t += 20f }
            } else {
                turns.add(Turn(s.speaker, s.start, s.end))
            }
        }

        progress("한국어 인식 모델 준비 중", 52)
        val rec = asr ?: OfflineRecognizer(
            am, OfflineRecognizerConfig(
                modelConfig = OfflineModelConfig(
                    transducer = OfflineTransducerModelConfig(
                        encoder = "models/asr/encoder.onnx",
                        decoder = "models/asr/decoder.onnx",
                        joiner = "models/asr/joiner.onnx",
                    ),
                    tokens = "models/asr/tokens.txt",
                    numThreads = 4,
                    modelType = "transducer",
                ),
                decodingMethod = "modified_beam_search",
                maxActivePaths = 4,
            )
        ).also { asr = it }

        val out = JSONArray()
        turns.forEachIndexed { i, t ->
            val a = (t.t0 * sr).toInt().coerceIn(0, n)
            val b = ((t.t1 + 0.15f) * sr).toInt().coerceIn(a, n)
            if (b - a >= sr / 4) {
                val st = rec.createStream()
                st.acceptWaveform(samples.copyOfRange(a, b), sr)
                rec.decode(st)
                val text = rec.getResult(st).text.trim()
                st.release()
                if (text.isNotEmpty()) {
                    out.put(JSONObject().put("s", t.spk).put("t0", t.t0.toDouble()).put("t1", t.t1.toDouble()).put("text", text))
                }
            }
            progress("글자로 바꾸는 중", 55 + (i + 1) * 45 / turns.size)
        }
        emit("result", out.toString())
    }

    private fun progress(stage: String, pct: Int) = emit("progress", "$stage|$pct")

    fun release() {
        cancel()
        asr?.release()
        asr = null
    }
}
