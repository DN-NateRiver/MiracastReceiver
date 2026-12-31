package top.jast.miracastreceiver.legacy43.wfd;

import android.view.Surface;

import top.jast.miracastreceiver.legacy43.ui.SurfaceRegistry;
import top.jast.miracastreceiver.legacy43.util.Logs;

import java.util.ArrayDeque;

/**
 * Miracast 视频：把 TS 解出的 H.264 访问单元直接喂给 MediaCodec（移植自上游 MiracastVideoRenderer.kt）。
 *
 * - 先攒够 SPS + PPS 才能配置解码器；新解码器必须从 IDR 开始。
 * - Surface 不可用（播放页未起 / 切后台）时释放解码器，并暂存到下一个 IDR 为止的数据。
 * - 丢包后丢弃到下一个 IDR，并通过 {@link #recoveryListener} 请求 Source 发关键帧（M13）。
 */
final class VideoRenderer {
    interface Recovery {
        void onRecoveryNeeded();
    }

    private static final int MAX_PENDING_UNITS = 120;
    private static final int MAX_PENDING_BYTES = 8 * 1024 * 1024;

    private final String codecName;
    private final Recovery recovery;

    private static final class Unit {
        final byte[] data;
        final long ptsUs;

        Unit(byte[] data, long ptsUs) {
            this.data = data;
            this.ptsUs = ptsUs;
        }
    }

    private final ArrayDeque<Unit> pending = new ArrayDeque<Unit>();
    private int pendingBytes = 0;
    private VideoDecoder decoder;
    private Surface configuredSurface;
    private byte[] sps;
    private byte[] pps;
    private boolean awaitingKeyframe = true;
    private long droppedBeforeConfig = 0L;
    private long inputStalls = 0L;
    private long sourceFrames = 0L;
    private long statsStartMs = 0L;
    private long lastStatsMs = 0L;
    private long firstPtsUs = 0L;
    private volatile boolean released = false;
    private boolean spsLogged = false;

    VideoRenderer(String codecName, Recovery recovery) {
        this.codecName = codecName;
        this.recovery = recovery;
    }

    void requestStop() {
        released = true;
    }

    boolean isRendering() {
        VideoDecoder d = decoder;
        return d != null && d.isRendering();
    }

    String decoderName() {
        VideoDecoder d = decoder;
        return d == null ? null : d.name();
    }

    /** 丢包 / 流不连续：丢掉半截帧，等待下一个 IDR。 */
    void onDiscontinuity() {
        clearPending();
        if (!awaitingKeyframe) {
            awaitingKeyframe = true;
            Logs.w(TAG, "data loss detected, waiting for next keyframe");
            if (recovery != null) recovery.onRecoveryNeeded();
        }
    }

    private static final String TAG = "VideoRenderer";

    void onAccessUnit(byte[] data, int offset, int length, long ptsUs) {
        if (released) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (statsStartMs == 0L) {
            statsStartMs = now;
            firstPtsUs = ptsUs;
        }
        sourceFrames++;
        if (now - lastStatsMs >= 2000L) {
            lastStatsMs = now;
            VideoDecoder d = decoder;
            Logs.i(TAG, "stats units=" + sourceFrames + " queued=" + (d == null ? 0 : d.framesQueued)
                + " rendered=" + (d == null ? 0 : d.framesReleased) + " sourceMs=" + (ptsUs - firstPtsUs) / 1000
                + " wallMs=" + (now - statsStartMs) + " stalls=" + inputStalls + " waitKey=" + awaitingKeyframe);
        }
        if (sps == null) sps = NalUnits.extractNal(data, offset, length, 7);
        if (pps == null) pps = NalUnits.extractNal(data, offset, length, 8);
        if (sps != null && pps != null && decoder == null && !spsLogged) {
            spsLogged = true;
            Logs.i(TAG, "SPS/PPS captured");
        }

        Surface surface = SurfaceRegistry.get();
        if (surface == null || !surface.isValid()) {
            releaseDecoder();
            bufferUntilSurfaceReady(data, offset, length, ptsUs);
            return;
        }

        VideoDecoder current = decoder;
        if (current != null && (surface != configuredSurface || !current.healthy)) {
            releaseDecoder();
        }
        if (decoder == null) {
            if (!rebuildDecoder(surface)) {
                droppedBeforeConfig++;
                if (droppedBeforeConfig % 60 == 0) {
                    Logs.d(TAG, "waiting for SPS/PPS, dropped " + droppedBeforeConfig + " units");
                }
                return;
            }
        }

        if (!pending.isEmpty()) {
            if (!NalUnits.containsIdr(data, offset, length)) {
                while (!pending.isEmpty()) {
                    Unit u = pending.poll();
                    pendingBytes -= u.data.length;
                    decodeUnit(u.data, 0, u.data.length, u.ptsUs);
                }
            } else {
                clearPending();
            }
        }
        decodeUnit(data, offset, length, ptsUs);
    }

