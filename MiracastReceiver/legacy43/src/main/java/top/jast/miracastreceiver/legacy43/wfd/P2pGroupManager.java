package top.jast.miracastreceiver.legacy43.wfd;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pGroup;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Handler;
import android.os.Looper;

import top.jast.miracastreceiver.legacy43.util.Logs;

/**
 * Wi-Fi Direct 组管理（移植自上游 miracast/WifiDirectManager.kt，去掉了 Android 11+ 的权限分支）。
 *
 * 以自治 Group Owner 身份 createGroup，组丢失后 3 秒内重建；监听 Wi-Fi / P2P 状态广播。
 * WFD IE 注入不在这里做（需要 signature 权限），见 {@link WfdAdvertiser}。
 */
public final class P2pGroupManager {
    public enum State { STARTING, UNSUPPORTED, WIFI_DISABLED, FAILED, READY }

    public interface Listener {
        void onStateChanged(State state, String detail);

        void onGroupReady(WifiP2pGroup group);
    }

    private static final String TAG = "P2P";
    private final Context context;
    private final String deviceName;
    private final Listener listener;
    private final WifiP2pManager manager;
    private final WifiManager wifiManager;
    private final Handler main = new Handler(Looper.getMainLooper());
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private boolean started;
    private boolean groupReported;
    private volatile boolean groupOwner;

    private final Runnable recover = new Runnable() {
        @Override
        public void run() {
            ensureGroup();
        }
    };
    private final Runnable discover = new Runnable() {
        @Override
        public void run() {
            refreshDiscovery();
        }
    };

    public P2pGroupManager(Context context, String deviceName, Listener listener) {
        this.context = context.getApplicationContext();
        this.deviceName = deviceName;
        this.listener = listener;
        Object svc = this.context.getSystemService(Context.WIFI_P2P_SERVICE);
        manager = svc instanceof WifiP2pManager ? (WifiP2pManager) svc : null;
        wifiManager = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    }

    public static boolean isSupported(Context context) {
        return context.getApplicationContext().getSystemService(Context.WIFI_P2P_SERVICE) instanceof WifiP2pManager;
    }

    public boolean isGroupOwner() {
        return groupOwner;
    }

    public void start() {
        if (started) {
            createGroup();
            return;
        }
        if (manager == null) {
            listener.onStateChanged(State.UNSUPPORTED, "本机不支持 Wi-Fi Direct（无 WifiP2pManager）");
            Logs.w(TAG, "no WifiP2pManager service; Miracast unavailable");
            return;
        }
        started = true;
        listener.onStateChanged(State.STARTING, "正在建立 Wi-Fi Direct 组");
        try {
            channel = manager.initialize(context, Looper.getMainLooper(), null);
            if (channel == null) {
                listener.onStateChanged(State.FAILED, "P2P channel 初始化失败");
                started = false;
                return;
            }
            registerReceiver();
            createGroup();
            setDeviceName(deviceName);
        } catch (Exception e) {
            listener.onStateChanged(State.FAILED, "P2P 启动异常: " + e);
            Logs.e(TAG, "start failed", e);
            started = false;
        }
    }

