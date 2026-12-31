package top.jast.miracastreceiver.legacy43.dlna;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.SystemClock;

import top.jast.miracastreceiver.legacy43.util.Logs;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.text.SimpleDateFormat;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * SSDP 发现（移植自上游 dlna/SsdpServer.kt）。
 *
 * - 监听 239.255.255.250:1900，应答 M-SEARCH；启动 / 更名后发 NOTIFY ssdp:alive，退出前发 byebye。
 * - 需要 CHANGE_WIFI_MULTICAST_STATE 权限并持有 MulticastLock，否则很多电视收不到组播。
 */
public class SsdpServer {
    private static final String TAG = "SSDP";
    private static final String SSDP_ADDRESS = "239.255.255.250";
    private static final int SSDP_PORT = 1900;
    private static final String DEVICE_TYPE = "urn:schemas-upnp-org:device:MediaRenderer:1";
    private static final String SERVICE_TYPE_AV = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final String SERVICE_TYPE_RC = "urn:schemas-upnp-org:service:RenderingControl:1";
    private static final String SERVICE_TYPE_CM = "urn:schemas-upnp-org:service:ConnectionManager:1";

    private final Context context;
    private final String uuid;
    private final int httpPort;
    private volatile String localIp;
    private volatile String serverHeader = "Android/4.3 UPnP/1.0 MiracastReceiver-legacy43/0.1";

    private MulticastSocket socket;
    private WifiManager.MulticastLock multicastLock;
    private Thread receiveThread;
    private volatile boolean running;
    private ScheduledExecutorService scheduler;
    private final Random random = new Random();

    public SsdpServer(Context context, String uuid, String localIp, int httpPort) {
        this.context = context.getApplicationContext();
        this.uuid = uuid;
        this.localIp = localIp;
        this.httpPort = httpPort;
    }

    public void setLocalIp(String ip) {
        if (ip != null) localIp = ip;
    }

