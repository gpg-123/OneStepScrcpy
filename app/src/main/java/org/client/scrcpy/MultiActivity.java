package org.client.scrcpy;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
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

import java.util.ArrayList;
import java.util.List;

/**
 * 多手机控制：同一个界面里同时控制多台被控手机（最多 4 台）。
 *
 * OneStep 风格布局：
 *  - 一台手机作为"焦点"，是一个大窗口，接收触控；
 *  - 其余手机缩成小窗口，竖着排成一列，贴在大窗口的左边或右边；
 *  - 点击小窗口，它就变成焦点，原来的焦点缩成小窗口；
 *  - 按住大窗口顶部的拖动条，向小窗口所在的那一侧拖，松手后大窗口和小窗口列互换左右位置。
 *
 * 不依赖 MainActivity，直接使用 SendCommands（推送并启动 server）+ Session（画面和触控）。
 * 每台手机使用不同的本地转发端口（7108、7109…），不会和单机界面（7008）冲突。
 */
public class MultiActivity extends Activity {

    private static final String TAG = "Scrcpy";
    private static final int SLOT_COUNT = 4;
    private static final int BASE_LOCAL_PORT = 7108;

    // 为了同时跑多路，画质先压低一点
    private static final int MAX_SIZE = 1280;
    private static final int BIT_RATE = 2 * 1024 * 1024;
    private static final int FRAME_RATE = 30;

    // 还没拿到被控手机分辨率时，用常见的竖屏比例占位
    private static final int[] DEFAULT_REMOTE_SIZE = {1080, 2340};

    // 小窗口那一列占舞台宽度的比例
    private static final float THUMB_AREA_RATIO = 0.26f;
    // 拖动大窗口超过舞台宽度的这个比例，松手后就换边
    private static final float DRAG_SWAP_RATIO = 0.2f;
    private static final int HANDLE_HEIGHT_DP = 22;

    private static final int COLOR_FOCUS = 0xFF3D8BFF;
    private static final int COLOR_THUMB = 0xFF555555;

    private static final String PREFS = "multi_prefs";

    private static class Slot {
        final int index;
        final int localPort;
        FrameLayout frame;
        TextView handle;
        EditText addrEdit;
        SurfaceView view;
        TextView statusView;
        volatile Surface surface;
        volatile int surfaceW;
        volatile int surfaceH;
        volatile Session session;
        // 0=未连接 1=连接中 2=已断开/失败
        volatile int state = 0;
        volatile boolean focused = false;
        // 这一路是否参与布局（地址框里填了地址才算）
        boolean active = false;
        // 等待 Surface 就绪时的重试次数
        int retries = 0;
        // 最近一次得到的被控手机分辨率，以及当前布局所依据的分辨率
        int[] lastSize = null;
        int laidW = 0;
        int laidH = 0;

        Slot(int index) {
            this.index = index;
            this.localPort = BASE_LOCAL_PORT + index;
        }
    }

    private final Slot[] slots = new Slot[SLOT_COUNT];
    private int focusIndex = 0;
    // 小窗口那一列是否在右边
    private boolean thumbOnRight = true;
    private boolean dragging = false;

    private FrameLayout stage;
    private LinearLayout addrPanel;
    private Button toggleBtn;

