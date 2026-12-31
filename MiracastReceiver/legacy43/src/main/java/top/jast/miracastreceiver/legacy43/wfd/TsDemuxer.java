package top.jast.miracastreceiver.legacy43.wfd;

import top.jast.miracastreceiver.legacy43.util.Logs;

import java.io.ByteArrayOutputStream;

/**
 * MPEG-2 传输流解复用器（移植自上游 miracast/TsDemuxer.kt）：
 * PID 0 → PAT → PMT PID；PMT → H.264 (0x1B) / HEVC (0x24) 视频 PID，AAC (0x0F) / LPCM (0x83) 音频 PID；
 * 视频 PES 负载即 Annex B H.264 访问单元；音频 PES 负载交给 AudioPlayer。
 */
public class TsDemuxer {
    public enum AudioCodec { AAC_ADTS, LPCM }

    public interface Listener {
        void onAccessUnit(byte[] data, int offset, int length, long ptsUs);

        void onVideoDiscontinuity();

        void onAudioPes(AudioCodec codec, byte[] data, int offset, int length, long ptsUs);

        void onAudioDiscontinuity();
    }

    private static final int TS_PACKET_SIZE = 188;
    private static final byte SYNC_BYTE = 0x47;
    private static final int STREAM_TYPE_H264 = 0x1B;
    private static final int STREAM_TYPE_HEVC = 0x24;
    private static final int STREAM_TYPE_AAC_ADTS = 0x0F;
    private static final int STREAM_TYPE_LPCM = 0x83;

    private final Listener listener;
    private int pmtPid = -1;
    private int videoPid = -1;
    private int audioPid = -1;
    private AudioCodec audioCodec = AudioCodec.AAC_ADTS;

    private final PesAssembler videoPes = new PesAssembler("video") {
        @Override
        void emit(byte[] data, long ptsUs) {
            listener.onAccessUnit(data, 0, data.length, ptsUs);
        }
    };
    private final PesAssembler audioPes = new PesAssembler("audio") {
        @Override
        void emit(byte[] data, long ptsUs) {
            listener.onAudioPes(audioCodec, data, 0, data.length, ptsUs);
        }
    };

    public TsDemuxer(Listener listener) {
        this.listener = listener;
    }

    /** 喂入 188 字节对齐的 TS 数据。 */
    public void feed(byte[] data, int offset, int length) {
        int pos = offset;
        int end = offset + length;
        while (pos + TS_PACKET_SIZE <= end) {
            if (data[pos] != SYNC_BYTE) {
                pos++;
                continue;
            }
            handlePacket(data, pos);
            pos += TS_PACKET_SIZE;
        }
    }

    private void handlePacket(byte[] d, int start) {
        int b1 = d[start + 1] & 0xFF;
        int b2 = d[start + 2] & 0xFF;
        int b3 = d[start + 3] & 0xFF;
        if ((b1 & 0x80) != 0) return;  // transport_error_indicator
        boolean payloadUnitStart = (b1 & 0x40) != 0;
        int pid = ((b1 & 0x1F) << 8) | b2;
        int adaptationControl = (b3 >> 4) & 0x03;
        if (adaptationControl == 0 || adaptationControl == 2) return;

        int payloadStart = start + 4;
        if (adaptationControl == 3) {
            int adaptationLength = d[start + 4] & 0xFF;
            payloadStart = start + 5 + adaptationLength;
        }
        int payloadEnd = start + TS_PACKET_SIZE;
        if (payloadStart >= payloadEnd) return;
        int continuity = b3 & 0x0F;

        if (pid == 0) {
            parsePat(d, payloadStart, payloadEnd, payloadUnitStart);
        } else if (pid == pmtPid) {
            parsePmt(d, payloadStart, payloadEnd, payloadUnitStart);
        } else if (pid == videoPid) {
            switch (videoPes.checkContinuity(continuity)) {
                case DUPLICATE: return;
                case GAP: listener.onVideoDiscontinuity(); break;
                default: break;
            }
            videoPes.onPacket(d, payloadStart, payloadEnd, payloadUnitStart);
        } else if (pid == audioPid) {
            switch (audioPes.checkContinuity(continuity)) {
                case DUPLICATE: return;
                case GAP: listener.onAudioDiscontinuity(); break;
                default: break;
            }
            audioPes.onPacket(d, payloadStart, payloadEnd, payloadUnitStart);
        }
    }

    private void parsePat(byte[] d, int start, int end, boolean payloadUnitStart) {
        if (pmtPid >= 0) return;
        int pos = start;
        if (payloadUnitStart) pos += 1 + (d[pos] & 0xFF);
        if (pos + 12 > end) return;
        if ((d[pos] & 0xFF) != 0x00) return;
        int sectionLength = ((d[pos + 1] & 0x0F) << 8) | (d[pos + 2] & 0xFF);
        int entry = pos + 8;
        int loopEnd = Math.min(pos + 3 + sectionLength - 4, end);
        while (entry + 4 <= loopEnd) {
            int programNumber = ((d[entry] & 0xFF) << 8) | (d[entry + 1] & 0xFF);
            int pid = ((d[entry + 2] & 0x1F) << 8) | (d[entry + 3] & 0xFF);
            if (programNumber != 0) {
                pmtPid = pid;
                Logs.i("TS", "PMT pid=" + pmtPid + " program=" + programNumber);
                return;
            }
            entry += 4;
        }
    }

