package top.jast.miracastreceiver.legacy43.wfd;

/**
 * H.264 SPS 解析，只为得到解码尺寸（含 crop），用于 MediaCodec 配置（移植自上游 VideoDecoder.parseSpsResolution）。
 * 跳过 Annex B 起始码与 NAL 头后按位读取；读取前先去掉防竞争字节（0x03）。
 */
public final class SpsParser {
    public static final class Size {
        public final int width;
        public final int height;

        Size(int width, int height) {
            this.width = width;
            this.height = height;
        }

        @Override
        public String toString() {
            return width + "x" + height;
        }
    }

    private SpsParser() {}

    /** 返回显示尺寸；解析失败或尺寸不合理返回 null。 */
    public static Size parse(byte[] sps) {
        if (sps == null || sps.length < 4) return null;
        int nalStart;
        if (sps.length >= 4 && sps[0] == 0 && sps[1] == 0 && sps[2] == 0 && sps[3] == 1) nalStart = 4;
        else if (sps[0] == 0 && sps[1] == 0 && sps[2] == 1) nalStart = 3;
        else nalStart = 0;
        if (nalStart + 1 >= sps.length) return null;

        byte[] rbsp = unescape(sps, nalStart + 1, sps.length);
        BitReader r = new BitReader(rbsp, 0);
        try {
            int profileIdc = r.readBits(8);
            r.readBits(8);   // constraint flags + reserved
            r.readBits(8);   // level_idc
            r.readUe();      // seq_parameter_set_id
            int chromaFormatIdc = 1;
            int separateColorPlaneFlag = 0;
            switch (profileIdc) {
                case 100: case 110: case 122: case 244: case 44: case 83: case 86:
                case 118: case 128: case 138: case 139: case 134: case 135:
                    chromaFormatIdc = r.readUe();
                    if (chromaFormatIdc == 3) separateColorPlaneFlag = r.readBits(1);
                    r.readUe(); // bit_depth_luma_minus8
                    r.readUe(); // bit_depth_chroma_minus8
                    r.readBits(1); // qpprime_y_zero_transform_bypass_flag
                    if (r.readBits(1) == 1) { // seq_scaling_matrix_present_flag
                        int count = chromaFormatIdc != 3 ? 8 : 12;
                        for (int i = 0; i < count; i++) {
                            if (r.readBits(1) == 1) r.skipScalingList(i < 6 ? 16 : 64);
                        }
                    }
                    break;
                default:
                    break;
            }
            r.readUe(); // log2_max_frame_num_minus4
            int picOrderCntType = r.readUe();
            if (picOrderCntType == 0) {
                r.readUe();
            } else if (picOrderCntType == 1) {
                r.readBits(1);
                r.readSe();
                r.readSe();
                int n = r.readUe();
                for (int i = 0; i < n; i++) r.readSe();
            }
            r.readUe(); // max_num_ref_frames
            r.readBits(1); // gaps_in_frame_num_value_allowed_flag
            int picWidthInMbsMinus1 = r.readUe();
            int picHeightInMapUnitsMinus1 = r.readUe();
            int frameMbsOnlyFlag = r.readBits(1);
            if (frameMbsOnlyFlag == 0) r.readBits(1);
            r.readBits(1); // direct_8x8_inference_flag
            int cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
            if (r.readBits(1) == 1) {
                cropLeft = r.readUe();
                cropRight = r.readUe();
                cropTop = r.readUe();
                cropBottom = r.readUe();
            }
            int codedWidth = (picWidthInMbsMinus1 + 1) * 16;
            int codedHeight = (picHeightInMapUnitsMinus1 + 1) * 16 * (2 - frameMbsOnlyFlag);
            int chromaArrayType = separateColorPlaneFlag == 1 ? 0 : chromaFormatIdc;
            int subWidthC = chromaArrayType == 1 || chromaArrayType == 2 ? 2 : 1;
            int subHeightC = chromaArrayType == 1 ? 2 : 1;
            int cropUnitX = chromaArrayType == 0 ? 1 : subWidthC;
            int cropUnitY = chromaArrayType == 0 ? (2 - frameMbsOnlyFlag) : subHeightC * (2 - frameMbsOnlyFlag);
            int width = codedWidth - (cropLeft + cropRight) * cropUnitX;
            int height = codedHeight - (cropTop + cropBottom) * cropUnitY;
            if (!plausible(width, height)) return null;
            return new Size(width, height);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static boolean plausible(int w, int h) {
        return w >= 16 && h >= 16 && w <= 4096 && h <= 4096 && (w % 2 == 0) && (h % 2 == 0);
    }

    private static byte[] unescape(byte[] src, int from, int to) {
        byte[] out = new byte[to - from];
        int o = 0;
        for (int i = from; i < to; i++) {
            if (i + 2 < to && src[i] == 0 && src[i + 1] == 0 && src[i + 2] == 3) {
                out[o++] = 0;
                out[o++] = 0;
                i += 2;
            } else {
                out[o++] = src[i];
            }
        }
        byte[] trimmed = new byte[o];
        System.arraycopy(out, 0, trimmed, 0, o);
        return trimmed;
    }

    static final class BitReader {
        private final byte[] data;
        private int bytePos;
        private int bitPos = 7;

        BitReader(byte[] data, int offset) {
            this.data = data;
            this.bytePos = offset;
        }

        int readBit() {
            if (bytePos >= data.length) throw new IllegalStateException("RBSP underflow");
            int bit = (data[bytePos] >>> bitPos) & 1;
            if (--bitPos < 0) {
                bitPos = 7;
                bytePos++;
            }
            return bit;
        }

        int readBits(int n) {
            int result = 0;
            for (int i = 0; i < n; i++) result = (result << 1) | readBit();
            return result;
        }

        int readUe() {
            int zeros = 0;
            while (readBit() == 0) {
                if (++zeros > 31) throw new IllegalStateException("ue(v) overflow");
            }
            if (zeros == 0) return 0;
            return (1 << zeros) - 1 + readBits(zeros);
        }

        int readSe() {
            int k = readUe();
            if (k == 0) return 0;
            return k % 2 == 1 ? (k + 1) / 2 : -(k / 2);
        }

        void skipScalingList(int size) {
            int lastScale = 8;
            int nextScale = 8;
            for (int i = 0; i < size; i++) {
                if (nextScale != 0) {
                    int delta = readSe();
                    nextScale = (lastScale + delta + 256) % 256;
                }
                lastScale = nextScale == 0 ? lastScale : nextScale;
            }
        }
    }
}
