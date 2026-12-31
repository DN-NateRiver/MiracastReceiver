package top.jast.miracastreceiver.legacy43.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import top.jast.miracastreceiver.legacy43.R;
import top.jast.miracastreceiver.legacy43.service.ReceiverService;
import top.jast.miracastreceiver.legacy43.util.AppPrefs;
import top.jast.miracastreceiver.legacy43.util.Diagnostics;
import top.jast.miracastreceiver.legacy43.util.Logs;

import java.io.File;

/**
 * 主界面（遥控器可操作）：状态、设置、自检。
 */
public class MainActivity extends Activity {
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView name;
    private TextView ip;
    private TextView statusDlna;
    private TextView statusMiracast;
    private TextView hint;
    private TextView diagnostics;
    private CheckBox autoStart;
    private CheckBox allow1080p60;
    private Button decoder;
    private volatile boolean visible;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (visible) main.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Logs.init(this);
        setContentView(R.layout.activity_main);
        name = (TextView) findViewById(R.id.device_name);
        ip = (TextView) findViewById(R.id.ip);
        statusDlna = (TextView) findViewById(R.id.status_dlna);
        statusMiracast = (TextView) findViewById(R.id.status_miracast);
        hint = (TextView) findViewById(R.id.hint_dlna);
        diagnostics = (TextView) findViewById(R.id.diagnostics);
        autoStart = (CheckBox) findViewById(R.id.check_autostart);
        allow1080p60 = (CheckBox) findViewById(R.id.check_1080p60);
        decoder = (Button) findViewById(R.id.btn_decoder);

        autoStart.setChecked(AppPrefs.autoStart(this));
        allow1080p60.setChecked(AppPrefs.allow1080p60(this));
        autoStart.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                AppPrefs.setAutoStart(MainActivity.this, v);
            }
        });
        allow1080p60.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton b, boolean v) {
                AppPrefs.setAllow1080p60(MainActivity.this, v);
                ReceiverService s = ReceiverService.get();
                if (s != null) s.restartMiracast();
            }
        });

        findViewById(R.id.btn_rename).setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                showRenameDialog();
            }
        });
        findViewById(R.id.btn_restart).setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                ReceiverService.stop(MainActivity.this);
                main.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        ReceiverService.start(MainActivity.this);
                    }
                }, 500);
            }
        });
        decoder.setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                showDecoderDialog();
            }
        });
        findViewById(R.id.btn_export).setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                exportLogs();
            }
        });
        findViewById(R.id.btn_clear).setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                Logs.clear();
                Toast.makeText(MainActivity.this, R.string.saving, Toast.LENGTH_SHORT).show();
            }
        });
        findViewById(R.id.btn_refresh).setOnClickListener(new android.view.View.OnClickListener() {
            @Override
            public void onClick(android.view.View v) {
                runDiagnostics();
            }
        });
        updateDecoderButton();
        ReceiverService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        refreshStatus();
        main.postDelayed(refresh, 2000);
        runDiagnostics();
    }

    @Override
    protected void onPause() {
        visible = false;
        main.removeCallbacks(refresh);
        super.onPause();
    }

    private void refreshStatus() {
        String n = AppPrefs.deviceName(this);
        name.setText(n);
        hint.setText(getString(R.string.hint_phone_dlna) + n + getString(R.string.hint_phone_dlna_tail));
        String addr = top.jast.miracastreceiver.legacy43.util.NetUtil.localIpv4();
        ip.setText(getString(R.string.ip_label) + ": " + (addr == null ? getString(R.string.ip_unknown) : addr));
        statusDlna.setText(getString(R.string.status_dlna) + "：" + ReceiverService.dlnaStatus());
        statusMiracast.setText(getString(R.string.status_miracast) + "：" + ReceiverService.miracastStatus());
    }

    private void runDiagnostics() {
        diagnostics.setText("…");
        final Context app = getApplicationContext();
        new Thread(new Runnable() {
            @Override
            public void run() {
                final String report;
                String tmp;
                try {
                    tmp = Diagnostics.build(app);
                } catch (Throwable t) {
                    tmp = "自检失败: " + t;
                }
                report = tmp;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        diagnostics.setText(report);
                    }
                });
            }
        }, "diagnostics").start();
    }

    private void showRenameDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine(true);
        input.setText(AppPrefs.deviceName(this));
        new AlertDialog.Builder(this)
            .setTitle(R.string.device_name_label)
            .setView(input)
            .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    String value = input.getText().toString().trim();
                    if (value.length() == 0) value = AppPrefs.defaultName(MainActivity.this);
                    AppPrefs.setDeviceName(MainActivity.this, value);
                    ReceiverService s = ReceiverService.get();
                    if (s != null) s.onNameChanged(value);
                    refreshStatus();
                }
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
        input.requestFocus();
    }

    private void showDecoderDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT);
        input.setSingleLine(true);
        input.setText(AppPrefs.decoderName(this));
        input.setHint("OMX.MTK.VIDEO.DECODER.AVC");
        new AlertDialog.Builder(this)
            .setTitle(R.string.decoder_name)
            .setView(input)
            .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    AppPrefs.setDecoderName(MainActivity.this, input.getText().toString());
                    updateDecoderButton();
                    ReceiverService s = ReceiverService.get();
                    if (s != null) s.restartMiracast();
                }
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void updateDecoderButton() {
        String d = AppPrefs.decoderName(this);
        decoder.setText(getString(R.string.decoder_name) + (d.length() == 0 ? "" : ": " + d));
    }

    private void exportLogs() {
        File out = Logs.exportCombined(this);
        if (out == null) {
            Toast.makeText(this, "导出失败", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent share = new Intent(Intent.ACTION_SEND);
        share.setType("text/plain");
        share.putExtra(Intent.EXTRA_STREAM, Uri.fromFile(out));
        share.putExtra(Intent.EXTRA_SUBJECT, "MiracastReceiver legacy43 日志");
        try {
            startActivity(Intent.createChooser(share, out.getName()));
        } catch (Throwable t) {
            Toast.makeText(this, "日志已保存到 " + out.getAbsolutePath(), Toast.LENGTH_LONG).show();
        }
        Toast.makeText(this, out.getAbsolutePath(), Toast.LENGTH_LONG).show();
    }
}
