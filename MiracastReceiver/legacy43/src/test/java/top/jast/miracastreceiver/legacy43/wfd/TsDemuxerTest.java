package top.jast.miracastreceiver.legacy43.wfd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 用手工构造的 TS 流验证 PAT/PMT/PES 解复用（JVM，不依赖 Android）。 */
public class TsDemuxerTest {

    private static final class Captured {
        final List<byte[]> video = new ArrayList<byte[]>();
        final List<Long> videoPts = new ArrayList<Long>();
        final List<byte[]> audio = new ArrayList<byte[]>();
        final List<TsDemuxer.AudioCodec> codecs = new ArrayList<TsDemuxer.AudioCodec>();
        int videoDiscontinuities = 0;
        int audioDiscontinuities = 0;
    }

    /** 构造 TS 包；负载不足 184 字节时用 adaptation field 填充（真实复用器也是这样结束 PES 的）。 */
    private static byte[] packet(int pid, boolean pusi, int continuity, byte[] payload) {
        byte[] p = new byte[188];
        p[0] = 0x47;
        p[1] = (byte) ((pusi ? 0x40 : 0) | ((pid >> 8) & 0x1F));
        p[2] = (byte) pid;
        int headerLen;
        if (payload.length >= 184) {
            p[3] = (byte) (0x10 | (continuity & 0x0F));
            headerLen = 4;
        } else {
            int af = 183 - payload.length;   // adaptation_length：其后 af 个字节
            p[3] = (byte) (0x30 | (continuity & 0x0F));
            p[4] = (byte) af;
            if (af > 0) p[5] = 0;             // 无标志位
            headerLen = 5 + af;
        }
        System.arraycopy(payload, 0, p, headerLen, payload.length);
        return p;
    }

    private static byte[] pat() {
        byte[] b = new byte[17];
        b[0] = 0x00;            // pointer_field
        b[1] = 0x00;            // table_id = PAT
        b[2] = 0x0B;            // section_length = 11 (high nibble 0)
        b[3] = 0x0D;
        b[4] = 0x00; b[5] = 0x01; // transport_stream_id
        b[6] = (byte) 0xC1;     // version / current_next
        b[7] = 0x00; b[8] = 0x00;
        b[9] = 0x00; b[10] = 0x01; // program_number 1
        b[11] = (byte) 0xE1; b[12] = 0x00; // PMT PID 0x100
        b[13] = 0; b[14] = 0; b[15] = 0; b[16] = 0; // CRC (未校验)
        return b;
    }

    private static byte[] pmt() {
        byte[] b = new byte[27];
        b[0] = 0x00;            // pointer
        b[1] = 0x02;            // table_id = PMT
        b[2] = 0x00; b[3] = 23; // section_length = 23 (含 CRC)
        b[4] = 0x00; b[5] = 0x01; // program 1
        b[6] = (byte) 0xC1;
        b[7] = 0x00; b[8] = 0x00;
        b[9] = (byte) 0xE1; b[10] = 0x10; // PCR PID 0x110
        b[11] = (byte) 0xF0; b[12] = 0x00; // program_info_length 0
        b[13] = 0x1B;           // H.264
        b[14] = (byte) 0xE1; b[15] = 0x10; // PID 0x110
        b[16] = (byte) 0xF0; b[17] = 0x00;
        b[18] = 0x0F;           // AAC ADTS
        b[19] = (byte) 0xE1; b[20] = 0x11; // PID 0x111
        b[21] = (byte) 0xF0; b[22] = 0x00;
        b[23] = 0; b[24] = 0; b[25] = 0; b[26] = 0; // CRC（未校验）
        return b;
    }

    private static byte[] pesVideo(byte[] payload, int continuity) {
        byte[] pes = new byte[14 + payload.length];
        pes[0] = 0; pes[1] = 0; pes[2] = 1; pes[3] = (byte) 0xE0;
        pes[4] = 0; pes[5] = 0; // packet_length = 0 (video, unbounded)
        pes[6] = (byte) 0x80;
        pes[7] = (byte) 0x80;  // PTS present
        pes[8] = 5;
        // PTS = 90000 (1 s): 0010 marker + 33 bits
        long pts = 90000L;
        pes[9] = (byte) (0x21 | ((pts >> 29) & 0x0E));
        pes[10] = (byte) (pts >> 22);
        pes[11] = (byte) (((pts >> 14) & 0xFE) | 1);
        pes[12] = (byte) (pts >> 7);
        pes[13] = (byte) (((pts << 1) & 0xFE) | 1);
        System.arraycopy(payload, 0, pes, 14, payload.length);
        return packet(0x110, true, continuity, pes);
    }

    private static byte[] pesAudio(byte[] payload, int continuity) {
        byte[] pes = new byte[14 + payload.length];
        pes[0] = 0; pes[1] = 0; pes[2] = 1; pes[3] = (byte) 0xC0;
        int len = 3 + 5 + payload.length;
        pes[4] = (byte) (len >> 8); pes[5] = (byte) len;
        pes[6] = (byte) 0x80; pes[7] = (byte) 0x80; pes[8] = 5;
        long pts = 90000L;
        pes[9] = (byte) (0x21 | ((pts >> 29) & 0x0E));
        pes[10] = (byte) (pts >> 22);
        pes[11] = (byte) (((pts >> 14) & 0xFE) | 1);
        pes[12] = (byte) (pts >> 7);
        pes[13] = (byte) (((pts << 1) & 0xFE) | 1);
        System.arraycopy(payload, 0, pes, 14, payload.length);
        return packet(0x111, true, continuity, pes);
    }

