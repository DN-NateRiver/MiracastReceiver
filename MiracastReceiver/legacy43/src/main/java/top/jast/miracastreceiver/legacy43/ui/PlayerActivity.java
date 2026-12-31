package top.jast.miracastreceiver.legacy43.ui;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.TextView;

import top.jast.miracastreceiver.legacy43.R;
import top.jast.miracastreceiver.legacy43.service.ReceiverService;
import top.jast.miracastreceiver.legacy43.service.Host;

/**
 * 投屏播放页：一块全屏 SurfaceView，供 DLNA（MediaPlayer）与 Miracast（MediaCodec）共用。
 * 按返回键：通知服务结束当前投屏并退出。
 */
public class PlayerActivity extends Activity implements SurfaceHolder.Callback {
    public static final String EXTRA_MODE = "mode";
    public static final String MODE_DLNA = "DLNA";
    public static final String MODE_MIRACAST = "MIRACAST";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile PlayerActivity current;

    private TextView overlay;

    public static boolean isShowing() {
        return current != null;
    }

    /** 更新左上角提示文字（任意线程）。 */
    public static void setOverlay(final int textRes) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                PlayerActivity a = current;
                if (a != null && a.overlay != null) a.overlay.setText(textRes);
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_player);
        overlay = (TextView) findViewById(R.id.overlay);
        SurfaceView sv = (SurfaceView) findViewById(R.id.surface);
        sv.getHolder().addCallback(this);
        String mode = getIntent().getStringExtra(EXTRA_MODE);
        if (MODE_MIRACAST.equals(mode)) {
            overlay.setText(R.string.player_miracast);
        } else if (MODE_DLNA.equals(mode)) {
            overlay.setText(R.string.player_dlna);
        }
        current = this;
    }

    @Override
    protected void onDestroy() {
        current = null;
        super.onDestroy();
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        android.util.Log.i("Player", "surface created: " + holder.getSurface());
        SurfaceRegistry.set(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        SurfaceRegistry.set(holder.getSurface());
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        android.util.Log.i("Player", "surface destroyed");
        SurfaceRegistry.set(null);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK || keyCode == KeyEvent.KEYCODE_HOME
            || keyCode == KeyEvent.KEYCODE_MEDIA_STOP) {
            Context app = getApplicationContext();
            if (app instanceof Host) {
                ((Host) app).stopPlaybackFromUi();
            }
            finish();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 用户按 Home 离开播放页：视为停止投屏
        if (!isFinishing()) {
            Context app = getApplicationContext();
            if (app instanceof Host) {
                ((Host) app).stopPlaybackFromUi();
            }
        }
    }
}
