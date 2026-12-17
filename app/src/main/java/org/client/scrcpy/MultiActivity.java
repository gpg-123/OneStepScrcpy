package org.client.scrcpy;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.Util;

/**
 * 多手机控制原型：同一个界面里并排显示 2 台被控手机，各自独立连接、独立触控。
 *
 * 不依赖 MainActivity，直接使用 SendCommands（推送并启动 server）+ Session（接收画面、发送触控）。
 * 每台手机使用不同的本地转发端口（7108、7109），不会和原来的单机界面（7008）冲突。
 */
public class MultiActivity extends Activity {

    private static final String TAG = "Scrcpy";
    private static final int SLOT_COUNT = 2;
    private static final int BASE_LOCAL_PORT = 7108;

    // 为了同时跑两路，画质先压低一点
    private static final int MAX_SIZE = 1280;
    private static final int BIT_RATE = 2 * 1024 * 1024;
    private static final int FRAME_RATE = 30;

    private static final String PREFS = "multi_prefs";

    private static class Slot {
        final int index;
        final int localPort;
        EditText addrEdit;
        SurfaceView view;
        TextView statusView;
        volatile Surface surface;
        volatile int surfaceW;
        volatile int surfaceH;
        volatile Session session;
        // 状态文字：0=未连接 1=连接中 2=已断开/失败
        volatile int state = 0;

        Slot(int index) {
            this.index = index;
            this.localPort = BASE_LOCAL_PORT + index;
        }
    }

