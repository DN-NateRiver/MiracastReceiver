package top.jast.miracastreceiver.legacy43.wfd;

import top.jast.miracastreceiver.legacy43.util.Logs;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.Charset;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Wi-Fi Display RTSP 会话（Sink 侧，移植自上游 miracast/WfdSessionHandler.kt）。
 *
 * WFD 里 **Source 是 RTSP 监听方**，Sink 主动连到 Source 的 7236 端口，之后双方在同一条 TCP 上互为客户端 / 服务端：
 * <pre>
 * M1  Source → Sink   OPTIONS         本类回 200 + Public
 * M2  Sink   → Source OPTIONS         本类主动发
 * M3  Source → Sink   GET_PARAMETER   本类回能力集（必须含 wfd_client_rtp_ports）
 * M4  Source → Sink   SET_PARAMETER   选定格式 + presentation URL
 * M5  Source → Sink   SET_PARAMETER   wfd_trigger_method: SETUP
 * M6  Sink   → Source SETUP           本类主动发，带 client_port
 * M7  Sink   → Source PLAY            本类主动发，之后 RTP 开始流入
 * </pre>
 */
final class WfdSessionHandler {
    interface Listener {
        void onSessionEstablished(String sessionId);

        void onStreamStart(int rtpPort);

        void onStreamStop();
    }

    private static final String TAG = "WFD";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String AUDIO_CODECS = "AAC 00000001 00";

    private final Socket socket;
    private final int rtpPort;
    private final Listener listener;
    private final boolean allow1080p60;
    private final InputStream input;
    private final OutputStream output;
    private final Object sendLock = new Object();
    private final AtomicInteger outCseq = new AtomicInteger();

    private volatile String sessionId = "";
    private String presentationUrl = "";
    private volatile boolean playing = false;
    private boolean playRequested = false;
    private volatile boolean closed = false;
    private long lastIdrRequestMs = -1000L;
    private volatile int idrRequestCseq = -1;
    private volatile boolean idrUnsupported = false;

    WfdSessionHandler(Socket socket, int rtpPort, boolean allow1080p60, Listener listener) throws IOException {
        this.socket = socket;
        this.rtpPort = rtpPort;
        this.listener = listener;
        this.allow1080p60 = allow1080p60;
        this.input = socket.getInputStream();
        this.output = socket.getOutputStream();
    }

    /** 阻塞直到会话结束。 */
    void handleSession() {
        try {
            Logs.i(TAG, "session started with source " + socket.getInetAddress().getHostAddress());
            while (!closed && !socket.isClosed()) {
                String msg = readMessage();
                if (msg == null) break;
                if (msg.startsWith("RTSP/1.0")) handleResponse(msg);
                else handleRequest(msg);
            }
        } catch (Exception e) {
            if (!closed) Logs.e(TAG, "session error", e);
        } finally {
            Logs.i(TAG, "session ended");
            playing = false;
            listener.onStreamStop();
            close();
        }
    }

