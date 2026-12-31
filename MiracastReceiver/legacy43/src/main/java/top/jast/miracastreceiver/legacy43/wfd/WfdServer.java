package top.jast.miracastreceiver.legacy43.wfd;

import top.jast.miracastreceiver.legacy43.util.Logs;
import top.jast.miracastreceiver.legacy43.util.NetUtil;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Wi-Fi Display 会话发起器（移植自上游 miracast/WfdServer.kt）。
 *
 * Source 才是 RTSP 监听方：本类在 P2P 网段里找出监听 7236 的 Source，把那条 socket 直接交给
 * {@link WfdSessionHandler}（Source 的监听队列只接受一次连接，不能"探测后关闭再连"）。
 */
public final class WfdServer {
    public interface Listener {
        void onConnectionRequested(String clientName, String address);

        void onConnectionEstablished(String sessionId);

        void onStreamStarted(int rtpPort);

        void onStreamStopped();
    }

    private static final String TAG = "WfdServer";
    private static final long SCAN_INTERVAL_MS = 3000L;
    private static final int CONNECT_TIMEOUT_MS = 400;
    private static final int SCAN_CHUNK = 32;
    private static final int MAX_CONNECTIONS = 8;

    private final String codecName;
    private final boolean allow1080p60;
    private final Listener listener;
    private volatile boolean running = false;
    private volatile long reconnectAfterMs = 0L;
    private final ConcurrentHashMap<String, Socket> connections = new ConcurrentHashMap<String, Socket>();
    private final ConcurrentHashMap<String, Long> retryAfter = new ConcurrentHashMap<String, Long>();
    private final Set<Integer> rtpPorts = new HashSet<Integer>();
    private Thread scanThread;
    private volatile RtpReceiver activeReceiver;
    private volatile WfdSessionHandler activeHandler;

    public WfdServer(String codecName, boolean allow1080p60, Listener listener) {
        this.codecName = codecName;
        this.allow1080p60 = allow1080p60;
        this.listener = listener;
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        scanThread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "wfd-scan");
        scanThread.setDaemon(true);
        scanThread.start();
        Logs.i(TAG, "WFD session starter running (dial source:7236)");
    }

    public synchronized void stop() {
        running = false;
        RtpReceiver r = activeReceiver;
        if (r != null) r.stop();
        for (Socket s : connections.values()) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        connections.clear();
        Thread t = scanThread;
        if (t != null) t.interrupt();
        Logs.i(TAG, "WFD session starter stopped");
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isStreaming() {
        RtpReceiver r = activeReceiver;
        return r != null && r.isRendering();
    }

    public String decoderName() {
        RtpReceiver r = activeReceiver;
        return r == null ? null : r.decoderName();
    }

    private void loop() {
        while (running) {
            try {
                if (android.os.SystemClock.elapsedRealtime() >= reconnectAfterMs) scanSources();
            } catch (Exception e) {
                if (running) Logs.e(TAG, "scan loop error", e);
            }
            try {
                Thread.sleep(SCAN_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void scanSources() {
        String prefix = NetUtil.p2pSubnetPrefix();
        if (prefix == null) return;
        for (int chunkStart = 2; chunkStart <= 254; chunkStart += SCAN_CHUNK) {
            if (!running || connections.size() >= MAX_CONNECTIONS) return;
            int chunkEnd = Math.min(chunkStart + SCAN_CHUNK, 255);
            for (int host = chunkStart; host < chunkEnd; host++) {
                final String ip = prefix + host;
                if (!running || connections.size() >= MAX_CONNECTIONS) return;
                if (connections.containsKey(ip)) continue;
                Long retry = retryAfter.get(ip);
                if (retry != null && android.os.SystemClock.elapsedRealtime() < retry) continue;
                Socket socket = tryConnect(ip);
                if (socket == null) continue;
                if (!running || connections.putIfAbsent(ip, socket) != null) {
                    try { socket.close(); } catch (Throwable ignored) {}
                    continue;
                }
                Logs.i(TAG, "connected to source at " + ip + ":7236");
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        runSession(ip);
                    }
                }, "wfd-session");
                t.setDaemon(true);
                t.start();
            }
        }
    }

    private Socket tryConnect(String ip) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(ip, 7236), CONNECT_TIMEOUT_MS);
            socket.setTcpNoDelay(true);
            return socket;
        } catch (Exception e) {
            try { socket.close(); } catch (Throwable ignored) {}
            return null;
        }
    }

    private void runSession(String ip) {
        Socket socket = connections.get(ip);
        if (socket == null) return;
        RtpReceiver receiver = null;
        WfdSessionHandler handler = null;
        final int sessionPort;
        synchronized (rtpPorts) {
            int p = 19000;
            while (!rtpPorts.add(p)) p += 2;
            sessionPort = p;
        }
        listener.onConnectionRequested("Miracast", ip);
        try {
            // RTP 接收必须先起来：M3 会把端口告诉 Source，M7 之后随时可能来包
            receiver = new RtpReceiver(sessionPort, codecName, new RtpReceiver.Listener() {
                @Override
                public void onVideoRecoveryRequested() {
                    WfdSessionHandler h = activeHandler;
                    if (h != null) h.requestKeyFrame();
                }

                @Override
                public void onError(String message) {
                    Logs.e(TAG, "RTP error: " + message);
                }
            });
            activeReceiver = receiver;
            receiver.start();
            handler = new WfdSessionHandler(socket, sessionPort, allow1080p60, new WfdSessionHandler.Listener() {
                @Override
                public void onSessionEstablished(String sessionId) {
                    listener.onConnectionEstablished(sessionId);
                }

                @Override
                public void onStreamStart(int rtpPort) {
                    listener.onStreamStarted(rtpPort);
                }

                @Override
                public void onStreamStop() {
                    listener.onStreamStopped();
                }
            });
            activeHandler = handler;
            handler.handleSession();
        } catch (Exception e) {
            Logs.w(TAG, "session failed: " + ip + " " + e);
        } finally {
            activeHandler = null;
            activeReceiver = null;
            if (receiver != null) receiver.stop();
            try { socket.close(); } catch (Throwable ignored) {}
            connections.remove(ip);
            retryAfter.put(ip, android.os.SystemClock.elapsedRealtime() + 5000L);
            synchronized (rtpPorts) {
                rtpPorts.remove(sessionPort);
            }
        }
    }
}
