package top.jast.miracastreceiver.legacy43.dlna;

import android.os.SystemClock;

import top.jast.miracastreceiver.legacy43.util.Logs;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * UPnP HTTP 服务器（移植自上游 dlna/UpnpHttpServer.kt）：
 * 设备描述、SCPD、SOAP 控制、GENA 事件订阅与 NOTIFY。
 */
public class UpnpHttpServer {
    private static final String TAG = "UPnP";
    private static final int MAX_BODY = 1024 * 1024;

    private final RendererState renderer;
    private final String deviceUuid;
    private volatile String deviceName;
    private final String localIp;
    private final int port;

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private ExecutorService clients;
    private volatile boolean running;

    private static final class Subscription {
        final URI callback;
        final String service;
        long expiresAt;
        long nextSequence = 0L;

        Subscription(URI callback, String service, long expiresAt) {
            this.callback = callback;
            this.service = service;
            this.expiresAt = expiresAt;
        }
    }

    private final Map<String, Subscription> subscriptions = new HashMap<String, Subscription>();

    public UpnpHttpServer(RendererState renderer, String deviceUuid, String deviceName, String localIp, int port) {
        this.renderer = renderer;
        this.deviceUuid = deviceUuid;
        this.deviceName = deviceName;
        this.localIp = localIp;
        this.port = port;
    }

