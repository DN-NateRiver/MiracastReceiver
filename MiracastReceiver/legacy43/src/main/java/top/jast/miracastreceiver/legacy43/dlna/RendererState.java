package top.jast.miracastreceiver.legacy43.dlna;

import top.jast.miracastreceiver.legacy43.util.Logs;

/**
 * DLNA MediaRenderer 的状态机（移植自上游 DlnaMediaRenderer.kt）。
 * 所有方法线程安全；业务回调（{@link Listener}）在调用方线程上执行。
 */
public class RendererState {
    public enum Transport { STOPPED, PLAYING, PAUSED_PLAYBACK, TRANSITIONING, NO_MEDIA_PRESENT }

    public interface Listener {
        void onSetUri(String uri, String metadata);
        void onPlay();
        void onPause();
        void onStop();
        void onSeek(long positionMs);
        void onVolume(int volume);
        void onMute(boolean muted);
    }

    private String uri = "";
    private String metadata = "";
    private Transport transport = Transport.NO_MEDIA_PRESENT;
    private int volume = 50;
    private boolean muted = false;
    private long position = 0L;
    private long duration = 0L;
    private long mediaSessionId = 0L;
    private Listener listener;

    public synchronized void setListener(Listener l) {
        listener = l;
    }

    public synchronized String getUri() { return uri; }
    public synchronized String getMetadata() { return metadata; }
    public synchronized Transport getTransport() { return transport; }
    public synchronized int getVolume() { return volume; }
    public synchronized boolean isMuted() { return muted; }
    public synchronized long getPosition() { return position; }
    public synchronized long getDuration() { return duration; }
    public synchronized long getMediaSessionId() { return mediaSessionId; }

    public synchronized void setAVTransportURI(String newUri, String meta) {
        mediaSessionId++;
        uri = SoapParser.decodeXmlEntities(newUri);
        metadata = meta == null ? "" : meta;
        position = 0L;
        duration = 0L;
        transport = Transport.STOPPED;
        Logs.i("DLNA", "SetAVTransportURI: " + uri);
        if (listener != null) listener.onSetUri(uri, metadata);
    }

    public synchronized void play() {
        if (uri.length() == 0) return;
        transport = Transport.PLAYING;
        Logs.i("DLNA", "Play");
        if (listener != null) listener.onPlay();
    }

    public synchronized void pause() {
        if (uri.length() == 0) return;
        transport = Transport.PAUSED_PLAYBACK;
        Logs.i("DLNA", "Pause");
        if (listener != null) listener.onPause();
    }

    public synchronized void stop() {
        setStopped();
        Logs.i("DLNA", "Stop");
        if (listener != null) listener.onStop();
    }

    public synchronized void seek(String target) {
        if (uri.length() == 0) return;
        long ms = SoapParser.parseTimeToMs(target);
        position = ms;
        Logs.i("DLNA", "Seek " + target + " -> " + ms + " ms");
        if (listener != null) listener.onSeek(ms);
    }

    public synchronized void setVolume(int v) {
        int nv = Math.max(0, Math.min(100, v));
        if (nv == volume) return;
        volume = nv;
        Logs.i("DLNA", "SetVolume " + volume);
        if (listener != null) listener.onVolume(volume);
    }

    public synchronized void setMute(boolean m) {
        if (m == muted) return;
        muted = m;
        Logs.i("DLNA", "SetMute " + muted);
        if (listener != null) listener.onMute(muted);
    }

    /** 播放器回调：位置与时长；只有当前会话的回调才更新状态。 */
    public synchronized void onPlayerProgress(long sessionId, long posMs, long durMs, boolean playing) {
        if (sessionId != mediaSessionId || uri.length() == 0 || isImageUri(uri)) return;
        position = posMs;
        duration = durMs;
        transport = playing ? Transport.PLAYING : Transport.PAUSED_PLAYBACK;
    }

    /** 播放器自然结束 / 出错。releaseMedia=true 时清空 URI（控制器会看到 STOPPED → NO_MEDIA）。 */
    public synchronized boolean onPlayerEnded(long sessionId, boolean releaseMedia) {
        if (sessionId != mediaSessionId) return false;
        if (releaseMedia) {
            uri = "";
            metadata = "";
            position = 0L;
            duration = 0L;
            transport = Transport.STOPPED;
            mediaSessionId++;
        } else {
            position = 0L;
            setStopped();
        }
        return releaseMedia;
    }

    public synchronized void setPlaying() {
        transport = Transport.PLAYING;
    }

    public synchronized void setPaused() {
        transport = Transport.PAUSED_PLAYBACK;
    }

    public synchronized void setStopped() {
        if (uri.length() > 0 || transport != Transport.NO_MEDIA_PRESENT) {
            transport = Transport.STOPPED;
        }
    }

    public static boolean isImageUri(String u) {
        String clean = u.toLowerCase(java.util.Locale.US);
        int q = clean.indexOf('?');
        if (q >= 0) clean = clean.substring(0, q);
        return clean.endsWith(".jpg") || clean.endsWith(".jpeg") || clean.endsWith(".png")
            || clean.endsWith(".gif") || clean.endsWith(".bmp");
    }
}
