package top.jast.miracastreceiver.legacy43.wfd;

/** Annex B 码流里的 NAL 遍历（移植自上游 MiracastVideoRenderer.forEachNal）。 */
public final class NalUnits {
    public interface Visitor {
        /** [start, end) 为去掉起始码后的 NAL 数据区间。 */
        void visit(byte[] data, int start, int end);
    }

    private NalUnits() {}

    public static void forEachNal(byte[] data, int offset, int length, Visitor v) {
        int i = offset;
        int end = offset + length;
        int nalStart = -1;
        while (i + 3 <= end) {
            boolean sc3 = data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1;
            boolean sc4 = i + 4 <= end && data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1;
            if (sc3 || sc4) {
                if (nalStart >= 0) v.visit(data, nalStart, i);
                i += sc4 ? 4 : 3;
                nalStart = i;
            } else {
                i++;
            }
        }
        if (nalStart >= 0 && nalStart < end) v.visit(data, nalStart, end);
    }

    public static boolean containsIdr(byte[] data, int offset, int length) {
        final boolean[] found = new boolean[1];
        forEachNal(data, offset, length, new Visitor() {
            @Override
            public void visit(byte[] d, int start, int end) {
                if ((d[start] & 0x1F) == 5) found[0] = true;
            }
        });
        return found[0];
    }

    /** 取出第一个 SPS（type 7）与 PPS（type 8），带 4 字节起始码，可直接作为 csd。 */
    public static byte[] extractNal(byte[] data, int offset, int length, final int nalType) {
        final int[] range = new int[] { -1, -1 };
        forEachNal(data, offset, length, new Visitor() {
            @Override
            public void visit(byte[] d, int start, int end) {
                if (range[0] < 0 && (d[start] & 0x1F) == nalType) {
                    range[0] = start;
                    range[1] = end;
                }
            }
        });
        if (range[0] < 0) return null;
        byte[] out = new byte[4 + (range[1] - range[0])];
        out[2] = 0;
        out[3] = 1;
        System.arraycopy(data, range[0], out, 4, range[1] - range[0]);
        return out;
    }
}
