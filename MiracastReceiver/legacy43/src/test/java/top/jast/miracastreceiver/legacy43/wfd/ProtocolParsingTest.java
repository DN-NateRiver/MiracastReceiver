package top.jast.miracastreceiver.legacy43.wfd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotNull;

import org.junit.Test;

import top.jast.miracastreceiver.legacy43.dlna.SoapParser;
import top.jast.miracastreceiver.legacy43.dlna.SsdpServer;

/** 协议层纯 JVM 单元测试：SOAP / SSDP / RTP 头 / SPS / RTSP 头解析。 */
public class ProtocolParsingTest {

    @Test
    public void soapActionAndTags() {
        assertEquals("SetAVTransportURI",
            SoapParser.extractAction("\"urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI\""));
        String body = "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\"><s:Body>"
            + "<u:SetAVTransportURI xmlns:u=\"urn:schemas-upnp-org:service:AVTransport:1\">"
            + "<InstanceID>0</InstanceID><CurrentURI>http://192.168.1.10/a.mp4?x=1&amp;y=2</CurrentURI>"
            + "<CurrentURIMetaData>&lt;DIDL-Lite/&gt;</CurrentURIMetaData></u:SetAVTransportURI></s:Body></s:Envelope>";
        assertEquals("http://192.168.1.10/a.mp4?x=1&y=2", SoapParser.decodeXmlEntities(SoapParser.extractTagValue(body, "CurrentURI")));
        // 元数据保持原始转义形式（与上游一致，响应时原样回传）
        assertEquals("&lt;DIDL-Lite/&gt;", SoapParser.extractTagValue(body, "CurrentURIMetaData"));
        String cdata = "<CurrentURI><![CDATA[http://host/v.m3u8]]></CurrentURI>";
        assertEquals("http://host/v.m3u8", SoapParser.extractTagValue(cdata, "CurrentURI"));
        assertEquals("", SoapParser.extractTagValue(body, "NoSuchTag"));
    }

    @Test
    public void timeFormatting() {
        assertEquals("01:01:05", SoapParser.formatTime(3665000L));
        assertEquals("00:00:00", SoapParser.formatTime(-5L));
        assertEquals(3665123L, SoapParser.parseTimeToMs("01:01:05.123"));
        assertEquals(0L, SoapParser.parseTimeToMs("bogus"));
    }

    @Test
    public void ssdpSearchTargetParsing() {
        String msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n"
            + "MX: 3\r\nST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";
        assertEquals("urn:schemas-upnp-org:device:MediaRenderer:1", SsdpServer.extractSearchTarget(msg));
        String lfOnly = "M-SEARCH * HTTP/1.1\nHOST: 239.255.255.250:1900\nst: ssdp:all\n\n";
        assertEquals("ssdp:all", SsdpServer.extractSearchTarget(lfOnly));
        assertNull(SsdpServer.extractSearchTarget("M-SEARCH * HTTP/1.1\r\nHOST: x\r\n\r\n"));
    }

    @Test
    public void rtpHeaderLength() {
        byte[] basic = new byte[20];
        basic[0] = (byte) 0x80;
        assertEquals(12, RtpReceiver.rtpHeaderLength(basic, basic.length));
        byte[] csrc = new byte[24];
        csrc[0] = (byte) 0x82; // 2 CSRC
        assertEquals(20, RtpReceiver.rtpHeaderLength(csrc, csrc.length));
        byte[] ext = new byte[24];
        ext[0] = (byte) 0x90; // extension bit
        ext[14] = 0; ext[15] = 1; // 1 extension word
        assertEquals(20, RtpReceiver.rtpHeaderLength(ext, ext.length));
        byte[] bad = new byte[8];
        bad[0] = (byte) 0x80;
        assertEquals(-1, RtpReceiver.rtpHeaderLength(bad, bad.length));
        assertEquals(-1, RtpReceiver.rtpHeaderLength(new byte[20], 20)); // version 0
    }

    @Test
    public void rtspHeaderExtraction() {
        String msg = "RTSP/1.0 200 OK\r\nCSeq: 4\r\nSession: ABC123;timeout=30\r\n\r\n";
        assertEquals("4", WfdSessionHandler.header(msg, "CSeq"));
        assertEquals("ABC123;timeout=30", WfdSessionHandler.header(msg, "session"));
        assertNull(WfdSessionHandler.header(msg, "Transport"));
    }

    /** 构造 Baseline SPS：1920x1088 编码尺寸 + 底部裁 4 个单位（×2 = 8 行）→ 1920x1080。 */
    @Test
    public void spsResolutionWithCropping() {
        BitWriter w = new BitWriter();
        w.bits(66, 8);   // profile_idc baseline
        w.bits(0xE0, 8); // constraint flags
        w.bits(30, 8);   // level 3.0
        w.ue(0);         // sps id
        w.ue(0);         // log2_max_frame_num_minus4
        w.ue(0);         // pic_order_cnt_type
        w.ue(0);         // log2_max_pic_order_cnt_lsb_minus4
        w.ue(1);         // max_num_ref_frames
        w.bits(0, 1);    // gaps flag
        w.ue(119);       // 1920 / 16 - 1
        w.ue(67);        // 1088 / 16 - 1
        w.bits(1, 1);    // frame_mbs_only_flag
        w.bits(1, 1);    // direct_8x8_inference_flag
        w.bits(1, 1);    // frame_cropping_flag
        w.ue(0); w.ue(0); w.ue(0); w.ue(4); // crop bottom = 4 → 8 rows
        w.bits(1, 1);    // rbsp_stop_one_bit
        byte[] rbsp = w.toByteArray();
        byte[] sps = new byte[5 + rbsp.length];
        sps[2] = 0; sps[3] = 1; sps[4] = 0x67;
        System.arraycopy(rbsp, 0, sps, 5, rbsp.length);
        SpsParser.Size size = SpsParser.parse(sps);
        assertNotNull(size);
        assertEquals(1920, size.width);
        assertEquals(1080, size.height);
    }

    private static final class BitWriter {
        private final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        private int current;
        private int bitsFilled;

        void bits(int value, int n) {
            for (int i = n - 1; i >= 0; i--) {
                current = (current << 1) | ((value >>> i) & 1);
                bitsFilled++;
                if (bitsFilled == 8) {
                    out.write(current);
                    current = 0;
                    bitsFilled = 0;
                }
            }
        }

        void ue(int v) {
            int vPlus = v + 1;
            int len = 32 - Integer.numberOfLeadingZeros(vPlus);
            bits(0, len - 1);
            bits(vPlus, len);
        }

        byte[] toByteArray() {
            while (bitsFilled != 0) bits(0, 1);
            return out.toByteArray();
        }
    }
}
