package org.client.scrcpy;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 多手机控制，OneStep 风格界面。
 *
 * 屏幕从上到下：
 *  1. 主窗口手机的信息卡片（名称、状态、电量、系统版本、分辨率）；
 *  2. 工具栏：返回 / 主页 / 最近任务（发给主窗口手机），中间是标题，右边是设置；
 *  3. 主窗口手机的常用应用（点一下就在那台手机上打开）；
 *  4. 舞台：永远是 4 个窗口——1 个主窗口 + 一列 3 个小窗口。还没连接手机的窗口显示"+"，点一下添加手机。
 *
 * 其他交互：点小窗口 -> 它变成主窗口；长按小窗口 -> 重新连接/移除；
 * 按住主窗口顶部的拖动条向小窗口一侧拖 -> 大窗口和小窗口列互换左右。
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

    // 窗口格子的大小是固定的，只按这个竖屏比例算，和被控手机当前横竖屏无关
    private static final double CELL_ASPECT = 1080.0 / 2340.0;
    // 主窗口选择"横屏窗口"时，窗口按这个横屏比例排
    private static final double LANDSCAPE_ASPECT = 2340.0 / 1080.0;
    // 拖动大窗口超过舞台宽度的这个比例，松手后就换边
    private static final float DRAG_SWAP_RATIO = 0.2f;
    private static final int HANDLE_HEIGHT_DP = 20;
    // 上半部分三行（信息卡片 / 工具栏 / 常用应用）的最小高度，单位 dp。
    // 屏幕上剩下的高度会按比例再加给这三行。想让上半部分更高就调大，想让窗口更大就调小。
    private static final int TOP_CARD_MIN_DP = 56;
    private static final int TOP_BAR_MIN_DP = 60;
    private static final int TOP_APPS_MIN_DP = 84;
    private static final long LONG_PRESS_MS = 600;
    private static final long INFO_REFRESH_MS = 30_000;

    private static final int COLOR_FOCUS = 0xFF3D8BFF;
    private static final int COLOR_THUMB = 0xFF555555;
    private static final int COLOR_EMPTY = 0xFF1A1A1A;

    private static final String PREFS = "multi_prefs";

    private static final int KEY_BACK = 4;
    private static final int KEY_HOME = 3;
    private static final int KEY_APP_SWITCH = 187;

    // 常见应用的中文名，没有收录的就显示包名最后一段
    private static final String[][] KNOWN_APPS = {
            {"com.ss.android.ugc.aweme", "抖音"},
            {"tv.danmaku.bili", "哔哩哔哩"},
            {"com.tencent.mm", "微信"},
            {"com.tencent.mobileqq", "QQ"},
            {"com.autonavi.minimap", "高德地图"},
            {"com.baidu.BaiduMap", "百度地图"},
            {"com.qiyi.video", "爱奇艺"},
            {"com.taobao.taobao", "淘宝"},
            {"com.jingdong.app.mall", "京东"},
            {"com.eg.android.AlipayGphone", "支付宝"},
            {"com.xingin.xhs", "小红书"},
            {"com.sina.weibo", "微博"},
            {"com.netease.cloudmusic", "网易云音乐"},
            {"com.tencent.qqmusic", "QQ音乐"},
            {"com.zhihu.android", "知乎"},
            {"com.smile.gifmaker", "快手"},
            {"com.sankuai.meituan", "美团"},
            {"com.google.android.youtube", "YouTube"},
            {"org.telegram.messenger", "Telegram"},
            {"com.android.chrome", "Chrome"},
    };

    private static class Slot {
        final int index;
        final int localPort;
        FrameLayout frame;
        TextView handle;
        TextView plus;
        SurfaceView view;
        TextView statusView;
        volatile Surface surface;
        volatile int surfaceW;
        volatile int surfaceH;
        volatile Session session;
        // 0=未连接 1=连接中 2=已断开/失败
        volatile int state = 0;
        volatile boolean focused = false;
        // 画面四周的黑色衬底（画面比窗口小时显示为黑边）
        View letterbox;
        // 这台手机作为主窗口时，是否用横屏窗口显示（由用户用按钮选择，会记住）
        boolean landscape = false;
        // 这个窗口里是否放着一台手机
        boolean active = false;
        String addr = "";
        String serial = null;
        // 等待 Surface 就绪时的重试次数
        int retries = 0;
        // 最近一次得到的被控手机分辨率，以及当前布局所依据的分辨率
        int[] lastSize = null;
        int laidW = 0;
        int laidH = 0;
        // 手机信息（名称、电量等），由后台线程读取
        volatile String infoTitle = "";
        volatile String infoSub = "";
        volatile long infoTime = 0;
        volatile boolean infoLoading = false;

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
    private boolean autoStarted = false;
    private boolean jarReady = false;

    private LinearLayout rootView;
    private LinearLayout topPanel;
    private LinearLayout infoCard;
    private LinearLayout toolBar;
    private HorizontalScrollView appsScroll;
    private int appIconPx = 0;
    private int lastInnerH = 0;

    private FrameLayout stage;
    private TextView topTitle;
    private TextView topSub;
    private TextView orientBtn;
    private LinearLayout appRow;
    private SharedPreferences prefs;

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
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        for (int i = 0; i < SLOT_COUNT; i++) {
            slots[i] = new Slot(i);
            String saved = prefs.getString("addr" + i, "").trim();
            if (!TextUtils.isEmpty(saved)) {
                String serial = computeSerial(saved);
                if (serial != null) {
                    slots[i].addr = saved;
                    slots[i].serial = serial;
                    slots[i].active = true;
                    slots[i].landscape = prefs.getBoolean("land_" + serial, false);
                    slots[i].state = 1;
                }
            }
        }
        focusIndex = firstActiveIndex();
        setContentView(buildUi());
        refreshTopBar();
        refreshApps();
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
        rootView = root;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.BLACK);
        root.setFitsSystemWindows(true);

        // 顶部区域的高度由 layoutStage() 根据窗口排布算出来，这里的数值只是初始值
        LinearLayout top = new LinearLayout(this);
        topPanel = top;
        top.setOrientation(LinearLayout.VERTICAL);
        top.setPadding(dp(8), dp(4), dp(8), dp(4));

        // 1. 信息卡片
        LinearLayout card = new LinearLayout(this);
        infoCard = card;
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(6), dp(16), dp(6));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF1B2430);
        cardBg.setCornerRadius(dp(18));
        card.setBackground(cardBg);
        topTitle = new TextView(this);
        topTitle.setTextColor(Color.WHITE);
        topTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        topTitle.setSingleLine(true);
        topTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        topSub = new TextView(this);
        topSub.setTextColor(0xFF9FB0C3);
        topSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        topSub.setSingleLine(true);
        card.addView(topTitle);
        card.addView(topSub);
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        cardLp.bottomMargin = dp(4);
        top.addView(card, cardLp);

        // 2. 工具栏：返回 / 主页 / 最近任务（又大又宽，方便点按） | 标题 | 设置
        LinearLayout bar = new LinearLayout(this);
        toolBar = bar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.addView(toolButton("◁", v -> sendKeyToFocus(KEY_BACK)), weightLp(1.25f));
        bar.addView(toolButton("○", v -> sendKeyToFocus(KEY_HOME)), weightLp(1.25f));
        bar.addView(toolButton("▢", v -> sendKeyToFocus(KEY_APP_SWITCH)), weightLp(1.25f));
        orientBtn = toolButton("▯", v -> toggleMainOrientation());
        bar.addView(orientBtn, weightLp(1.25f));
        bar.addView(toolButton("⚙", v -> showMainMenu()), weightLp(1.0f));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60));
        barLp.bottomMargin = dp(4);
        top.addView(bar, barLp);

        // 3. 常用应用
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        appsScroll = scroll;
        scroll.setHorizontalScrollBarEnabled(false);
        appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(appRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT));
        top.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(84)));

        root.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(216)));

        // 4. 舞台：高度由 layoutStage() 决定，正好等于大窗口的高度
        stage = new FrameLayout(this);
        for (int i = 0; i < SLOT_COUNT; i++) {
            stage.addView(buildSlotView(slots[i]));
        }
        root.addView(stage, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(300)));

        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) {
                root.post(() -> {
                    layoutStage();
                    if (!autoStarted) {
                        autoStarted = true;
                        autoStart();
                    }
                });
            }
        });
        return root;
    }

    private LinearLayout.LayoutParams weightLp(float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, weight);
        lp.setMargins(dp(3), dp(3), dp(3), dp(3));
        return lp;
    }

    private GradientDrawable roundedBg(int color) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(16));
        return g;
    }

    private TextView toolButton(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        tv.setGravity(Gravity.CENTER);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, roundedBg(0xFF3F5270));
        bg.addState(new int[]{}, roundedBg(0xFF222B38));
        tv.setBackground(bg);
        tv.setOnClickListener(listener);
        return tv;
    }

    private View buildSlotView(final Slot slot) {
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));
        frame.setBackgroundColor(COLOR_THUMB);
        slot.frame = frame;
        // 窗口里还没有手机时，点一下就是添加手机
        frame.setOnClickListener(v -> {
            if (!slot.active) {
                showAddDialog(slot);
            }
        });

        // 黑色衬底放在最底下：窗口大小固定，画面按手机比例缩放居中，多出来的部分就是黑边
        View letterbox = new View(this);
        letterbox.setBackgroundColor(Color.BLACK);
        slot.letterbox = letterbox;
        frame.addView(letterbox, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        SurfaceView sv = new SurfaceView(this);
        slot.view = sv;
        frame.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 空窗口的"+"
        TextView plus = new TextView(this);
        plus.setText("+");
        plus.setTextColor(0xFF8A8A8A);
        plus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 44);
        plus.setGravity(Gravity.CENTER);
        plus.setBackgroundColor(COLOR_EMPTY);
        slot.plus = plus;
        frame.addView(plus, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 拖动条：只在主窗口上显示，用来拖动换边
        TextView handle = new TextView(this);
        handle.setText("⇆ 拖动换边");
        handle.setTextColor(Color.WHITE);
        handle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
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

        // 画面和黑边都用同一个触摸处理：小窗口点哪里都能切换，主窗口只有画面区域转发触控
        View.OnTouchListener touch = (v, event) -> {
            if (!slot.active) {
                // 空窗口：交给 frame 自己的点击（添加手机）
                return false;
            }
            if (!slot.focused) {
                // 小窗口：点一下切换成主窗口，长按弹出菜单，都不把触控转发给手机
                if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                    long held = event.getEventTime() - event.getDownTime();
                    if (held >= LONG_PRESS_MS) {
                        showSlotMenu(slot);
                    } else {
                        setFocus(slot.index);
                    }
                }
                return true;
            }
            if (v != slot.view) {
                return false;
            }
            Session s = slot.session;
            if (s == null) {
                return false;
            }
            boolean controllerLandscape = getResources().getConfiguration().orientation
                    == Configuration.ORIENTATION_LANDSCAPE;
            return s.touchevent(event, controllerLandscape, v.getWidth(), v.getHeight());
        };
        sv.setOnTouchListener(touch);
        frame.setOnTouchListener(touch);
        return frame;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------ 焦点和布局

    private int firstActiveIndex() {
        for (Slot slot : slots) {
            if (slot.active) {
                return slot.index;
            }
        }
        return 0;
    }

    private void setFocus(int index) {
        if (index < 0 || index >= SLOT_COUNT || index == focusIndex || !slots[index].active) {
            return;
        }
        focusIndex = index;
        layoutStage();
        refreshTopBar();
        refreshApps();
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

    private int innerHeight() {
        return rootView.getHeight() - rootView.getPaddingTop() - rootView.getPaddingBottom();
    }

    private void setHeight(View v, int h) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp != null && lp.height != h) {
            lp.height = h;
            v.setLayoutParams(lp);
        }
    }

    /**
     * OneStep 布局：1 个主窗口 + 一列 3 个小窗口（左边或右边），紧密排列、不留空隙。
     *
     * 思路：先由主窗口、小窗口的宽高比和屏幕宽度，算出"整块舞台"能有多高（Hc），
     * 小窗口列 3 个格子各占 Hc/3，所以列的总高度正好等于主窗口高度；
     * 屏幕上剩下的高度全部给上半部分的三行，所以底部不会留白，上半部分的三行也会自动变高。
     * 如果屏幕太矮（比如横屏），则舞台高度受限，左右两边会留一点黑边，整块居中。
     */
    private void layoutStage() {
        if (dragging || rootView == null) {
            return;
        }
        int rw = rootView.getWidth() - rootView.getPaddingLeft() - rootView.getPaddingRight();
        int rh = innerHeight();
        if (rw <= 0 || rh <= 0) {
            return;
        }
        lastInnerH = rh;

        // 上半部分三行的最小高度（竖屏 / 横屏）
        float f = rw > rh ? 0.62f : 1f;
        int cardMin = dp(Math.round(TOP_CARD_MIN_DP * f));
        int barMin = dp(Math.round(TOP_BAR_MIN_DP * f));
        int appsMin = dp(Math.round(TOP_APPS_MIN_DP * f));
        int overhead = dp(16); // 上下内边距 8dp + 行间距 8dp
        int minTop = cardMin + barMin + appsMin + overhead;

        Slot focus = slots[focusIndex];
        int padF = dp(2);
        int padT = dp(1);
        int gap = dp(3);
        int handleH = dp(HANDLE_HEIGHT_DP);

        // 窗口格子永远按固定的竖屏比例算，不随被控手机的横竖屏变化
        double am = CELL_ASPECT;
        double at = CELL_ASPECT;

        // 总宽度 = 主窗口宽 + 间隙 + 小窗口列宽，写成关于 Hc 的一次函数后解出 Hc
        double a = am + at / 3.0;
        double b = -am * (handleH + 2 * padF) + 2 * padF + gap - at * 2 * padT + 2 * padT;
        int hcByWidth = (int) Math.floor((rw - b) / a);
        int hcByHeight = rh - minTop;
        int hc = Math.min(hcByWidth, hcByHeight);
        hc = Math.max(dp(180), hc);
        hc = (hc / 3) * 3; // 3 个小窗口正好均分
        int top = Math.max(minTop, rh - hc);

        // 上半部分三行：在最小高度的基础上，按比例分配多出来的高度
        int rowsTotal = top - overhead;
        int extra = rowsTotal - (cardMin + barMin + appsMin);
        int cardH = cardMin + Math.round(extra * 0.25f);
        int barH = barMin + Math.round(extra * 0.40f);
        int appsH = rowsTotal - cardH - barH;
        setHeight(topPanel, top);
        setHeight(infoCard, cardH);
        setHeight(toolBar, barH);
        setHeight(appsScroll, appsH);
        setHeight(stage, hc);

        int newIcon = Math.max(dp(36), Math.min(dp(58), appsH - dp(24)));
        if (newIcon != appIconPx) {
            appIconPx = newIcon;
            refreshApps();
        }

        // 主窗口格子、小窗口列的宽度，整块左右居中
        int mainCellW = (int) Math.round(am * (hc - handleH - 2 * padF) + 2 * padF);
        int colW = (int) Math.round(at * (hc / 3.0 - 2 * padT) + 2 * padT);
        int groupW = mainCellW + gap + colW;
        int x0 = Math.max(0, (rw - groupW) / 2);
        int mx;
        int tx;
        if (thumbOnRight) {
            mx = x0;
            tx = x0 + mainCellW + gap;
        } else {
            tx = x0;
            mx = x0 + colW + gap;
        }

        // 主窗口：默认是竖屏格子；用户选了"横屏窗口"时，改成横屏形状，占满主窗口一侧的宽度
        int mainCx = mx;
        int mainCw = mainCellW;
        int mainCy = 0;
        int mainCh = hc;
        if (focus.landscape) {
            int margin = dp(4);
            int areaLeft;
            int areaRight;
            if (thumbOnRight) {
                areaLeft = margin;
                areaRight = tx - gap;
            } else {
                areaLeft = tx + colW + gap;
                areaRight = rw - margin;
            }
            int cw = Math.max(dp(120), areaRight - areaLeft);
            int ch = (int) Math.round((cw - 2 * padF) / LANDSCAPE_ASPECT) + 2 * padF + handleH;
            ch = Math.min(ch, hc);
            mainCx = areaLeft;
            mainCw = cw;
            mainCh = ch;
            mainCy = (hc - ch) / 2;
        }
        place(focus, mainCx, mainCy, mainCw, mainCh, true);
        int cellH = hc / 3;
        int k = 0;
        for (Slot slot : slots) {
            if (slot == focus) {
                continue;
            }
            place(slot, tx, k * cellH, colW, cellH, false);
            k++;
        }
    }

    /**
     * 摆放一个窗口。窗口（边框）的大小就是格子的大小，固定不变；
     * 手机画面按它自己的宽高比缩放（不变形）后居中，多出来的部分是黑边。
     */
    private void place(Slot slot, int cx, int cy, int cw, int ch, boolean focused) {
        int pad = focused ? dp(2) : dp(1);
        int handleH = focused ? dp(HANDLE_HEIGHT_DP) : 0;

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(cw, ch);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = cx;
        lp.topMargin = cy;
        slot.frame.setLayoutParams(lp);
        slot.frame.setPadding(pad, pad, pad, pad);
        slot.frame.setTranslationX(0);
        slot.frame.setVisibility(View.VISIBLE);

        // 窗口内部（去掉边框和拖动条）可用的区域，画面在里面缩放居中
        int availW = Math.max(1, cw - 2 * pad);
        int availH = Math.max(1, ch - 2 * pad - handleH);
        int[] r = remoteSize(slot);
        float scale = Math.min((float) availW / r[0], (float) availH / r[1]);
        int w = Math.max(1, Math.round(r[0] * scale));
        int h = Math.max(1, Math.round(r[1] * scale));

        FrameLayout.LayoutParams lblp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lblp.topMargin = handleH;
        slot.letterbox.setLayoutParams(lblp);

        FrameLayout.LayoutParams svlp = new FrameLayout.LayoutParams(w, h);
        svlp.gravity = Gravity.TOP | Gravity.START;
        svlp.leftMargin = (availW - w) / 2;
        svlp.topMargin = handleH + (availH - h) / 2;
        slot.view.setLayoutParams(svlp);

        FrameLayout.LayoutParams pllp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        pllp.topMargin = handleH;
        slot.plus.setLayoutParams(pllp);
        FrameLayout.LayoutParams stlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        stlp.gravity = Gravity.TOP | Gravity.START;
        stlp.topMargin = handleH;
        slot.statusView.setLayoutParams(stlp);

        slot.letterbox.setVisibility(slot.active ? View.VISIBLE : View.GONE);
        slot.view.setVisibility(slot.active ? View.VISIBLE : View.GONE);
        slot.plus.setVisibility(slot.active ? View.GONE : View.VISIBLE);
        slot.statusView.setVisibility(slot.active ? View.VISIBLE : View.GONE);
        slot.handle.setVisibility(focused ? View.VISIBLE : View.GONE);

        slot.focused = focused;
        slot.laidW = r[0];
        slot.laidH = r[1];
        slot.frame.setBackgroundColor(focused ? COLOR_FOCUS : COLOR_THUMB);
        slot.plus.setTextSize(TypedValue.COMPLEX_UNIT_SP, focused ? 64 : 36);
        slot.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, focused ? 12 : 10);
    }

    // ------------------------------------------------------------ 顶部信息和应用

    private void refreshStatus() {
        boolean sizeChanged = false;
        for (Slot slot : slots) {
            if (!slot.active) {
                continue;
            }
            slot.statusView.setText("手机" + (slot.index + 1) + "：" + stateText(slot));

            int[] r = remoteSize(slot);
            if (r[0] != slot.laidW || r[1] != slot.laidH) {
                sizeChanged = true;
            }
        }
        // 刚连上拿到真实分辨率、被控手机旋转、或系统栏高度变了，重新摆放
        if (sizeChanged || (rootView != null && innerHeight() != lastInnerH)) {
            layoutStage();
        }

        Slot f = slots[focusIndex];
        if (f.active && isConnected(f) && !f.infoLoading
                && (f.infoTime == 0 || SystemClock.elapsedRealtime() - f.infoTime > INFO_REFRESH_MS)) {
            fetchInfo(f);
        }
        refreshTopBar();
    }

    private boolean isConnected(Slot slot) {
        Session s = slot.session;
        return s != null && s.check_socket_connection();
    }

    private String stateText(Slot slot) {
        if (isConnected(slot)) {
            return "已连接";
        }
        if (slot.state == 2) {
            return "已断开或失败";
        }
        return "连接中…";
    }

    /** 主窗口在"竖屏窗口"和"横屏窗口"之间切换，每台手机各自记住自己的选择。 */
    private void toggleMainOrientation() {
        Slot f = slots[focusIndex];
        if (!f.active) {
            toast("先点窗口里的 + 添加一台手机");
            return;
        }
        f.landscape = !f.landscape;
        if (f.serial != null) {
            prefs.edit().putBoolean("land_" + f.serial, f.landscape).apply();
        }
        layoutStage();
        refreshTopBar();
        toast(f.landscape ? "主窗口：横屏窗口" : "主窗口：竖屏窗口");
    }

    private void refreshTopBar() {
        Slot f = slots[focusIndex];
        orientBtn.setText(f.active && f.landscape ? "▭" : "▯");
        if (!f.active) {
            topTitle.setText("还没有连接手机");
            topSub.setText("点击下方窗口里的 + 添加手机");
            return;
        }
        topTitle.setText(!TextUtils.isEmpty(f.infoTitle) ? f.infoTitle : f.addr);
        StringBuilder sub = new StringBuilder(stateText(f));
        if (!TextUtils.isEmpty(f.infoSub)) {
            sub.append(" · ").append(f.infoSub);
        }
        if (f.lastSize != null) {
            sub.append(" · ").append(f.lastSize[0]).append("×").append(f.lastSize[1]);
        }
        topSub.setText(sub.toString());
    }

    /** 在后台读取主窗口手机的名称、电量、系统版本。 */
    private void fetchInfo(final Slot slot) {
        final String serial = slot.serial;
        if (serial == null) {
            return;
        }
        slot.infoLoading = true;
        new Thread(() -> {
            try {
                String model = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                        "shell", "getprop", "ro.product.model"));
                String release = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                        "shell", "getprop", "ro.build.version.release"));
                String battery = AdbHelper.adbCmd(App.mContext, "-s", serial,
                        "shell", "dumpsys", "battery");
                String level = "";
                if (battery != null) {
                    for (String line : battery.split("\\r?\\n")) {
                        String t = line.trim();
                        if (t.startsWith("level:")) {
                            level = t.substring(6).trim();
                            break;
                        }
                    }
                }
                StringBuilder sub = new StringBuilder();
                if (!TextUtils.isEmpty(level)) {
                    sub.append("电量 ").append(level).append("%");
                }
                if (!TextUtils.isEmpty(release)) {
                    if (sub.length() > 0) {
                        sub.append(" · ");
                    }
                    sub.append("Android ").append(release);
                }
                if (!TextUtils.isEmpty(model)) {
                    slot.infoTitle = model;
                }
                slot.infoSub = sub.toString();
            } catch (Exception e) {
                Log.e(TAG, "[slot" + slot.index + "] fetchInfo failed: " + e);
            } finally {
                slot.infoTime = SystemClock.elapsedRealtime();
                slot.infoLoading = false;
                runOnUiThread(this::refreshTopBar);
            }
        }, "phone-info-" + slot.index).start();
    }

    private static String firstLine(String s) {
        if (s == null) {
            return "";
        }
        String t = s.trim();
        int nl = t.indexOf('\n');
        return (nl >= 0 ? t.substring(0, nl) : t).trim();
    }

    private void sendKeyToFocus(int keycode) {
        Session s = slots[focusIndex].session;
        if (s == null) {
            toast("主窗口还没有连上手机");
            return;
        }
        s.sendKeyevent(keycode);
    }

    // ---- 常用应用

    private List<String> getApps(String serial) {
        List<String> list = new ArrayList<>();
        if (serial == null) {
            return list;
        }
        String raw = prefs.getString("apps_" + serial, "");
        for (String p : raw.split(",")) {
            if (!p.trim().isEmpty()) {
                list.add(p.trim());
            }
        }
        return list;
    }

    private void saveApps(String serial, List<String> pkgs) {
        prefs.edit().putString("apps_" + serial, TextUtils.join(",", pkgs)).apply();
    }

    private String labelFor(String pkg) {
        for (String[] kv : KNOWN_APPS) {
            if (kv[0].equals(pkg)) {
                return kv[1];
            }
        }
        int dot = pkg.lastIndexOf('.');
        return dot >= 0 && dot < pkg.length() - 1 ? pkg.substring(dot + 1) : pkg;
    }

    private int colorFor(String pkg) {
        float hue = (pkg.hashCode() & 0x7fffffff) % 360;
        return Color.HSVToColor(new float[]{hue, 0.55f, 0.72f});
    }

    private void refreshApps() {
        appRow.removeAllViews();
        Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            TextView hint = new TextView(this);
            hint.setText("添加手机后，这里显示它的常用应用");
            hint.setTextColor(0xFF7A8798);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            hint.setPadding(dp(8), dp(14), dp(8), dp(14));
            appRow.addView(hint);
            return;
        }
        for (String pkg : getApps(f.serial)) {
            appRow.addView(appChip(labelFor(pkg), colorFor(pkg), v -> launchApp(pkg)));
        }
        appRow.addView(appChip("编辑", 0xFF3A4452, v -> showAppPicker()));
    }

    private View appChip(String label, int color, View.OnClickListener listener) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.CENTER_HORIZONTAL);
        chip.setPadding(dp(6), dp(2), dp(6), dp(2));
        int iconPx = appIconPx > 0 ? appIconPx : dp(48);

        TextView icon = new TextView(this);
        icon.setText(label.equals("编辑") ? "＋" : label.substring(0, 1).toUpperCase());
        icon.setTextColor(Color.WHITE);
        icon.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        icon.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        icon.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(color);
        icon.setBackground(bg);
        chip.addView(icon, new LinearLayout.LayoutParams(iconPx, iconPx));

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(0xFFCFD8E3);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        name.setSingleLine(true);
        name.setGravity(Gravity.CENTER);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chip.addView(name, new LinearLayout.LayoutParams(iconPx + dp(14), LinearLayout.LayoutParams.WRAP_CONTENT));

        chip.setOnClickListener(listener);
        return chip;
    }

    /** 在主窗口手机上打开某个应用。 */
    private void launchApp(final String pkg) {
        final Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            return;
        }
        new Thread(() -> AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "monkey",
                "-p", pkg, "-c", "android.intent.category.LAUNCHER", "1"), "launch-app").start();
    }

    private void showAppPicker() {
        final Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            toast("先添加一台手机");
            return;
        }
        toast("正在读取手机上的应用…");
        new Thread(() -> {
            String out = AdbHelper.adbCmd(App.mContext, "-s", f.serial,
                    "shell", "pm", "list", "packages", "-3");
            final List<String> pkgs = new ArrayList<>();
            if (out != null) {
                for (String line : out.split("\\r?\\n")) {
                    String t = line.trim();
                    if (t.startsWith("package:")) {
                        pkgs.add(t.substring(8).trim());
                    }
                }
            }
            runOnUiThread(() -> {
                if (isFinishing()) {
                    return;
                }
                if (pkgs.isEmpty()) {
                    toast("没有读到应用列表，请确认这台手机已连接");
                    return;
                }
                presentAppPicker(f, pkgs);
            });
        }, "app-list").start();
    }

    private void presentAppPicker(final Slot f, final List<String> pkgs) {
        Collections.sort(pkgs, (a, b) -> labelFor(a).compareToIgnoreCase(labelFor(b)));
        final String[] names = new String[pkgs.size()];
        final boolean[] checked = new boolean[pkgs.size()];
        final List<String> saved = getApps(f.serial);
        for (int i = 0; i < pkgs.size(); i++) {
            String p = pkgs.get(i);
            names[i] = labelFor(p) + "  (" + p + ")";
            checked[i] = saved.contains(p);
        }
        new AlertDialog.Builder(this)
                .setTitle("选择常用应用")
                .setMultiChoiceItems(names, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton("保存", (d, w) -> {
                    List<String> result = new ArrayList<>();
                    // 保持原来的顺序，新勾选的排在后面
                    for (String s : saved) {
                        int idx = pkgs.indexOf(s);
                        if (idx >= 0 && checked[idx]) {
                            result.add(s);
                        }
                    }
                    for (int i = 0; i < pkgs.size(); i++) {
                        if (checked[i] && !result.contains(pkgs.get(i))) {
                            result.add(pkgs.get(i));
                        }
                    }
                    saveApps(f.serial, result);
                    refreshApps();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    // ------------------------------------------------------------ 添加/移除手机

    /** 把 "IP:端口" 规范成 adb 用的设备序列号；格式不对返回 null。 */
    private String computeSerial(String addr) {
        try {
            String[] info = Util.getServerHostAndPort(addr);
            Integer.parseInt(info[1]);
            return info[0] + ":" + info[1];
        } catch (Exception e) {
            return null;
        }
    }

    private void showAddDialog(final Slot slot) {
        final EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setHint("IP:端口，例如 192.168.1.20:5555");
        edit.setText(prefs.getString("last_addr", ""));
        edit.setSelection(edit.getText().length());
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(20), dp(8), dp(20), 0);
        box.addView(edit);
        new AlertDialog.Builder(this)
                .setTitle("添加手机")
                .setView(box)
                .setPositiveButton("连接", (d, w) -> addPhone(slot, edit.getText().toString().trim()))
                .setNegativeButton("取消", null)
                .show();
    }

    private void addPhone(Slot slot, String addr) {
        if (TextUtils.isEmpty(addr)) {
            toast("请输入手机地址");
            return;
        }
        String serial = computeSerial(addr);
        if (serial == null) {
            toast("地址格式不对，应该像 192.168.1.20:5555");
            return;
        }
        for (Slot other : slots) {
            if (other != slot && other.active && serial.equals(other.serial)) {
                toast("这台手机已经在窗口 " + (other.index + 1) + " 里了");
                return;
            }
        }
        slot.addr = addr;
        slot.serial = serial;
        slot.active = true;
        slot.landscape = prefs.getBoolean("land_" + serial, false);
        slot.state = 1;
        slot.retries = 0;
        slot.lastSize = null;
        slot.infoTitle = "";
        slot.infoSub = "";
        slot.infoTime = 0;
        prefs.edit().putString("addr" + slot.index, addr).putString("last_addr", addr).apply();

        // 主窗口还是空的，就让新加的手机成为主窗口
        if (!slots[focusIndex].active) {
            focusIndex = slot.index;
        }
        layoutStage();
        refreshTopBar();
        refreshApps();
        startConnection(slot);
    }

    private void removePhone(Slot slot) {
        Session s = slot.session;
        slot.session = null;
        if (s != null) {
            s.stop();
            final int port = slot.localPort;
            new Thread(() -> AdbHelper.adbCmd(App.mContext, "forward", "--remove", "tcp:" + port),
                    "multi-cleanup").start();
        }
        slot.active = false;
        slot.landscape = false;
        slot.state = 0;
        slot.addr = "";
        slot.serial = null;
        slot.lastSize = null;
        slot.infoTitle = "";
        slot.infoSub = "";
        prefs.edit().remove("addr" + slot.index).apply();
        if (focusIndex == slot.index) {
            focusIndex = firstActiveIndex();
        }
        layoutStage();
        refreshTopBar();
        refreshApps();
    }

    private void reconnect(Slot slot) {
        if (!slot.active) {
            return;
        }
        Session s = slot.session;
        slot.session = null;
        if (s != null) {
            s.stop();
        }
        slot.state = 1;
        slot.retries = 0;
        slot.infoTime = 0;
        startConnection(slot);
    }

    private void showSlotMenu(final Slot slot) {
        if (!slot.active) {
            showAddDialog(slot);
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("手机" + (slot.index + 1) + "  " + slot.addr)
                .setItems(new String[]{"重新连接", "移除这台手机"}, (d, which) -> {
                    if (which == 0) {
                        reconnect(slot);
                    } else {
                        removePhone(slot);
                    }
                })
                .show();
    }

    private void showMainMenu() {
        final Slot f = slots[focusIndex];
        if (!f.active) {
            toast("先点窗口里的 + 添加一台手机");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("设置")
                .setItems(new String[]{"编辑主窗口手机的常用应用", "重新连接主窗口手机",
                        "移除主窗口手机", "重新连接全部手机"}, (d, which) -> {
                    switch (which) {
                        case 0:
                            showAppPicker();
                            break;
                        case 1:
                            reconnect(f);
                            break;
                        case 2:
                            removePhone(f);
                            break;
                        default:
                            for (Slot slot : slots) {
                                reconnect(slot);
                            }
                            break;
                    }
                })
                .show();
    }

    // ------------------------------------------------------------- 连接逻辑

    /** 打开界面时，自动连接上次保存的手机。 */
    private void autoStart() {
        for (Slot slot : slots) {
            if (slot.active) {
                slot.state = 1;
                startConnection(slot);
            }
        }
    }

    /** server jar 只需要从 assets 写一次，多路同时连接时不能重复写。 */
    private synchronized void ensureJar() {
        if (!jarReady) {
            AdbHelper.writeAssetsJarServer(App.mContext);
            jarReady = true;
        }
    }

    private void startConnection(final Slot slot) {
        new Thread(() -> {
            ensureJar();
            connectSlot(slot);
        }, "connect-" + slot.index).start();
    }

    private void connectSlot(final Slot slot) {
        try {
            String[] info = Util.getServerHostAndPort(slot.addr);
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
        if (isFinishing() || !slot.active) {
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
