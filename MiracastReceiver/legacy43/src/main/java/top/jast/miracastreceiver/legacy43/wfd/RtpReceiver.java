package top.jast.miracastreceiver.legacy43.wfd;

import android.os.SystemClock;

import top.jast.miracastreceiver.legacy43.util.Logs;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * RTP 接收器（移植自上游 miracast/RtpReceiver.kt）。
 *
 * 实测确认（上游对 Windows 11 MSMiracastSource）：Miracast 的 RTP 负载类型 33 = MP2T，
 * 每包 12 字节 RTP 头 + 7×188 字节 TS 包。接收线程只做"收包 + 入队"，解码线程做重排 / 解复用 / 送解码器。
 */
final class RtpReceiver {
    private static final String TAG = "Rtp";

    interface Listener {
        /** 丢包后需要向 Source 请求关键帧（M13）。 */
        void onVideoRecoveryRequested();

        void onError(String message);
    }

    private static final class Payload {
        final int sequence;
        final byte[] data;
        final long arrivedMs;

        Payload(int sequence, byte[] data, long arrivedMs) {
            this.sequence = sequence;
            this.data = data;
            this.arrivedMs = arrivedMs;
        }
    }

    private final int port;
    private final String codecName;
    private final Listener listener;
    private final ArrayBlockingQueue<Payload> queue = new ArrayBlockingQueue<Payload>(256);
    private final CountDownLatch decoderStopped = new CountDownLatch(1);
    private final AtomicLong queueDrops = new AtomicLong();
    private volatile long packetsLost = 0L;
    private volatile long packetsReceived = 0L;
    private volatile long bytesReceived = 0L;
    private volatile boolean running = false;
    private volatile DatagramSocket socket;
    private Thread rxThread;
    private Thread decodeThread;
    private VideoRenderer renderer;
    private AudioPlayer audioPlayer;
    private TsDemuxer demuxer;

    RtpReceiver(int port, String codecName, Listener listener) {
        this.port = port;
        this.codecName = codecName;
        this.listener = listener;
    }