    private String readMessage() throws IOException {
        // 握手阶段 Source 可能不关 TCP，不能永久占住会话线程
        socket.setSoTimeout(sessionId.length() == 0 ? 15000 : 90000);
        StringBuilder buf = new StringBuilder();
        byte[] one = new byte[1];
        while (!endsWithHeader(buf)) {
            int n = input.read(one);
            if (n <= 0) return null;
            buf.append((char) (one[0] & 0xFF));
            if (buf.length() > 64 * 1024) {
                Logs.w(TAG, "header too large, dropping session");
                return null;
            }
        }
        Matcher m = Pattern.compile("(?i)Content-Length:\\s*(\\d+)").matcher(buf);
        int contentLength = 0;
        if (m.find()) {
            try {
                contentLength = Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        if (contentLength > 0) {
            byte[] body = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = input.read(body, read, contentLength - read);
                if (n <= 0) return null;
                read += n;
            }
            buf.append(new String(body, UTF8));
        }
        String msg = buf.toString();
        Logs.d(TAG, ">> " + firstLine(msg));
        Logs.d(TAG, ">> full: " + msg.replace("\r\n", " | "));
        return msg;
    }

    private static boolean endsWithHeader(StringBuilder buf) {
        int len = buf.length();
        return len >= 4 && buf.charAt(len - 1) == '\n' && buf.charAt(len - 2) == '\r'
            && buf.charAt(len - 3) == '\n' && buf.charAt(len - 4) == '\r';
    }

    private void send(String msg) throws IOException {
        Logs.d(TAG, "<< " + firstLine(msg));
        Logs.d(TAG, "<< full: " + msg.replace("\r\n", " | "));
        synchronized (sendLock) {
            output.write(msg.getBytes(UTF8));
            output.flush();
        }
    }

    private void handleRequest(String msg) throws IOException {
        int sp = msg.indexOf(' ');
        String method = sp < 0 ? msg : msg.substring(0, sp);
        String cseq = header(msg, "CSeq");
        if (cseq == null) cseq = "0";

        if ("OPTIONS".equals(method)) {
            sendOk(cseq, "Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER\r\n");
            sendOptions();                                                   // M2
        } else if ("GET_PARAMETER".equals(method)) {
            Set<String> requested = requestedParams(msg);
            boolean wantsCaps = false;
            for (String p : requested) {
                if (p.startsWith("wfd") || "microsoft_custom_video_formats".equals(p)) wantsCaps = true;
            }
            if (wantsCaps) sendCapabilities(cseq, requested);                // M3
            else sendOk(cseq);                                               // keep-alive
        } else if ("SET_PARAMETER".equals(method)) {
            String url = param(msg, "wfd_presentation_URL");
            if (url != null) {
                int space = url.indexOf(' ');
                String first = space >= 0 ? url.substring(0, space) : url;
                if (first.startsWith("rtsp://")) {
                    presentationUrl = first;
                    Logs.i(TAG, "presentation URL = " + first);
                }
            }
            String selected = param(msg, "wfdx_video_formats");
            if (selected == null) selected = param(msg, "wfd_video_formats");
            if (selected != null) Logs.i(TAG, "source selected video format = " + selected);
            String audio = param(msg, "wfd_audio_codecs");
            if (audio != null) Logs.i(TAG, "source selected audio codec = " + audio);
            sendOk(cseq);
            if (msg.contains("wfd_trigger_method: SETUP")) sendSetup();       // M5 → M6
            else if (msg.contains("wfd_trigger_method: TEARDOWN")) close();
        } else if ("TEARDOWN".equals(method)) {
            sendOk(cseq);
            playing = false;
            listener.onStreamStop();
            close();
        } else {
            sendOk(cseq);
        }
    }

    private void handleResponse(String msg) throws IOException {
        String cseq = header(msg, "CSeq");
        if (cseq != null) {
            try {
                if (Integer.parseInt(cseq.trim()) == idrRequestCseq) {
                    Logs.i(TAG, "keyframe request response = " + firstLine(msg));
                    if (firstLine(msg).contains(" 4")) idrUnsupported = true;
                    return;
                }
            } catch (NumberFormatException ignored) {
            }
        }
        String session = header(msg, "Session");
        if (session != null) {
            int semi = session.indexOf(';');
            if (semi >= 0) session = session.substring(0, semi);
            session = session.trim();
        }
        if (session != null && session.length() > 0 && sessionId.length() == 0) {
            sessionId = session;
            Logs.i(TAG, "session id = " + sessionId);
            listener.onSessionEstablished(sessionId);
            sendPlay();                                                      // M7
        } else if (playRequested) {
            playing = true;
            playRequested = false;
            Logs.i(TAG, "PLAY acknowledged, RTP should start on " + rtpPort);
            listener.onStreamStart(rtpPort);
        }
    }

    private void sendOptions() throws IOException {
        send("OPTIONS * RTSP/1.0\r\nCSeq: " + outCseq.incrementAndGet() + "\r\nRequire: org.wfa.wfd1.0\r\n\r\n");
    }

    private void sendSetup() throws IOException {
        if (presentationUrl.length() == 0) {
            presentationUrl = "rtsp://" + socket.getInetAddress().getHostAddress() + "/wfd1.0/streamid=0";
        }
        send("SETUP " + presentationUrl + " RTSP/1.0\r\nCSeq: " + outCseq.incrementAndGet()
            + "\r\nTransport: RTP/AVP/UDP;unicast;client_port=" + rtpPort + "\r\n\r\n");
    }

    private void sendPlay() throws IOException {
        playRequested = true;
        send("PLAY " + presentationUrl + " RTSP/1.0\r\nCSeq: " + outCseq.incrementAndGet()
            + "\r\nSession: " + sessionId + "\r\n\r\n");
    }

    private void sendOk(String cseq) throws IOException {
        sendOk(cseq, "");
    }

    private void sendOk(String cseq, String extraHeaders) throws IOException {
        send("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n" + extraHeaders + "\r\n");
    }

    /** M3 能力响应：Source 问什么答什么；CEA 位图 bit5=720p30 bit6=720p60 bit7=1080p30 bit8=1080p60。 */
    private void sendCapabilities(String cseq, Set<String> requested) throws IOException {
        String cea = allow1080p60 ? "000001E0" : "000000E0";
        StringBuilder body = new StringBuilder();
        body.append("wfd_video_formats: 00 00 02 40 ").append(cea)
            .append(" 00000000 00000000 00 0000 0000 00 none none\r\n");
        if (requested.contains("microsoft_custom_video_formats")) {
            body.append("microsoft_custom_video_formats: none\r\n");
        }
        body.append("wfd_audio_codecs: ").append(AUDIO_CODECS).append(", LPCM 00000003 00\r\n");
        // 关键：告诉 Source 往哪个 UDP 端口发 RTP，缺了这项收不到画面
        body.append("wfd_client_rtp_ports: RTP/AVP/UDP;unicast ").append(rtpPort).append(" 0 mode=play\r\n");
        body.append("wfd_content_protection: none\r\n");
        body.append("wfd_display_edid: none\r\n");
        body.append("wfd_uibc_capability: none\r\n");
        body.append("wfd_connector_type: 05\r\n");
        byte[] bytes = body.toString().getBytes(UTF8);
        send("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nContent-Type: text/parameters\r\nContent-Length: "
            + bytes.length + "\r\n\r\n" + body);
    }

    private static Set<String> requestedParams(String msg) {
        Set<String> set = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
        int idx = msg.indexOf("\r\n\r\n");
        String body = idx >= 0 ? msg.substring(idx + 4) : "";
        String[] lines = body.split("\r?\n");
        for (String line : lines) {
            int c = line.indexOf(':');
            String name = (c >= 0 ? line.substring(0, c) : line).trim().toLowerCase(Locale.US);
            if (name.length() > 0) set.add(name);
        }
        return set;
    }

    static String header(String msg, String name) {
        Matcher m = Pattern.compile("(?im)^" + Pattern.quote(name) + ":\\s*(.+)$").matcher(msg);
        return m.find() ? m.group(1).trim() : null;
    }

    private static String param(String msg, String name) {
        return header(msg, name);
    }

    private static String firstLine(String msg) {
        int nl = msg.indexOf("\r\n");
        return nl >= 0 ? msg.substring(0, nl) : msg;
    }

    /** M13：向 Source 请求新的 IDR（对应 AOSP WifiDisplaySink::sendIDRFrameRequest）。 */
    void requestKeyFrame() {
        if (!playing || socket.isClosed() || sessionId.length() == 0 || idrUnsupported) return;
        long now = android.os.SystemClock.elapsedRealtime();
        if (now - lastIdrRequestMs < 1000L) return;
        lastIdrRequestMs = now;
        try {
            synchronized (sendLock) {
                idrRequestCseq = outCseq.incrementAndGet();
                String body = "wfd_idr_request\r\n";
                send("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\nCSeq: " + idrRequestCseq
                    + "\r\nSession: " + sessionId + "\r\nContent-Type: text/parameters\r\nContent-Length: "
                    + body.getBytes(UTF8).length + "\r\n\r\n" + body);
                Logs.i(TAG, "requested fresh video keyframe");
            }
        } catch (IOException e) {
            Logs.w(TAG, "keyframe request failed: " + e);
        }
    }

    void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException e) {
            Logs.w(TAG, "close: " + e);
        }
    }

    boolean isClosed() {
        return closed;
    }
}
