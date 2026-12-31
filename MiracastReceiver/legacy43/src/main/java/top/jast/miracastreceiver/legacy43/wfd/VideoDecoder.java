package top.jast.miracastreceiver.legacy43.wfd;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * H.264 → MediaCodec → Surface（API 16–20 接口形态）。
 *
 * 与上游 VideoDecoder 的差异：按索引的 getInputBuffer(int) / getOutputBuffer(int) 是 API 21 才有，
 * 这里用 getInputBuffers() / getOutputBuffers() 数组，并在 INFO_OUTPUT_BUFFERS_CHANGED 后重新获取。
 * 输出排空放在独立线程，输入线程只负责喂数据。
 */
final class VideoDecoder {
    private static final String TAG = "VideoDecoder";
    private static final long INPUT_TIMEOUT_US = 10_000L;
    private static final long OUTPUT_TIMEOUT_US = 10_000L;

    private final MediaCodec codec;
    private ByteBuffer[] inputBuffers;
    private ByteBuffer[] outputBuffers;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private final Object outputLock = new Object();
    private Thread outputThread;
    private volatile boolean running = true;
    volatile boolean healthy = true;
    volatile long framesQueued = 0L;
    volatile long framesReleased = 0L;
    volatile int outputWidth = 0;
    volatile int outputHeight = 0;
    private volatile long lastReleaseMs = 0L;

    static boolean canCreate(String name) {
        try {
            MediaCodec c = name != null && name.length() > 0 ? MediaCodec.createByCodecName(name)
                : MediaCodec.createDecoderByType("video/avc");
            c.release();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    VideoDecoder(String codecName, Surface surface, byte[] sps, byte[] pps, int width, int height) throws IOException {
        codec = codecName != null && codecName.length() > 0
            ? MediaCodec.createByCodecName(codecName)
            : MediaCodec.createDecoderByType("video/avc");
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setByteBuffer("csd-0", ByteBuffer.wrap(sps));
        format.setByteBuffer("csd-1", ByteBuffer.wrap(pps));
        // API 18 没有 KEY_MAX_WIDTH/HEIGHT（API 19）与 KEY_LOW_LATENCY（API 30），只设置存在的键
        codec.configure(format, surface, null, 0);
        codec.start();
        codec.setVideoScalingMode(MediaCodec.VIDEO_SCALING_MODE_SCALE_TO_FIT);
        inputBuffers = codec.getInputBuffers();
        outputBuffers = codec.getOutputBuffers();
        outputThread = new Thread(new Runnable() {
            @Override
            public void run() {
                drainLoop();
            }
        }, "video-out");
        outputThread.start();
        Log.i(TAG, "decoder " + codec.getName() + " configured " + width + "x" + height);
    }

    String name() {
        try {
            return codec.getName();
        } catch (IllegalStateException e) {
            return "?";
        }
    }

    /** 返回 false 表示暂时没有输入缓冲（调用方可重试同一帧）。 */
    boolean tryQueue(byte[] data, int offset, int length, long ptsUs) {
        if (!healthy) return false;
        try {
            int idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US);
            if (idx < 0) return false;
            ByteBuffer buf = inputBuffers[idx];
            buf.clear();
            int n = Math.min(length, buf.capacity());
            buf.put(data, offset, n);
            codec.queueInputBuffer(idx, 0, n, ptsUs, 0);
            framesQueued++;
            return true;
        } catch (IllegalStateException e) {
            Log.e(TAG, "input error", e);
            healthy = false;
            return false;
        }
    }

    private void drainLoop() {
        while (running) {
            try {
                int idx = codec.dequeueOutputBuffer(info, OUTPUT_TIMEOUT_US);
                if (idx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                    synchronized (outputLock) {
                        outputBuffers = codec.getOutputBuffers();
                    }
                    inputBuffers = codec.getInputBuffers();
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = codec.getOutputFormat();
                    outputWidth = f.getInteger(MediaFormat.KEY_WIDTH);
                    outputHeight = f.getInteger(MediaFormat.KEY_HEIGHT);
                    Log.i(TAG, "output format " + outputWidth + "x" + outputHeight);
                } else if (idx >= 0) {
                    codec.releaseOutputBuffer(idx, true);
                    framesReleased++;
                    lastReleaseMs = android.os.SystemClock.elapsedRealtime();
                }
            } catch (IllegalStateException e) {
                if (running) Log.e(TAG, "output error", e);
                healthy = false;
                break;
            } catch (Throwable t) {
                if (running) Log.w(TAG, "output: " + t);
            }
        }
    }

    /** 最近 1 秒内是否有帧送显（用于判断"有流但黑屏"）。 */
    boolean isRendering() {
        long last = lastReleaseMs;
        return last > 0 && android.os.SystemClock.elapsedRealtime() - last < 1000;
    }

    void release() {
        running = false;
        Thread t = outputThread;
        if (t != null) {
            try { t.join(500); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        try { codec.stop(); } catch (Throwable ignored) {}
        try { codec.release(); } catch (Throwable ignored) {}
        Log.i(TAG, "decoder released, queued=" + framesQueued + " released=" + framesReleased);
    }
}