    public synchronized boolean start() {
        if (running) return true;
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(port));
            running = true;
            clients = Executors.newCachedThreadPool(new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "upnp-client");
                    t.setDaemon(true);
                    return t;
                }
            });
            acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop();
                }
            }, "upnp-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Logs.i(TAG, "UPnP HTTP server started on port " + port);
            return true;
        } catch (IOException e) {
            Logs.e(TAG, "UPnP HTTP server failed to bind port " + port, e);
            running = false;
            serverSocket = null;
            return false;
        }
    }

    public int getPort() {
        return port;
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        synchronized (subscriptions) {
            subscriptions.clear();
        }
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (clients != null) {
            clients.shutdownNow();
            clients = null;
        }
        Logs.i(TAG, "UPnP HTTP server stopped");
    }

    public boolean isRunning() {
        return running;
    }

    public void updateDisplayName(String value) {
        deviceName = value;
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = serverSocket;
            if (ss == null || ss.isClosed()) break;
            try {
                final Socket client = ss.accept();
                ExecutorService c = clients;
                if (c != null) {
                    c.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(client);
                        }
                    });
                } else {
                    client.close();
                }
            } catch (IOException e) {
                if (running) Logs.w(TAG, "accept: " + e);
            }
        }
    }

    private static final class Request {
        String method;
        String path;
        TreeMap<String, String> headers = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        String body = "";
    }

    private Request readRequest(Socket socket) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), "ISO-8859-1"));
        Request req = new Request();
        String requestLine = reader.readLine();
        if (requestLine == null) return null;
        String[] parts = requestLine.split(" ");
        if (parts.length < 2) return null;
        req.method = parts[0];
        req.path = parts[1];
        String line;
        while ((line = reader.readLine()) != null) {
            if (line.length() == 0) break;
            int idx = line.indexOf(':');
            if (idx > 0) {
                req.headers.put(line.substring(0, idx).trim(), line.substring(idx + 1).trim());
            }
        }
        int contentLength = 0;
        try {
            String cl = req.headers.get("Content-Length");
            if (cl != null) contentLength = Integer.parseInt(cl.trim());
        } catch (NumberFormatException ignored) {
        }
        if (contentLength > 0) {
            int n = Math.min(contentLength, MAX_BODY);
            char[] buf = new char[n];
            int read = 0;
            while (read < n) {
                int r = reader.read(buf, read, n - read);
                if (r < 0) break;
                read += r;
            }
            // 按字节读出再按 UTF-8 解码：读流用 ISO-8859-1 只是为了让 BufferedReader 按字节处理头部
            byte[] raw = new byte[read];
            for (int i = 0; i < read; i++) raw[i] = (byte) buf[i];
            req.body = new String(raw, "UTF-8");
        }
        return req;
    }

    private void handleClient(Socket socket) {
        try {
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(15000);
            Request req;
            try {
                req = readRequest(socket);
            } catch (IOException e) {
                return;
            }
            if (req == null) return;
            String path = req.path;
            int q = path.indexOf('?');
            if (q >= 0) path = path.substring(0, q);
            Logs.d(TAG, req.method + " " + req.path + " from " + socket.getInetAddress().getHostAddress());
            OutputStream out = socket.getOutputStream();
            if ("GET".equals(req.method)) {
                if ("/device.xml".equals(path)) sendXml(out, DlnaXml.deviceDescription(deviceUuid, deviceName, "http://" + localIp + ":" + port));
                else if ("/service/ConnectionManager.xml".equals(path)) sendXml(out, DlnaXml.connectionManagerScpd());
                else if ("/service/AVTransport.xml".equals(path)) sendXml(out, DlnaXml.avTransportScpd());
                else if ("/service/RenderingControl.xml".equals(path)) sendXml(out, DlnaXml.renderingControlScpd());
                else sendNotFound(out);
            } else if ("POST".equals(req.method)) {
                if ("/control/AVTransport".equals(path)) handleAvTransport(out, req);
                else if ("/control/RenderingControl".equals(path)) handleRenderingControl(out, req);
                else if ("/control/ConnectionManager".equals(path)) handleConnectionManager(out, req);
                else sendNotFound(out);
            } else if ("SUBSCRIBE".equals(req.method) || "UNSUBSCRIBE".equals(req.method)) {
                if (path.startsWith("/event/")) {
                    handleSubscription(socket, req, path.substring(path.lastIndexOf('/') + 1));
                    return;
                }
                sendNotFound(out);
            } else if ("NOTIFY".equals(req.method)) {
                // 控制器发来的（非标准）NOTIFY，直接确认
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".getBytes("ISO-8859-1"));
                out.flush();
            } else {
                sendNotFound(out);
            }
            out.flush();
        } catch (Throwable t) {
            Logs.w(TAG, "client error", t);
        } finally {
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    // ─── 控制动作 ────────────────────────────────────────────────────────────

    private void handleAvTransport(OutputStream out, Request req) throws IOException {
        String action = SoapParser.extractAction(req.headers.get("SOAPAction"));
        Logs.i(TAG, "AVTransport action: " + action);
        String body = req.body;
        String response;
        boolean notify = false;
        if ("SetAVTransportURI".equals(action)) {
            String uri = SoapParser.extractTagValue(body, "CurrentURI");
            String metadata = SoapParser.extractTagValue(body, "CurrentURIMetaData");
            if (uri.length() == 0) {
                String[] fallbacks = new String[] { "URI", "Url", "MediaUri", "CurrentUri" };
                for (String tag : fallbacks) {
                    String v = SoapParser.extractTagValue(body, tag);
                    if (v.length() > 0) {
                        uri = v;
                        break;
                    }
                }
            }
            renderer.setAVTransportURI(uri, metadata);
            response = soapResponse(action, "", "AVTransport");
            notify = true;
        } else if ("SetNextAVTransportURI".equals(action)) {
            response = soapResponse(action, "", "AVTransport");
        } else if ("Play".equals(action)) {
            String speed = extractSpeed(body);
            if (speed.length() > 0) Logs.i(TAG, "Play speed=" + speed);
            renderer.play();
            response = soapResponse(action, "", "AVTransport");
            notify = true;
        } else if ("Pause".equals(action)) {
            renderer.pause();
            response = soapResponse(action, "", "AVTransport");
            notify = true;
        } else if ("Stop".equals(action)) {
            renderer.stop();
            response = soapResponse(action, "", "AVTransport");
            notify = true;
        } else if ("Seek".equals(action)) {
            renderer.seek(SoapParser.extractTagValue(body, "Target"));
            response = soapResponse(action, "", "AVTransport");
            notify = true;
        } else if ("GetTransportInfo".equals(action)) {
            String content = "<CurrentTransportState>" + renderer.getTransport().name() + "</CurrentTransportState>"
                + "<CurrentTransportStatus>OK</CurrentTransportStatus><CurrentSpeed>1</CurrentSpeed>";
            response = soapResponse(action, content, "AVTransport");
        } else if ("GetPositionInfo".equals(action)) {
            String uri = renderer.getUri();
            String content = "<Track>" + (uri.length() == 0 ? 0 : 1) + "</Track>"
                + "<TrackDuration>" + SoapParser.formatTime(renderer.getDuration()) + "</TrackDuration>"
                + "<TrackMetaData>" + SoapParser.escapeXml(renderer.getMetadata()) + "</TrackMetaData>"
                + "<TrackURI>" + SoapParser.escapeXml(uri) + "</TrackURI>"
                + "<RelTime>" + SoapParser.formatTime(renderer.getPosition()) + "</RelTime>"
                + "<AbsTime>" + SoapParser.formatTime(renderer.getPosition()) + "</AbsTime>"
                + "<RelCount>2147483647</RelCount><AbsCount>2147483647</AbsCount>";
            response = soapResponse(action, content, "AVTransport");
        } else if ("GetMediaInfo".equals(action)) {
            String uri = renderer.getUri();
            String content = "<NrTracks>" + (uri.length() == 0 ? 0 : 1) + "</NrTracks>"
                + "<MediaDuration>" + SoapParser.formatTime(renderer.getDuration()) + "</MediaDuration>"
                + "<CurrentURI>" + SoapParser.escapeXml(uri) + "</CurrentURI>"
                + "<CurrentURIMetaData>" + SoapParser.escapeXml(renderer.getMetadata()) + "</CurrentURIMetaData>"
                + "<NextURI></NextURI><NextURIMetaData></NextURIMetaData>"
                + "<PlayMedium>NETWORK</PlayMedium><RecordMedium>NOT_IMPLEMENTED</RecordMedium>"
                + "<WriteStatus>NOT_IMPLEMENTED</WriteStatus>";
            response = soapResponse(action, content, "AVTransport");
        } else if ("GetCurrentTransportActions".equals(action)) {
            String actions = renderer.getUri().length() == 0 ? "" : "Play,Pause,Stop,Seek";
            response = soapResponse(action, "<Actions>" + actions + "</Actions>", "AVTransport");
        } else if ("GetTransportSettings".equals(action)) {
            response = soapResponse(action, "<PlayMode>NORMAL</PlayMode><RecQualityMode>NOT_IMPLEMENTED</RecQualityMode>", "AVTransport");
        } else if ("X_GetFeatureList".equals(action)) {
            response = soapResponse(action, "<FeatureList></FeatureList>", "AVTransport");
        } else if (action.startsWith("X_Set") || "SetRate".equals(action) || "SetSpeed".equals(action)) {
            // 倍速扩展：本机按 1.0 播放，仅确认
            response = soapResponse(action, "", "AVTransport");
        } else {
            response = soapFault("401", "Invalid Action");
        }
        sendSoap(out, response);
        if (notify) notifyAvTransportChanged();
    }

    private void handleRenderingControl(OutputStream out, Request req) throws IOException {
        String action = SoapParser.extractAction(req.headers.get("SOAPAction"));
        Logs.i(TAG, "RenderingControl action: " + action);
        String body = req.body;
        String response;
        if ("GetVolume".equals(action)) {
            response = soapResponse(action, "<CurrentVolume>" + renderer.getVolume() + "</CurrentVolume>", "RenderingControl");
        } else if ("SetVolume".equals(action)) {
            int v = 50;
            try {
                v = Integer.parseInt(SoapParser.extractTagValue(body, "DesiredVolume").trim());
            } catch (NumberFormatException ignored) {
            }
            renderer.setVolume(v);
            response = soapResponse(action, "", "RenderingControl");
        } else if ("GetMute".equals(action)) {
            response = soapResponse(action, "<CurrentMute>" + (renderer.isMuted() ? 1 : 0) + "</CurrentMute>", "RenderingControl");
        } else if ("SetMute".equals(action)) {
            renderer.setMute("1".equals(SoapParser.extractTagValue(body, "DesiredMute").trim()));
            response = soapResponse(action, "", "RenderingControl");
        } else {
            response = soapFault("401", "Invalid Action");
        }
        sendSoap(out, response);
    }

    private void handleConnectionManager(OutputStream out, Request req) throws IOException {
        String action = SoapParser.extractAction(req.headers.get("SOAPAction"));
        Logs.i(TAG, "ConnectionManager action: " + action);
        String response;
        if ("GetProtocolInfo".equals(action)) {
            String sink = "http-get:*:video/mp4:*,http-get:*:video/mpeg:*,http-get:*:video/mpegts:*,http-get:*:video/x-matroska:*,"
                + "http-get:*:video/x-msvideo:*,http-get:*:video/quicktime:*,http-get:*:video/3gpp:*,"
                + "http-get:*:audio/mpeg:*,http-get:*:audio/mp4:*,http-get:*:audio/x-flac:*,http-get:*:audio/wav:*,"
                + "http-get:*:audio/L16:*,http-get:*:image/jpeg:*,http-get:*:image/png:*,http-get:*:video/*:*,http-get:*:audio/*:*,http-get:*:image/*:*";
            response = soapResponse(action, "<Source></Source><Sink>" + sink + "</Sink>", "ConnectionManager");
        } else if ("GetCurrentConnectionIDs".equals(action)) {
            response = soapResponse(action, "<ConnectionIDs>0</ConnectionIDs>", "ConnectionManager");
        } else if ("GetCurrentConnectionInfo".equals(action)) {
            String content = "<RcsID>0</RcsID><AVTransportID>0</AVTransportID><ProtocolInfo></ProtocolInfo>"
                + "<PeerConnectionManager></PeerConnectionManager><PeerConnectionID>-1</PeerConnectionID>"
                + "<Direction>Input</Direction><Status>OK</Status>";
            response = soapResponse(action, content, "ConnectionManager");
        } else {
            response = soapFault("401", "Invalid Action");
        }
        sendSoap(out, response);
    }

    // ─── GENA 事件 ───────────────────────────────────────────────────────────

    private void handleSubscription(Socket socket, Request req, String service) throws IOException {
        String peer = socket.getInetAddress().getHostAddress();
        String sid = req.headers.get("SID");
        String callbackHeader = req.headers.get("CALLBACK");
        URI callback = null;
        if (callbackHeader != null) {
            Matcher m = Pattern.compile("<([^>]+)>").matcher(callbackHeader);
            while (m.find()) {
                try {
                    URI u = new URI(m.group(1));
                    if ("http".equals(u.getScheme()) && peer.equals(u.getHost()) && u.getUserInfo() == null) {
                        callback = u;
                        break;
                    }
                } catch (Exception ignored) {
                }
            }
        }
        long timeout = 1800L;
        String timeoutHeader = req.headers.get("TIMEOUT");
        if (timeoutHeader != null) {
            int dash = timeoutHeader.indexOf('-');
            try {
                timeout = Math.max(1, Math.min(1800, Long.parseLong(timeoutHeader.substring(dash + 1).trim())));
            } catch (Exception ignored) {
            }
        }
        long now = SystemClock.elapsedRealtime();
        long expiresAt = now + timeout * 1000L;
        String activeSid;
        boolean isNew = false;
        synchronized (subscriptions) {
            List<String> expired = new ArrayList<String>();
            for (Map.Entry<String, Subscription> e : subscriptions.entrySet()) {
                if (e.getValue().expiresAt <= now) expired.add(e.getKey());
            }
            for (String k : expired) subscriptions.remove(k);
            Subscription existing = sid == null ? null : subscriptions.get(sid);
            if (existing != null && !(peer.equals(existing.callback.getHost()) && existing.service.equals(service))) {
                existing = null;
            }
            if ("UNSUBSCRIBE".equals(req.method)) {
                activeSid = existing != null ? sid : null;
                if (activeSid != null) subscriptions.remove(sid);
            } else if (existing != null) {
                existing.expiresAt = expiresAt;
                activeSid = sid;
            } else if (sid == null && callback != null && "upnp:event".equalsIgnoreCase(req.headers.get("NT"))
                && subscriptions.size() < 128) {
                activeSid = "uuid:" + UUID.randomUUID();
                subscriptions.put(activeSid, new Subscription(callback, service, expiresAt));
                isNew = true;
            } else {
                activeSid = null;
            }
        }
        StringBuilder resp = new StringBuilder();
        if (activeSid == null) {
            resp.append("HTTP/1.1 412 Precondition Failed\r\n");
        } else if ("UNSUBSCRIBE".equals(req.method)) {
            resp.append("HTTP/1.1 200 OK\r\n");
        } else {
            resp.append("HTTP/1.1 200 OK\r\nSID: ").append(activeSid).append("\r\nTIMEOUT: Second-").append(timeout).append("\r\n");
        }
        resp.append("Content-Length: 0\r\nConnection: close\r\n\r\n");
        OutputStream out = socket.getOutputStream();
        out.write(resp.toString().getBytes("ISO-8859-1"));
        out.flush();
        if (isNew) {
            Subscription sub;
            synchronized (subscriptions) {
                sub = subscriptions.get(activeSid);
            }
            if (sub != null) sendEvent(activeSid, sub);
        }
    }

    private void notifyAvTransportChanged() {
        List<String> sids = new ArrayList<String>();
        synchronized (subscriptions) {
            long now = SystemClock.elapsedRealtime();
            for (Map.Entry<String, Subscription> e : subscriptions.entrySet()) {
                if ("AVTransport".equals(e.getValue().service) && e.getValue().expiresAt > now) sids.add(e.getKey());
            }
        }
        for (final String sid : sids) {
            ExecutorService c = clients;
            if (c == null) continue;
            c.execute(new Runnable() {
                @Override
                public void run() {
                    Subscription sub;
                    synchronized (subscriptions) {
                        sub = subscriptions.get(sid);
                    }
                    // 只对已完成初始事件（nextSequence != 0）的订阅发送状态变化
                    if (sub != null && sub.nextSequence != 0L) sendEvent(sid, sub);
                }
            });
        }
    }

    private void sendEvent(String sid, Subscription sub) {
        synchronized (sub) {
            URI callback = sub.callback;
            long sequence = sub.nextSequence;
            sub.nextSequence = sequence == 0xFFFFFFFFL ? 1L : sequence + 1;
            String lastChange;
            if ("AVTransport".equals(sub.service)) {
                String uri = SoapParser.escapeXml(SoapParser.escapeXml(renderer.getUri()));
                String metadata = SoapParser.escapeXml(SoapParser.escapeXml(renderer.getMetadata()));
                int tracks = renderer.getUri().length() == 0 ? 0 : 1;
                String actions = renderer.getUri().length() == 0 ? "" : "Play,Pause,Stop,Seek";
                lastChange = "&lt;Event xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/AVT/&quot;&gt;"
                    + "&lt;InstanceID val=&quot;0&quot;&gt;"
                    + "&lt;TransportState val=&quot;" + renderer.getTransport().name() + "&quot;/&gt;"
                    + "&lt;TransportStatus val=&quot;OK&quot;/&gt;"
                    + "&lt;AVTransportURI val=&quot;" + uri + "&quot;/&gt;"
                    + "&lt;AVTransportURIMetaData val=&quot;" + metadata + "&quot;/&gt;"
                    + "&lt;CurrentTrackURI val=&quot;" + uri + "&quot;/&gt;"
                    + "&lt;CurrentTrackMetaData val=&quot;" + metadata + "&quot;/&gt;"
                    + "&lt;NumberOfTracks val=&quot;" + tracks + "&quot;/&gt;"
                    + "&lt;CurrentTrack val=&quot;" + tracks + "&quot;/&gt;"
                    + "&lt;CurrentTrackDuration val=&quot;" + SoapParser.formatTime(renderer.getDuration()) + "&quot;/&gt;"
                    + "&lt;CurrentTransportActions val=&quot;" + actions + "&quot;/&gt;"
                    + "&lt;/InstanceID&gt;&lt;/Event&gt;";
            } else {
                lastChange = "&lt;Event xmlns=&quot;urn:schemas-upnp-org:metadata-1-0/RCS/&quot;&gt;"
                    + "&lt;InstanceID val=&quot;0&quot;&gt;"
                    + "&lt;Volume channel=&quot;Master&quot; val=&quot;" + renderer.getVolume() + "&quot;/&gt;"
                    + "&lt;Mute channel=&quot;Master&quot; val=&quot;" + (renderer.isMuted() ? 1 : 0) + "&quot;/&gt;"
                    + "&lt;/InstanceID&gt;&lt;/Event&gt;";
            }
            String body = "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\"><e:property><LastChange>"
                + lastChange + "</LastChange></e:property></e:propertyset>";
            try {
                byte[] payload = body.getBytes("UTF-8");
                String path = callback.getRawPath() == null || callback.getRawPath().length() == 0 ? "/" : callback.getRawPath();
                if (callback.getRawQuery() != null) path += "?" + callback.getRawQuery();
                int port = callback.getPort() == -1 ? 80 : callback.getPort();
                String headers = "NOTIFY " + path + " HTTP/1.1\r\nHOST: " + callback.getHost() + ":" + port + "\r\n"
                    + "CONTENT-TYPE: text/xml; charset=\"utf-8\"\r\nNT: upnp:event\r\nNTS: upnp:propchange\r\n"
                    + "SID: " + sid + "\r\nSEQ: " + sequence + "\r\nCONTENT-LENGTH: " + payload.length + "\r\nConnection: close\r\n\r\n";
                Socket s = new Socket();
                try {
                    s.connect(new InetSocketAddress(callback.getHost(), port), 2000);
                    s.setSoTimeout(2000);
                    OutputStream os = s.getOutputStream();
                    os.write(headers.getBytes("ISO-8859-1"));
                    os.write(payload);
                    os.flush();
                    BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream(), "ISO-8859-1"));
                    String status = r.readLine();
                    Logs.d(TAG, sub.service + " event seq=" + sequence + " -> " + status);
                } finally {
                    s.close();
                }
            } catch (IOException e) {
                Logs.d(TAG, sub.service + " event failed: " + e);
            }
        }
    }

    // ─── 响应构造 ────────────────────────────────────────────────────────────

    private static String extractSpeed(String body) {
        String[] tags = new String[] { "Speed", "DesiredSpeed", "Rate", "DesiredRate", "PlaybackSpeed", "TransportPlaySpeed", "CurrentSpeed" };
        for (String tag : tags) {
            String v = SoapParser.extractTagValue(body, tag);
            if (v.length() > 0) return normalizeSpeed(v);
        }
        Matcher m = Pattern.compile("(?i)([0-9]+(?:\\.[0-9]+)?)\\s*x").matcher(body);
        if (m.find()) return normalizeSpeed(m.group(1));
        return "";
    }

    private static String normalizeSpeed(String v) {
        String s = v.trim();
        if (s.endsWith("x") || s.endsWith("X")) s = s.substring(0, s.length() - 1);
        try {
            float f = Float.parseFloat(s);
            if (f < 0.25f) f = 0.25f;
            if (f > 4f) f = 4f;
            if (f == 1f) return "1";
            return String.format(Locale.US, "%s", f);
        } catch (NumberFormatException e) {
            return "";
        }
    }

    static String soapResponse(String action, String content, String service) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
            + "<s:Body><u:" + action + "Response xmlns:u=\"urn:schemas-upnp-org:service:" + service + ":1\">" + content
            + "</u:" + action + "Response></s:Body></s:Envelope>";
    }

    static String soapFault(String code, String description) {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n"
            + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
            + "<s:Body><s:Fault><faultcode>s:Client</faultcode><faultstring>UPnPError</faultstring><detail>"
            + "<UPnPError xmlns=\"urn:schemas-upnp-org:control-1-0\"><errorCode>" + code + "</errorCode><errorDescription>"
            + description + "</errorDescription></UPnPError></detail></s:Fault></s:Body></s:Envelope>";
    }

    private void sendXml(OutputStream out, String xml) throws IOException {
        byte[] data = xml.getBytes("UTF-8");
        String header = "HTTP/1.1 200 OK\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nContent-Length: "
            + data.length + "\r\nConnection: close\r\n\r\n";
        out.write(header.getBytes("ISO-8859-1"));
        out.write(data);
    }

    private void sendSoap(OutputStream out, String xml) throws IOException {
        byte[] data = xml.getBytes("UTF-8");
        String header = "HTTP/1.1 200 OK\r\nContent-Type: text/xml; charset=\"utf-8\"\r\nEXT:\r\nServer: "
            + "Android/4.3 UPnP/1.0 MiracastReceiver-legacy43/0.1\r\nContent-Length: "
            + data.length + "\r\nConnection: close\r\n\r\n";
        out.write(header.getBytes("ISO-8859-1"));
        out.write(data);
    }

    private void sendNotFound(OutputStream out) throws IOException {
        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes("ISO-8859-1"));
        out.flush();
    }

}