    private final Slot[] slots = new Slot[SLOT_COUNT];
    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (!isFinishing()) {
                View root = getWindow().getDecorView();
                root.postDelayed(this, 1000);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i] = new Slot(i);
        }
        setContentView(buildUi());
        loadAddresses();
        getWindow().getDecorView().postDelayed(statusTicker, 1000);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        getWindow().getDecorView().removeCallbacks(statusTicker);
        stopAll();
    }

    // ------------------------------------------------------------------ UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);

        // 顶部：两个地址输入框 + 开始/停止按钮
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(8), dp(4), dp(8), dp(4));

        for (int i = 0; i < SLOT_COUNT; i++) {
            EditText edit = new EditText(this);
            edit.setHint("手机" + (i + 1) + " 地址，例如 192.168.1.20:5555");
            edit.setHintTextColor(Color.GRAY);
            edit.setTextColor(Color.WHITE);
            edit.setSingleLine(true);
            edit.setInputType(InputType.TYPE_CLASS_TEXT);
            controls.addView(edit, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            slots[i].addrEdit = edit;
        }

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        Button startBtn = new Button(this);
        startBtn.setText("开始连接");
        startBtn.setOnClickListener(v -> startAll());
        Button stopBtn = new Button(this);
        stopBtn.setText("停止");
        stopBtn.setOnClickListener(v -> stopAll());
        buttons.addView(startBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(stopBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        controls.addView(buttons);

        root.addView(controls, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 下面：两个画面并排
        LinearLayout videoRow = new LinearLayout(this);
        videoRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < SLOT_COUNT; i++) {
            videoRow.addView(buildSlotView(slots[i]), new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        }
        root.addView(videoRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private View buildSlotView(final Slot slot) {
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));

        SurfaceView sv = new SurfaceView(this);
        slot.view = sv;
        frame.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0x88000000);
        status.setPadding(dp(6), dp(2), dp(6), dp(2));
        status.setText("手机" + (slot.index + 1) + "：未连接");
        slot.statusView = status;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        frame.addView(status, lp);

        sv.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override
            public void surfaceCreated(SurfaceHolder holder) {
                slot.surface = holder.getSurface();
            }

            @Override
            public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
                slot.surface = holder.getSurface();
                slot.surfaceW = width;
                slot.surfaceH = height;
                final Session s = slot.session;
                if (s != null) {
                    s.setParms(holder.getSurface(), width, height);
                    // resume() 会请求关键帧，放到后台线程，避免在主线程写 socket
                    new Thread(s::resume).start();
                }
            }

            @Override
            public void surfaceDestroyed(SurfaceHolder holder) {
                slot.surface = null;
                Session s = slot.session;
                if (s != null) {
                    s.pause();
                }
            }
        });

        sv.setOnTouchListener((v, event) -> {
            Session s = slot.session;
            if (s == null) {
                return false;
            }
            boolean landscape = getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            return s.touchevent(event, landscape, v.getWidth(), v.getHeight());
        });
        return frame;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void refreshStatus() {
        for (Slot slot : slots) {
            Session s = slot.session;
            String text;
            if (s != null && s.check_socket_connection()) {
                text = "已连接";
            } else if (slot.state == 1 || s != null) {
                text = "连接中…";
            } else if (slot.state == 2) {
                text = "已断开或失败";
            } else {
                text = "未连接";
            }
            slot.statusView.setText("手机" + (slot.index + 1) + "：" + text);
        }
    }

    private void loadAddresses() {
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        for (Slot slot : slots) {
            slot.addrEdit.setText(sp.getString("addr" + slot.index, ""));
        }
    }

    private void saveAddresses() {
        SharedPreferences.Editor ed = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
        for (Slot slot : slots) {
            ed.putString("addr" + slot.index, slot.addrEdit.getText().toString().trim());
        }
        ed.apply();
    }

    // ------------------------------------------------------------- 连接逻辑

    private void startAll() {
        final String[] addrs = new String[SLOT_COUNT];
        boolean any = false;
        for (int i = 0; i < SLOT_COUNT; i++) {
            addrs[i] = slots[i].addrEdit.getText().toString().trim();
            if (!TextUtils.isEmpty(addrs[i])) {
                any = true;
            }
        }
        if (!any) {
            Toast.makeText(this, "请至少输入一台手机的地址", Toast.LENGTH_SHORT).show();
            return;
        }
        saveAddresses();
        stopAll();

        for (int i = 0; i < SLOT_COUNT; i++) {
            if (!TextUtils.isEmpty(addrs[i])) {
                slots[i].state = 1;
            }
        }

        new Thread(() -> {
            // 把 server jar 从 assets 写到内部存储（只需要一次）
            AdbHelper.writeAssetsJarServer(App.mContext);
            for (int i = 0; i < SLOT_COUNT; i++) {
                final Slot slot = slots[i];
                final String addr = addrs[i];
                if (TextUtils.isEmpty(addr)) {
                    continue;
                }
                // 每台手机一个独立线程，互不等待
                new Thread(() -> connectSlot(slot, addr), "connect-" + slot.index).start();
            }
        }, "multi-start").start();
    }

    private void connectSlot(final Slot slot, String addr) {
        try {
            String[] info = Util.getServerHostAndPort(addr);
            String host = info[0];
            int port = Integer.parseInt(info[1]);

            Options options = new Options();
            options.setIp(Scrcpy.LOCAL_IP);
            options.setMaxSize(MAX_SIZE);
            options.setBitRate(BIT_RATE);
            options.setTunnelForward(true);
            options.setEnableAudioForward(false); // 两路同时出声会很吵，原型先关掉
            options.setVideoCodec(Options.CODEC_H264);
            options.setFrameRate(FRAME_RATE);

            SendCommands send = new SendCommands();
            SendCommands.CmdStatus status = send.SendAdbCommands(
                    App.mContext, host, port, slot.localPort, options);
            Log.i(TAG, "[slot" + slot.index + "] SendAdbCommands -> " + status);

            if (status != SendCommands.CmdStatus.SUCCESS) {
                slot.state = 2;
                return;
            }
            runOnUiThread(() -> beginSession(slot));
        } catch (Exception e) {
            Log.e(TAG, "[slot" + slot.index + "] connect failed: " + e);
            slot.state = 2;
        }
    }

    private void beginSession(final Slot slot) {
        if (isFinishing()) {
            return;
        }
        Surface surface = slot.surface;
        if (surface == null || !surface.isValid()) {
            Log.e(TAG, "[slot" + slot.index + "] surface not ready");
            slot.state = 2;
            return;
        }
        Session session = new Session("phone" + (slot.index + 1));
        session.setCallbacks(new Session.Callbacks() {
            @Override
            public void loadNewRotation() {
                // 原型暂不处理被控手机旋转
            }

            @Override
            public void errorDisconnect() {
                slot.state = 2;
                slot.session = null;
            }
        });
        slot.session = session;
        slot.state = 1;
        session.start(surface, Scrcpy.LOCAL_IP + ":" + slot.localPort,
                slot.surfaceH, slot.surfaceW, 50, false);
    }

    private void stopAll() {
        boolean hadAny = false;
        for (Slot slot : slots) {
            Session s = slot.session;
            slot.session = null;
            if (s != null) {
                hadAny = true;
                s.stop();
            }
            slot.state = 0;
        }
        if (hadAny) {
            // 只移除本界面用到的端口转发，不影响别的连接
            new Thread(() -> {
                for (Slot slot : slots) {
                    AdbHelper.adbCmd(App.mContext, "forward", "--remove", "tcp:" + slot.localPort);
                }
            }, "multi-cleanup").start();
        }
    }
}
