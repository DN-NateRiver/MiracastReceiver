package top.jast.miracastreceiver.legacy43.dlna;

import android.content.Context;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

import top.jast.miracastreceiver.legacy43.ui.SurfaceRegistry;
import top.jast.miracastreceiver.legacy43.util.Logs;

import java.io.IOException;

/**
 * 用系统 MediaPlayer 实现 DLNA 渲染（API 18 没有 media3 / ExoPlayer）。
 *
 * 上游用 ExoPlayer；这里改为：SetAVTransportURI 记录 URI，Play 时等待播放页 Surface 就绪后
 * setDataSource → prepareAsync → start，每秒回报进度（FR-08 / FR-09），音量映射到 STREAM_MUSIC（FR-10）。
 */
public class DlnaPlayer implements RendererState.Listener {
    private static final String TAG = "DlnaPlayer";

    public interface Host {
        /** 需要把播放页拉到前台（已在非 UI 线程调用）。 */
        void showPlayer(String mode);
    }

    private final Context context;
    private final RendererState state;
    private final Host host;
    private final AudioManager audioManager;
    private final Handler main = new Handler(Looper.getMainLooper());

    private MediaPlayer player;
    private volatile boolean preparing;
    private volatile long activeSession = -1;
    private volatile boolean wantPlay;
    private final Runnable progressTask = new Runnable() {
        @Override
        public void run() {
            MediaPlayer p = player;
            if (p != null && activeSession >= 0) {
                try {
                    int pos = p.getCurrentPosition();
                    int dur = p.getDuration();
                    state.onPlayerProgress(activeSession, pos, dur, p.isPlaying());
                } catch (IllegalStateException e) {
                    // 播放器已释放
                }
            }
            main.postDelayed(this, 1000);
        }
    };

    public DlnaPlayer(Context context, RendererState state, Host host) {
        this.context = context.getApplicationContext();
        this.state = state;
        this.host = host;
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
        state.setListener(this);
        main.post(progressTask);
    }

    public void release() {
        main.removeCallbacks(progressTask);
        releasePlayer();
    }

    @Override
    public void onSetUri(String uri, String metadata) {
        releasePlayer();
        wantPlay = false;
        activeSession = state.getMediaSessionId();
        if (RendererState.isImageUri(uri)) {
            Logs.w(TAG, "image push not supported yet: " + uri);
        }
    }

    @Override
    public void onPlay() {
        wantPlay = true;
        final String uri = state.getUri();
        final long session = state.getMediaSessionId();
        if (uri.length() == 0) return;
        if (host != null) host.showPlayer("DLNA");
        new Thread(new Runnable() {
            @Override
            public void run() {
                playInternal(uri, session);
            }
        }, "dlna-play").start();
    }

    private void playInternal(String uri, long session) {
        try {
            Surface surface;
            try {
                surface = SurfaceRegistry.await(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (surface == null) {
                Logs.w(TAG, "no surface for playback; aborting");
                return;
            }
            MediaPlayer p = new MediaPlayer();
            p.setAudioStreamType(AudioManager.STREAM_MUSIC);
            p.setDataSource(context, Uri.parse(uri));
            p.setSurface(surface);
            p.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
                @Override
                public void onPrepared(MediaPlayer mp) {
                    preparing = false;
                    if (session != activeSession) {
                        releasePlayer();
                        return;
                    }
                    if (pendingSeekMs > 0) {
                        mp.seekTo((int) Math.min(Integer.MAX_VALUE, pendingSeekMs));
                        pendingSeekMs = -1;
                    }
                    mp.start();
                    state.setPlaying();
                    Logs.i(TAG, "playing " + state.getUri());
                }
            });
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) {
                    Logs.i(TAG, "playback completed");
                    state.onPlayerEnded(session, false);
                    releasePlayer();
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer mp, int what, int extra) {
                    Logs.e(TAG, "MediaPlayer error what=" + what + " extra=" + extra + " uri=" + state.getUri());
                    state.onPlayerEnded(session, true);
                    releasePlayer();
                    return true;
                }
            });
            p.setOnBufferingUpdateListener(new MediaPlayer.OnBufferingUpdateListener() {
                @Override
                public void onBufferingUpdate(MediaPlayer mp, int percent) {
                    Logs.d(TAG, "buffering " + percent + "%");
                }
            });
            synchronized (this) {
                player = p;
            }
            preparing = true;
            p.prepareAsync();
        } catch (IOException e) {
            Logs.e(TAG, "setDataSource failed for " + uri, e);
            state.onPlayerEnded(session, true);
            releasePlayer();
        } catch (IllegalStateException e) {
            Logs.e(TAG, "player state error", e);
            releasePlayer();
        }
    }

    @Override
    public void onPause() {
        MediaPlayer p = player;
        try {
            if (p != null && p.isPlaying()) p.pause();
        } catch (IllegalStateException e) {
            Logs.w(TAG, "pause: " + e);
        }
    }

    @Override
    public void onStop() {
        wantPlay = false;
        activeSession = -1;
        releasePlayer();
    }

    @Override
    public void onSeek(long positionMs) {
        MediaPlayer p = player;
        if (p == null) {
            // 还没准备好：记住位置，准备完成后跳转
            pendingSeekMs = positionMs;
            return;
        }
        try {
            p.seekTo((int) Math.min(Integer.MAX_VALUE, positionMs));
        } catch (IllegalStateException e) {
            Logs.w(TAG, "seek: " + e);
        }
    }

    private volatile long pendingSeekMs = -1;

    @Override
    public void onVolume(int volume) {
        int max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, volume * max / 100, 0);
    }

    @Override
    public void onMute(boolean muted) {
        audioManager.setStreamMute(AudioManager.STREAM_MUSIC, muted);
    }

    private void releasePlayer() {
        MediaPlayer p;
        synchronized (this) {
            p = player;
            player = null;
        }
        if (p != null) {
            try { p.stop(); } catch (Throwable ignored) {}
            try { p.release(); } catch (Throwable ignored) {}
            Logs.i(TAG, "player released");
        }
    }

}

