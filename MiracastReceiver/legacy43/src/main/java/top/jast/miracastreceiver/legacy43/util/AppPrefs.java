package top.jast.miracastreceiver.legacy43.util;

import android.content.Context;
import android.content.SharedPreferences;

/** 应用设置（FR-20 / FR-21 / FR-23 等）。 */
public final class AppPrefs {
    private static final String FILE = "legacy43_prefs";
    private static final String KEY_NAME = "device_name";
    private static final String KEY_AUTOSTART = "autostart";
    private static final String KEY_ALLOW_1080P60 = "allow_1080p60";
    private static final String KEY_DECODER = "decoder_name";

    private AppPrefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    /** 默认名称：客厅电视-xxxx（4 位十六进制，来自设备序列号或随机）。 */
    public static String deviceName(Context c) {
        String name = sp(c).getString(KEY_NAME, null);
        if (name != null && name.trim().length() > 0) return name.trim();
        return defaultName(c);
    }

    public static String defaultName(Context c) {
        return "客厅电视-" + Integer.toHexString((c.getPackageName().hashCode() ^ c.hashCode()) & 0xFFFF).toUpperCase(java.util.Locale.US);
    }

    public static void setDeviceName(Context c, String name) {
        String n = name == null ? "" : name.trim();
        if (n.length() > 32) n = n.substring(0, 32);
        sp(c).edit().putString(KEY_NAME, n).commit();
    }

    public static boolean autoStart(Context c) {
        return sp(c).getBoolean(KEY_AUTOSTART, true);
    }

    public static void setAutoStart(Context c, boolean v) {
        sp(c).edit().putBoolean(KEY_AUTOSTART, v).commit();
    }

    public static boolean allow1080p60(Context c) {
        return sp(c).getBoolean(KEY_ALLOW_1080P60, false);
    }

    public static void setAllow1080p60(Context c, boolean v) {
        sp(c).edit().putBoolean(KEY_ALLOW_1080P60, v).commit();
    }

    public static String decoderName(Context c) {
        return sp(c).getString(KEY_DECODER, "");
    }

    public static void setDecoderName(Context c, String v) {
        sp(c).edit().putString(KEY_DECODER, v == null ? "" : v.trim()).commit();
    }

    private static final String KEY_UUID = "device_uuid";

    /** 设备 UUID（UPnP UDN / SSDP USN），首次生成后固定。 */
    public static String deviceUuid(Context c) {
        SharedPreferences p = sp(c);
        String id = p.getString(KEY_UUID, null);
        if (id != null) return id;
        id = java.util.UUID.randomUUID().toString();
        p.edit().putString(KEY_UUID, id).commit();
        return id;
    }
}
