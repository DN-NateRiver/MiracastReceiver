package top.jast.miracastreceiver.legacy43.util;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 极简滚动文件日志（API 18 无 Timber）。
 *
 * 同时写 Logcat 和私有目录下的文本文件：单文件上限 2 MB，保留 5 个；
 * 文件目录优先 {@code getExternalFilesDir}（用户可用文件管理器 / adb 取到），
 * 不可用时回退到 {@code getFilesDir}。
 */
public final class Logs {
    private static final int MAX_FILES = 5;
    private static final long MAX_BYTES = 2L * 1024 * 1024;
    private static final String DIR_NAME = "logs";
    private static final String FILE_PREFIX = "receiver-";

    private static final Object LOCK = new Object();
    private static File dir;
    private static File current;
    private static long currentSize;
    private static final SimpleDateFormat TS = new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US);
    private static final List<String> RECENT = new ArrayList<String>(256);
    private static final int RECENT_LIMIT = 400;

    private Logs() {}

    public static void init(Context context) {
        synchronized (LOCK) {
            if (dir != null) return;
            Context app = context.getApplicationContext();
            File base = null;
            if (Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
                base = app.getExternalFilesDir(null);
            }
            if (base == null) base = app.getFilesDir();
            dir = new File(base, DIR_NAME);
            if (!dir.exists()) dir.mkdirs();
            rotateIfNeeded();
        }
    }

    public static File getLogDir() {
        synchronized (LOCK) {
            return dir;
        }
    }

    public static void d(String tag, String msg) {
        Log.d(tag, msg);
        write("D", tag, msg, null);
    }

    public static void i(String tag, String msg) {
        Log.i(tag, msg);
        write("I", tag, msg, null);
    }

    public static void w(String tag, String msg) {
        Log.w(tag, msg);
        write("W", tag, msg, null);
    }

    public static void w(String tag, String msg, Throwable t) {
        Log.w(tag, msg, t);
        write("W", tag, msg, t);
    }

    public static void e(String tag, String msg, Throwable t) {
        Log.e(tag, msg, t);
        write("E", tag, msg, t);
    }

    public static void e(String tag, String msg) {
        Log.e(tag, msg);
        write("E", tag, msg, null);
    }

    /** 最近若干条日志（内存副本），供主界面快速展示。 */
    public static List<String> recent() {
        synchronized (RECENT) {
            return new ArrayList<String>(RECENT);
        }
    }

    /** 导出目录内全部日志为单个文本文件，返回文件；失败返回 null。 */
    public static File exportCombined(Context context) {
        File logDir = getLogDir();
        if (logDir == null) return null;
        File out = new File(logDir, "export-" + System.currentTimeMillis() + ".txt");
        PrintWriter pw = null;
        try {
            pw = new PrintWriter(new FileWriter(out, true));
            pw.println("==== diagnostics ====");
            pw.println(Diagnostics.build(context));
            pw.println("==== log files ====");
            File[] files = logDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (!f.getName().startsWith(FILE_PREFIX)) continue;
                    pw.println("---- " + f.getName() + " ----");
                    String content = readText(f);
                    pw.print(content);
                    pw.println();
                }
            }
            pw.flush();
            return out;
        } catch (IOException e) {
            Log.e("Logs", "export failed", e);
            return null;
        } finally {
            if (pw != null) pw.close();
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            File[] files = dir == null ? null : dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.getName().startsWith(FILE_PREFIX) || f.getName().startsWith("export-")) {
                        f.delete();
                    }
                }
            }
            current = null;
            currentSize = 0;
            synchronized (RECENT) {
                RECENT.clear();
            }
            rotateIfNeeded();
        }
    }

    private static String readText(File f) {
        StringBuilder sb = new StringBuilder();
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, "UTF-8"));
            }
        } catch (IOException e) {
            sb.append("(read error: ").append(e.getMessage()).append(")");
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) {}
        }
        return sb.toString();
    }

    private static void write(String level, String tag, String msg, Throwable t) {
        String line = TS.format(new Date()) + " " + level + "/" + tag + ": " + msg;
        if (t != null) {
            StringWriter sw = new StringWriter();
            t.printStackTrace(new PrintWriter(sw));
            line += "\n" + sw.toString();
        }
        synchronized (RECENT) {
            RECENT.add(line);
            if (RECENT.size() > RECENT_LIMIT) {
                RECENT.remove(0);
            }
        }
        synchronized (LOCK) {
            if (dir == null) return;
            try {
                rotateIfNeeded();
                if (current == null) return;
                FileWriter w = new FileWriter(current, true);
                try {
                    w.write(line);
                    w.write('\n');
                } finally {
                    w.close();
                }
                currentSize += line.length() + 1;
            } catch (IOException e) {
                // 文件写失败不影响 Logcat
            }
        }
    }

    private static void rotateIfNeeded() {
        if (current != null && currentSize < MAX_BYTES) return;
        if (dir == null) return;
        File[] files = dir.listFiles();
        List<File> ours = new ArrayList<File>();
        if (files != null) {
            for (File f : files) {
                if (f.getName().startsWith(FILE_PREFIX)) ours.add(f);
            }
        }
        // 按名字（含时间戳）排序，删掉最旧的
        java.util.Collections.sort(ours);
        while (ours.size() >= MAX_FILES) {
            ours.remove(0).delete();
        }
        current = new File(dir, FILE_PREFIX + System.currentTimeMillis() + ".log");
        currentSize = 0;
    }
}
