package top.jast.miracastreceiver.legacy43.service;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;

import top.jast.miracastreceiver.legacy43.R;
import top.jast.miracastreceiver.legacy43.ui.MainActivity;
import top.jast.miracastreceiver.legacy43.ui.PlayerActivity;
import top.jast.miracastreceiver.legacy43.util.AppPrefs;
import top.jast.miracastreceiver.legacy43.util.Logs;
import top.jast.miracastreceiver.legacy43.util.NetUtil;
import top.jast.miracastreceiver.legacy43.dlna.DlnaPlayer;
import top.jast.miracastreceiver.legacy43.dlna.RendererState;
import top.jast.miracastreceiver.legacy43.dlna.SsdpServer;
import top.jast.miracastreceiver.legacy43.dlna.UpnpHttpServer;
import top.jast.miracastreceiver.legacy43.wfd.P2pGroupManager;
import top.jast.miracastreceiver.legacy43.wfd.WfdAdvertiser;
import top.jast.miracastreceiver.legacy43.wfd.WfdServer;

/**
 * 投屏接收服务：同时运行 DLNA（局域网）与 Miracast（Wi-Fi Direct）两条链路，任一链路失败不影响另一条。
 * 前台服务只为提高进程优先级（老电视内存紧张时后台服务容易被杀）。
 */
public class ReceiverService extends Service implements Host {

    private static final String TAG = "Receiver";
    private static final int HTTP_PORT = 8080;
    private static final int NOTIFICATION_ID = 1;

    private static volatile String dlnaStatus = "未启动";
    private static volatile String miracastStatus = "未启动";
    private static volatile ReceiverService instance;

    private RendererState renderer;
    private SsdpServer ssdp;
    private UpnpHttpServer upnp;
    private DlnaPlayer dlnaPlayer;
    private P2pGroupManager p2p;
    private WfdServer wfdServer;
    private String uuid;
    private String localIp;
    private Handler worker;
    private final Runnable ipWatch = new Runnable() {
        @Override
        public void run() {
            checkIp();
            worker.postDelayed(this, 15000);
        }
    };

    public static String dlnaStatus() {
        return dlnaStatus;
    }

    public static String miracastStatus() {
        return miracastStatus;
    }

    public static ReceiverService get() {
        return instance;
    }

    public static void start(Context context) {
        Context app = context.getApplicationContext();
        app.startService(new Intent(app, ReceiverService.class));
    }