    public void stop() {
        if (!started) return;
        started = false;
        main.removeCallbacks(recover);
        main.removeCallbacks(discover);
        WifiP2pManager.Channel ch = channel;
        if (ch != null && manager != null) {
            try {
                manager.removeGroup(ch, new WifiP2pManager.ActionListener() {
                    @Override
                    public void onSuccess() {
                        Logs.i(TAG, "group removed");
                    }

                    @Override
                    public void onFailure(int reason) {
                        Logs.w(TAG, "removeGroup failed: " + reason);
                    }
                });
            } catch (Throwable t) {
                Logs.w(TAG, "removeGroup: " + t);
            }
        }
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (Throwable ignored) {}
            receiver = null;
        }
        channel = null;
        groupOwner = false;
        groupReported = false;
        Logs.i(TAG, "stopped");
    }

    public boolean isStarted() {
        return started;
    }

    /** 断开当前 Source 的 P2P 链路并重建组。 */
    public void disconnectSender() {
        final WifiP2pManager.Channel ch = channel;
        if (ch == null || manager == null) return;
        groupReported = false;
        try {
            manager.removeGroup(ch, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    if (started && channel == ch) createGroup();
                }

                @Override
                public void onFailure(int reason) {
                    Logs.w(TAG, "disconnect group failed: " + reason);
                }
            });
        } catch (Throwable t) {
            Logs.w(TAG, "disconnectSender: " + t);
        }
    }

    private void createGroup() {
        final WifiP2pManager.Channel ch = channel;
        if (ch == null || manager == null || !started) return;
        try {
            manager.createGroup(ch, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    Logs.i(TAG, "group created (requested)");
                    requestGroupInfo();
                }

                @Override
                public void onFailure(int reason) {
                    Logs.w(TAG, "createGroup failed: " + reasonText(reason));
                    if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
                        listener.onStateChanged(State.UNSUPPORTED, "Wi-Fi Direct 不可用（P2P_UNSUPPORTED）");
                    } else if (reason == WifiP2pManager.BUSY) {
                        // 已有组（可能是厂商 Miracast 应用占用）
                        requestGroupInfo();
                    } else {
                        listener.onStateChanged(State.FAILED, "建组失败: " + reasonText(reason));
                        scheduleRecover(5000L);
                    }
                }
            });
        } catch (Throwable t) {
            listener.onStateChanged(State.FAILED, "createGroup 异常: " + t);
        }
    }

    private void requestGroupInfo() {
        final WifiP2pManager.Channel ch = channel;
        if (ch == null || manager == null) return;
        try {
            manager.requestGroupInfo(ch, new WifiP2pManager.GroupInfoListener() {
                @Override
                public void onGroupInfoAvailable(WifiP2pGroup group) {
                    if (!started || channel != ch) return;
                    if (group != null) {
                        groupOwner = group.isGroupOwner();
                        Logs.i(TAG, "group: ssid=" + group.getNetworkName() + " owner=" + groupOwner
                            + " clients=" + group.getClientList().size());
                        if (groupOwner) {
                            if (!groupReported) {
                                groupReported = true;
                                listener.onStateChanged(State.READY, "Wi-Fi Direct 组已建立，等待无线显示器连接");
                                listener.onGroupReady(group);
                            }
                            main.removeCallbacks(discover);
                            main.postDelayed(discover, 1000L);
                        } else if (!groupReported) {
                            groupReported = true;
                            listener.onStateChanged(State.READY, "已加入现有 Wi-Fi Direct 组（非组主）");
                            listener.onGroupReady(group);
                        }
                    } else {
                        scheduleRecover(3000L);
                    }
                }
            });
        } catch (Throwable t) {
            Logs.w(TAG, "requestGroupInfo: " + t);
        }
    }

    private void ensureGroup() {
        if (!started) return;
        if (wifiManager != null && !wifiManager.isWifiEnabled()) return;
        requestGroupInfo();
        if (!groupReported) {
            groupOwner = false;
            createGroup();
        }
    }

    private void refreshDiscovery() {
        if (!started) return;
        main.removeCallbacks(discover);
        main.postDelayed(discover, 90000L);
        WifiP2pManager.Channel ch = channel;
        if (ch == null || manager == null) return;
        try {
            manager.discoverPeers(ch, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    Logs.i(TAG, "peer discovery started");
                }

                @Override
                public void onFailure(int reason) {
                    Logs.w(TAG, "discoverPeers failed: " + reasonText(reason));
                }
            });
        } catch (Throwable t) {
            Logs.w(TAG, "discoverPeers: " + t);
        }
    }

    private void scheduleRecover(long delay) {
        if (!started) return;
        main.removeCallbacks(recover);
        main.postDelayed(recover, delay);
    }

    /** 隐藏 API，普通应用会被拒绝（需要 NETWORK_SETTINGS 等系统权限）；失败只记日志。 */
    private void setDeviceName(String name) {
        final WifiP2pManager.Channel ch = channel;
        if (ch == null || manager == null || name == null) return;
        try {
            java.lang.reflect.Method m = WifiP2pManager.class.getMethod("setDeviceName",
                WifiP2pManager.Channel.class, String.class, WifiP2pManager.ActionListener.class);
            m.invoke(manager, ch, name, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    Logs.i(TAG, "device name set (framework)");
                }

                @Override
                public void onFailure(int reason) {
                    Logs.w(TAG, "setDeviceName failed: " + reasonText(reason));
                }
            });
        } catch (Throwable t) {
            Logs.w(TAG, "setDeviceName unavailable in app process (expected without system permission): " + t);
        }
    }

    private void registerReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        filter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String action = intent.getAction();
                if (WifiManager.WIFI_STATE_CHANGED_ACTION.equals(action)) {
                    int state = intent.getIntExtra(WifiManager.EXTRA_WIFI_STATE, WifiManager.WIFI_STATE_UNKNOWN);
                    if (state == WifiManager.WIFI_STATE_DISABLED) {
                        listener.onStateChanged(State.WIFI_DISABLED, "Wi-Fi 已关闭，Wi-Fi Direct 不可用");
                    } else if (state == WifiManager.WIFI_STATE_ENABLED && !isInitialStickyBroadcast()) {
                        scheduleRecover(2000L);
                    }
                } else if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                    int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
                    if (state != WifiP2pManager.WIFI_P2P_STATE_ENABLED) {
                        listener.onStateChanged(State.WIFI_DISABLED, "Wi-Fi Direct 已关闭");
                    } else if (!isInitialStickyBroadcast()) {
                        scheduleRecover(2000L);
                    }
                } else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                    WifiP2pManager.Channel ch = channel;
                    if (ch == null || manager == null) return;
                    try {
                        manager.requestConnectionInfo(ch, new WifiP2pManager.ConnectionInfoListener() {
                            @Override
                            public void onConnectionInfoAvailable(android.net.wifi.p2p.WifiP2pInfo info) {
                                if (!started) return;
                                if (info.groupFormed) {
                                    groupOwner = info.isGroupOwner;
                                    Logs.i(TAG, "P2P connected, groupOwner=" + groupOwner + " go=" + info.groupOwnerAddress);
                                    ensureGroup();
                                } else if (!isInitialStickyBroadcast()) {
                                    groupReported = false;
                                    scheduleRecover(3000L);
                                }
                            }
                        });
                    } catch (Throwable t) {
                        Logs.w(TAG, "requestConnectionInfo: " + t);
                    }
                } else if (WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION.equals(action)) {
                    WifiP2pDevice dev = intent.getParcelableExtra(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE);
                    if (dev != null) Logs.d(TAG, "this device: " + dev.deviceName + " " + dev.deviceAddress);
                }
            }
        };
        // API 18：直接用两参数 registerReceiver
        context.registerReceiver(receiver, filter);
    }

    private static String reasonText(int reason) {
        switch (reason) {
            case WifiP2pManager.ERROR: return "ERROR";
            case WifiP2pManager.P2P_UNSUPPORTED: return "P2P_UNSUPPORTED";
            case WifiP2pManager.BUSY: return "BUSY";
            default: return "UNKNOWN(" + reason + ")";
        }
    }
}
