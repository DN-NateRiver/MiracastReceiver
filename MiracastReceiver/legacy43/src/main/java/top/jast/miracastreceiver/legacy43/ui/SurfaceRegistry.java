package top.jast.miracastreceiver.legacy43.ui;

import android.view.Surface;

import java.util.ArrayList;
import java.util.List;

/**
 * 播放页 Surface 的注册表：PlayerActivity 在 surfaceCreated / surfaceDestroyed 时更新，
 * DLNA 播放器与 Miracast 渲染器从这里取当前可用的 {@link Surface}（对应上游 PlayerActivity.miracastSurface）。
 */
public final class SurfaceRegistry {
    public interface Listener {
        void onSurfaceReady(Surface surface);

        void onSurfaceGone();
    }

    private static volatile Surface surface;
    private static final List<Listener> LISTENERS = new ArrayList<Listener>();

    private SurfaceRegistry() {}

    public static Surface get() {
        return surface;
    }

    public static synchronized void set(Surface s) {
        surface = s;
        List<Listener> copy;
        synchronized (LISTENERS) {
            copy = new ArrayList<Listener>(LISTENERS);
        }
        for (Listener l : copy) {
            if (s != null && s.isValid()) l.onSurfaceReady(s);
            else l.onSurfaceGone();
        }
    }

    public static void addListener(Listener l) {
        synchronized (LISTENERS) {
            if (!LISTENERS.contains(l)) LISTENERS.add(l);
        }
    }

    public static void removeListener(Listener l) {
        synchronized (LISTENERS) {
            LISTENERS.remove(l);
        }
    }

    /** 最多等待 {@code timeoutMs} 直到有可用 Surface（播放页已经起来）。 */
    public static Surface await(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            Surface s = surface;
            if (s != null && s.isValid()) return s;
            if (System.currentTimeMillis() >= deadline) return null;
            Thread.sleep(50);
        }
    }
}