    public static void stop(Context context) {
        Context app = context.getApplicationContext();
        app.stopService(new Intent(app, ReceiverService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        Logs.init(this);
        ((top.jast.miracastreceiver.legacy43.LegacyApp) getApplication()).attachService(this);
        HandlerThread ht = new HandlerThread("receiver-worker");
        ht.start();
        worker = new Handler(ht.getLooper());
        uuid = AppPrefs.deviceUuid(this);
        startForeground(NOTIFICATION_ID, buildNotification());
        startDlna();
        startMiracast();
        worker.post(ipWatch);
        Logs.i(TAG, "service created (API " + Build.VERSION.SDK_INT + ")");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        worker.removeCallbacks(ipWatch);
        stopMiracast();
        stopDlna();
        instance = null;
        Logs.i(TAG, "service destroyed");
        super.onDestroy();
    }

    // ─── DLNA ────────────────────────────────────────────────────────────────

    private void startDlna() {
        renderer = new RendererState();
        dlnaPlayer = new DlnaPlayer(this, renderer, new DlnaPlayer.Host() {
            @Override
            public void showPlayer(String mode) {
                ReceiverService.this.showPlayer(mode);
            }
        });
        localIp = NetUtil.localIpv4();
        if (localIp == null) {
            dlnaStatus = "等待局域网地址…";
            Logs.w(TAG, "no IPv4 yet; DLNA will start once network is up");
            return;
        }
        String name = AppPrefs.deviceName(this);
        upnp = new UpnpHttpServer(renderer, uuid, name, localIp, HTTP_PORT);
        if (!upnp.start()) {
            dlnaStatus = "HTTP 端口 " + HTTP_PORT + " 被占用";
            return;
        }
        ssdp = new SsdpServer(this, uuid, localIp, HTTP_PORT);
        ssdp.start();
        dlnaStatus = ssdp.isRunning() ? ("运行中 " + localIp + ":" + HTTP_PORT) : "SSDP 启动失败（无组播权限？）";
        updateNotification();
    }

    private void stopDlna() {
        if (ssdp != null) {
            ssdp.stop();
            ssdp = null;
        }
        if (upnp != null) {
            upnp.stop();
            upnp = null;
        }
        if (dlnaPlayer != null) {
            dlnaPlayer.release();
            dlnaPlayer = null;
        }
        dlnaStatus = "已停止";
    }

    // ─── Miracast ────────────────────────────────────────────────────────────

    private void startMiracast() {
        if (!P2pGroupManager.isSupported(this)) {
            miracastStatus = "不可用：本机无 Wi-Fi Direct";
            Logs.w(TAG, "Wi-Fi Direct unsupported; Miracast disabled");
            return;
        }
        final String name = AppPrefs.deviceName(this);
        p2p = new P2pGroupManager(this, name, new P2pGroupManager.Listener() {
            @Override
            public void onStateChanged(P2pGroupManager.State state, String detail) {
                Logs.i(TAG, "P2P: " + state + " " + detail);
                if (state == P2pGroupManager.State.READY && !wfdAdvertised) {
                    wfdAdvertised = true;
                    worker.post(new Runnable() {
                        @Override
                        public void run() {
                            advertiseWfd(name);
                        }
                    });
                }
                refreshMiracastStatus();
            }

            @Override
            public void onGroupReady(android.net.wifi.p2p.WifiP2pGroup group) {
                refreshMiracastStatus();
            }
        });
        p2p.start();
        wfdServer = new WfdServer(AppPrefs.decoderName(this), AppPrefs.allow1080p60(this), new WfdServer.Listener() {
            @Override
            public void onConnectionRequested(String clientName, String address) {
                Logs.i(TAG, "Miracast connection from " + address);
                showPlayer(PlayerActivity.MODE_MIRACAST);
            }

            @Override
            public void onConnectionEstablished(String sessionId) {
                miracastStatus = "会话已建立 " + sessionId;
                updateNotification();
            }

            @Override
            public void onStreamStarted(int rtpPort) {
                miracastStatus = "镜像中 RTP:" + rtpPort;
                updateNotification();
            }

            @Override
            public void onStreamStopped() {
                miracastStatus = "等待无线显示器连接";
                updateNotification();
            }
        });
        wfdServer.start();
        refreshMiracastStatus();
    }

    private volatile boolean wfdAdvertised;

    private void advertiseWfd(String name) {
        WfdAdvertiser advertiser = new WfdAdvertiser(this);
        if (!WfdAdvertiser.isRootAvailable()) {
            miracastStatus = "组网可用，但无 root：Win+K / 无线显示无法发现本机（DLNA 不受影响）";
            updateNotification();
            return;
        }
        WfdAdvertiser.Result r = advertiser.advertise(7236);
        if (r == WfdAdvertiser.Result.SUCCESS) {
            advertiser.setDeviceName(name);
            miracastStatus = "已广播 Miracast 接收，等待 Win+K / 无线显示连接";
        } else {
            miracastStatus = "WFD IE 注入失败：" + r + "（见日志）";
        }
        updateNotification();
    }

    private void refreshMiracastStatus() {
        if (miracastStatus == null || miracastStatus.startsWith("未启动")) {
            miracastStatus = "正在建立 Wi-Fi Direct 组…";
        }
        updateNotification();
    }

    private void stopMiracast() {
        if (wfdServer != null) {
            wfdServer.stop();
            wfdServer = null;
        }
        if (p2p != null) {
            p2p.stop();
            p2p = null;
        }
        miracastStatus = "已停止";
    }

    // ─── 其它 ────────────────────────────────────────────────────────────────

    private void checkIp() {
        String ip = NetUtil.localIpv4();
        if (ip == null) {
            if (localIp != null) {
                Logs.i(TAG, "network lost");
                localIp = null;
                dlnaStatus = "等待局域网地址…";
            }
            return;
        }
        if (!ip.equals(localIp)) {
            Logs.i(TAG, "IP changed " + localIp + " -> " + ip + ", restarting DLNA");
            stopDlna();
            startDlna();
        } else if (ssdp == null && upnp == null) {
            startDlna();
        }
    }

    /** 设备名变化：更新 UPnP 描述并重新广播。 */
    public void onNameChanged(String newName) {
        if (upnp != null) {
            upnp.updateDisplayName(newName);
            if (ssdp != null) ssdp.refreshAdvertisement();
        }
        if (p2p != null) {
            final String n = newName;
            worker.post(new Runnable() {
                @Override
                public void run() {
                    new WfdAdvertiser(ReceiverService.this).setDeviceName(n);
                }
            });
        }
    }

    public void restartMiracast() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                stopMiracast();
                wfdAdvertised = false;
                startMiracast();
            }
        });
    }

    @Override
    public void stopPlaybackFromUi() {
        if (renderer != null) renderer.stop();
        if (wfdServer != null) {
            wfdServer.stop();
            wfdServer.start();
        }
        if (p2p != null) p2p.disconnectSender();
    }

    @Override
    public void showPlayer(String mode) {
        Intent intent = new Intent(this, PlayerActivity.class);
        intent.putExtra(PlayerActivity.EXTRA_MODE, mode);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(intent);
        } catch (Throwable t) {
            Logs.w(TAG, "showPlayer failed: " + t);
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder b = new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_send);
        b.setContentTitle(getString(R.string.notification_title));
        b.setContentText(getString(R.string.notification_text, dlnaStatus, miracastStatus));
        b.setContentIntent(pi);
        b.setOngoing(true);
        b.setPriority(Notification.PRIORITY_MIN);
        return b.build();
    }

    private void updateNotification() {
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Throwable t) {
            Logs.w(TAG, "notification: " + t);
        }
    }
}
