package top.jast.miracastreceiver.legacy43.wfd;

import android.content.Context;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.HandlerThread;
import android.os.Looper;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 以 root（或 uid 1000）身份运行的入口：由 {@link WfdAdvertiser} 通过
 * {@code su -c app_process -Djava.class.path=<base.apk> /system/bin top.jast...WfdSystemMain <port>} 启动。
 *
 * 作用与上游 WfdSystemMain.kt 相同：在特权 uid 的进程里调用框架隐藏 API
 * {@code WifiP2pManager.setWFDInfo(Channel, WifiP2pWfdInfo, ActionListener)}，让 wpa_supplicant 广播
 * WFD IE（设备类型 Primary Sink、Session Available、控制端口 7236），Windows / Android 才能发现本机。
 * 普通应用调用它需要 signature 级 CONFIGURE_WIFI_DISPLAY 权限，必定失败；uid 0 不受检查。
 *
 * 结果通过 stdout 输出 {@code RESULT=<success|failure:reason|timeout|error:...>}，由调用方解析。
 */
public final class WfdSystemMain {
    private WfdSystemMain() {}

    public static void main(String[] args) {
        String cmd = args.length > 0 ? args[0] : "";
        if ("list".equals(cmd)) {
            listApi();
            return;
        }
        boolean setName = "name".equals(cmd);
        String portArg = setName ? (args.length > 3 ? args[3] : "7236") : (args.length > 0 ? args[0] : "7236");
        String encodedName = setName && args.length > 1 ? args[1] : null;
        int port = 7236;
        try {
            port = Integer.parseInt(portArg);
        } catch (NumberFormatException ignored) {
        }
        try {
            runCatchingPrepareMainLooper();
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("systemMain").invoke(null);
            Context ctx = (Context) at.getMethod("getSystemContext").invoke(thread);
            WifiP2pManager mgr = safeGet(ctx);
            if (mgr == null) {
                System.out.println("RESULT=error:NoWifiP2pService");
                return;
            }
            HandlerThread cb = new HandlerThread("wfd-cb");
            cb.start();
            WifiP2pManager.Channel channel = mgr.initialize(ctx, cb.getLooper(), null);
            CountDownLatch latch = new CountDownLatch(1);
            WifiP2pManager.ActionListener listener = new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    System.out.println("RESULT=success");
                    latch.countDown();
                }

                @Override
                public void onFailure(int reason) {
                    System.out.println("RESULT=failure:" + reason);
                    latch.countDown();
                }
            };
            if (setName) {
                String name = decodeName(encodedName);
                if (name == null) {
                    System.out.println("RESULT=error:BadName");
                    return;
                }
                Method m = WifiP2pManager.class.getMethod("setDeviceName", WifiP2pManager.Channel.class,
                    String.class, WifiP2pManager.ActionListener.class);
                m.invoke(mgr, channel, name, listener);
            } else {
                Class<?> wfdCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo");
                Object info = wfdCls.getDeclaredConstructor().newInstance();
                // AOSP 4.3 为 setWfdEnabled；新版本改名 setEnabled，两者都试
                if (!invokeIfPresent(wfdCls, info, "setWfdEnabled", boolean.class, true)) {
                    invokeIfPresent(wfdCls, info, "setEnabled", boolean.class, true);
                }
                int primarySink = 1;
                try {
                    primarySink = wfdCls.getField("WFD_PRIMARY_SINK").getInt(null);
                } catch (Throwable ignored) {
                    // AOSP 4.3 没有命名常量，1 即 primary sink
                }
                invokeIfPresent(wfdCls, info, "setDeviceType", int.class, primarySink);
                invokeIfPresent(wfdCls, info, "setSessionAvailable", boolean.class, true);
                invokeIfPresent(wfdCls, info, "setControlPort", int.class, port);
                invokeIfPresent(wfdCls, info, "setMaxThroughput", int.class, 50);
                Method m;
                try {
                    m = WifiP2pManager.class.getMethod("setWFDInfo", WifiP2pManager.Channel.class, wfdCls,
                        WifiP2pManager.ActionListener.class);
                } catch (NoSuchMethodException e) {
                    m = WifiP2pManager.class.getMethod("setWfdInfo", WifiP2pManager.Channel.class, wfdCls,
                        WifiP2pManager.ActionListener.class);
                }
                m.invoke(mgr, channel, info, listener);
            }
            if (!latch.await(5, TimeUnit.SECONDS)) {
                System.out.println("RESULT=timeout");
            }
            cb.quitSafely();
            latch.await(300, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            System.out.println("RESULT=error:" + t.getClass().getSimpleName() + ":" + t.getMessage());
        } finally {
            System.exit(0);
        }
    }

    private static WifiP2pManager safeGet(Context ctx) {
        Object svc = ctx.getSystemService(Context.WIFI_P2P_SERVICE);
        return svc instanceof WifiP2pManager ? (WifiP2pManager) svc : null;
    }


    private static void runCatchingPrepareMainLooper() {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
            // 已有主 Looper
        }
    }

    private static boolean invokeIfPresent(Class<?> cls, Object target, String name, Class<?> type, Object value) {
        try {
            cls.getMethod(name, type).invoke(target, value);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String decodeName(String encoded) {
        try {
            byte[] bytes = android.util.Base64.decode(encoded, android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
            String s = new String(bytes, "UTF-8");
            return s.trim().length() == 0 ? null : s;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void listApi() {
        try {
            Class<?> c = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo");
            for (java.lang.reflect.Constructor<?> ctor : c.getDeclaredConstructors()) {
                System.out.println("ctor(" + ctor.getParameterTypes().length + ")");
            }
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                System.out.println("field " + f.getName() + ": " + f.getType().getSimpleName());
            }
            for (Method m : c.getDeclaredMethods()) {
                StringBuilder sb = new StringBuilder("method " + m.getName() + "(");
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (i > 0) sb.append(',');
                    sb.append(ps[i].getSimpleName());
                }
                System.out.println(sb.append(')'));
            }
        } catch (Throwable t) {
            System.out.println("list failed: " + t);
        }
    }
}
