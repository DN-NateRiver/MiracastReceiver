package top.jast.miracastreceiver.legacy43.wfd;

import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Miracast 音频（移植自上游 MiracastAudioPlayer.kt）：AAC ADTS → MediaCodec → AudioTrack；LPCM 直接 AudioTrack。
 * API 18 差异：AudioTrack 只能用 streamType 构造函数；AAC profile 常量在 MediaCodec.CodecProfileLevel；
 * MediaCodec 缓冲区用 getInputBuffers()/getOutputBuffers() 数组。
 */
final class AudioPlayer {
    private static final String TAG = "AudioPlayer";
    private static final int QUEUE_CAPACITY = 64;
    private static final int[] SAMPLE_RATES = new int[] {
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    };

    private static final class Pes {
        final TsDemuxer.AudioCodec type;
        final byte[] data;
        final long ptsUs;

        Pes(TsDemuxer.AudioCodec type, byte[] data, long ptsUs) {
            this.type = type;
            this.data = data;
            this.ptsUs = ptsUs;
        }
    }

    private final ArrayDeque<Pes> queue = new ArrayDeque<Pes>();
    private final Object queueLock = new Object();
    private volatile boolean running = false;
    private volatile boolean released = false;
    private volatile boolean resyncRequested = false;
    private Thread thread;

    // 仅播放线程访问
    private MediaCodec codec;
    private int codecConfig = 0;
    private AudioTrack track;
    private int trackSampleRate = 0;
    private int trackChannels = 0;
    private final ByteArrayOutputStream adts = new ByteArrayOutputStream(16 * 1024);
    private boolean firstPcm = true;
    private ByteBuffer[] codecInput;
    private ByteBuffer[] codecOutput;

    private final AtomicLong droppedPes = new AtomicLong();
    private volatile long receivedPes = 0L;
    private volatile long firstSourcePtsUs = 0L;
    private volatile long latestSourcePtsUs = 0L;
    private volatile long firstArrivalMs = 0L;
    private long decodedFrames = 0L;
    private long lastStatsMs = 0L;

    /** 解复用线程调用：只入队。 */
    void onAudioPes(TsDemuxer.AudioCodec type, byte[] data, int offset, int length, long ptsUs) {
        if (released) return;
        if (!running) start();
        receivedPes++;
        if (firstArrivalMs == 0L) firstArrivalMs = android.os.SystemClock.elapsedRealtime();
        if (ptsUs > 0) {
            if (firstSourcePtsUs == 0L) firstSourcePtsUs = ptsUs;
            latestSourcePtsUs = ptsUs;
        }
        byte[] copy = new byte[length];
        System.arraycopy(data, offset, copy, 0, length);
        synchronized (queueLock) {
            if (queue.size() >= QUEUE_CAPACITY) {
                queue.pollFirst();
                droppedPes.incrementAndGet();
                resyncRequested = true;
            }
            queue.addLast(new Pes(type, copy, ptsUs));
            queueLock.notifyAll();
        }
    }

    void onDiscontinuity() {
        resyncRequested = true;
    }

