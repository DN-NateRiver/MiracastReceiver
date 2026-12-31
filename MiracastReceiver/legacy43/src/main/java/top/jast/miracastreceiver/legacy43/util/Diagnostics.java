package top.jast.miracastreceiver.legacy43.util;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.MediaCodec;
import android.net.wifi.p2p.WifiP2pManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.util.List;

/**
 * 设备能力自检（FR-01）。逐项对应需求分析 §3 的必要条件：
 * N1/N2 发现与组网（Wi-Fi Direct、root），N6 解码（H.264 解码器），N7 显示。
 * 每项输出 "通过 / 不支持 / 未授权 / 未知" 之一，绝不在检查中抛出异常。
 */
public final class Diagnostics {
    private Diagnostics() {}

    public static String build(final Context context) {
        final Context app = context.getApplicationContext();
        StringBuilder sb = new StringBuilder();
        sb.append("== 系统 ==\n");
        sb.append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        sb.append("型号: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(" / ").append(Build.DEVICE).append('\n');
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
            sb.append("应用: ").append(pi.packageName).append(" v").append(pi.versionName).append('\n');
        } catch (PackageManager.NameNotFoundException e) {
            sb.append("应用: unknown\n");
        }

        sb.append("\n== 显示 ==\n");
        try {
            DisplayMetrics dm = new DisplayMetrics();
            ((WindowManager) app.getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getMetrics(dm);
            sb.append(dm.widthPixels).append('x').append(dm.heightPixels)
              .append(" @").append(dm.densityDpi).append("dpi\n");
        } catch (Throwable t) {
            sb.append("未知: ").append(t.getClass().getSimpleName()).append('\n');
        }

        sb.append("\n== 网络 ==\n");
        List<String> ifs = NetUtil.describeInterfaces();
        for (String s : ifs) sb.append(s).append('\n');
        String ip = NetUtil.localIpv4();
        sb.append("局域网 IPv4: ").append(ip == null ? "未获取到（DLNA 不可用）" : ip).append('\n');

        sb.append("\n== Wi-Fi Direct（Miracast 组网前提）==\n");
        boolean p2pFeature = app.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT);
        Object svc = app.getSystemService(Context.WIFI_P2P_SERVICE);
        sb.append("系统特性 android.hardware.wifi.direct: ").append(p2pFeature ? "有" : "无").append('\n');
        sb.append("WifiP2pManager 服务: ").append(svc instanceof WifiP2pManager ? "可用" : "不可用（无 Wi-Fi Direct 驱动）").append('\n');

        sb.append("\n== root（WFD IE 注入前提）==\n");
        boolean root = RootShell.isRootAvailable();
        sb.append("su: ").append(root ? "可用" : "不可用（Miracast 无法被 Win+K / 无线显示发现，DLNA 不受影响）").append('\n');
        if (root) {
            RootShell.Result r = RootShell.run("ls /data/misc/wifi/sockets/ /data/misc/wifi/ 2>/dev/null", 4000);
            sb.append("wpa_supplicant socket 目录:\n").append(r.stdout.trim()).append('\n');
        }

        sb.append("\n== H.264 解码器（镜像 / DLNA 硬解前提）==\n");
        MediaCodec mc = null;
        try {
            mc = MediaCodec.createDecoderByType("video/avc");
            sb.append("video/avc 默认解码器: ").append(mc.getName()).append(" → 可创建\n");
        } catch (Throwable t) {
            sb.append("video/avc 默认解码器: 创建失败 ").append(t.getClass().getSimpleName()).append('\n');
        } finally {
            if (mc != null) {
                try { mc.release(); } catch (Throwable ignored) {}
            }
        }
        String preferred = AppPrefs.decoderName(app);
        if (preferred.length() > 0) {
            MediaCodec mc2 = null;
            try {
                mc2 = MediaCodec.createByCodecName(preferred);
                sb.append("指定解码器 ").append(preferred).append(" → 可创建\n");
            } catch (Throwable t) {
                sb.append("指定解码器 ").append(preferred).append(" → 不可用（").append(t.getClass().getSimpleName()).append("）\n");
            } finally {
                if (mc2 != null) {
                    try { mc2.release(); } catch (Throwable ignored) {}
                }
            }
        }
        MediaCodec audio = null;
        try {
            audio = MediaCodec.createDecoderByType("audio/mp4a-latm");
            sb.append("AAC 解码器: ").append(audio.getName()).append('\n');
        } catch (Throwable t) {
            sb.append("AAC 解码器: 创建失败 ").append(t.getClass().getSimpleName()).append('\n');
        } finally {
            if (audio != null) {
                try { audio.release(); } catch (Throwable ignored) {}
            }
        }

        sb.append("\n== 结论 ==\n");
        sb.append("DLNA: ").append(ip == null ? "等待网络" : "可用").append('\n');
        if (!p2pFeature && !(svc instanceof WifiP2pManager)) {
            sb.append("Miracast: 不可用（本机无 Wi-Fi Direct）\n");
        } else if (!root) {
            sb.append("Miracast: 组网可用，但无 root，无法被无线显示器列表发现\n");
        } else {
            sb.append("Miracast: 具备前提（Wi-Fi Direct + root），需实机验证 Win+K 连接\n");
        }
        return sb.toString();
    }
}
