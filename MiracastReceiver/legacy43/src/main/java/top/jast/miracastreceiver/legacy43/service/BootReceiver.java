package top.jast.miracastreceiver.legacy43.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import top.jast.miracastreceiver.legacy43.util.AppPrefs;
import top.jast.miracastreceiver.legacy43.util.Logs;

/** 开机自启（FR-21）：不打开界面，只拉起接收服务。 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            if (!AppPrefs.autoStart(context)) return;
            Logs.init(context);
            Logs.i("Boot", "boot completed, starting receiver service");
            ReceiverService.start(context);
        }
    }
}
