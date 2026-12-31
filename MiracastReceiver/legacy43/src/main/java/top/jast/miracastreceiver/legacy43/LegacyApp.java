package top.jast.miracastreceiver.legacy43;

import android.app.Application;

import top.jast.miracastreceiver.legacy43.service.ReceiverService;
import top.jast.miracastreceiver.legacy43.service.Host;
import top.jast.miracastreceiver.legacy43.util.Logs;

/** Application：持有接收服务的引用，供播放页 / 主界面在任意线程回调。 */
public class LegacyApp extends Application implements Host {
    private volatile ReceiverService service;

    public void attachService(ReceiverService s) {
        service = s;
    }

    public ReceiverService service() {
        return service;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Logs.init(this);
        final Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable ex) {
                Logs.e("Crash", "uncaught on " + thread.getName(), ex);
                android.util.Log.e("Crash", "uncaught on " + thread.getName(), ex);
                // 先把异常写入文件，再交给原先的默认处理器（进程退出）；
                // 不能再调用 getDefaultUncaughtExceptionHandler()，那已是本处理器，会无限递归
                if (previous != null && previous != this) previous.uncaughtException(thread, ex);
                else System.exit(2);
            }
        });
    }

    @Override
    public void stopPlaybackFromUi() {
        ReceiverService s = service;
        if (s != null) s.stopPlaybackFromUi();
    }

    @Override
    public void showPlayer(String mode) {
        ReceiverService s = service;
        if (s != null) s.showPlayer(mode);
    }
}