    private void parsePmt(byte[] d, int start, int end, boolean payloadUnitStart) {
        if (videoPid >= 0) return;
        int pos = start;
        if (payloadUnitStart) pos += 1 + (d[pos] & 0xFF);
        if (pos + 12 > end) return;
        if ((d[pos] & 0xFF) != 0x02) return;
        int sectionLength = ((d[pos + 1] & 0x0F) << 8) | (d[pos + 2] & 0xFF);
        int programInfoLength = ((d[pos + 10] & 0x0F) << 8) | (d[pos + 11] & 0xFF);
        int entry = pos + 12 + programInfoLength;
        int loopEnd = Math.min(pos + 3 + sectionLength - 4, end);
        while (entry + 5 <= loopEnd) {
            int streamType = d[entry] & 0xFF;
            int pid = ((d[entry + 1] & 0x1F) << 8) | (d[entry + 2] & 0xFF);
            int esInfoLength = ((d[entry + 3] & 0x0F) << 8) | (d[entry + 4] & 0xFF);
            if (streamType == STREAM_TYPE_H264 || streamType == STREAM_TYPE_HEVC) {
                if (videoPid < 0) {
                    videoPid = pid;
                    Logs.i("TS", "video pid=" + videoPid + " stream_type=0x" + Integer.toHexString(streamType));
                }
            } else if (streamType == STREAM_TYPE_AAC_ADTS || streamType == STREAM_TYPE_LPCM) {
                if (audioPid < 0) {
                    audioPid = pid;
                    audioCodec = streamType == STREAM_TYPE_LPCM ? AudioCodec.LPCM : AudioCodec.AAC_ADTS;
                    Logs.i("TS", "audio pid=" + audioPid + " stream_type=0x" + Integer.toHexString(streamType) + " " + audioCodec);
                }
            }
            entry += 5 + esInfoLength;
        }
        if (videoPid >= 0 && audioPid < 0) Logs.w("TS", "no audio stream in PMT");
    }

    public void reset() {
        pmtPid = -1;
        videoPid = -1;
        audioPid = -1;
        videoPes.reset();
        audioPes.reset();
    }

    /** 在 RTP 实际丢包位置调用：清掉两条流的半截 PES 并通知上层。 */
    public void onTransportDiscontinuity() {
        videoPes.reset();
        audioPes.reset();
        listener.onVideoDiscontinuity();
        listener.onAudioDiscontinuity();
    }

    private enum Continuity { OK, DUPLICATE, GAP }

    /** 把同一 PID 的 TS 包拼回完整 PES（移植自上游 PesAssembler）。 */
    private abstract static class PesAssembler {
        private final String name;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(64 * 1024);
        private long pendingPts;
        private boolean hasPending;
        private int expectedLength;
        private int lastContinuity = -1;
        private int lossCount;

        PesAssembler(String name) {
            this.name = name;
        }

        abstract void emit(byte[] data, long ptsUs);

        Continuity checkContinuity(int continuity) {
            if (continuity == lastContinuity) return Continuity.DUPLICATE;
            boolean gap = lastContinuity >= 0 && continuity != (lastContinuity + 1) % 16;
            lastContinuity = continuity;
            if (!gap) return Continuity.OK;
            lossCount++;
            Logs.w("TS", name + " continuity gap, total " + lossCount);
            discardPending();
            return Continuity.GAP;
        }

        void onPacket(byte[] d, int start, int end, boolean payloadUnitStart) {
            int pos = start;
            if (payloadUnitStart) {
                flush();
                if (pos + 9 > end) return;
                if (d[pos] != 0 || d[pos + 1] != 0 || (d[pos + 2] & 0xFF) != 1) return;
                int packetLength = ((d[pos + 4] & 0xFF) << 8) | (d[pos + 5] & 0xFF);
                int flags2 = d[pos + 7] & 0xFF;
                int headerDataLength = d[pos + 8] & 0xFF;
                boolean ptsPresent = (flags2 & 0x80) != 0;
                if (ptsPresent && pos + 14 <= end) pendingPts = readPts(d, pos + 9);
                expectedLength = packetLength > 0 ? packetLength - 3 - headerDataLength : 0;
                hasPending = true;
                pos += 9 + headerDataLength;
                if (pos >= end) return;
            }
            if (!hasPending) return;
            buffer.write(d, pos, end - pos);
            if (expectedLength > 0 && buffer.size() >= expectedLength) flush();
        }

        private static long readPts(byte[] d, int p) {
            long b0 = d[p] & 0xFF;
            long b1 = d[p + 1] & 0xFF;
            long b2 = d[p + 2] & 0xFF;
            long b3 = d[p + 3] & 0xFF;
            long b4 = d[p + 4] & 0xFF;
            long pts90k = ((b0 & 0x0E) << 29) | (b1 << 22) | ((b2 & 0xFE) << 14) | (b3 << 7) | ((b4 & 0xFE) >> 1);
            return pts90k * 1000 / 90;
        }

        private void flush() {
            if (!hasPending || buffer.size() == 0) {
                discardPending();
                return;
            }
            byte[] unit = buffer.toByteArray();
            discardPending();
            emit(unit, pendingPts);
        }

        private void discardPending() {
            buffer.reset();
            hasPending = false;
        }

        void reset() {
            lastContinuity = -1;
            discardPending();
        }
    }
}
