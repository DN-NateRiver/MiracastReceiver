package top.jast.miracastreceiver.legacy43.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 以 root 执行 shell 命令（4.3 时代的 Superuser / 内置 su 均支持 {@code su -c}）。
 *
 * 所有调用都带超时并吞掉异常：没有 root 时返回失败，调用方必须降级而不是崩溃。
 */
public final class RootShell {
    private static final String TAG = "Root";

    public static final class Result {
        public final boolean ok;
        public final String stdout;
        public final String stderr;

        Result(boolean ok, String stdout, String stderr) {
            this.ok = ok;
            this.stdout = stdout;
            this.stderr = stderr;
        }
    }

    private RootShell() {}

    /** 探测 su 是否存在且真正给 root（{@code su -c id} 输出含 uid=0）。 */
    public static boolean isRootAvailable() {
        for (String prefix : suPrefixes()) {
            Result r = exec(prefix, "id", 4000);
            if (r.ok && r.stdout != null && r.stdout.contains("uid=0")) {
                Logs.i(TAG, "root available via: " + prefix);
                return true;
            }
        }
        return false;
    }

    private static List<String> suPrefixes() {
        List<String> l = new ArrayList<String>();
        l.add("su -c");
        l.add("su 0 sh -c");
        l.add("/system/xbin/su -c");
        l.add("/system/bin/su -c");
        return l;
    }

    /** 用默认的几种 su 写法依次尝试，任一成功即返回。 */
    public static Result run(String cmd, long timeoutMs) {
        for (String prefix : suPrefixes()) {
            Result r = exec(prefix, cmd, timeoutMs);
            if (r.ok) return r;
        }
        return new Result(false, "", "no working su");
    }

    /** 执行 {@code <prefix> <cmd>}，把 cmd 作为一个整体参数交给 su / sh。 */
    public static Result exec(String prefix, String cmd, long timeoutMs) {
        List<String> argv = new ArrayList<String>();
        String[] parts = prefix.split(" ");
        for (String p : parts) argv.add(p);
        argv.add(cmd);
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            pb.redirectErrorStream(false);
            p = pb.start();
            final InputStream out = p.getInputStream();
            final InputStream err = p.getErrorStream();
            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            Thread t1 = pump(out, outBuf);
            Thread t2 = pump(err, errBuf);
            t1.start();
            t2.start();
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                try {
                    p.exitValue();
                    break;
                } catch (IllegalThreadStateException e) {
                    if (System.currentTimeMillis() > deadline) {
                        p.destroy();
                        Logs.w(TAG, "timeout: " + cmd);
                        return new Result(false, outBuf.toString("UTF-8"), "timeout");
                    }
                    Thread.sleep(50);
                }
            }
            t1.join(1000);
            t2.join(1000);
            int code = p.exitValue();
            return new Result(code == 0, outBuf.toString("UTF-8"), errBuf.toString("UTF-8"));
        } catch (IOException e) {
            return new Result(false, "", e.getClass().getSimpleName() + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, "", "interrupted");
        } finally {
            if (p != null) p.destroy();
        }
    }

    private static Thread pump(final InputStream in, final ByteArrayOutputStream buf) {
        return new Thread(new Runnable() {
            @Override
            public void run() {
                byte[] b = new byte[4096];
                try {
                    int n;
                    while ((n = in.read(b)) > 0) {
                        buf.write(b, 0, n);
                    }
                } catch (IOException ignored) {
                }
            }
        }, "root-pump");
    }
}