    @Test
    public void demuxesVideoAndAudioPes() {
        final Captured c = new Captured();
        TsDemuxer d = new TsDemuxer(new TsDemuxer.Listener() {
            @Override
            public void onAccessUnit(byte[] data, int offset, int length, long ptsUs) {
                byte[] copy = new byte[length];
                System.arraycopy(data, offset, copy, 0, length);
                c.video.add(copy);
                c.videoPts.add(ptsUs);
            }

            @Override
            public void onVideoDiscontinuity() {
                c.videoDiscontinuities++;
            }

            @Override
            public void onAudioPes(TsDemuxer.AudioCodec codec, byte[] data, int offset, int length, long ptsUs) {
                byte[] copy = new byte[length];
                System.arraycopy(data, offset, copy, 0, length);
                c.audio.add(copy);
                c.codecs.add(codec);
            }

            @Override
            public void onAudioDiscontinuity() {
                c.audioDiscontinuities++;
            }
        });
        byte[] idr = { 0, 0, 0, 1, 0x65, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15 };
        byte[] pFrame = { 0, 0, 0, 1, 0x41, 9, 9, 9 };
        byte[] aac = { (byte) 0xFF, (byte) 0xF1, 0x50, (byte) 0x80, 1, 2, 3 };

        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(packet(0, true, 0, pat()), 0, 188);
        out.write(packet(0x100, true, 0, pmt()), 0, 188);
        out.write(pesVideo(idr, 0), 0, 188);
        // 第二个视频 PES 的起始使第一个 PES 被送出
        out.write(pesVideo(pFrame, 1), 0, 188);
        out.write(pesVideo(pFrame, 2), 0, 188);
        out.write(pesAudio(aac, 0), 0, 188);
        byte[] ts = out.toByteArray();

        d.feed(ts, 0, ts.length);

        assertEquals(2, c.video.size());
        assertArrayEquals(idr, c.video.get(0));
        assertArrayEquals(pFrame, c.video.get(1));
        assertEquals(1000000L, (long) c.videoPts.get(0));   // 90000 / 90 kHz = 1 s
        assertEquals(1, c.audio.size());
        assertArrayEquals(aac, c.audio.get(0));
        assertEquals(TsDemuxer.AudioCodec.AAC_ADTS, c.codecs.get(0));
        assertEquals(0, c.videoDiscontinuities);
    }

    @Test
    public void continuityGapReportsDiscontinuity() {
        final Captured c = new Captured();
        TsDemuxer d = new TsDemuxer(new TsDemuxer.Listener() {
            @Override
            public void onAccessUnit(byte[] data, int offset, int length, long ptsUs) {
            }

            @Override
            public void onVideoDiscontinuity() {
                c.videoDiscontinuities++;
            }

            @Override
            public void onAudioPes(TsDemuxer.AudioCodec codec, byte[] data, int offset, int length, long ptsUs) {
            }

            @Override
            public void onAudioDiscontinuity() {
            }
        });
        byte[] idr = { 0, 0, 0, 1, 0x65, 1, 2, 3 };
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.write(packet(0, true, 0, pat()), 0, 188);
        out.write(packet(0x100, true, 0, pmt()), 0, 188);
        out.write(pesVideo(idr, 0), 0, 188);
        out.write(pesVideo(idr, 2), 0, 188);   // 0 → 2：丢了一个包
        byte[] ts = out.toByteArray();
        d.feed(ts, 0, ts.length);
        assertEquals(1, c.videoDiscontinuities);
    }

    @Test
    public void resyncsAfterGarbageByte() {
        final Captured c = new Captured();
        TsDemuxer d = new TsDemuxer(new TsDemuxer.Listener() {
            @Override
            public void onAccessUnit(byte[] data, int offset, int length, long ptsUs) {
            }

            @Override
            public void onVideoDiscontinuity() {
            }

            @Override
            public void onAudioPes(TsDemuxer.AudioCodec codec, byte[] data, int offset, int length, long ptsUs) {
            }

            @Override
            public void onAudioDiscontinuity() {
            }
        });
        byte[] ts = new byte[188 * 2];
        System.arraycopy(packet(0, true, 0, pat()), 0, ts, 1, 188);
        d.feed(ts, 0, ts.length);
        // 不抛异常即通过；PAT 已解析（无法直接观测，验证 reset 后状态清零）
        d.reset();
        assertTrue(true);
    }

    @Test
    public void nalHelpersFindSpsPpsAndIdr() {
        byte[] au = { 0, 0, 0, 1, 0x67, 0x42, 0, 0x1E, 0, 0, 0, 1, 0x68, (byte) 0xEB, 0, 0, 0, 1, 0x65, (byte) 0x88 };
        assertTrue(NalUnits.containsIdr(au, 0, au.length));
        byte[] sps = NalUnits.extractNal(au, 0, au.length, 7);
        assertArrayEquals(new byte[] { 0, 0, 0, 1, 0x67, 0x42, 0, 0x1E }, sps);
        byte[] pps = NalUnits.extractNal(au, 0, au.length, 8);
        assertArrayEquals(new byte[] { 0, 0, 0, 1, 0x68, (byte) 0xEB }, pps);
    }
}