    public synchronized void start() {
        if (running) return;
        try {
            WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                multicastLock = wifi.createMulticastLock("legacy43-ssdp");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
            socket = new MulticastSocket(SSDP_PORT);
            socket.setReuseAddress(true);
            socket.joinGroup(new InetSocketAddress(InetAddress.getByName(SSDP_ADDRESS), SSDP_PORT), null);
            running = true;
            receiveThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    receiveLoop();
                }
            }, "ssdp-rx");
            receiveThread.setDaemon(true);
            receiveThread.start();
            scheduler = Executors.newScheduledThreadPool(1, new ThreadFactory() {
                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ssdp-tx");
                    t.setDaemon(true);
                    return t;
                }
            });
            Logs.i(TAG, "SSDP server started on " + SSDP_PORT);
            scheduler.schedule(new Runnable() {
                @Override
                public void run() {
                    sendAlive();
                }
            }, 1500, TimeUnit.MILLISECONDS);
            scheduler.scheduleWithFixedDelay(new Runnable() {
                @Override
                public void run() {
                    sendAlive();
                }
            }, 30, 30, TimeUnit.MINUTES);
        } catch (IOException e) {
            Logs.e(TAG, "SSDP server failed to start", e);
            stop();
        }
    }

    public synchronized void stop() {
        if (!running && socket == null) return;
        running = false;
        if (scheduler != null) {
            scheduler.shutdownNow();
            scheduler = null;
        }
        sendByebye();
        if (socket != null) {
            try { socket.close(); } catch (Throwable ignored) {}
            socket = null;
        }
        if (multicastLock != null) {
            try { multicastLock.release(); } catch (Throwable ignored) {}
            multicastLock = null;
        }
        Logs.i(TAG, "SSDP server stopped");
    }

    public boolean isRunning() {
        return running;
    }

    /** 设备名变化后：byebye → 短暂等待 → alive，促使控制器重新拉取 device.xml。 */
    public void refreshAdvertisement() {
        ScheduledExecutorService s = scheduler;
        if (s == null) return;
        s.execute(new Runnable() {
            @Override
            public void run() {
                sendByebye();
                SystemClock.sleep(250);
                sendAlive();
            }
        });
    }

    private void receiveLoop() {
        byte[] buffer = new byte[2048];
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (running) {
            MulticastSocket s = socket;
            if (s == null || s.isClosed()) break;
            try {
                packet.setLength(buffer.length);
                s.receive(packet);
                String message = new String(packet.getData(), 0, packet.getLength(), "UTF-8");
                if (message.startsWith("M-SEARCH") || message.contains("M-SEARCH")) {
                    handleSearch(message, packet.getAddress(), packet.getPort());
                }
            } catch (IOException e) {
                if (running) Logs.w(TAG, "receive: " + e);
            } catch (Throwable t) {
                Logs.w(TAG, "unexpected", t);
            }
        }
    }

    private void handleSearch(String message, final InetAddress address, final int port) {
        final String st = extractSearchTarget(message);
        if (st == null) return;
        // MX：规范要求在 0..MX 秒内随机延迟应答；这里限制在 0..300 ms，避免电视端等待过久
        long delay = random.nextInt(300);
        final List<String> targets = new ArrayList<String>();
        if ("ssdp:all".equals(st)) {
            targets.add("upnp:rootdevice");
            targets.add("uuid:" + uuid);
            targets.add(DEVICE_TYPE);
            targets.add(SERVICE_TYPE_AV);
            targets.add(SERVICE_TYPE_RC);
            targets.add(SERVICE_TYPE_CM);
        } else if (shouldRespond(st)) {
            targets.add(st);
        } else {
            return;
        }
        ScheduledExecutorService s = scheduler;
        if (s == null) return;
        s.schedule(new Runnable() {
            @Override
            public void run() {
                for (String t : targets) sendSearchResponse(address, port, t);
            }
        }, delay, TimeUnit.MILLISECONDS);
    }

    private boolean shouldRespond(String st) {
        return "upnp:rootdevice".equals(st)
            || st.contains("MediaRenderer")
            || st.contains("AVTransport")
            || st.contains("RenderingControl")
            || st.contains("ConnectionManager")
            || st.equalsIgnoreCase("uuid:" + uuid)
            || st.equalsIgnoreCase("ssdp:all");
    }

    /** 解析 ST: 行；兼容只有 LF 的客户端。返回 null 表示无 ST。 */
    public static String extractSearchTarget(String message) {
        String[] lines = message.split("\r?\n");
        for (String line : lines) {
            String l = line.trim();
            if (l.length() == 0) break;
            if (l.length() > 3 && l.substring(0, 3).toUpperCase(Locale.US).equals("ST:")) {
                String v = l.substring(3).trim();
                return v.length() == 0 ? null : v;
            }
        }
        return null;
    }

    /** RFC 1123 日期（android.text.format.HttpDate 是隐藏类，不可用）。 */
    private static String httpDate() {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(java.util.TimeZone.getTimeZone("GMT"));
        return f.format(new java.util.Date());
    }

    private static String usnFor(String uuid, String nt) {
        if (("uuid:" + uuid).equals(nt)) return "uuid:" + uuid;
        return "uuid:" + uuid + "::" + nt;
    }

    private void sendSearchResponse(InetAddress address, int port, String st) {
        String location = "http://" + localIp + ":" + httpPort + "/device.xml";
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 200 OK\r\n")
          .append("CACHE-CONTROL: max-age=1800\r\n")
          .append("EXT:\r\n")
          .append("LOCATION: ").append(location).append("\r\n")
          .append("SERVER: ").append(serverHeader).append("\r\n")
          .append("ST: ").append(st).append("\r\n")
          .append("USN: ").append(usnFor(uuid, st)).append("\r\n")
          .append("DATE: ").append(httpDate()).append("\r\n")
          .append("\r\n");
        sendDatagram(sb.toString(), address, port);
        Logs.d(TAG, "M-SEARCH response " + st + " -> " + address.getHostAddress() + ":" + port);
    }

    private void sendAlive() {
        String location = "http://" + localIp + ":" + httpPort + "/device.xml";
        for (String nt : advertisedTargets()) {
            StringBuilder sb = new StringBuilder();
            sb.append("NOTIFY * HTTP/1.1\r\n")
              .append("HOST: ").append(SSDP_ADDRESS).append(':').append(SSDP_PORT).append("\r\n")
              .append("CACHE-CONTROL: max-age=1800\r\n")
              .append("LOCATION: ").append(location).append("\r\n")
              .append("NT: ").append(nt).append("\r\n")
              .append("NTS: ssdp:alive\r\n")
              .append("SERVER: ").append(serverHeader).append("\r\n")
              .append("USN: ").append(usnFor(uuid, nt)).append("\r\n")
              .append("\r\n");
            try {
                byte[] data = sb.toString().getBytes("UTF-8");
                DatagramSocket ds = new DatagramSocket();
                try {
                    ds.send(new DatagramPacket(data, data.length,
                        InetAddress.getByName(SSDP_ADDRESS), SSDP_PORT));
                } finally {
                    ds.close();
                }
            } catch (IOException e) {
                Logs.w(TAG, "alive: " + e);
            }
        }
        Logs.i(TAG, "NOTIFY alive sent");
    }

    private void sendByebye() {
        for (String nt : advertisedTargets()) {
            StringBuilder sb = new StringBuilder();
            sb.append("NOTIFY * HTTP/1.1\r\n")
              .append("HOST: ").append(SSDP_ADDRESS).append(':').append(SSDP_PORT).append("\r\n")
              .append("NT: ").append(nt).append("\r\n")
              .append("NTS: ssdp:byebye\r\n")
              .append("USN: ").append(usnFor(uuid, nt)).append("\r\n")
              .append("\r\n");
            try {
                byte[] data = sb.toString().getBytes("UTF-8");
                DatagramSocket ds = new DatagramSocket();
                try {
                    ds.send(new DatagramPacket(data, data.length,
                        InetAddress.getByName(SSDP_ADDRESS), SSDP_PORT));
                } finally {
                    ds.close();
                }
            } catch (IOException e) {
                // 退出路径上忽略
            }
        }
    }

    private List<String> advertisedTargets() {
        List<String> l = new ArrayList<String>();
        l.add("upnp:rootdevice");
        l.add("uuid:" + uuid);
        l.add(DEVICE_TYPE);
        l.add(SERVICE_TYPE_AV);
        l.add(SERVICE_TYPE_RC);
        l.add(SERVICE_TYPE_CM);
        return l;
    }

    private void sendDatagram(String text, InetAddress address, int port) {
        try {
            byte[] data = text.getBytes("UTF-8");
            DatagramSocket ds = new DatagramSocket();
            try {
                ds.send(new DatagramPacket(data, data.length, address, port));
            } finally {
                ds.close();
            }
        } catch (IOException e) {
            Logs.w(TAG, "send: " + e);
        }
    }
}