    synchronized void start() {
        if (running) return;
        running = true;
        audioPlayer = new AudioPlayer();
        renderer = new VideoRenderer(codecName, new VideoRenderer.Recovery() {
            @Override
            public void onRecoveryNeeded() {
                listener.onVideoRecoveryRequested();
            }
        });
        demuxer = new TsDemuxer(new TsDemuxer.Listener() {
            @Override
            public void onAccessUnit(byte[] data, int offset, int length, long ptsUs) {
                renderer.onAccessUnit(data, offset, length, ptsUs);
            }

            @Override
            public void onVideoDiscontinuity() {
                renderer.onDiscontinuity();
            }

            @Override
            public void onAudioPes(TsDemuxer.AudioCodec codec, byte[] data, int offset, int length, long ptsUs) {
                audioPlayer.onAudioPes(codec, data, offset, length, ptsUs);
            }

            @Override
            public void onAudioDiscontinuity() {
                audioPlayer.onDiscontinuity();
            }
        });
        decodeThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runDecoder();
            }
        }, "rtp-decode");
        decodeThread.start();
        rxThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runReceive();
            }
        }, "rtp-rx");
        rxThread.start();
    }

    private void runReceive() {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(port);
            try {
                ds.setReceiveBufferSize(1024 * 1024);
            } catch (SocketException e) {
                Logs.w(TAG, "receive buffer: " + e);
            }
            socket = ds;
            if (!running) {
                ds.close();
                return;
            }
            Logs.i(TAG, "listening on UDP " + port + " (expecting MPEG-2 TS, PT=33) recvBuf=" + ds.getReceiveBufferSize());
            byte[] buffer = new byte[65536];
            DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
            boolean loggedFirst = false;
            while (running) {
                try {
                    packet.setLength(buffer.length);
                    ds.receive(packet);
                    int len = packet.getLength();
                    if (len <= 0) continue;
                    packetsReceived++;
                    bytesReceived += len;
                    int offset = rtpHeaderLength(buffer, len);
                    if (offset <= 0 || offset >= len) continue;
                    if ((buffer[1] & 0x7F) != 33) continue;
                    int padding = (buffer[0] & 0x20) != 0 ? buffer[len - 1] & 0xFF : 0;
                    if ((buffer[0] & 0x20) != 0 && padding == 0) continue;
                    int end = len - padding;
                    if (end <= offset) continue;
                    if (!loggedFirst) {
                        loggedFirst = true;
                        Logs.i(TAG, "first RTP packet: " + len + "B payloadType=" + (buffer[1] & 0x7F) + " payload=" + (end - offset) + "B");
                    }
                    int seq = ((buffer[2] & 0xFF) << 8) | (buffer[3] & 0xFF);
                    byte[] payload = new byte[end - offset];
                    System.arraycopy(buffer, offset, payload, 0, payload.length);
                    if (!queue.offer(new Payload(seq, payload, SystemClock.elapsedRealtime()))) queueDrops.incrementAndGet();
                    if (packetsReceived % 1000L == 0L) {
                        Logs.i(TAG, "stats packets=" + packetsReceived + " bytes=" + bytesReceived + " lost=" + packetsLost
                            + " queue=" + queue.size() + " drops=" + queueDrops.get());
                    }
                } catch (SocketException e) {
                    if (running) Logs.e(TAG, "receive socket closed", e);
                } catch (Exception e) {
                    if (running) Logs.e(TAG, "receive error", e);
                }
            }
        } catch (Exception e) {
            if (running) {
                Logs.e(TAG, "failed to start RTP receiver on port " + port, e);
                listener.onError("RTP 接收启动失败: " + e.getMessage());
            }
            running = false;
        } finally {
            if (ds != null) ds.close();
        }
    }

    private void runDecoder() {
        RtpReorderBuffer reorder = new RtpReorderBuffer(new RtpReorderBuffer.Sink() {
            @Override
            public void onPayload(byte[] data, int length) {
                demuxer.feed(data, 0, length);
            }

            @Override
            public void onGap(int lost) {
                packetsLost += lost;
                Logs.w(TAG, "confirmed gap=" + lost + " lost=" + packetsLost + " queueDrops=" + queueDrops.get());
            }
        }, 64, 40L);
        try {
            while (running) {
                try {
                    Payload p = queue.poll(20, TimeUnit.MILLISECONDS);
                    if (p != null) reorder.offer(p.sequence, p.data, p.arrivedMs);
                    else reorder.drain(SystemClock.elapsedRealtime());
                } catch (Exception e) {
                    if (running) Logs.e(TAG, "demux error", e);
                    demuxer.onTransportDiscontinuity();
                }
            }
        } finally {
            try {
                renderer.release();
                audioPlayer.release();
                demuxer.reset();
                Logs.i(TAG, "decode stopped: lost=" + packetsLost + " queueDrops=" + queueDrops.get());
            } finally {
                decoderStopped.countDown();
            }
        }
    }

    /** RTP 头长度：12 + CSRC + 扩展头；不合法返回 -1（供单元测试）。 */
    static int rtpHeaderLength(byte[] data, int length) {
        if (length < 12) return -1;
        int version = (data[0] & 0xFF) >>> 6;
        if (version != 2) return -1;
        int csrcCount = data[0] & 0x0F;
        boolean hasExtension = ((data[0] >>> 4) & 0x01) == 1;
        int headerLength = 12 + csrcCount * 4;
        if (hasExtension) {
            if (length < headerLength + 4) return -1;
            int extWords = ((data[headerLength + 2] & 0xFF) << 8) | (data[headerLength + 3] & 0xFF);
            headerLength += 4 + extWords * 4;
        }
        return headerLength < length ? headerLength : -1;
    }

    boolean isRendering() {
        VideoRenderer r = renderer;
        return r != null && r.isRendering();
    }

    String decoderName() {
        VideoRenderer r = renderer;
        return r == null ? null : r.decoderName();
    }

    long getPacketsLost() {
        return packetsLost;
    }

    long getPacketsReceived() {
        return packetsReceived;
    }

    synchronized void stop() {
        if (!running) return;
        running = false;
        VideoRenderer r = renderer;
        if (r != null) r.requestStop();
        DatagramSocket s = socket;
        if (s != null) s.close();
        AudioPlayer a = audioPlayer;
        if (a != null) a.release();
        try {
            decoderStopped.await(1, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        Logs.i(TAG, "stopped: " + packetsReceived + " packets, " + bytesReceived / 1024 + "KB");
    }
}
