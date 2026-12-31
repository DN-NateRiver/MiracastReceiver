package top.jast.miracastreceiver.legacy43.service;

/** UI 层（Application / Activity）调用接收服务的入口，避免直接依赖 Service 实例。 */
public interface Host {
    /** 用户按返回键 / Home 离开播放页：停止当前投屏。 */
    void stopPlaybackFromUi();

    /** 把播放页拉到前台（任意线程）。mode 为 PlayerActivity.MODE_DLNA / MODE_MIRACAST。 */
    void showPlayer(String mode);
}