    private synchronized void start() {
        if (running || released) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                runPlayback();
            }
        }, "miracast-audio");
        thread.start();
    }

    synchronized void release() {
        released = true;
        running = false;
        Thread t = thread;
        thread = null;
        if (t != null) t.interrupt();
        synchronized (queueLock) {
            queue.clear();
            queueLock.notifyAll();
        }
    }

    private void runPlayback() {
        Log.i(TAG, "playback thread started");
        try {
            while (running) {
                Pes item;
                synchronized (queueLock) {
                    while (queue.isEmpty() && running) {
                        try {
                            queueLock.wait(200);
                        } catch (InterruptedException e) {
                            return;
                        }
                    }
                    item = queue.pollFirst();
                }
                if (item == null) continue;
                // PTS 积压超过 600 ms 则追赶：丢掉旧 PES 直到最新
                long newest = latestSourcePtsUs;
                while (newest - item.ptsUs > 600_000L) {
                    Pes next;
                    synchronized (queueLock) {
                        next = queue.peekFirst();
                    }
                    if (next == null) break;
                    droppedPes.incrementAndGet();
                    resyncRequested = true;
                    item = next;
                    synchronized (queueLock) {
                        queue.pollFirst();
                    }
                }
                try {
                    if (item.type == TsDemuxer.AudioCodec.AAC_ADTS) handleAac(item.data);
                    else handleLpcm(item.data);
                    reportStats();
                } catch (Exception e) {
                    if (running) Log.e(TAG, "decode error", e);
                    releaseCodec();
                    releaseTrack();
                }
            }
        } finally {
            releaseCodec();
            releaseTrack();
            Log.i(TAG, "playback thread stopped, dropped=" + droppedPes.get());
        }
    }

    private void handleAac(byte[] data) {
        if (resyncRequested) {
            resyncRequested = false;
            adts.reset();
        }
        adts.write(data, 0, data.length);
        byte[] buf = adts.toByteArray();
        int pos = 0;
        while (pos + 7 <= buf.length) {
            if ((buf[pos] & 0xFF) != 0xFF || (buf[pos + 1] & 0xF0) != 0xF0) {
                pos++;
                continue;
            }
            int b1 = buf[pos + 1] & 0xFF;
            int b2 = buf[pos + 2] & 0xFF;
            int b3 = buf[pos + 3] & 0xFF;
            int b4 = buf[pos + 4] & 0xFF;
            int b5 = buf[pos + 5] & 0xFF;
            int headerLength = (b1 & 0x01) != 0 ? 7 : 9;
            int objectType = ((b2 >> 6) & 0x03) + 1;
            int srIndex = (b2 >> 2) & 0x0F;
            int channelConfig = ((b2 & 0x01) << 2) | ((b3 >> 6) & 0x03);
            int frameLength = ((b3 & 0x03) << 11) | (b4 << 3) | ((b5 >> 5) & 0x07);
            if (srIndex >= SAMPLE_RATES.length || channelConfig == 0 || frameLength <= headerLength) {
                pos++;
                continue;
            }
            if (pos + frameLength > buf.length) break;
            ensureAacDecoder(objectType, srIndex, channelConfig);
            decodeAacFrame(buf, pos + headerLength, frameLength - headerLength);
            pos += frameLength;
        }
        adts.reset();
        if (pos < buf.length) adts.write(buf, pos, buf.length - pos);
    }

    private void ensureAacDecoder(int objectType, int srIndex, int channelConfig) {
        int asc = (objectType << 11) | (srIndex << 7) | (channelConfig << 3);
        if (codec != null && asc == codecConfig) return;
        releaseCodec();
        int sampleRate = SAMPLE_RATES[srIndex];
        int channels = channelConfig == 7 ? 8 : channelConfig;
        MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, channels);
        if (objectType == 2) {
            format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        }
        format.setByteBuffer("csd-0", ByteBuffer.wrap(new byte[] { (byte) (asc >> 8), (byte) asc }));
        try {
            codec = MediaCodec.createDecoderByType("audio/mp4a-latm");
            codec.configure(format, null, null, 0);
            codec.start();
            codecInput = codec.getInputBuffers();
            codecOutput = codec.getOutputBuffers();
            codecConfig = asc;
            ensureTrack(sampleRate, channels);
            Log.i(TAG, "AAC decoder ready objectType=" + objectType + " " + sampleRate + "Hz x" + channels);
        } catch (Exception e) {
            Log.e(TAG, "AAC decoder init failed", e);
            codec = null;
            codecConfig = 0;
            throw new IllegalStateException(e);
        }
    }

    private void decodeAacFrame(byte[] buf, int offset, int length) {
        MediaCodec mc = codec;
        if (mc == null) return;
        long started = System.nanoTime();
        while (running) {
            int inIdx = -1;
            try {
                inIdx = mc.dequeueInputBuffer(10_000);
            } catch (IllegalStateException e) {
                throw e;
            }
            boolean accepted = inIdx >= 0;
            if (accepted) {
                ByteBuffer inBuf = codecInput[inIdx];
                inBuf.clear();
                inBuf.put(buf, offset, length);
                mc.queueInputBuffer(inIdx, 0, length, 0, 0);
                decodedFrames++;
            }
            drainAacOutput(mc);
            if (accepted) return;
            if (System.nanoTime() - started >= 500_000_000L) {
                resyncRequested = true;
                Log.w(TAG, "decoder input stalled for 500ms");
                return;
            }
        }
    }

    private void drainAacOutput(MediaCodec mc) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int outIdx = mc.dequeueOutputBuffer(info, 0);
            if (outIdx >= 0) {
                ByteBuffer outBuf = codecOutput[outIdx];
                byte[] pcm = new byte[info.size];
                outBuf.position(info.offset);
                outBuf.get(pcm);
                mc.releaseOutputBuffer(outIdx, false);
                writePcm(pcm, pcm.length);
            } else if (outIdx == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                codecOutput = mc.getOutputBuffers();
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat fmt = mc.getOutputFormat();
                ensureTrack(fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
            } else {
                return;
            }
        }
    }

    /** WFD LPCM PES：4 字节私有头（0xA0、帧数、保留、量化/采样率/声道）+ 16 位大端 PCM。 */
    private void handleLpcm(byte[] data) {
        int offset = 0;
        int sampleRate = 48000;
        int channels = 2;
        if (data.length >= 4 && (data[0] & 0xFF) == 0xA0) {
            int info = data[3] & 0xFF;
            sampleRate = ((info >> 3) & 0x07) == 1 ? 44100 : 48000;
            channels = (info & 0x07) == 0 ? 1 : 2;
            offset = 4;
        }
        int length = (data.length - offset) & ~1;
        if (length <= 0) return;
        byte[] pcm = new byte[length];
        for (int i = 0; i < length; i += 2) {
            pcm[i] = data[offset + i + 1];
            pcm[i + 1] = data[offset + i];
        }
        ensureTrack(sampleRate, channels);
        writePcm(pcm, length);
    }

    private void ensureTrack(int sampleRate, int channels) {
        if (track != null && sampleRate == trackSampleRate && channels == trackChannels) return;
        releaseTrack();
        int channelMask = channels >= 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) minBuf = sampleRate * channels * 2 / 5;
        // API 18：只有 streamType 构造函数（AudioTrack.Builder 为 API 21）
        track = new AudioTrack(AudioManager.STREAM_MUSIC, sampleRate, channelMask,
            AudioFormat.ENCODING_PCM_16BIT, minBuf, AudioTrack.MODE_STREAM);
        track.play();
        trackSampleRate = sampleRate;
        trackChannels = channels;
        Log.i(TAG, "AudioTrack " + sampleRate + "Hz x" + channels + " buffer=" + minBuf + "B");
    }

    /** 阻塞写入：由 AudioTrack 的消耗速度给播放线程定速。 */
    private void writePcm(byte[] pcm, int length) {
        AudioTrack t = track;
        if (t == null) return;
        if (firstPcm) {
            firstPcm = false;
            Log.i(TAG, "first PCM " + length + "B -> AudioTrack");
        }
        int offset = 0;
        while (offset < length && running) {
            int written = t.write(pcm, offset, length - offset);
            if (written <= 0) {
                Log.w(TAG, "AudioTrack.write returned " + written);
                break;
            }
            offset += written;
        }
    }

    private void reportStats() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastStatsMs < 2000L) return;
        lastStatsMs = now;
        int q;
        synchronized (queueLock) {
            q = queue.size();
        }
        Log.i(TAG, "stats pes=" + receivedPes + " aac=" + decodedFrames + " sourceMs="
            + (latestSourcePtsUs - firstSourcePtsUs) / 1000 + " wallMs=" + (now - firstArrivalMs)
            + " q=" + q + " drops=" + droppedPes.get());
    }

    private void releaseCodec() {
        if (codec != null) {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
            codec = null;
            codecConfig = 0;
        }
    }

    private void releaseTrack() {
        if (track != null) {
            try { track.stop(); } catch (Throwable ignored) {}
            try { track.release(); } catch (Throwable ignored) {}
            track = null;
            trackSampleRate = 0;
            trackChannels = 0;
        }
    }

}

