package top.jast.miracastreceiver.legacy43.wfd;

import android.content.Context;
import android.util.Base64;

import top.jast.miracastreceiver.legacy43.util.Logs;
import top.jast.miracastreceiver.legacy43.util.RootShell;

/**
 * WFD IE 注入（FR-14）：用 root 跑 {@link WfdSystemMain}，在特权进程里调用框架 setWFDInfo。
 *
 * 为什么不在应用进程里直接调：需要 signature 级 CONFIGURE_WIFI_DISPLAY（AOSP 4.3 core/res/AndroidManifest.xml）。
 * 为什么不用上游的 libwfdctl.so：那需要 NDK；对 4.3（SELinux 默认 permissive）而言 app_process + root 已足够，
 * 且不依赖 wpa_supplicant 控制 socket 路径。若实机证明此路不通，再启用原生 wfdctl 方案（见需求分析 R-K）。
 */
public final class WfdAdvertiser {
    public enum Result { SUCCESS, ROOT_UNAVAILABLE, FAILED, TIMEOUT, ERROR }

    private static final String TAG = "WfdAd";

    private final Context context;

    public WfdAdvertiser(Context context) {
        this.context = context.getApplicationContext();
    }

    public static boolean isRootAvailable() {
        return RootShell.isRootAvailable();
    }

    /** 注入 Sink IE；port 为宣告的 RTSP 控制端口。 */
    public Result advertise(int port) {
        if (!RootShell.isRootAvailable()) return Result.ROOT_UNAVAILABLE;
        String apk = context.getApplicationInfo().sourceDir;
        String cmd = "/system/bin/app_process -Djava.class.path=" + apk + " /system/bin "
            + WfdSystemMain.class.getName() + " " + port;
        RootShell.Result r = RootShell.run(cmd, 25000L);
        Result result = parse(r);
        Logs.i(TAG, "setWFDInfo via root: " + result + " stdout=" + oneLine(r.stdout) + " stderr=" + oneLine(r.stderr));
        return result;
    }

    /** 同步 P2P 设备名（隐藏 API setDeviceName），需要 root。 */
    public Result setDeviceName(String name) {
        if (!RootShell.isRootAvailable()) return Result.ROOT_UNAVAILABLE;
        String apk = context.getApplicationInfo().sourceDir;
        String encoded = Base64.encodeToString(name.getBytes(), Base64.URL_SAFE | Base64.NO_WRAP);
        String cmd = "/system/bin/app_process -Djava.class.path=" + apk + " /system/bin "
            + WfdSystemMain.class.getName() + " name " + encoded + " 7236";
        RootShell.Result r = RootShell.run(cmd, 15000L);
        Result result = parse(r);
        Logs.i(TAG, "setDeviceName via root: " + result + " stdout=" + oneLine(r.stdout));
        return result;
    }

    static Result parse(RootShell.Result r) {
        if (r == null) return Result.ERROR;
        String out = r.stdout == null ? "" : r.stdout;
        if (out.contains("RESULT=success")) return Result.SUCCESS;
        if (out.contains("RESULT=timeout")) return Result.TIMEOUT;
        if (out.contains("RESULT=failure")) return Result.FAILED;
        if (out.contains("RESULT=error")) return Result.ERROR;
        return r.ok ? Result.ERROR : Result.ROOT_UNAVAILABLE;
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }
}