    private final Runnable statusTicker = new Runnable() {
        @Override
        public void run() {
            refreshStatus();
            if (!isFinishing()) {
                getWindow().getDecorView().postDelayed(this, 1000);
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

        // 顶部：地址输入框（可收起）+ 按钮行
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.VERTICAL);
        controls.setPadding(dp(8), dp(4), dp(8), dp(4));

        addrPanel = new LinearLayout(this);
        addrPanel.setOrientation(LinearLayout.VERTICAL);
        for (int i = 0; i < SLOT_COUNT; i++) {
            EditText edit = new EditText(this);
            edit.setHint("手机" + (i + 1) + " 地址，例如 192.168.1.20:5555");
            edit.setHintTextColor(Color.GRAY);
            edit.setTextColor(Color.WHITE);
            edit.setSingleLine(true);
            edit.setInputType(InputType.TYPE_CLASS_TEXT);
            addrPanel.addView(edit, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            slots[i].addrEdit = edit;
        }
        controls.addView(addrPanel);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        Button startBtn = new Button(this);
        startBtn.setText("开始连接");
        startBtn.setOnClickListener(v -> startAll());
        Button stopBtn = new Button(this);
        stopBtn.setText("停止");
        stopBtn.setOnClickListener(v -> stopAll());
        toggleBtn = new Button(this);
        toggleBtn.setText("收起地址");
        toggleBtn.setOnClickListener(v -> setAddrPanelVisible(addrPanel.getVisibility() != View.VISIBLE));
        buttons.addView(startBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(stopBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        buttons.addView(toggleBtn, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        controls.addView(buttons);

        root.addView(controls, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 舞台：所有手机的画面都放在这里，位置和大小由 layoutStage() 决定
        stage = new FrameLayout(this);
        for (int i = 0; i < SLOT_COUNT; i++) {
            stage.addView(buildSlotView(slots[i]));
        }
        stage.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                stage.post(this::layoutStage);
            }
        });
        root.addView(stage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    private View buildSlotView(final Slot slot) {
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));
        frame.setBackgroundColor(COLOR_THUMB);
        slot.frame = frame;

        SurfaceView sv = new SurfaceView(this);
        slot.view = sv;
        frame.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 拖动条：只在焦点大窗口上显示，用来拖动换边
        TextView handle = new TextView(this);
        handle.setText("⇆ 拖动这里换边");
        handle.setTextColor(Color.WHITE);
        handle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        handle.setGravity(Gravity.CENTER);
        handle.setVisibility(View.GONE);
        slot.handle = handle;
        FrameLayout.LayoutParams hlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(HANDLE_HEIGHT_DP));
        hlp.gravity = Gravity.TOP | Gravity.START;
        frame.addView(handle, hlp);
        handle.setOnTouchListener(new View.OnTouchListener() {
            private float downX;

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX();
                        dragging = true;
                        slot.frame.bringToFront();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = ev.getRawX() - downX;
                        float min = -slot.frame.getLeft();
                        float max = stage.getWidth() - slot.frame.getRight();
                        slot.frame.setTranslationX(Math.max(min, Math.min(max, dx)));
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float dx = ev.getRawX() - downX;
                        dragging = false;
                        finishDrag(slot, dx);
                        return true;
                    }
                    default:
                        return true;
                }
            }
        });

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
            if (!slot.focused) {
                // 小窗口：点一下切换成焦点，不把触控转发给手机
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    setFocus(slot.index);
                }
                return true;
            }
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

    // ------------------------------------------------------------ 焦点和布局

    private void setFocus(int index) {
        if (index < 0 || index >= SLOT_COUNT || index == focusIndex || !slots[index].active) {
            return;
        }
        focusIndex = index;
        layoutStage();
    }

    private List<Slot> activeSlots() {
        List<Slot> list = new ArrayList<>();
        for (Slot slot : slots) {
            if (slot.active) {
                list.add(slot);
            }
        }
        return list;
    }

    /** 拖动结束：拖过阈值且方向朝着小窗口那一侧就换边，否则弹回原位。 */
    private void finishDrag(Slot slot, float dx) {
        float threshold = stage.getWidth() * DRAG_SWAP_RATIO;
        boolean swap = (thumbOnRight && dx > threshold) || (!thumbOnRight && dx < -threshold);
        if (swap) {
            thumbOnRight = !thumbOnRight;
            layoutStage();
        } else {
            slot.frame.animate().translationX(0).setDuration(150).start();
        }
    }

    /** 被控手机当前的屏幕分辨率（方向已经考虑旋转）；还没连上时用占位值。 */
    private int[] remoteSize(Slot slot) {
        Session s = slot.session;
        if (s != null) {
            int[] r = s.getOrientedRemoteSize(false);
            if (r[0] > 0 && r[1] > 0) {
                slot.lastSize = r;
                return r;
            }
        }
        return slot.lastSize != null ? slot.lastSize : DEFAULT_REMOTE_SIZE;
    }

    /**
     * OneStep 布局：一个焦点大窗口 + 一列小窗口（左边或右边）。
     * 只有一台手机时，大窗口占满整个舞台。
     * 每个画面按被控手机的宽高比缩放，居中放进自己的格子，保证不变形、触控坐标准确。
     */
    private void layoutStage() {
        if (dragging) {
            return;
        }
        int sw = stage.getWidth();
        int sh = stage.getHeight();
        if (sw <= 0 || sh <= 0) {
            return;
        }
        List<Slot> act = activeSlots();
        for (Slot slot : slots) {
            slot.frame.setVisibility(slot.active ? View.VISIBLE : View.GONE);
        }
        if (act.isEmpty()) {
            return;
        }
        Slot focus = slots[focusIndex].active ? slots[focusIndex] : act.get(0);
        focusIndex = focus.index;

        int n = act.size();
        int gap = dp(4);
        int fx = 0;
        int fw = sw;
        int tx = 0;
        int tw = 0;
        if (n > 1) {
            tw = Math.round(sw * THUMB_AREA_RATIO);
            fw = sw - tw - gap;
            if (thumbOnRight) {
                fx = 0;
                tx = sw - tw;
            } else {
                tx = 0;
                fx = tw + gap;
            }
        }

        place(focus, fx, 0, fw, sh, true, n > 1);

        int others = n - 1;
        int k = 0;
        for (Slot slot : act) {
            if (slot == focus) {
                continue;
            }
            int bh = sh / others;
            place(slot, tx, k * bh, tw, bh, false, false);
            k++;
        }
    }

    private void place(Slot slot, int bx, int by, int bw, int bh, boolean focused, boolean withHandle) {
        int pad = dp(2);
        int handleH = withHandle ? dp(HANDLE_HEIGHT_DP) : 0;
        int[] r = remoteSize(slot);
        int availW = Math.max(1, bw - 2 * pad);
        int availH = Math.max(1, bh - 2 * pad - handleH);
        float scale = Math.min((float) availW / r[0], (float) availH / r[1]);
        int w = Math.max(1, Math.round(r[0] * scale));
        int h = Math.max(1, Math.round(r[1] * scale));

        int frameW = w + 2 * pad;
        int frameH = h + 2 * pad + handleH;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(frameW, frameH);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = bx + (bw - frameW) / 2;
        lp.topMargin = by + (bh - frameH) / 2;
        slot.frame.setLayoutParams(lp);
        slot.frame.setTranslationX(0);

        // 画面和状态文字都让出顶部的拖动条
        FrameLayout.LayoutParams svlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        svlp.topMargin = handleH;
        slot.view.setLayoutParams(svlp);
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        stlp.gravity = Gravity.TOP | Gravity.START;
        stlp.topMargin = handleH;
        slot.statusView.setLayoutParams(stlp);
        slot.handle.setVisibility(withHandle ? View.VISIBLE : View.GONE);

        slot.focused = focused;
        slot.laidW = r[0];
        slot.laidH = r[1];
        slot.frame.setBackgroundColor(focused ? COLOR_FOCUS : COLOR_THUMB);
        slot.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, focused ? 12 : 10);
    }

    private void refreshStatus() {
        boolean sizeChanged = false;
        for (Slot slot : slots) {
            if (!slot.active) {
                continue;
            }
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

            int[] r = remoteSize(slot);
            if (r[0] != slot.laidW || r[1] != slot.laidH) {
                sizeChanged = true;
            }
        }
        // 刚连上拿到真实分辨率，或被控手机旋转后，重新按新的宽高比摆放
        if (sizeChanged) {
            layoutStage();
        }
    }

    private void setAddrPanelVisible(boolean visible) {
        addrPanel.setVisibility(visible ? View.VISIBLE : View.GONE);
        toggleBtn.setText(visible ? "收起地址" : "展开地址");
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
        // 连接开始后收起地址框，给画面腾出空间
        setAddrPanelVisible(false);

        int firstActive = -1;
        for (int i = 0; i < SLOT_COUNT; i++) {
            boolean on = !TextUtils.isEmpty(addrs[i]);
            slots[i].active = on;
            slots[i].retries = 0;
            slots[i].state = on ? 1 : 0;
            if (on && firstActive < 0) {
                firstActive = i;
            }
        }
        focusIndex = firstActive;
        // 立刻按新的手机数量排版，这样各个画面的 Surface 在连接期间就能创建好
        layoutStage();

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
            options.setEnableAudioForward(false); // 多路同时出声会很吵，先关掉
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
            if (slot.retries++ < 20) {
                // Surface 还没创建好，稍等再试
                stage.postDelayed(() -> beginSession(slot), 300);
            } else {
                Log.e(TAG, "[slot" + slot.index + "] surface not ready");
                slot.state = 2;
            }
            return;
        }
        Session session = new Session("phone" + (slot.index + 1));
        session.setCallbacks(new Session.Callbacks() {
            @Override
            public void loadNewRotation() {
                // 被控手机旋转了：Session 已经交换了分辨率，这里重新摆放画面
                runOnUiThread(MultiActivity.this::layoutStage);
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