    private void decodeUnit(byte[] data, int offset, int length, long ptsUs) {
        if (awaitingKeyframe) {
            if (!NalUnits.containsIdr(data, offset, length)) return;
            awaitingKeyframe = false;
            Logs.i(TAG, "keyframe found, decoding started");
        }
        VideoDecoder d = decoder;
        if (d == null) return;
        long started = System.nanoTime();
        boolean stalled = false;
        // 输入暂时满时最多等 500 ms，不能把这一帧丢掉（会破坏参考链）
        while (!released && d.healthy) {
            if (d.tryQueue(data, offset, length, ptsUs)) {
                if (stalled) Logs.i(TAG, "AU accepted after stall (stalls=" + inputStalls + ")");
                return;
            }
            if (!stalled) {
                inputStalls++;
                stalled = true;
            }
            if (System.nanoTime() - started >= 500_000_000L) break;
        }
        if (!released) {
            Logs.w(TAG, "codec input stalled; waiting for clean keyframe (stalls=" + inputStalls + ")");
            onDiscontinuity();
            releaseDecoder();
        }
    }

    private void bufferUntilSurfaceReady(byte[] data, int offset, int length, long ptsUs) {
        if (NalUnits.containsIdr(data, offset, length)) {
            clearPending();
        } else if (pending.isEmpty()) {
            return;
        }
        if (pending.size() >= MAX_PENDING_UNITS || length > MAX_PENDING_BYTES - pendingBytes) {
            clearPending();
            return;
        }
        byte[] copy = new byte[length];
        System.arraycopy(data, offset, copy, 0, length);
        pending.addLast(new Unit(copy, ptsUs));
        pendingBytes += length;
    }

    private void clearPending() {
        pending.clear();
        pendingBytes = 0;
    }

    private boolean rebuildDecoder(Surface surface) {
        if (sps == null || pps == null) return false;
        releaseDecoder();
        SpsParser.Size size = SpsParser.parse(sps);
        int w = size == null ? 1920 : size.width;
        int h = size == null ? 1080 : size.height;
        try {
            decoder = new VideoDecoder(codecName, surface, sps, pps, w, h);
        } catch (Exception e) {
            Logs.e(TAG, "decoder init failed", e);
            decoder = null;
            return false;
        } catch (java.lang.UnsatisfiedLinkError e) {
            Logs.e(TAG, "decoder init failed (link)", e);
            return false;
        }
        configuredSurface = surface;
        awaitingKeyframe = true;
        Logs.i(TAG, "decoder initialized " + w + "x" + h);
        return true;
    }

    private void releaseDecoder() {
        VideoDecoder d = decoder;
        decoder = null;
        configuredSurface = null;
        if (d != null) d.release();
    }

    void release() {
        released = true;
        releaseDecoder();
        clearPending();
        sps = null;
        pps = null;
        awaitingKeyframe = true;
    }
}
