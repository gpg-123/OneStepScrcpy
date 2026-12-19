package org.client.scrcpy;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContentValues;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.drawable.AdaptiveIconDrawable;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.location.Address;
import android.location.Geocoder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.client.scrcpy.utils.AdbHelper;
import org.client.scrcpy.utils.Util;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.Enumeration;
import java.util.Iterator;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 多手机控制，OneStep 风格界面。
 *
 * 屏幕从上到下：
 *  1. 主窗口手机的信息卡片（名称、状态、电量、系统版本、分辨率）；
 *  2. 工具栏：返回 / 主页 / 最近任务（发给主窗口手机），中间是标题，右边是设置；
 *  3. 主窗口手机的常用应用（点一下就在那台手机上打开）；
 *  4. 舞台：永远是 4 个窗口——1 个主窗口 + 一列 3 个小窗口。还没连接手机的窗口显示"+"，点一下添加手机。
 *
 * 其他交互：小窗口点击/滑动直接操作对应手机；将小窗口按住拖入主窗口区域并松手 -> 切换主窗口；
 * 长按左上角设备名称可修改名称、重新连接或移除设备；主窗口顶部拖动条可换边。
 *
 * 不依赖 MainActivity，直接使用 SendCommands（推送并启动 server）+ Session（画面和触控）。
 * 每台手机使用不同的本地转发端口（7108、7109…），不会和单机界面（7008）冲突。
 */
public class MultiActivity extends Activity {

    private static final String TAG = "Scrcpy";
    // 最多同时放多少台手机。主窗口 1 个，其余在侧边列里，超过 3 个时侧边列可以上下滚动。
    private static final int SLOT_COUNT = 12;
    private static final int BASE_LOCAL_PORT = 7108;

    // 为了同时跑多路，画质先压低一点
    private static final int MAX_SIZE = 1280;
    private static final int BIT_RATE = 2 * 1024 * 1024;
    private static final int FRAME_RATE = 30;

    // 还没拿到被控手机分辨率时，用常见的竖屏比例占位
    private static final int[] DEFAULT_REMOTE_SIZE = {1080, 2340};

    // 窗口格子的大小是固定的，只按这个竖屏比例算，和被控手机当前横竖屏无关
    private static final double CELL_ASPECT = 1080.0 / 2340.0;
    // 历史记录里最多保存多少台连接过的手机
    private static final int HISTORY_MAX = 50;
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

    // Smartisan-inspired warm material palette: ivory, graphite, stone and signature red.
    private static final int COLOR_BG = 0xFFE7E3DC;
    private static final int COLOR_CARD = 0xFFFAF8F3;
    private static final int COLOR_BUTTON = 0xFFF1EEE8;
    private static final int COLOR_FOCUS = 0xFFD71920;
    private static final int COLOR_THUMB = 0xFFBEB9B0;
    private static final int COLOR_EMPTY = 0xFFDDD8CF;
    private static final int COLOR_INK = 0xFF292A2C;
    private static final int COLOR_MUTED = 0xFF77746F;
    private static final int COLOR_LINE = 0xFFD5D0C7;

    private static final String PREFS = "multi_prefs";
    // 定位信息读取比较慢，间隔拉长一些
    private static final long LOCATION_REFRESH_MS = 90_000;

    // 应用图标：失败后至少隔这么久才会重试；太大的安装包不拉（流量和时间都不划算）
    private static final long ICON_RETRY_MS = 60_000;
    private static final long MAX_ICON_APK_BYTES = 400L * 1024 * 1024;
    // ADB TCP 默认端口，局域网和 Tailscale 扫描都探测这个端口
    private static final int ADB_PORT = 5555;
    private static final String TS_DEVICES_URL = "https://api.tailscale.com/api/v2/tailnet/-/devices";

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
            {"com.android.settings", "设置"},
            {"com.android.camera", "相机"},
            {"com.sec.android.app.camera", "相机"},
            {"com.google.android.GoogleCamera", "相机"},
            {"com.android.contacts", "通讯录"},
            {"com.samsung.android.dialer", "电话"},
            {"com.google.android.dialer", "电话"},
            {"com.android.dialer", "电话"},
            {"com.samsung.android.messaging", "信息"},
            {"com.google.android.apps.messaging", "信息"},
            {"com.sec.android.app.clockpackage", "时钟"},
            {"com.google.android.deskclock", "时钟"},
            {"com.android.deskclock", "时钟"},
            {"com.sec.android.gallery3d", "相册"},
            {"com.google.android.apps.photos", "Google 相册"},
            {"com.android.vending", "Play 商店"},
            {"com.google.android.gm", "Gmail"},
            {"com.google.android.apps.maps", "谷歌地图"},
            {"com.sec.android.app.popupcalculator", "计算器"},
            {"com.google.android.calculator", "计算器"},
            {"com.android.calculator2", "计算器"},
            {"com.samsung.android.calendar", "日历"},
            {"com.google.android.calendar", "日历"},
            {"com.samsung.android.app.notes", "三星笔记"},
            {"com.sec.android.app.myfiles", "我的文件"},
            {"com.google.android.apps.nbu.files", "文件"},
            {"com.sec.android.app.sbrowser", "三星浏览器"},
            {"com.microsoft.emmx", "Edge"},
            {"org.mozilla.firefox", "Firefox"},
            {"com.tencent.wework", "企业微信"},
            {"com.alibaba.android.rimet", "钉钉"},
            {"com.ss.android.lark", "飞书"},
            {"com.tencent.qqlive", "腾讯视频"},
            {"com.youku.phone", "优酷"},
            {"com.baidu.netdisk", "百度网盘"},
            {"com.tencent.tmgp.sgame", "王者荣耀"},
            {"com.miHoYo.Yuanshen", "原神"},
    };


    /** 工具栏图标：全部用代码画出来，比文字符号更清晰，大小颜色统一。 */
    private static class IconButton extends View {
        static final int BACK = 0;
        static final int HOME = 1;
        static final int RECENTS = 2;
        static final int VOL_UP = 3;
        static final int VOL_DOWN = 4;
        static final int ROTATE = 5;
        static final int SHOT = 6;
        static final int REBOOT = 7;
        static final int SETTINGS = 8;

        private final int type;
        private final int color;
        private final float density;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF rect = new RectF();
        private String badge = "";

        IconButton(Context context, int type, int color) {
            super(context);
            this.type = type;
            this.color = color;
            this.density = context.getResources().getDisplayMetrics().density;
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTypeface(Typeface.DEFAULT_BOLD);
        }

        void setBadge(String text) {
            if (!text.equals(badge)) {
                badge = text;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float cx = w / 2f;
            float cy = h / 2f;
            float s = Math.min(w, h) * 0.27f;
            paint.setStrokeWidth(Math.max(2f, density * 2.1f));
            paint.setColor(color);
            switch (type) {
                case BACK:
                    path.reset();
                    path.moveTo(cx + s * 0.7f, cy - s);
                    path.lineTo(cx - s * 0.8f, cy);
                    path.lineTo(cx + s * 0.7f, cy + s);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                case HOME:
                    canvas.drawCircle(cx, cy, s, paint);
                    break;
                case RECENTS:
                    rect.set(cx - s, cy - s, cx + s, cy + s);
                    canvas.drawRoundRect(rect, s * 0.35f, s * 0.35f, paint);
                    break;
                case VOL_UP:
                case VOL_DOWN:
                    path.reset();
                    path.moveTo(cx - s, cy - s * 0.4f);
                    path.lineTo(cx - s * 0.5f, cy - s * 0.4f);
                    path.lineTo(cx + s * 0.05f, cy - s * 0.9f);
                    path.lineTo(cx + s * 0.05f, cy + s * 0.9f);
                    path.lineTo(cx - s * 0.5f, cy + s * 0.4f);
                    path.lineTo(cx - s, cy + s * 0.4f);
                    path.close();
                    canvas.drawPath(path, paint);
                    rect.set(cx - s * 0.35f, cy - s * 0.55f, cx + s * 0.75f, cy + s * 0.55f);
                    canvas.drawArc(rect, -45, 90, false, paint);
                    if (type == VOL_UP) {
                        rect.set(cx - s * 0.55f, cy - s * 0.95f, cx + s * 1.15f, cy + s * 0.95f);
                        canvas.drawArc(rect, -45, 90, false, paint);
                    }
                    break;
                case ROTATE: {
                    rect.set(cx - s, cy - s, cx + s, cy + s);
                    canvas.drawArc(rect, -50, 280, false, paint);
                    double end = Math.toRadians(230);
                    float ex = cx + s * (float) Math.cos(end);
                    float ey = cy + s * (float) Math.sin(end);
                    float tx = (float) -Math.sin(end);
                    float ty = (float) Math.cos(end);
                    float nx = (float) Math.cos(end);
                    float ny = (float) Math.sin(end);
                    float a = s * 0.6f;
                    canvas.drawLine(ex, ey, ex - tx * a + nx * a * 0.8f, ey - ty * a + ny * a * 0.8f, paint);
                    canvas.drawLine(ex, ey, ex - tx * a - nx * a * 0.8f, ey - ty * a - ny * a * 0.8f, paint);
                    if (!badge.isEmpty()) {
                        textPaint.setColor(color);
                        textPaint.setTextSize(s * 0.95f);
                        canvas.drawText(badge, cx, cy + textPaint.getTextSize() * 0.35f, textPaint);
                    }
                    break;
                }
                case SHOT: {
                    float c = s * 0.55f;
                    canvas.drawLine(cx - s, cy - s, cx - s + c, cy - s, paint);
                    canvas.drawLine(cx - s, cy - s, cx - s, cy - s + c, paint);
                    canvas.drawLine(cx + s, cy - s, cx + s - c, cy - s, paint);
                    canvas.drawLine(cx + s, cy - s, cx + s, cy - s + c, paint);
                    canvas.drawLine(cx - s, cy + s, cx - s + c, cy + s, paint);
                    canvas.drawLine(cx - s, cy + s, cx - s, cy + s - c, paint);
                    canvas.drawLine(cx + s, cy + s, cx + s - c, cy + s, paint);
                    canvas.drawLine(cx + s, cy + s, cx + s, cy + s - c, paint);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawCircle(cx, cy, s * 0.28f, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    break;
                }
                case REBOOT:
                    rect.set(cx - s, cy - s * 0.9f, cx + s, cy + s * 1.1f);
                    canvas.drawArc(rect, -60, 300, false, paint);
                    canvas.drawLine(cx, cy - s * 1.15f, cx, cy - s * 0.1f, paint);
                    break;
                case SETTINGS:
                    canvas.drawCircle(cx, cy, s * 0.78f, paint);
                    canvas.drawCircle(cx, cy, s * 0.3f, paint);
                    for (int i = 0; i < 8; i++) {
                        canvas.save();
                        canvas.rotate(i * 45f, cx, cy);
                        canvas.drawLine(cx, cy - s * 0.78f, cx, cy - s * 1.1f, paint);
                        canvas.restore();
                    }
                    break;
                default:
                    break;
            }
        }
    }

    /** 空窗口里的虚线框和加号。 */
    private static class PlusView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint plus = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float density;

        PlusView(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            fill.setColor(COLOR_EMPTY);
            dash.setStyle(Paint.Style.STROKE);
            dash.setColor(0xFFB9B2A6);
            dash.setStrokeWidth(density * 1.5f);
            dash.setPathEffect(new DashPathEffect(new float[]{density * 6f, density * 5f}, 0f));
            plus.setStyle(Paint.Style.STROKE);
            plus.setColor(0xFF9A9388);
            plus.setStrokeCap(Paint.Cap.ROUND);
            plus.setStrokeWidth(density * 2.6f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float inset = density * 3f;
            box.set(inset, inset, w - inset, h - inset);
            canvas.drawRoundRect(box, density * 12f, density * 12f, fill);
            canvas.drawRoundRect(box, density * 12f, density * 12f, dash);
            float arm = Math.max(density * 8f, Math.min(density * 22f, Math.min(w, h) * 0.13f));
            canvas.drawLine(w / 2f - arm, h / 2f, w / 2f + arm, h / 2f, plus);
            canvas.drawLine(w / 2f, h / 2f - arm, w / 2f, h / 2f + arm, plus);
        }
    }

    /** 侧边小窗口列的滚动条：窗口超过 3 个时出现，按住上下拖动来滚动列表。 */
    private static class ThumbScrollBar extends View {
        interface Listener {
            void onScroll(float scrollY);
        }

        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint thumb = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF box = new RectF();
        private final float density;
        private float viewH = 1f;
        private float contentH = 1f;
        private float scrollY = 0f;
        private Listener listener;

        ThumbScrollBar(Context context) {
            super(context);
            density = context.getResources().getDisplayMetrics().density;
            track.setColor(0x33000000);
            thumb.setColor(0xE6FFFFFF);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(density);
            edge.setColor(0x66000000);
        }

        void setListener(Listener l) {
            listener = l;
        }

        void setMetrics(float viewH, float contentH, float scrollY) {
            this.viewH = Math.max(1f, viewH);
            this.contentH = Math.max(1f, contentH);
            this.scrollY = scrollY;
            invalidate();
        }

        private float thumbLength() {
            float len = getHeight() * viewH / contentH;
            return Math.min(getHeight(), Math.max(density * 36f, len));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float r = w / 2f;
            box.set(w * 0.3f, 0, w * 0.7f, h);
            canvas.drawRoundRect(box, r, r, track);
            float maxScroll = Math.max(1f, contentH - viewH);
            float len = thumbLength();
            float top = (scrollY / maxScroll) * (h - len);
            box.set(w * 0.12f, top, w * 0.88f, top + len);
            canvas.drawRoundRect(box, r, r, thumb);
            canvas.drawRoundRect(box, r, r, edge);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (contentH <= viewH || getHeight() <= 0) return false;
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN && getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                float len = thumbLength();
                float room = Math.max(1f, getHeight() - len);
                float frac = Math.max(0f, Math.min(1f, (ev.getY() - len / 2f) / room));
                if (listener != null) listener.onScroll(frac * (contentH - viewH));
            }
            return true;
        }
    }

    private static class Slot {
        final int index;
        final int localPort;
        FrameLayout frame;
        TextView handle;
        View plus;
        TextureView view;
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
        // 画面在窗口里的旋转角度（0/90/180/270），由用户用按钮选择，按手机记住
        int rotation = 0;
        // 这个窗口里是否放着一台手机
        boolean active = false;
        String addr = "";
        String displayName = "";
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
        volatile String infoDetail = "";
        volatile String[][] infoItems = new String[0][0];
        float[] thumbnailGesture;
        volatile long infoTime = 0;
        volatile boolean infoLoading = false;
        // 状态栏摘要：运存、内存（存储）、定位等，由后台线程读取
        volatile String statRam = "";
        volatile String statStorage = "";
        volatile String statUptime = "";
        volatile String statIp = "";
        volatile String statBattery = "";
        volatile String statLocation = "";
        volatile String statCoords = "";
        volatile long locTime = 0;
        volatile boolean locLoading = false;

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
    // 侧边小窗口列：当前列里的窗口、每格高度、滚动位置（超过 3 个窗口时可上下滚动）
    private final List<Slot> columnSlots = new ArrayList<>();
    private int thumbCellH = 0;
    private int thumbViewH = 0;
    private int thumbContentH = 0;
    private float thumbScrollY = 0f;
    private ThumbScrollBar thumbBar;
    private boolean autoStarted = false;
    private boolean jarReady = false;

    private LinearLayout rootView;
    private FrameLayout topPanel;
    private LinearLayout topFront;
    private FrameLayout infoCard;
    private LinearLayout infoFront;
    private LinearLayout infoBack;
    private LinearLayout infoGrid;
    private boolean infoFlipped = false;
    // 应用图标：内存缓存 + 磁盘缓存（getFilesDir()/app_icons），下次打开直接读磁盘，不用等 ADB 连接
    private final Map<String, Bitmap> appIconCache = new HashMap<>();
    private final Set<String> appIconLoading = new HashSet<>();
    private final Map<String, Long> appIconFailedAt = new HashMap<>();
    private final ExecutorService iconExecutor = Executors.newSingleThreadExecutor();
    private String iconCheckedSerial = null;
    private LinearLayout toolBar;
    private HorizontalScrollView appsScroll;
    private int appIconPx = 0;
    private int lastInnerH = 0;

    private FrameLayout stage;
    private TextView topTitle;
    private TextView topSub;
    private IconButton orientBtn;
    private HorizontalScrollView toolScroll;
    private int infoCellIndex = 0;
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
                    slots[i].displayName = prefs.getString("display_name_" + serial, "");
                    slots[i].active = true;
                    slots[i].rotation = prefs.getInt("rot_" + serial, 0);
                    slots[i].state = 1;
                    ensureInHistory(saved);
                }
            }
        }
        ensureInHistory(prefs.getString("last_addr", "").trim());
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
        iconExecutor.shutdownNow();
        stopAll();
    }

    // ------------------------------------------------------------------ UI

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        rootView = root;
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        root.setPadding(dp(3), dp(2), dp(3), dp(2));
        root.setFitsSystemWindows(true);

        // 顶部三行作为一个整体翻转：正面是信息栏、工具栏和常用应用，背面是完整设备信息。
        FrameLayout top = new FrameLayout(this) {
            private float downX, downY;
            private boolean trackingSwipe;

            @Override
            public boolean onInterceptTouchEvent(MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                    downX = ev.getX();
                    downY = ev.getY();
                    // 从按键栏（或放不下的常用应用行）上开始的左右滑动，留给它们自己滚动，不翻页
                    trackingSwipe = !startsOnHorizontalScroller(ev);
                    return false;
                }
                if (ev.getActionMasked() == MotionEvent.ACTION_MOVE && trackingSwipe) {
                    float dx = ev.getX() - downX;
                    float dy = ev.getY() - downY;
                    int slop = ViewConfiguration.get(MultiActivity.this).getScaledTouchSlop();
                    if (Math.abs(dx) > slop * 1.4f && Math.abs(dx) > Math.abs(dy) * 1.25f) {
                        return true;
                    }
                }
                if (ev.getActionMasked() == MotionEvent.ACTION_CANCEL
                        || ev.getActionMasked() == MotionEvent.ACTION_UP) trackingSwipe = false;
                return false;
            }

            @Override
            public boolean onTouchEvent(MotionEvent ev) {
                if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                    float dx = ev.getX() - downX;
                    if (Math.abs(dx) > dp(36)) showInfoPage(dx < 0);
                    trackingSwipe = false;
                    return true;
                }
                return true;
            }
        };
        top.setClickable(true);
        topPanel = top;
        top.setPadding(dp(9), dp(5), dp(9), dp(6));
        top.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFEAE6DF, 0xFFDCD7CE}));
        top.setCameraDistance(dp(10000));

        LinearLayout front = new LinearLayout(this);
        topFront = front;
        front.setOrientation(LinearLayout.VERTICAL);
        top.addView(front, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 1. 主手机摘要栏。点击这里会翻转整个顶部三行，而不是只翻转这一张卡片。
        FrameLayout card = new FrameLayout(this);
        infoCard = card;
        GradientDrawable infoSurface = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFFFFEFB, 0xFFF0ECE4});
        infoSurface.setCornerRadius(dp(13));
        infoSurface.setStroke(dp(1), 0xFFD4CEC3);
        card.setBackground(infoSurface);
        card.setClipToOutline(true);
        card.setElevation(dp(1));
        infoFront = new LinearLayout(this);
        infoFront.setOrientation(LinearLayout.VERTICAL);
        infoFront.setGravity(Gravity.CENTER_VERTICAL);
        infoFront.setPadding(dp(16), dp(5), dp(16), dp(5));
        topTitle = new TextView(this);
        topTitle.setTextColor(COLOR_INK);
        topTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        topTitle.setSingleLine(true);
        topTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        topTitle.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        topSub = new TextView(this);
        topSub.setTextColor(COLOR_MUTED);
        topSub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        topSub.setSingleLine(true);
        topSub.setEllipsize(android.text.TextUtils.TruncateAt.END);
        TextView tapHint = new TextView(this);
        tapHint.setText("← 左滑查看设备参数    右滑返回 →");
        tapHint.setTextColor(0xFF9A948A);
        tapHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9);
        tapHint.setGravity(Gravity.RIGHT);
        infoFront.addView(topTitle);
        infoFront.addView(topSub);
        infoFront.addView(tapHint);
        card.addView(infoFront, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        card.setContentDescription("向左滑动查看主手机详细信息，向右滑动返回");
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        cardLp.bottomMargin = dp(4);
        front.addView(card, cardLp);

        // 2. 实体按键栏：功能键可以左右滑动（放不下的藏在右边），设置键固定在最右侧。
        LinearLayout bar = new LinearLayout(this);
        toolBar = bar;
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(4), dp(3), dp(4), dp(3));
        bar.setBackground(outlinedBg(0xFFE3DED5, 0xFFCEC7BC));
        HorizontalScrollView keyScroll = new HorizontalScrollView(this);
        toolScroll = keyScroll;
        keyScroll.setHorizontalScrollBarEnabled(false);
        keyScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        keyScroll.setHorizontalFadingEdgeEnabled(true);
        keyScroll.setFadingEdgeLength(dp(24));
        LinearLayout keyRow = new LinearLayout(this);
        keyRow.setOrientation(LinearLayout.HORIZONTAL);
        keyRow.setGravity(Gravity.CENTER_VERTICAL);
        keyRow.addView(iconButton(IconButton.BACK, v -> sendKeyToFocus(KEY_BACK)), keyLp());
        keyRow.addView(iconButton(IconButton.HOME, v -> sendKeyToFocus(KEY_HOME)), keyLp());
        keyRow.addView(iconButton(IconButton.RECENTS, v -> sendKeyToFocus(KEY_APP_SWITCH)), keyLp());
        keyRow.addView(iconButton(IconButton.VOL_UP, v -> sendKeyToFocus(24)), keyLp());
        keyRow.addView(iconButton(IconButton.VOL_DOWN, v -> sendKeyToFocus(25)), keyLp());
        orientBtn = iconButton(IconButton.ROTATE, v -> rotateMainContent());
        keyRow.addView(orientBtn, keyLp());
        keyRow.addView(iconButton(IconButton.SHOT, v -> screenshotFocus()), keyLp());
        keyRow.addView(iconButton(IconButton.REBOOT, v -> rebootFocusDevice()), keyLp());
        keyScroll.addView(keyRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT));
        bar.addView(keyScroll, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        IconButton settingsButton = iconButton(IconButton.SETTINGS, v -> showMainMenu());
        LinearLayout.LayoutParams settingsLp = new LinearLayout.LayoutParams(dp(50),
                LinearLayout.LayoutParams.MATCH_PARENT);
        settingsLp.setMargins(dp(4), dp(3), dp(1), dp(3));
        bar.addView(settingsButton, settingsLp);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(60));
        barLp.bottomMargin = dp(4);
        front.addView(bar, barLp);

        // 3. 常用应用
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        appsScroll = scroll;
        scroll.setHorizontalScrollBarEnabled(false);
        appRow = new LinearLayout(this);
        appRow.setOrientation(LinearLayout.HORIZONTAL);
        appRow.setGravity(Gravity.CENTER_VERTICAL);
        scroll.addView(appRow, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT));
        GradientDrawable appsSurface = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFF1EDE5, 0xFFE5DFD5});
        appsSurface.setCornerRadius(dp(9));
        appsSurface.setStroke(dp(1), 0xFFD8D0C4);
        scroll.setBackground(appsSurface);
        scroll.setClipToOutline(true);
        front.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(84)));

        // 第二页：设备参数采用 2 列卡片网格，每项独立显示，便于快速阅读。
        infoBack = new LinearLayout(this);
        infoBack.setOrientation(LinearLayout.VERTICAL);
        infoBack.setGravity(Gravity.TOP);
        infoBack.setPadding(dp(10), dp(8), dp(10), dp(7));
        infoBack.setBackground(new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFF5F1E9, 0xFFE7E1D7}));
        ((GradientDrawable) infoBack.getBackground()).setCornerRadius(dp(13));
        ((GradientDrawable) infoBack.getBackground()).setStroke(dp(1), 0xFFD0C8BC);
        infoBack.setElevation(dp(1));
        infoBack.setTranslationX(0);
        infoBack.setAlpha(1f);
        infoBack.setVisibility(View.GONE);
        TextView detailTitle = new TextView(this);
        detailTitle.setText("设备参数    ·    右滑返回");
        detailTitle.setTextColor(COLOR_FOCUS);
        detailTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        detailTitle.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        detailTitle.setGravity(Gravity.CENTER_VERTICAL);
        infoBack.addView(detailTitle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(25)));
        infoGrid = new LinearLayout(this);
        infoGrid.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams gridLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = dp(4);
        ScrollView infoScroll = new ScrollView(this);
        infoScroll.setVerticalScrollBarEnabled(false);
        infoScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        infoScroll.addView(infoGrid, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        infoBack.addView(infoScroll, gridLp);
        top.addView(infoBack, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        root.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220)));

        // 4. 舞台
        stage = new FrameLayout(this);
        // 小窗口列滚动时，滚出舞台范围的窗口要被裁掉，所以必须裁剪子视图
        stage.setClipChildren(true);
        stage.setClipToPadding(true);
        for (int i = 0; i < SLOT_COUNT; i++) stage.addView(buildSlotView(slots[i]));
        thumbBar = new ThumbScrollBar(this);
        thumbBar.setElevation(dp(12));
        thumbBar.setVisibility(View.GONE);
        thumbBar.setListener(this::onThumbScroll);
        stage.addView(thumbBar, new FrameLayout.LayoutParams(dp(12), dp(100)));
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
        g.setCornerRadius(dp(13));
        return g;
    }

    private GradientDrawable outlinedBg(int color, int strokeColor) {
        GradientDrawable g = roundedBg(color);
        g.setStroke(dp(1), strokeColor);
        return g;
    }

    private LinearLayout.LayoutParams fixedKeyLp(float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48),
                LinearLayout.LayoutParams.MATCH_PARENT);
        lp.setMargins(dp(2), dp(1), dp(2), dp(2));
        return lp;
    }

    private StateListDrawable buttonBackground() {
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFFD8D1C6, 0xFFC9C1B5});
        pressed.setCornerRadius(dp(12));
        pressed.setStroke(dp(1), 0xFFB8AFA2);
        GradientDrawable normal = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[]{0xFFFFFEFC, 0xFFE4DED3});
        normal.setCornerRadius(dp(12));
        normal.setStroke(dp(1), 0xFFC8BFB2);
        bg.addState(new int[]{android.R.attr.state_pressed}, pressed);
        bg.addState(new int[]{}, normal);
        return bg;
    }

    private IconButton iconButton(int type, View.OnClickListener listener) {
        IconButton b = new IconButton(this, type, COLOR_INK);
        b.setBackground(buttonBackground());
        b.setElevation(dp(2));
        b.setTranslationZ(dp(1));
        b.setOnClickListener(listener);
        return b;
    }

    private LinearLayout.LayoutParams keyLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(52),
                LinearLayout.LayoutParams.MATCH_PARENT);
        lp.setMargins(dp(3), dp(3), dp(3), dp(4));
        return lp;
    }

    private TextView toolButton(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_INK);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 24);
        tv.setGravity(Gravity.CENTER);
        tv.setElevation(dp(2));
        tv.setTranslationZ(dp(1));
        tv.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        tv.setPadding(dp(2), dp(1), dp(2), dp(3));
        StateListDrawable bg = new StateListDrawable();
        GradientDrawable pressed = new GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFD8D1C6, 0xFFC9C1B5});
        pressed.setCornerRadius(dp(10));
        pressed.setStroke(dp(1), 0xFFB8AFA2);
        GradientDrawable normal = new GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFFFFEFC, 0xFFE4DED3});
        normal.setCornerRadius(dp(10));
        normal.setStroke(dp(1), 0xFFC8BFB2);
        bg.addState(new int[]{android.R.attr.state_pressed}, pressed);
        bg.addState(new int[]{}, normal);
        tv.setBackground(bg);
        tv.setOnClickListener(listener);
        return tv;
    }

    private View buildSlotView(final Slot slot) {
        FrameLayout frame = new FrameLayout(this);
        frame.setPadding(dp(2), dp(2), dp(2), dp(2));
        frame.setBackground(roundedBg(COLOR_THUMB));
        frame.setElevation(dp(1));
        // 圆角裁切：画面和黑边都跟着窗口的圆角走，不会从圆角里露出直角
        roundClip(frame, dp(13));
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

        TextureView sv = new TextureView(this);
        slot.view = sv;
        frame.addView(sv, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 空窗口：虚线框加号，点一下添加手机
        PlusView plus = new PlusView(this);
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
            private float downX, downY;
            @Override public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = ev.getRawX(); downY = ev.getRawY();
                        dragging = true;
                        slot.frame.animate().cancel();
                        slot.frame.bringToFront();
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = ev.getRawX() - downX;
                        float dy = ev.getRawY() - downY;
                        float minX = -slot.frame.getLeft();
                        float maxX = stage.getWidth() - slot.frame.getRight();
                        float minY = -slot.frame.getTop();
                        float maxY = stage.getHeight() - slot.frame.getBottom();
                        slot.frame.setTranslationX(Math.max(minX, Math.min(maxX, dx)));
                        slot.frame.setTranslationY(Math.max(minY, Math.min(maxY, dy)));
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: {
                        float dx = ev.getRawX() - downX;
                        float dy = ev.getRawY() - downY;
                        int target = ev.getActionMasked() == MotionEvent.ACTION_UP
                                ? findThumbnailAt(ev.getRawX(), ev.getRawY(), focusIndex) : -1;
                        dragging = false;
                        slot.frame.setTranslationY(0);
                        if (target >= 0) {
                            slot.frame.animate().translationX(0).setDuration(100)
                                    .withEndAction(() -> setFocus(target)).start();
                        } else {
                            finishDrag(slot, dx);
                        }
                        return true;
                    }
                    default: return true;
                }
            }
        });

        TextView status = new TextView(this);
        status.setTextColor(COLOR_INK);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        status.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        // 设备名称区域只响应长按，避免单击与窗口正常操控产生冲突。
        status.setClickable(false);
        status.setFocusable(false);
        status.setLongClickable(true);
        status.setOnLongClickListener(v -> { showSlotMenu(slot); return true; });
        status.setContentDescription("长按打开设备管理菜单");
        status.setSingleLine(true);
        status.setEllipsize(android.text.TextUtils.TruncateAt.END);
        // 半透明浅色底，减少对主窗口画面和系统通知的遮挡。
        status.setBackground(roundedBg(0x73FAF8F3));
        status.setPadding(dp(8), dp(4), dp(8), dp(4));
        status.setElevation(dp(1));
        slot.statusView = status;
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        frame.addView(status, lp);

        sv.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int width, int height) {
                Surface sf = new Surface(st);
                slot.surface = sf;
                slot.surfaceW = width;
                slot.surfaceH = height;
                final Session s = slot.session;
                if (s != null) {
                    s.setParms(sf, width, height);
                    // resume() 会请求关键帧，放到后台线程，避免在主线程写 socket
                    new Thread(s::resume).start();
                }
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int width, int height) {
                slot.surfaceW = width;
                slot.surfaceH = height;
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                slot.surface = null;
                Session s = slot.session;
                if (s != null) {
                    s.pause();
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
                // 每一帧都会回调，不需要处理
            }
        });

        // 主窗口触摸直接控制手机；小窗口支持“点按操作、拖入主窗口切换”。
        View.OnTouchListener touch = (v, event) -> {
            if (!slot.focused) return handleThumbnailTouch(slot, v, event);
            if (!slot.active) return false;
            if (v != slot.view) return false;
            return forwardTouchToPhone(slot, v, event);
        };
        sv.setOnTouchListener(touch);
        frame.setOnTouchListener(touch);
        plus.setOnTouchListener((v, event) -> {
            if (slot.focused) return false;
            return handleThumbnailTouch(slot, v, event);
        });
        return frame;
    }

    /** 小窗口：普通点击完整转发触控；超过系统触摸阈值后转为拖拽手势。 */
    private boolean handleThumbnailTouch(Slot slot, View source, MotionEvent event) {
        final int action = event.getActionMasked();
        final float rawX = event.getRawX();
        final float rawY = event.getRawY();
        final float slop = ViewConfiguration.get(this).getScaledTouchSlop() * 1.35f;

        if (action == MotionEvent.ACTION_DOWN) {
            slot.thumbnailGesture = new float[]{rawX, rawY, 0f, 0f};
            // 已连接时先发送 DOWN；空窗口则只记录手势，允许拖到主窗口交换位置。
            if (slot.active) forwardTouchToPhone(slot, source, event);
            return true;
        }

        float[] gesture = slot.thumbnailGesture;
        if (gesture == null) return true;
        float dx = rawX - gesture[0];
        float dy = rawY - gesture[1];
        boolean isDragging = gesture[2] == 1f;

        // 只有手指真正进入当前主窗口区域，才把手势认定为“拖动窗口”；
        // 在小窗口内部的点击、滑动、滚动仍完整交给被控手机。
        boolean enteringMain = false;
        if (action == MotionEvent.ACTION_MOVE && !isDragging
                && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
            FrameLayout mainFrame = slots[focusIndex].frame;
            int[] mainLoc = new int[2];
            mainFrame.getLocationOnScreen(mainLoc);
            enteringMain = rawX >= mainLoc[0] && rawX <= mainLoc[0] + mainFrame.getWidth()
                    && rawY >= mainLoc[1] && rawY <= mainLoc[1] + mainFrame.getHeight();
        }
        if (enteringMain) {
            gesture[2] = 1f;
            isDragging = true;
            if (slot.active) {
                MotionEvent cancel = MotionEvent.obtain(event);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                forwardTouchToPhone(slot, source, cancel);
                cancel.recycle();
            }
            slot.frame.animate().cancel();
            slot.frame.bringToFront();
            slot.frame.setElevation(dp(4));
        }

        if (isDragging) {
            if (action == MotionEvent.ACTION_MOVE) {
                slot.frame.setTranslationX(dx);
                slot.frame.setTranslationY(dy);
                return true;
            }
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                FrameLayout mainFrame = slots[focusIndex].frame;
                int[] loc = new int[2];
                mainFrame.getLocationOnScreen(loc);
                boolean droppedOnMain = action == MotionEvent.ACTION_UP
                        && rawX >= loc[0] && rawX <= loc[0] + mainFrame.getWidth()
                        && rawY >= loc[1] && rawY <= loc[1] + mainFrame.getHeight();
                slot.thumbnailGesture = null;
                slot.frame.setElevation(dp(1));
                if (droppedOnMain) {
                    slot.frame.animate().translationX(0).translationY(0).setDuration(100)
                            .withEndAction(() -> setFocus(slot.index)).start();
                } else {
                    slot.frame.animate().translationX(0).translationY(0).setDuration(180).start();
                }
                return true;
            }
            return true;
        }

        // 未达到拖拽阈值：仍然作为真实触摸发送到对应手机。
        boolean handled = slot.active ? forwardTouchToPhone(slot, source, event) : true;
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            slot.thumbnailGesture = null;
            if (!slot.active && action == MotionEvent.ACTION_UP) showAddDialog(slot);
        }
        return handled;
    }

    /** 将控制器坐标按窗口旋转角度反变换后，交给 Scrcpy Session。 */
    private boolean forwardTouchToPhone(Slot slot, View v, MotionEvent event) {
        Session session = slot.session;
        if (session == null) return false;
        boolean controllerLandscape = getResources().getConfiguration().orientation
                == Configuration.ORIENTATION_LANDSCAPE;
        int rot = slot.rotation;
        if (rot == 0) {
            return session.touchevent(event, controllerLandscape, v.getWidth(), v.getHeight());
        }
        int w = v.getWidth();
        int h = v.getHeight();
        boolean odd = (rot % 180) != 0;
        int vw = odd ? h : w;
        int vh = odd ? w : h;
        Matrix inv = new Matrix();
        inv.postTranslate(-w / 2f, -h / 2f);
        inv.postRotate(-rot);
        inv.postTranslate(vw / 2f, vh / 2f);
        MotionEvent copy = MotionEvent.obtain(event);
        copy.transform(inv);
        boolean handled = session.touchevent(copy, controllerLandscape, vw, vh);
        copy.recycle();
        return handled;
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
        if (index < 0 || index >= SLOT_COUNT || index == focusIndex) {
            return;
        }
        focusIndex = index;
        resetInfoCardFace();
        layoutStage();
        refreshTopBar();
        refreshApps();
    }

    /** 返回手指松开位置命中的小窗口编号；空窗口也参与命中。 */
    private int findThumbnailAt(float rawX, float rawY, int excludeIndex) {
        for (Slot candidate : slots) {
            if (candidate.index == excludeIndex || candidate.frame == null
                    || candidate.frame.getVisibility() != View.VISIBLE) continue;
            int[] loc = new int[2];
            candidate.frame.getLocationOnScreen(loc);
            if (rawX >= loc[0] && rawX <= loc[0] + candidate.frame.getWidth()
                    && rawY >= loc[1] && rawY <= loc[1] + candidate.frame.getHeight()) {
                return candidate.index;
            }
        }
        return -1;
    }

    /** 拖动结束：拖过阈值且方向朝着小窗口那一侧就换边，否则弹回原位。 */
    private void finishDrag(Slot slot, float dx) {
        float threshold = stage.getWidth() * DRAG_SWAP_RATIO;
        boolean swap = (thumbOnRight && dx > threshold) || (!thumbOnRight && dx < -threshold);
        if (swap) {
            thumbOnRight = !thumbOnRight;
            layoutStage();
        } else {
            slot.frame.animate().translationX(0).translationY(0).setDuration(150).start();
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
     * 计算画面矩阵。TextureView 默认会把画面拉伸铺满整个 View（w×h），
     * 所以先还原成手机屏幕的比例（vw×vh），再旋转 rot 度，最后等比缩放到刚好放进 w×h 里并居中。
     */
    private Matrix videoMatrix(int w, int h, int rot, int vw, int vh) {
        boolean odd = (rot % 180) != 0;
        float dw = odd ? vh : vw;
        float dh = odd ? vw : vh;
        float scale = Math.min(w / dw, h / dh);
        Matrix m = new Matrix();
        m.postTranslate(-w / 2f, -h / 2f);
        m.postScale(vw / (float) w, vh / (float) h);
        m.postRotate(rot);
        m.postScale(scale, scale);
        m.postTranslate(w / 2f, h / 2f);
        return m;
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

        place(focus, mx, 0, mainCellW, hc, true);

        // 侧边小窗口列：先放已经连接的手机，再放空窗口（点"+"添加）。
        // 一屏固定显示 3 个格子；超过 3 个时，用旁边的滚动条上下滚动，还能继续添加。
        int cellH = hc / 3;
        columnSlots.clear();
        for (Slot other : slots) {
            if (other != focus && other.active) columnSlots.add(other);
        }
        int wanted = Math.max(3, columnSlots.size() + 1);
        for (Slot other : slots) {
            if (columnSlots.size() >= wanted) break;
            if (other != focus && !other.active) columnSlots.add(other);
        }
        thumbCellH = cellH;
        thumbViewH = hc;
        thumbContentH = columnSlots.size() * cellH;
        float maxScroll = Math.max(0, thumbContentH - thumbViewH);
        thumbScrollY = Math.max(0f, Math.min(maxScroll, thumbScrollY));
        int k = 0;
        for (Slot other : columnSlots) {
            place(other, tx, k * cellH - Math.round(thumbScrollY), colW, cellH, false);
            k++;
        }
        for (Slot other : slots) {
            if (other != focus && !columnSlots.contains(other)) {
                other.frame.setVisibility(View.GONE);
                other.focused = false;
            }
        }
        updateThumbBar(tx, colW, hc);

        // Android 10+ may interpret a horizontal swipe starting at the screen
        // edge as the system Back gesture before the remote device receives it.
        // Exclude the focused window from that gesture so edge swipes are sent
        // to the connected phone instead. Android still limits exclusions to
        // the system-defined edge area and maximum height.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            focus.frame.setSystemGestureExclusionRects(Collections.singletonList(
                    new Rect(0, 0, mainCellW, hc)));
            for (Slot slot : slots) {
                if (slot != focus) {
                    slot.frame.setSystemGestureExclusionRects(Collections.emptyList());
                }
            }
        }
    }

    /** 滚动条在小窗口列最外侧的边上，只有窗口超过 3 个时才显示。 */
    private void updateThumbBar(int tx, int colW, int hc) {
        boolean needed = thumbContentH > thumbViewH + 1;
        thumbBar.setVisibility(needed ? View.VISIBLE : View.GONE);
        if (!needed) return;
        int barW = dp(12);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(barW, hc);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = thumbOnRight ? tx + colW - barW - dp(1) : tx + dp(1);
        lp.topMargin = 0;
        thumbBar.setLayoutParams(lp);
        thumbBar.setMetrics(thumbViewH, thumbContentH, thumbScrollY);
    }

    /** 拖动滚动条：只移动小窗口列里窗口的位置，不重新计算整个布局，所以很流畅。 */
    private void onThumbScroll(float scrollY) {
        thumbScrollY = scrollY;
        int k = 0;
        for (Slot other : columnSlots) {
            ViewGroup.LayoutParams raw = other.frame.getLayoutParams();
            if (raw instanceof FrameLayout.LayoutParams) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
                lp.topMargin = k * thumbCellH - Math.round(thumbScrollY);
                other.frame.setLayoutParams(lp);
            }
            k++;
        }
        thumbBar.setMetrics(thumbViewH, thumbContentH, thumbScrollY);
    }

    /**
     * 摆放一个窗口。窗口（边框）的大小就是格子的大小，固定不变；
     * 手机画面按它自己的宽高比缩放（不变形）、按用户选的角度旋转后居中，多出来的部分是黑边。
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

        FrameLayout.LayoutParams lblp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lblp.topMargin = handleH;
        slot.letterbox.setLayoutParams(lblp);

        // TextureView 铺满窗口内部，画面的缩放、居中、旋转全部由矩阵完成
        FrameLayout.LayoutParams svlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        svlp.topMargin = handleH;
        slot.view.setLayoutParams(svlp);
        slot.view.setTransform(videoMatrix(availW, availH, slot.rotation, r[0], r[1]));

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
        slot.frame.setBackground(roundedBg(focused ? COLOR_FOCUS : COLOR_THUMB));
        slot.frame.setElevation(dp(focused ? 2 : 1));
        slot.statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, focused ? 12 : 10);
    }

    // ------------------------------------------------------------ 顶部信息和应用

    /** 窗口标题优先使用用户自定义名称，其次使用设备型号；型号尚未读取时暂用窗口编号。 */
    private String slotTitle(Slot slot) {
        if (!TextUtils.isEmpty(slot.displayName)) return slot.displayName;
        if (!TextUtils.isEmpty(slot.infoTitle)) return slot.infoTitle;
        return "手机" + (slot.index + 1);
    }

    private void refreshStatus() {
        boolean sizeChanged = false;
        for (Slot slot : slots) {
            if (!slot.active) {
                continue;
            }
            String state = stateText(slot);
            String statusLabel = slotTitle(slot) + "  ✎  ·  " + state;
            android.text.SpannableString styledStatus = new android.text.SpannableString(statusLabel);
            int stateStart = statusLabel.length() - state.length();
            if (isConnected(slot)) {
                styledStatus.setSpan(new android.text.style.ForegroundColorSpan(0xFF2E8B57),
                        stateStart, statusLabel.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            } else if (slot.state == 2 || state.startsWith("已断开")) {
                styledStatus.setSpan(new android.text.style.ForegroundColorSpan(0xFFD64545),
                        stateStart, statusLabel.length(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            slot.statusView.setText(styledStatus);

            int[] r = remoteSize(slot);
            if (r[0] != slot.laidW || r[1] != slot.laidH) {
                sizeChanged = true;
            }
        }
        // 刚连上拿到真实分辨率、被控手机旋转、或系统栏高度变了，重新摆放
        if (sizeChanged || (rootView != null && innerHeight() != lastInnerH)) {
            layoutStage();
        }

        for (Slot slot : slots) {
            if (slot.active && isConnected(slot) && !slot.infoLoading
                    && (slot.infoTime == 0 || SystemClock.elapsedRealtime() - slot.infoTime > INFO_REFRESH_MS)) {
                fetchInfo(slot);
            }
        }

        Slot locSlot = slots[focusIndex];
        if (locSlot.active && isConnected(locSlot) && !locSlot.locLoading
                && (locSlot.locTime == 0
                || SystemClock.elapsedRealtime() - locSlot.locTime > LOCATION_REFRESH_MS)) {
            fetchLocation(locSlot);
        }

        // 主窗口手机刚连上（或重连）时，重新刷新一次常用应用：本地已有的图标立刻显示，缺的开始后台拉取
        Slot fs = slots[focusIndex];
        if (fs.active && fs.serial != null && isConnected(fs)) {
            if (!fs.serial.equals(iconCheckedSerial)) {
                iconCheckedSerial = fs.serial;
                synchronized (appIconCache) {
                    String prefix = fs.serial + "|";
                    Iterator<String> it = appIconFailedAt.keySet().iterator();
                    while (it.hasNext()) {
                        if (it.next().startsWith(prefix)) {
                            it.remove();
                        }
                    }
                }
                refreshApps();
            }
        } else {
            iconCheckedSerial = null;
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

    /** 把主窗口手机的画面顺时针旋转 90°（0→90→180→270→0），每台手机各自记住。窗口大小不变。 */
    private void rotateMainContent() {
        Slot f = slots[focusIndex];
        if (!f.active) {
            toast("先点窗口里的 + 添加一台手机");
            return;
        }
        f.rotation = (f.rotation + 90) % 360;
        if (f.serial != null) {
            prefs.edit().putInt("rot_" + f.serial, f.rotation).apply();
        }
        layoutStage();
        refreshTopBar();
        toast("画面旋转 " + f.rotation + "°");
    }

    /** 顶部区域通过水平滑动切换摘要页和设备参数页。 */
    private boolean isInside(View v, MotionEvent ev) {
        if (v == null || v.getVisibility() != View.VISIBLE) return false;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return ev.getRawX() >= loc[0] && ev.getRawX() <= loc[0] + v.getWidth()
                && ev.getRawY() >= loc[1] && ev.getRawY() <= loc[1] + v.getHeight();
    }

    /** 触摸是否从一个能左右滚动的行里开始：按键栏、或内容超出宽度的常用应用行。 */
    private boolean startsOnHorizontalScroller(MotionEvent ev) {
        if (isInside(toolScroll, ev)
                && (toolScroll.canScrollHorizontally(1) || toolScroll.canScrollHorizontally(-1))) {
            return true;
        }
        return isInside(appsScroll, ev)
                && (appsScroll.canScrollHorizontally(1) || appsScroll.canScrollHorizontally(-1));
    }

    private void showInfoPage(final boolean showDetails) {
        if (topPanel == null || !slots[focusIndex].active || showDetails == infoFlipped) return;
        infoFlipped = showDetails;
        final View out = showDetails ? topFront : infoBack;
        final View in = showDetails ? infoBack : topFront;
        float width = Math.max(1, topPanel.getWidth());
        float direction = showDetails ? -1f : 1f;
        out.animate().cancel();
        in.animate().cancel();
        in.setVisibility(View.VISIBLE);
        in.setTranslationX(-direction * width * 0.28f);
        in.setAlpha(0.82f);
        out.animate().translationX(direction * width * 0.28f).alpha(0.82f)
                .setDuration(210).withEndAction(() -> {
                    out.setVisibility(View.GONE);
                    out.setTranslationX(0);
                    out.setAlpha(1f);
                }).start();
        in.animate().translationX(0).alpha(1f).setDuration(230).start();
    }

    private void resetInfoCardFace() {
        infoFlipped = false;
        if (topFront != null) {
            topFront.animate().cancel();
            topFront.setVisibility(View.VISIBLE);
            topFront.setTranslationX(0);
            topFront.setAlpha(1f);
        }
        if (infoBack != null) {
            infoBack.animate().cancel();
            infoBack.setVisibility(View.GONE);
            infoBack.setTranslationX(0);
            infoBack.setAlpha(1f);
        }
    }

    private void refreshTopBar() {
        if (topTitle == null || topSub == null || orientBtn == null) return;
        Slot f = slots[focusIndex];
        orientBtn.setBadge(f.active && f.rotation != 0 ? String.valueOf(f.rotation) : "");
        if (!f.active) {
            resetInfoCardFace();
            refreshInfoGrid(f);
            topTitle.setText("还没有连接手机");
            topSub.setText("点击下方窗口里的 + 添加手机");
            return;
        }
        topTitle.setText(titleWithDot(f));
        topSub.setText(statsLine(f));
        refreshInfoGrid(f);
    }

    /** 标题前面的小圆点表示连接状态：绿色已连接，橙色连接中，红色断开或失败。 */
    private CharSequence titleWithDot(Slot f) {
        int dotColor;
        if (isConnected(f)) dotColor = 0xFF2FA84F;
        else if (f.state == 2) dotColor = 0xFFD64545;
        else dotColor = 0xFFE69A1A;
        String name = slotTitle(f);
        boolean connected = isConnected(f);
        String suffix = connected ? "" : "   " + stateText(f);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder("● " + name + suffix);
        sb.setSpan(new android.text.style.ForegroundColorSpan(dotColor), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.setSpan(new android.text.style.RelativeSizeSpan(0.8f), 0, 1,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (!connected) {
            int start = 2 + name.length();
            sb.setSpan(new android.text.style.ForegroundColorSpan(COLOR_MUTED), start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.RelativeSizeSpan(0.7f), start, sb.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    /** 信息栏第二行：电量、运存、内存（存储）、定位。 */
    private String statsLine(Slot f) {
        List<String> parts = new ArrayList<>();
        if (!TextUtils.isEmpty(f.statBattery)) parts.add("电量 " + f.statBattery);
        if (!TextUtils.isEmpty(f.statRam)) parts.add("运存 " + f.statRam);
        if (!TextUtils.isEmpty(f.statStorage)) parts.add("内存 " + f.statStorage);
        if (!TextUtils.isEmpty(f.statLocation)) parts.add("定位 " + f.statLocation);
        if (parts.isEmpty()) {
            return isConnected(f) ? "正在读取设备信息…" : "等待连接…";
        }
        return TextUtils.join("  ·  ", parts);
    }

    private List<String[]> composeInfoItems(Slot slot) {
        List<String[]> list = new ArrayList<>();
        if (slot.infoItems != null) {
            for (String[] row : slot.infoItems) list.add(row);
        }
        if (list.isEmpty()) return list;
        if (!TextUtils.isEmpty(slot.statRam)) list.add(new String[]{"运存（已用 / 总量）", slot.statRam});
        if (!TextUtils.isEmpty(slot.statStorage)) list.add(new String[]{"内存（已用 / 总量）", slot.statStorage});
        list.add(new String[]{"定位", TextUtils.isEmpty(slot.statLocation) ? "正在读取…" : slot.statLocation});
        if (!TextUtils.isEmpty(slot.statCoords)) list.add(new String[]{"坐标", slot.statCoords});
        if (!TextUtils.isEmpty(slot.statUptime)) list.add(new String[]{"已运行", slot.statUptime});
        if (!TextUtils.isEmpty(slot.statIp)) list.add(new String[]{"局域网 IP", slot.statIp});
        return list;
    }

    private void refreshInfoGrid(Slot slot) {
        if (infoGrid == null) return;
        infoGrid.removeAllViews();
        infoCellIndex = 0;
        List<String[]> items = composeInfoItems(slot);
        if (items.isEmpty()) {
            addInfoGridCellRow("状态", slot.active ? "正在读取设备参数…" : "请先添加一台手机", "提示", "左滑查看详细信息");
            return;
        }
        for (int i = 0; i < items.size(); i += 2) {
            String[] left = items.get(i);
            String[] right = i + 1 < items.size() ? items.get(i + 1) : new String[]{"", ""};
            addInfoGridCellRow(left[0], left[1], right[0], right[1]);
        }
    }

    private void addInfoGridCellRow(String l1, String v1, String l2, String v2) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40));
        rowLp.bottomMargin = dp(3);
        infoGrid.addView(row, rowLp);
        row.addView(infoGridCell(l1, v1), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        View gap = new View(this);
        row.addView(gap, new LinearLayout.LayoutParams(dp(5), 1));
        row.addView(infoGridCell(l2, v2), new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f));
    }

    private View infoGridCell(String label, String value) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        cell.setGravity(Gravity.CENTER_VERTICAL);
        cell.setPadding(dp(8), dp(2), dp(6), dp(2));
        infoCellIndex++;
        // 第二页所有信息格统一使用 Android / API 格子的暖白渐变配色。
        GradientDrawable cellBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFFFFEFB, 0xFFF3EFE7});
        cellBg.setCornerRadius(dp(9));
        cellBg.setStroke(dp(1), 0xFFD8D0C4);
        cell.setBackground(cellBg);
        TextView key = new TextView(this);
        key.setText(label);
        key.setTextColor(COLOR_MUTED);
        key.setTextSize(TypedValue.COMPLEX_UNIT_SP, 8);
        key.setSingleLine(true);
        TextView val = new TextView(this);
        val.setText(value);
        val.setTextColor(COLOR_INK);
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        val.setTypeface(android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD);
        val.setSingleLine(true);
        val.setEllipsize(android.text.TextUtils.TruncateAt.END);
        cell.addView(key);
        cell.addView(val);
        return cell;
    }

    /** 在后台读取主窗口手机的名称、电量、系统版本。 */
    private void fetchInfo(final Slot slot) {
        final String serial = slot.serial;
        if (serial == null || slot.infoLoading) return;
        slot.infoLoading = true;
        new Thread(() -> {
            try {
                String model = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.model"));
                String brand = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.brand"));
                String manufacturer = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.manufacturer"));
                String release = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.build.version.release"));
                String sdk = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.build.version.sdk"));
                String abi = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.cpu.abi"));
                String device = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "getprop", "ro.product.device"));
                String resolution = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "wm", "size"));
                String density = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "wm", "density"));
                String battery = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "dumpsys", "battery");
                String level = "未知", health = "未知", temperature = "未知";
                if (battery != null) for (String line : battery.split("\\r?\\n")) {
                    String t = line.trim();
                    if (t.startsWith("level:")) level = t.substring(6).trim() + "%";
                    else if (t.startsWith("health:")) health = t.substring(7).trim();
                    else if (t.startsWith("temperature:")) {
                        try { temperature = String.format(java.util.Locale.US, "%.1f °C", Integer.parseInt(t.substring(12).trim()) / 10f); }
                        catch (Exception ignored) { }
                    }
                }
                // 运存、内存（存储）、运行时间、局域网 IP：一条命令一次读完
                String extras = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell",
                        "cat /proc/meminfo; echo @@SEP; df /data; echo @@SEP; cat /proc/uptime; "
                                + "echo @@SEP; ip -4 addr show wlan0");
                parseExtraStats(slot, extras == null ? "" : extras);
                slot.statBattery = "未知".equals(level) ? "" : level;
                if (!TextUtils.isEmpty(model)) {
                    slot.infoTitle = model;
                    prefs.edit().putString("name_" + serial, model).apply();
                }
                StringBuilder sub = new StringBuilder();
                sub.append("电量 ").append(level);
                if (!TextUtils.isEmpty(release)) sub.append(" · Android ").append(release);
                slot.infoSub = sub.toString();
                StringBuilder detail = new StringBuilder();
                detail.append("设备名称：").append(emptyDash(slotTitle(slot))).append("    连接地址：").append(emptyDash(slot.addr)).append("\n");
                detail.append("型号：").append(emptyDash(model)).append("    品牌：").append(emptyDash(brand)).append(" / ").append(emptyDash(manufacturer)).append("\n");
                detail.append("Android：").append(emptyDash(release)).append(" (API ").append(emptyDash(sdk)).append(")    CPU：").append(emptyDash(abi)).append("\n");
                detail.append("屏幕：").append(emptyDash(resolution)).append("    密度：").append(emptyDash(density)).append("\n");
                detail.append("电池：").append(level).append("    温度：").append(temperature).append("    健康：").append(health);
                slot.infoDetail = detail.toString();
                slot.infoItems = new String[][]{
                        {"设备名称", emptyDash(slotTitle(slot))},
                        {"连接地址", emptyDash(slot.addr)},
                        {"型号", emptyDash(model)},
                        {"品牌 / 制造商", emptyDash(brand) + " / " + emptyDash(manufacturer)},
                        {"Android / API", emptyDash(release) + " / " + emptyDash(sdk)},
                        {"CPU 架构", emptyDash(abi)},
                        {"屏幕 / 密度", emptyDash(resolution) + " / " + emptyDash(density)},
                        {"电池 / 温度", level + " / " + temperature + " · " + health}
                };
            } catch (Exception e) {
                Log.e(TAG, "[slot" + slot.index + "] fetchInfo failed: " + e);
                slot.infoDetail = "设备信息读取失败\n" + e.getMessage();
                slot.infoItems = new String[][]{{"设备信息", "读取失败"}, {"错误", String.valueOf(e.getMessage())}};
            } finally {
                slot.infoTime = SystemClock.elapsedRealtime();
                slot.infoLoading = false;
                runOnUiThread(() -> {
                    refreshStatus();
                    if (slot.index == focusIndex) refreshTopBar();
                });
            }
        }, "phone-info-" + slot.index).start();
    }

    private static long firstNumber(String text) {
        Matcher m = Pattern.compile("(\\d+)").matcher(text);
        return m.find() ? Long.parseLong(m.group(1)) : 0L;
    }

    private static String gbText(long kb) {
        return String.format(Locale.US, "%.1f", kb / 1048576.0);
    }

    private static String gbWhole(long kb) {
        return String.valueOf(Math.round(kb / 1048576.0));
    }

    /** 解析 meminfo / df / uptime / ip 的输出，得到摘要用的文字。 */
    private void parseExtraStats(Slot slot, String text) {
        String[] parts = text.split("@@SEP");
        try {
            if (parts.length > 0) {
                long total = 0;
                long avail = 0;
                for (String line : parts[0].split("\\r?\\n")) {
                    String t = line.trim();
                    if (t.startsWith("MemTotal:")) total = firstNumber(t);
                    else if (t.startsWith("MemAvailable:")) avail = firstNumber(t);
                }
                if (total > 0 && avail > 0) {
                    slot.statRam = gbText(total - avail) + "/" + gbWhole(total) + "G";
                }
            }
            if (parts.length > 1) {
                String[] lines = parts[1].trim().split("\\r?\\n");
                String[] tk = lines[lines.length - 1].trim().split("\\s+");
                if (tk.length >= 4) {
                    long totalKb = Long.parseLong(tk[1]);
                    long usedKb = Long.parseLong(tk[2]);
                    if (totalKb > 0) slot.statStorage = gbText(usedKb) + "/" + gbWhole(totalKb) + "G";
                }
            }
            if (parts.length > 2) {
                String first = parts[2].trim().split("\\s+")[0];
                long sec = (long) Double.parseDouble(first);
                long days = sec / 86400;
                long hours = (sec % 86400) / 3600;
                long mins = (sec % 3600) / 60;
                slot.statUptime = days > 0 ? days + "天" + hours + "小时" : hours + "小时" + mins + "分";
            }
            if (parts.length > 3) {
                Matcher m = Pattern.compile("inet (\\d+\\.\\d+\\.\\d+\\.\\d+)").matcher(parts[3]);
                if (m.find()) slot.statIp = m.group(1);
            }
        } catch (Exception e) {
            Log.w(TAG, "parseExtraStats failed: " + e);
        }
    }

    // ---- 定位信息

    /** 读取被控手机最近一次的定位（需要手机开着定位）；能反查地名就显示地名，否则显示坐标。 */
    private void fetchLocation(final Slot slot) {
        final String serial = slot.serial;
        if (serial == null || slot.locLoading) return;
        slot.locLoading = true;
        new Thread(() -> {
            String text = "暂无定位";
            String coords = "";
            try {
                String mode = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                        "shell", "settings", "get", "secure", "location_mode"));
                if ("0".equals(mode.trim())) {
                    text = "定位已关闭";
                } else {
                    String dump = AdbHelper.adbCmd(App.mContext, "-s", serial,
                            "shell", "dumpsys", "location");
                    Matcher m = Pattern.compile(
                            "Location\\[[A-Za-z_]+ (-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)")
                            .matcher(dump == null ? "" : dump);
                    if (m.find()) {
                        double lat = Double.parseDouble(m.group(1));
                        double lon = Double.parseDouble(m.group(2));
                        coords = String.format(Locale.US, "%.4f°%s  %.4f°%s",
                                Math.abs(lat), lat >= 0 ? "N" : "S", Math.abs(lon), lon >= 0 ? "E" : "W");
                        String place = reverseGeocode(lat, lon);
                        text = TextUtils.isEmpty(place) ? coords : place;
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "fetchLocation failed: " + e);
            } finally {
                slot.statLocation = text;
                slot.statCoords = coords;
                slot.locTime = SystemClock.elapsedRealtime();
                slot.locLoading = false;
                runOnUiThread(() -> {
                    if (!isFinishing()) refreshTopBar();
                });
            }
        }, "phone-location-" + slot.index).start();
    }

    /** 用本机的地理编码服务把坐标换成地名；没有服务或没有网络时返回空。 */
    private String reverseGeocode(double lat, double lon) {
        try {
            if (!Geocoder.isPresent()) return "";
            List<Address> list = new Geocoder(this, Locale.getDefault()).getFromLocation(lat, lon, 1);
            if (list == null || list.isEmpty()) return "";
            Address a = list.get(0);
            StringBuilder sb = new StringBuilder();
            if (a.getLocality() != null) sb.append(a.getLocality());
            if (a.getSubLocality() != null) sb.append(a.getSubLocality());
            if (sb.length() == 0 && a.getAdminArea() != null) sb.append(a.getAdminArea());
            if (sb.length() == 0 && a.getMaxAddressLineIndex() >= 0) sb.append(a.getAddressLine(0));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private String emptyDash(String value) {
        return TextUtils.isEmpty(value) ? "—" : value;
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

    // ---- 截图

    /**
     * 截取主窗口手机的屏幕，保存到本机相册（图片 / OneStep）。
     * 优先让手机用 screencap 截原始分辨率的图再拉回来；失败时退回到截取当前窗口里的画面。
     */
    private void screenshotFocus() {
        final Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            toast("主窗口还没有连接手机");
            return;
        }
        toast("正在截图…");
        final Bitmap frameShot = grabCurrentFrame(f);
        final String serial = f.serial;
        final String title = slotTitle(f);
        new Thread(() -> {
            Bitmap full = null;
            try {
                full = captureRemoteScreenshot(serial);
            } catch (Throwable t) {
                Log.w(TAG, "remote screencap failed: " + t);
            }
            final boolean original = full != null;
            Bitmap result = original ? full : frameShot;
            if (result == null) {
                runOnUiThread(() -> toast("截图失败，请确认手机已连接"));
                return;
            }
            final Uri uri = saveToGallery(result, title);
            runOnUiThread(() -> toast(uri == null ? "截图保存失败"
                    : (original ? "截图已保存到相册（原始分辨率）" : "截图已保存到相册")));
        }, "screenshot").start();
    }

    /** 取窗口里当前显示的这一帧（去掉黑边）；只在 UI 线程调用，作为远程截图失败时的备用。 */
    private Bitmap grabCurrentFrame(Slot f) {
        try {
            if (f.view == null || !f.view.isAvailable() || f.view.getWidth() <= 0) return null;
            Bitmap whole = f.view.getBitmap();
            if (whole == null) return null;
            int[] r = remoteSize(f);
            Matrix m = videoMatrix(f.view.getWidth(), f.view.getHeight(), f.rotation, r[0], r[1]);
            RectF content = new RectF(0, 0, f.view.getWidth(), f.view.getHeight());
            m.mapRect(content);
            int left = Math.max(0, Math.round(content.left));
            int top = Math.max(0, Math.round(content.top));
            int w = Math.min(whole.getWidth() - left, Math.round(content.width()));
            int h = Math.min(whole.getHeight() - top, Math.round(content.height()));
            if (w <= 0 || h <= 0) return whole;
            return Bitmap.createBitmap(whole, left, top, w, h);
        } catch (Exception e) {
            return null;
        }
    }

    private Bitmap captureRemoteScreenshot(String serial) throws IOException {
        String remote = "/data/local/tmp/onestep_shot.png";
        AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "screencap", "-p", remote);
        File local = new File(getCacheDir(), "shot_" + System.currentTimeMillis() + ".png");
        try {
            AdbHelper.adbCmd(App.mContext, "-s", serial, "pull", remote, local.getAbsolutePath());
            if (!local.exists() || local.length() == 0) return null;
            return BitmapFactory.decodeFile(local.getAbsolutePath());
        } finally {
            local.delete();
            AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "rm", "-f", remote);
        }
    }

    private Uri saveToGallery(Bitmap bmp, String title) {
        String safe = title.replaceAll("[^\\p{L}\\p{N}._-]", "_");
        String name = "OneStep_" + safe + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".png";
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, name);
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/OneStep");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                Uri uri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) return null;
                try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                    if (out == null) return null;
                    bmp.compress(Bitmap.CompressFormat.PNG, 100, out);
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.Images.Media.IS_PENDING, 0);
                getContentResolver().update(uri, done, null, null);
                return uri;
            }
            File dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES);
            if (dir == null) return null;
            File out = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(out)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            return Uri.fromFile(out);
        } catch (Exception e) {
            Log.w(TAG, "saveToGallery failed: " + e);
            return null;
        }
    }

    private void rebootFocusDevice() {
        final Slot f = slots[focusIndex];
        if (f == null || !f.active || f.serial == null) {
            toast("主窗口还没有连接手机");
            return;
        }
        showConfirmDialog("重启设备", "确定重启主窗口中的手机吗？", "重启", () -> {
            toast("正在重启 " + slotTitle(f));
            new Thread(() -> AdbHelper.adbCmd(App.mContext, "-s", f.serial,
                    "shell", "reboot"), "reboot-device").start();
            return true;
        });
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
        if (appRow == null) return;
        appRow.removeAllViews();
        Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            TextView hint = new TextView(this);
            hint.setText("添加手机后，这里显示它的常用应用");
            hint.setTextColor(0xFF7F8B9A);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            hint.setPadding(dp(8), dp(14), dp(8), dp(14));
            appRow.addView(hint);
            return;
        }
        for (String pkg : getApps(f.serial)) {
            appRow.addView(appChip(labelFor(pkg), colorFor(pkg), pkg, v -> launchApp(pkg)));
        }
        appRow.addView(appChip("编辑", 0xFFB94A43, null, v -> showAppPicker()));
    }

    private View appChip(String label, int color, String pkg, View.OnClickListener listener) {
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.VERTICAL);
        chip.setGravity(Gravity.CENTER_HORIZONTAL);
        chip.setPadding(dp(5), dp(2), dp(5), dp(2));
        int iconPx = appIconPx > 0 ? Math.min(appIconPx, dp(54)) : dp(48);

        FrameLayout iconBox = new FrameLayout(this);
        GradientDrawable iconBg = new GradientDrawable();
        if (pkg == null) {
            iconBg.setColor(color);
        } else {
            iconBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{0xFF596575, 0xFF343E4B});
        }
        iconBg.setCornerRadius(dp(13));
        iconBg.setStroke(dp(1), pkg == null ? 0xFFD1C8BA : 0xFF29323D);
        iconBox.setBackground(iconBg);
        ImageView icon = new ImageView(this);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setPadding(dp(5), dp(5), dp(5), dp(5));
        if (pkg == null) {
            TextView plus = new TextView(this);
            plus.setText("＋"); plus.setTextColor(Color.WHITE);
            plus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 25);
            plus.setGravity(Gravity.CENTER);
            iconBox.addView(plus, new FrameLayout.LayoutParams(-1, -1));
        } else {
            TextView fallback = new TextView(this);
            fallback.setText(label.isEmpty() ? "?" : label.substring(0, 1));
            fallback.setTextColor(Color.WHITE);
            fallback.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
            fallback.setGravity(Gravity.CENTER);
            iconBox.addView(fallback, new FrameLayout.LayoutParams(-1, -1));
            iconBox.addView(icon, new FrameLayout.LayoutParams(-1, -1));
            requestRemoteAppIcon(slots[focusIndex].serial, pkg, icon);
            if (icon.getDrawable() != null) {
                // 已经有真实图标：去掉首字母和底板，让图标直接显示（圆角裁切）
                fallback.setVisibility(View.GONE);
                iconBox.setBackground(null);
                icon.setPadding(0, 0, 0, 0);
                roundClip(icon, dp(13));
            }
        }
        chip.addView(iconBox, new LinearLayout.LayoutParams(iconPx, iconPx));

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(0xFF484640);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        name.setSingleLine(true);
        name.setGravity(Gravity.CENTER);
        name.setEllipsize(android.text.TextUtils.TruncateAt.END);
        chip.addView(name, new LinearLayout.LayoutParams(iconPx + dp(14), LinearLayout.LayoutParams.WRAP_CONTENT));
        chip.setOnClickListener(listener);
        if (pkg != null) {
            chip.setOnLongClickListener(v -> {
                showSingleAppEditor(pkg);
                return true;
            });
        }
        return chip;
    }

    private void roundClip(View v, final int radius) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        v.setClipToOutline(true);
    }

    private Slot slotBySerial(String serial) {
        for (Slot slot : slots) {
            if (slot.active && serial != null && serial.equals(slot.serial)) {
                return slot;
            }
        }
        return null;
    }

    /** 图标保存在 getFilesDir()/app_icons/<手机序列号>/<包名>.png，应用重启后依然在。 */
    private File iconFile(String serial, String pkg) {
        File dir = new File(getFilesDir(), "app_icons");
        String safe = serial.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(new File(dir, safe), pkg + ".png");
    }

    /** 同步读取本地已保存的图标（很小的 PNG，读取很快）；没有就返回 null。 */
    private Drawable loadSavedIcon(String serial, String pkg) {
        String key = serial + "|" + pkg;
        Bitmap bmp;
        synchronized (appIconCache) {
            bmp = appIconCache.get(key);
        }
        if (bmp == null) {
            File f = iconFile(serial, pkg);
            if (!f.exists()) {
                return null;
            }
            bmp = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (bmp == null) {
                return null;
            }
            synchronized (appIconCache) {
                appIconCache.put(key, bmp);
            }
        }
        return new BitmapDrawable(getResources(), bmp);
    }

    /**
     * 显示某个应用的图标。
     * 1. 本地已经保存过：立刻显示，不需要手机连着；
     * 2. 没有保存过：只有手机已经连上时才去拉取（拉取失败 60 秒后才会再试）；
     *    手机还没连上时什么都不做——等它连上后，状态刷新会重新调用这里。
     */
    private void requestRemoteAppIcon(final String serial, final String pkg, final ImageView target) {
        if (serial == null || pkg == null) return;
        Drawable saved = loadSavedIcon(serial, pkg);
        if (saved != null) {
            target.setImageDrawable(saved);
            return;
        }
        Slot owner = slotBySerial(serial);
        if (owner == null || !isConnected(owner)) return;

        final String key = serial + "|" + pkg;
        synchronized (appIconCache) {
            Long failed = appIconFailedAt.get(key);
            if (failed != null && SystemClock.elapsedRealtime() - failed < ICON_RETRY_MS) return;
            if (!appIconLoading.add(key)) return;
        }
        iconExecutor.execute(() -> {
            boolean ok = false;
            try {
                ok = fetchAndSaveIcon(serial, pkg);
            } catch (Throwable t) {
                Log.w(TAG, "Unable to load remote icon for " + pkg + ": " + t);
            }
            synchronized (appIconCache) {
                appIconLoading.remove(key);
                if (!ok) appIconFailedAt.put(key, SystemClock.elapsedRealtime());
            }
            if (ok) {
                runOnUiThread(() -> {
                    if (!isFinishing()) refreshApps();
                });
            }
        });
    }

    /** 通过 ADB 把应用的 base.apk 拉到缓存，解析出图标存成 PNG，随后删除 APK。 */
    private boolean fetchAndSaveIcon(String serial, String pkg) {
        String paths = AdbHelper.adbCmd(App.mContext, "-s", serial, "shell", "pm", "path", pkg);
        String remote = null;
        if (paths != null) {
            for (String line : paths.split("\\r?\\n")) {
                String t = line.trim();
                if (!t.startsWith("package:")) continue;
                String p = t.substring(8).trim();
                // 分包安装时有好几个 apk，图标在 base.apk 里
                if (remote == null || p.endsWith("/base.apk")) remote = p;
            }
        }
        if (remote == null) return false;

        String sizeText = firstLine(AdbHelper.adbCmd(App.mContext, "-s", serial,
                "shell", "stat", "-c", "%s", remote));
        try {
            if (Long.parseLong(sizeText.trim()) > MAX_ICON_APK_BYTES) return false;
        } catch (NumberFormatException ignored) {
            // 读不到大小就照常拉取
        }

        File dir = new File(getCacheDir(), "remote_app_icons");
        if (!dir.exists()) dir.mkdirs();
        File apk = new File(dir, Integer.toHexString((serial + "|" + pkg).hashCode()) + ".apk");
        try {
            apk.delete();
            AdbHelper.adbCmd(App.mContext, "-s", serial, "pull", remote, apk.getAbsolutePath());
            if (!apk.exists() || apk.length() == 0) return false;
            Bitmap bmp = renderApkIcon(apk.getAbsolutePath());
            if (bmp == null) return false;
            File out = iconFile(serial, pkg);
            File parent = out.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos);
            }
            return true;
        } catch (IOException e) {
            Log.w(TAG, "Cannot save icon for " + pkg + ": " + e);
            return false;
        } finally {
            apk.delete();
        }
    }

    /** 直接从 APK 文件里读出图标（尽量取高密度版本），渲染成 192×192 的位图。 */
    private Bitmap renderApkIcon(String apkPath) {
        PackageManager pm = getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(apkPath, 0);
        if (pi == null || pi.applicationInfo == null) return null;
        ApplicationInfo ai = pi.applicationInfo;
        ai.sourceDir = apkPath;
        ai.publicSourceDir = apkPath;
        Drawable d = null;
        try {
            Resources res = pm.getResourcesForApplication(ai);
            if (ai.icon != 0) {
                d = res.getDrawableForDensity(ai.icon, DisplayMetrics.DENSITY_XXXHIGH, null);
            }
        } catch (Exception ignored) {
            // 退回到下面的默认方式
        }
        if (d == null) d = ai.loadIcon(pm);
        return drawableToIconBitmap(d, 192);
    }

    private Bitmap drawableToIconBitmap(Drawable d, int size) {
        if (d == null) return null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && d instanceof AdaptiveIconDrawable) {
            // 自适应图标：把背景层和前景层铺满后取中间可见的那部分，圆角由界面统一裁切
            AdaptiveIconDrawable ad = (AdaptiveIconDrawable) d;
            int full = Math.round(size * 108f / 72f);
            Bitmap big = Bitmap.createBitmap(full, full, Bitmap.Config.ARGB_8888);
            Canvas bc = new Canvas(big);
            Drawable bg = ad.getBackground();
            Drawable fg = ad.getForeground();
            if (bg != null) {
                bg.setBounds(0, 0, full, full);
                bg.draw(bc);
            }
            if (fg != null) {
                fg.setBounds(0, 0, full, full);
                fg.draw(bc);
            }
            int off = (full - size) / 2;
            return Bitmap.createBitmap(big, off, off, size, size);
        }
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        d.setBounds(0, 0, size, size);
        d.draw(c);
        return b;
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

    private boolean isKnown(String pkg) {
        for (String[] kv : KNOWN_APPS) {
            if (kv[0].equals(pkg)) {
                return true;
            }
        }
        return false;
    }

    /** 长按单个常用应用，可直接删除或进入替换流程。 */
    private void showSingleAppEditor(final String pkg) {
        final Slot f = slots[focusIndex];
        if (f.serial == null) return;
        showMenuDialog(labelFor(pkg), new String[]{"替换此应用", "从常用应用中删除"}, which -> {
            if (which == 0) {
                toast("在编辑列表中取消原应用，并勾选要替换的应用");
                showAppPicker();
            } else {
                List<String> apps = getApps(f.serial);
                apps.remove(pkg);
                saveApps(f.serial, apps);
                refreshApps();
                toast("已删除 " + labelFor(pkg));
            }
        });
    }

    /** 读取设备上所有可见已安装包，并优先合并桌面可启动应用；支持多用户/工作资料。 */
    private void showAppPicker() {
        final Slot f = slots[focusIndex];
        if (!f.active || f.serial == null) {
            toast("先添加一台手机");
            return;
        }
        toast("正在读取手机上的全部应用…");
        new Thread(() -> {
            Set<String> found = new LinkedHashSet<>();
            // 先读取桌面可启动应用。不同 Android 厂商的输出格式略有差异，
            // 因此组件名解析尽量宽松，不因某一行格式不同而漏掉整批应用。
            String out = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "cmd", "package",
                    "query-activities", "--brief", "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER");
            if (out != null) {
                Pattern comp = Pattern.compile("^([A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)+)/\\S+$");
                for (String line : out.split("\\r?\\n")) {
                    Matcher m = comp.matcher(line.trim());
                    if (m.matches()) found.add(m.group(1));
                }
            }

            // 再合并所有用户/工作资料中的已安装包，而不是只显示带桌面图标的应用。
            // 这样设置类应用、部分厂商应用以及没有标准 Launcher category 的应用也能被选中。
            Set<String> userIds = new LinkedHashSet<>();
            userIds.add("0");
            String users = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "pm", "list", "users");
            if (users != null) {
                Pattern userPattern = Pattern.compile("UserInfo\\{(\\d+):");
                for (String line : users.split("\\r?\\n")) {
                    Matcher um = userPattern.matcher(line);
                    if (um.find()) userIds.add(um.group(1));
                }
            }
            for (String userId : userIds) {
                String all = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "pm",
                        "list", "packages", "--user", userId);
                addPackagesFromOutput(found, all);
                // 某些系统版本对 --user 参数支持不完整，额外尝试默认用户列表。
                if (all == null || all.trim().isEmpty()) {
                    all = AdbHelper.adbCmd(App.mContext, "-s", f.serial,
                            "shell", "pm", "list", "packages");
                    addPackagesFromOutput(found, all);
                }
                String disabled = AdbHelper.adbCmd(App.mContext, "-s", f.serial, "shell", "pm",
                        "list", "packages", "-d", "--user", userId);
                addPackagesFromOutput(found, disabled);
            }
            final List<String> pkgs = new ArrayList<>(found);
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

    private void addPackagesFromOutput(Set<String> target, String output) {
        if (output == null) return;
        for (String line : output.split("\\r?\\n")) {
            String value = line.trim();
            if (value.startsWith("package:")) {
                String pkg = value.substring(8).trim();
                if (!pkg.isEmpty()) target.add(pkg);
            }
        }
    }

    private void presentAppPicker(final Slot f, List<String> found) {
        final List<String> saved = getApps(f.serial);
        final List<String> all = new ArrayList<>(found);
        for (String sp : saved) {
            if (!all.contains(sp)) {
                all.add(sp);
            }
        }
        // 有中文名的常见应用排前面，其余按包名排
        Collections.sort(all, (a, b) -> {
            boolean ka = isKnown(a);
            boolean kb = isKnown(b);
            if (ka != kb) {
                return ka ? -1 : 1;
            }
            return ka ? labelFor(a).compareToIgnoreCase(labelFor(b)) : a.compareToIgnoreCase(b);
        });

        final Set<String> selected = new LinkedHashSet<>(saved);
        final List<String> shown = new ArrayList<>();

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        final EditText search = styledEdit("搜索应用名或包名");
        final ListView lv = new ListView(this);
        lv.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        final ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_list_item_multiple_choice, new ArrayList<String>()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = super.getView(position, convertView, parent);
                if (row instanceof TextView) {
                    TextView tv = (TextView) row;
                    tv.setTextColor(COLOR_INK);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
                }
                return row;
            }
        };
        lv.setAdapter(adapter);
        box.addView(search, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        box.addView(lv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(380)));

        // 按搜索词过滤列表，并把已选中的应用重新打上勾
        final Runnable refresh = () -> {
            String q = search.getText().toString().trim().toLowerCase();
            shown.clear();
            adapter.clear();
            for (String pkg : all) {
                String disp = labelFor(pkg) + "  (" + pkg + ")";
                if (q.isEmpty() || disp.toLowerCase().contains(q)) {
                    shown.add(pkg);
                    adapter.add(disp);
                }
            }
            adapter.notifyDataSetChanged();
            lv.clearChoices();
            for (int i = 0; i < shown.size(); i++) {
                lv.setItemChecked(i, selected.contains(shown.get(i)));
            }
        };
        refresh.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence cs, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence cs, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable e) {
                refresh.run();
            }
        });
        lv.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= shown.size()) {
                return;
            }
            String pkg = shown.get(position);
            if (lv.isItemChecked(position)) {
                selected.add(pkg);
            } else {
                selected.remove(pkg);
            }
        });

        showCardDialog("选择常用应用（共 " + all.size() + " 个）", box, "保存", () -> {
            saveApps(f.serial, new ArrayList<>(selected));
            refreshApps();
            return true;
        });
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

    private EditText styledEdit(String hint) {
        EditText edit = new EditText(this);
        edit.setSingleLine(true);
        edit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        edit.setTextColor(COLOR_INK);
        edit.setHintTextColor(0xFF969087);
        edit.setHint(hint);
        edit.setPadding(dp(12), dp(10), dp(12), dp(10));
        edit.setMinHeight(dp(44));
        edit.setBackground(outlinedBg(0xFFFFFEFC, 0xFFD8D1C6));
        return edit;
    }

    private interface DialogAction {
        /** 返回 true 表示做完了，关闭弹窗；返回 false 表示保持打开（比如输入有误）。 */
        boolean run();
    }

    /** 限制最大高度的滚动容器：内容再多，弹窗也不会超出屏幕。 */
    private static class MaxHeightScrollView extends ScrollView {
        private final int maxHeight;

        MaxHeightScrollView(Context context, int maxHeight) {
            super(context);
            this.maxHeight = maxHeight;
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            int size = MeasureSpec.getSize(heightMeasureSpec);
            int cap = mode == MeasureSpec.UNSPECIFIED ? maxHeight : Math.min(maxHeight, size);
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST));
        }
    }

    private TextView dialogButton(String text, boolean primary) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setGravity(Gravity.CENTER);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        tv.setPadding(dp(18), dp(9), dp(18), dp(9));
        tv.setMinWidth(dp(76));
        tv.setMinHeight(dp(40));
        StateListDrawable bg = new StateListDrawable();
        if (primary) {
            tv.setTextColor(Color.WHITE);
            bg.addState(new int[]{android.R.attr.state_pressed}, roundedBg(0xFFB5151B));
            bg.addState(new int[]{}, roundedBg(COLOR_FOCUS));
        } else {
            tv.setTextColor(COLOR_INK);
            bg.addState(new int[]{android.R.attr.state_pressed}, outlinedBg(0xFFDDD6CA, COLOR_LINE));
            bg.addState(new int[]{}, outlinedBg(COLOR_BUTTON, COLOR_LINE));
        }
        tv.setBackground(bg);
        return tv;
    }

    /**
     * 统一的卡片式弹窗：标题、内容、"取消 / 确定"按钮全部画在同一张卡片里，
     * 不再使用系统弹窗自带的按钮栏（它会跑到卡片外面）。
     */
    private AlertDialog showCardDialog(String title, View content, String positiveText,
                                       final DialogAction positive) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(16), dp(18), dp(14));
        GradientDrawable cardBg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFFFFEFC, 0xFFF0ECE4});
        cardBg.setCornerRadius(dp(16));
        cardBg.setStroke(dp(1), 0xFFD5CEC2);
        card.setBackground(cardBg);
        card.setElevation(dp(8));

        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextColor(COLOR_INK);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), 0, dp(2), dp(7));
        card.addView(heading);
        // 标题下的红色短横线：所有弹窗统一的标识
        View accent = new View(this);
        accent.setBackground(roundedBg(COLOR_FOCUS));
        LinearLayout.LayoutParams accentLp = new LinearLayout.LayoutParams(dp(30), dp(3));
        accentLp.leftMargin = dp(2);
        accentLp.bottomMargin = dp(12);
        card.addView(accent, accentLp);
        card.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView cancel = dialogButton(positiveText == null ? "关闭" : "取消", false);
        TextView ok = positiveText == null ? null : dialogButton(positiveText, true);
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams cancelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (ok != null) cancelLp.rightMargin = dp(10);
        buttons.addView(cancel, cancelLp);
        if (ok != null) {
            buttons.addView(ok, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        }
        LinearLayout.LayoutParams buttonsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        buttonsLp.topMargin = dp(14);
        card.addView(buttons, buttonsLp);

        // 外面留一点边距，卡片的阴影才不会被裁掉
        FrameLayout holder = new FrameLayout(this);
        holder.setPadding(dp(6), dp(6), dp(6), dp(6));
        holder.addView(card, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        final AlertDialog dialog = new AlertDialog.Builder(this).setView(holder).create();
        cancel.setOnClickListener(v -> dialog.dismiss());
        if (ok != null) {
            ok.setOnClickListener(v -> {
                if (positive == null || positive.run()) {
                    dialog.dismiss();
                }
            });
        }
        dialog.setOnShowListener(d -> {
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawableResource(android.R.color.transparent);
                int width = Math.min(getResources().getDisplayMetrics().widthPixels - dp(20), dp(480));
                window.setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT);
                window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
        });
        dialog.show();
        return dialog;
    }

    private interface MenuAction {
        void pick(int which);
    }

    private TextView menuRow(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(14), dp(12), dp(14), dp(12));
        tv.setMinHeight(dp(48));
        boolean danger = text.contains("移除") || text.contains("删除");
        tv.setTextColor(danger ? 0xFFC62828 : COLOR_INK);
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[]{android.R.attr.state_pressed}, outlinedBg(0xFFE3DED5, COLOR_LINE));
        bg.addState(new int[]{}, outlinedBg(0xFFFFFEFC, 0xFFD8D1C6));
        tv.setBackground(bg);
        return tv;
    }

    /** 菜单类弹窗：每个选项一行，和其他弹窗用同一套卡片样式。 */
    private AlertDialog showMenuDialog(String title, String[] items, final MenuAction action) {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        final AlertDialog[] ref = new AlertDialog[1];
        for (int i = 0; i < items.length; i++) {
            final int which = i;
            TextView row = menuRow(items[i]);
            row.setOnClickListener(v -> {
                if (ref[0] != null) ref[0].dismiss();
                action.pick(which);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.topMargin = dp(8);
            list.addView(row, lp);
        }
        MaxHeightScrollView scroll = new MaxHeightScrollView(this,
                (int) (getResources().getDisplayMetrics().heightPixels * 0.55f));
        scroll.addView(list, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        ref[0] = showCardDialog(title, scroll, null, null);
        return ref[0];
    }

    /** 确认类弹窗：一段说明文字 + 取消 / 确认。 */
    private AlertDialog showConfirmDialog(String title, String message, String positiveText,
                                          DialogAction action) {
        TextView body = new TextView(this);
        body.setText(message);
        body.setTextColor(COLOR_INK);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        body.setLineSpacing(0, 1.2f);
        body.setPadding(dp(2), dp(2), dp(2), dp(2));
        return showCardDialog(title, body, positiveText, action);
    }

    private void showAddDialog(final Slot slot) {
        final EditText edit = styledEdit("IP:端口，例如 192.168.1.20:5555");
        edit.setText(prefs.getString("last_addr", ""));
        edit.setSelection(edit.getText().length());

        // 局域网、Tailscale、历史设备是三个独立区域，可同时展开并上下排列。
        final LinearLayout details = new LinearLayout(this);
        details.setOrientation(LinearLayout.VERTICAL);

        final LinearLayout lanSection = createAddDeviceSection("局域网");
        final LinearLayout lanPanel = (LinearLayout) lanSection.getTag();
        final LinearLayout tsSection = createAddDeviceSection("Tailscale");
        final LinearLayout tsPanel = (LinearLayout) tsSection.getTag();
        final LinearLayout historySection = createAddDeviceSection("历史设备");
        final LinearLayout historyPanel = (LinearLayout) historySection.getTag();

        // Tailscale 分区的标题右边放一个"设置密钥"入口
        View tsHeading = tsSection.getChildAt(0);
        tsSection.removeViewAt(0);
        LinearLayout tsHead = new LinearLayout(this);
        tsHead.setOrientation(LinearLayout.HORIZONTAL);
        tsHead.setGravity(Gravity.CENTER_VERTICAL);
        tsHead.addView(tsHeading, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView keyBtn = new TextView(this);
        keyBtn.setText("设置密钥");
        keyBtn.setTextColor(COLOR_FOCUS);
        keyBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        keyBtn.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        keyBtn.setPadding(dp(10), dp(4), dp(4), dp(6));
        keyBtn.setOnClickListener(v -> showTailscaleKeyDialog(() -> {
            tsSection.setVisibility(View.VISIBLE);
            scanTailscale(edit, tsPanel);
        }));
        tsHead.addView(keyBtn);
        tsSection.addView(tsHead, 0);

        lanSection.setVisibility(View.GONE);
        tsSection.setVisibility(View.GONE);
        historySection.setVisibility(View.GONE);
        details.addView(lanSection, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams tsParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tsParams.topMargin = dp(8);
        details.addView(tsSection, tsParams);
        LinearLayout.LayoutParams historySectionParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        historySectionParams.topMargin = dp(8);
        details.addView(historySection, historySectionParams);

        // "扫描"同时扫局域网和 Tailscale
        final TextView scan = toolButton("扫描", v -> {
            lanSection.setVisibility(View.VISIBLE);
            tsSection.setVisibility(View.VISIBLE);
            scanLanDevices(edit, lanPanel);
            scanTailscale(edit, tsPanel);
        });
        scan.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        scan.setTextColor(COLOR_INK);
        scan.setPadding(dp(12), dp(8), dp(12), dp(8));
        scan.setMinHeight(dp(44));
        scan.setElevation(dp(2));
        scan.setTranslationZ(dp(1));
        scan.setContentDescription("扫描局域网和 Tailscale 里可连接的 ADB 设备");

        final TextView arrow = toolButton("▾", v -> {
            historySection.setVisibility(historySection.getVisibility() == View.VISIBLE
                    ? View.GONE : View.VISIBLE);
            if (historySection.getVisibility() == View.VISIBLE) {
                showHistoryPanel(edit, historyPanel);
            }
        });
        arrow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        arrow.setPadding(dp(10), dp(4), dp(10), dp(4));
        arrow.setMinWidth(dp(42));
        arrow.setMinHeight(dp(44));
        arrow.setContentDescription("展开历史连接设备");

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(edit, new LinearLayout.LayoutParams(0, dp(46), 1f));
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(46));
        scanParams.leftMargin = dp(8);
        scanParams.rightMargin = dp(6);
        row.addView(scan, scanParams);
        row.addView(arrow, new LinearLayout.LayoutParams(dp(44), dp(46)));

        TextView caption = new TextView(this);
        caption.setText("输入设备地址，或扫描并选择可连接的手机");
        caption.setTextColor(COLOR_MUTED);
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        caption.setPadding(dp(2), 0, dp(2), dp(10));

        // 扫描结果可能很长：放进限高的滚动区域，"取消 / 连接"按钮永远留在卡片底部
        MaxHeightScrollView scroll = new MaxHeightScrollView(this,
                (int) (getResources().getDisplayMetrics().heightPixels * 0.36f));
        scroll.addView(details, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(caption);
        content.addView(row);
        LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        scrollParams.topMargin = dp(10);
        content.addView(scroll, scrollParams);

        showCardDialog("添加手机", content, "连接",
                () -> addPhone(slot, edit.getText().toString().trim()));
    }

    // ---- Tailscale

    private static class TsPeer {
        final String name;
        final String ip;
        final String os;
        volatile boolean open = false;

        TsPeer(String name, String ip, String os) {
            this.name = name;
            this.ip = ip;
            this.os = os;
        }
    }

    /** Tailscale 分配的地址都在 100.64.0.0/10（100.64.x.x ~ 100.127.x.x）。 */
    private static boolean isTailscaleIp(String ip) {
        if (ip == null) return false;
        String[] parts = ip.trim().split("\\.");
        if (parts.length != 4) return false;
        try {
            int a = Integer.parseInt(parts[0]);
            int b = Integer.parseInt(parts[1]);
            return a == 100 && b >= 64 && b <= 127;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** 本机上 Tailscale 网卡的 IPv4 地址；为空说明 Tailscale 没连上。 */
    private List<String> tailscaleLocalIps() {
        List<String> result = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                try {
                    if (!network.isUp()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                Enumeration<InetAddress> addresses = network.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress inet = addresses.nextElement();
                    if (inet instanceof Inet4Address && isTailscaleIp(inet.getHostAddress())) {
                        result.add(inet.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Cannot enumerate network interfaces", e);
        }
        return result;
    }

    private static String hostOf(String addr) {
        int colon = addr.lastIndexOf(':');
        return colon > 0 ? addr.substring(0, colon) : addr;
    }

    private String historyDisplayName(String addr) {
        String serial = computeSerial(addr);
        if (serial != null) {
            String name = prefs.getString("display_name_" + serial, "");
            if (name.isEmpty()) name = prefs.getString("name_" + serial, "");
            if (!name.isEmpty()) return name;
        }
        return "历史设备";
    }

    /** 用 Tailscale API 读取整个 tailnet 的设备列表（需要用户提供 API 密钥）。 */
    private List<TsPeer> fetchTailnetDevices(String apiKey) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL(TS_DEVICES_URL).openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(12000);
            String basic = Base64.encodeToString((apiKey + ":").getBytes("UTF-8"), Base64.NO_WRAP);
            conn.setRequestProperty("Authorization", "Basic " + basic);
            int code = conn.getResponseCode();
            if (code == 401 || code == 403) {
                throw new IOException("密钥无效或已过期（HTTP " + code + "）");
            }
            if (code != 200) {
                throw new IOException("服务器返回 HTTP " + code);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            }
            List<TsPeer> list = new ArrayList<>();
            JSONArray arr = new JSONObject(bos.toString("UTF-8")).optJSONArray("devices");
            if (arr == null) return list;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String name = o.optString("hostname", "");
                if (name.isEmpty()) name = o.optString("name", "");
                JSONArray addrs = o.optJSONArray("addresses");
                String ip = null;
                if (addrs != null) {
                    for (int j = 0; j < addrs.length(); j++) {
                        String a = addrs.optString(j);
                        if (isTailscaleIp(a)) {
                            ip = a;
                            break;
                        }
                    }
                }
                if (ip != null) list.add(new TsPeer(name, ip, o.optString("os", "")));
            }
            return list;
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e.getMessage() == null ? e.toString() : e.getMessage());
        } finally {
            conn.disconnect();
        }
    }

    /** 并发探测每台设备的 5555 端口是否开放（Tailscale 网络延迟比局域网高，超时放宽到 2 秒）。 */
    private void probePeers(List<TsPeer> peers) {
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (final TsPeer peer : peers) {
                tasks.add(pool.submit(() -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(peer.ip, ADB_PORT), 2000);
                        peer.open = true;
                    } catch (Exception ignored) {
                        peer.open = false;
                    }
                }));
            }
            for (Future<?> task : tasks) {
                try {
                    task.get(15, TimeUnit.SECONDS);
                } catch (Exception ignored) {
                    task.cancel(true);
                }
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void scanTailscale(final EditText target, final LinearLayout panel) {
        setInlinePanelMessage(panel, "正在查找 Tailscale 设备…");
        new Thread(() -> {
            final List<String> localIps = tailscaleLocalIps();
            final boolean vpnUp = !localIps.isEmpty();
            final String apiKey = prefs.getString("ts_api_key", "").trim();
            final List<TsPeer> peers = new ArrayList<>();
            String error = null;
            if (!apiKey.isEmpty()) {
                try {
                    peers.addAll(fetchTailnetDevices(apiKey));
                } catch (Exception e) {
                    error = "读取 Tailscale 设备列表失败：" + e.getMessage();
                }
            }
            // 去掉本机自己；再把历史记录里的 Tailscale 地址补进来（没有密钥时靠这个）
            Set<String> seen = new HashSet<>(localIps);
            List<TsPeer> unique = new ArrayList<>();
            for (TsPeer p : peers) {
                if (seen.add(p.ip)) unique.add(p);
            }
            for (String h : getHistory()) {
                String host = hostOf(h);
                if (isTailscaleIp(host) && seen.add(host)) {
                    unique.add(new TsPeer(historyDisplayName(h), host, ""));
                }
            }
            if (vpnUp) probePeers(unique);
            final String finalError = error;
            runOnUiThread(() -> showTailscaleResults(target, panel, unique, vpnUp,
                    apiKey.isEmpty(), finalError));
        }, "tailscale-scan").start();
    }

    private void addPanelNote(LinearLayout panel, String text, int color) {
        TextView note = new TextView(this);
        note.setText(text);
        note.setTextColor(color);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        note.setPadding(dp(2), dp(2), dp(2), dp(6));
        panel.addView(note);
    }

    private void showTailscaleResults(final EditText target, final LinearLayout panel,
                                      List<TsPeer> peers, boolean vpnUp, boolean noKey, String error) {
        if (isFinishing()) return;
        panel.removeAllViews();
        panel.setVisibility(View.VISIBLE);
        if (!vpnUp) {
            addPanelNote(panel, "没有检测到 Tailscale 连接。请先打开 Tailscale（VPN 开关）再扫描。", COLOR_MUTED);
            return;
        }
        if (error != null) {
            addPanelNote(panel, error, 0xFFD64545);
        }
        if (noKey) {
            addPanelNote(panel, "还没有设置 Tailscale 密钥，目前只检查了历史记录里的 Tailscale 设备。"
                    + "点右上角“设置密钥”，就能列出整个 tailnet 里的设备。", COLOR_MUTED);
        }
        List<TsPeer> open = new ArrayList<>();
        List<String> closed = new ArrayList<>();
        for (TsPeer p : peers) {
            if (p.open) open.add(p);
            else closed.add(TextUtils.isEmpty(p.name) ? p.ip : p.name);
        }
        if (open.isEmpty()) {
            addPanelNote(panel, "没有发现开放 ADB " + ADB_PORT + " 端口的 Tailscale 设备。", COLOR_MUTED);
        } else {
            addPanelNote(panel, "发现 " + open.size() + " 台 Tailscale 设备，点击填入地址", COLOR_MUTED);
            for (TsPeer p : open) {
                final String address = p.ip + ":" + ADB_PORT;
                String name = TextUtils.isEmpty(p.name) ? "Tailscale 设备" : p.name;
                TextView item = inlineChoice(name + "    " + address, v -> {
                    target.setText(address);
                    target.setSelection(target.getText().length());
                    panel.setVisibility(View.GONE);
                });
                panel.addView(item);
            }
        }
        if (!closed.isEmpty()) {
            List<String> shown = closed.subList(0, Math.min(8, closed.size()));
            addPanelNote(panel, "另有 " + closed.size() + " 台设备没有开放 " + ADB_PORT + " 端口："
                    + TextUtils.join("、", shown) + (closed.size() > shown.size() ? "…" : ""), COLOR_MUTED);
        }
    }

    private void showTailscaleKeyDialog(final Runnable onSaved) {
        TextView help = new TextView(this);
        help.setText("Android 版 Tailscale 不提供设备列表，所以要用 API 密钥读取你的 tailnet 设备：\n"
                + "1. 在电脑浏览器打开 login.tailscale.com/admin/settings/keys\n"
                + "2. 生成一个 API access token（有效期建议设短一点）\n"
                + "3. 粘贴到下面。密钥只保存在这台手机里，只用来读取设备列表。\n"
                + "留空并保存，会清除已保存的密钥。");
        help.setTextColor(COLOR_MUTED);
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        help.setLineSpacing(0, 1.15f);
        help.setPadding(dp(2), 0, dp(2), dp(10));

        final EditText keyEdit = styledEdit("tskey-api-…");
        keyEdit.setText(prefs.getString("ts_api_key", ""));
        keyEdit.setSelection(keyEdit.getText().length());

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(help);
        content.addView(keyEdit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));

        showCardDialog("Tailscale 密钥", content, "保存", () -> {
            String key = keyEdit.getText().toString().trim();
            prefs.edit().putString("ts_api_key", key).apply();
            toast(key.isEmpty() ? "已清除密钥" : "密钥已保存");
            if (onSaved != null) onSaved.run();
            return true;
        });
    }

    private static class LanDevice {
        final String address;
        final String name;

        LanDevice(String address, String name) {
            this.address = address;
            this.name = name;
        }
    }

    /**
     * 扫描当前设备所在的 IPv4 局域网，查找开放 ADB TCP 端口 5555 的设备。
     * 先并发探测端口，再逐个通过 adb connect 读取设备型号，避免同时启动大量 adb 命令。
     */
    /** 创建添加手机弹窗内的独立分区，标题固定显示，内容可单独展开。 */
    private LinearLayout createAddDeviceSection(String title) {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        section.setPadding(dp(10), dp(8), dp(10), dp(8));
        GradientDrawable bg = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xFFFFFEFC, 0xFFF1EDE5});
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(1), 0xFFD8D0C4);
        section.setBackground(bg);
        section.setElevation(dp(2));

        TextView heading = new TextView(this);
        heading.setText(title);
        heading.setTextColor(COLOR_INK);
        heading.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        heading.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        heading.setPadding(dp(2), 0, dp(2), dp(5));
        section.addView(heading);

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        section.addView(content, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        section.setTag(content);
        return section;
    }

    private void setInlinePanelMessage(LinearLayout panel, String message) {
        panel.removeAllViews();
        panel.setVisibility(View.VISIBLE);
        TextView label = new TextView(this);
        label.setText(message);
        label.setTextColor(COLOR_MUTED);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        label.setGravity(Gravity.CENTER);
        label.setPadding(dp(8), dp(10), dp(8), dp(10));
        panel.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
    }

    private TextView inlineChoice(String text, View.OnClickListener listener) {
        TextView item = toolButton(text, listener);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        item.setPadding(dp(10), dp(9), dp(10), dp(9));
        item.setMinHeight(dp(40));
        item.setElevation(dp(1));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        return item;
    }

    /** 在添加手机弹窗内展开历史设备，不再另开对话框。 */
    private void showHistoryPanel(final EditText target, final LinearLayout panel) {
        final List<String> hist = getHistory();
        panel.removeAllViews();
        panel.setVisibility(View.VISIBLE);
        if (hist.isEmpty()) {
            setInlinePanelMessage(panel, "还没有连接过的手机");
            return;
        }
        for (String address : hist) {
            final String selectedAddress = address;
            TextView item = inlineChoice(historyLabel(address), v -> {
                target.setText(selectedAddress);
                target.setSelection(target.getText().length());
                panel.setVisibility(View.GONE);
            });
            item.setOnLongClickListener(v -> {
                removeHistory(selectedAddress);
                showHistoryPanel(target, panel);
                toast("已从列表中删除");
                return true;
            });
            panel.addView(item);
        }
    }

    /** 扫描结果、进度和错误信息均在添加手机弹窗内部向下展开。 */
    private void scanLanDevices(final EditText target, final LinearLayout panel) {
        setInlinePanelMessage(panel, "正在扫描…请稍候");
        final Thread scanThread = new Thread(() -> {
            final List<String> candidates = findAdbHosts();
            final List<LanDevice> found = new ArrayList<>();
            for (String host : candidates) {
                try {
                    String endpoint = host + ":5555";
                    String connect = AdbHelper.adbCmd(App.mContext, "connect", endpoint);
                    if (connect == null || !(connect.contains("connected to")
                            || connect.contains("already connected"))) {
                        continue;
                    }
                    String model = firstLine(AdbHelper.adbCmd(App.mContext, "-s", endpoint,
                            "shell", "getprop", "ro.product.model"));
                    String deviceName = firstLine(AdbHelper.adbCmd(App.mContext, "-s", endpoint,
                            "shell", "settings", "get", "global", "device_name"));
                    if (TextUtils.isEmpty(deviceName) || "null".equalsIgnoreCase(deviceName)) {
                        deviceName = model;
                    }
                    if (TextUtils.isEmpty(deviceName)) deviceName = "Android 设备";
                    found.add(new LanDevice(endpoint, deviceName));
                } catch (Exception e) {
                    Log.d(TAG, "LAN ADB probe failed for " + host + ": " + e.getMessage());
                }
            }
            runOnUiThread(() -> {
                if (isFinishing()) return;
                panel.removeAllViews();
                panel.setVisibility(View.VISIBLE);
                if (found.isEmpty()) {
                    setInlinePanelMessage(panel,
                            "没有发现可连接的设备。请确认手机处于同一局域网，并已开启 ADB TCP/IP（5555 端口）。");
                    return;
                }
                TextView summary = new TextView(this);
                summary.setText("发现 " + found.size() + " 台设备，点击填入地址");
                summary.setTextColor(COLOR_MUTED);
                summary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                summary.setPadding(dp(2), 0, dp(2), dp(4));
                panel.addView(summary);
                for (LanDevice device : found) {
                    final String address = device.address;
                    TextView item = inlineChoice(device.name + "    " + device.address, v -> {
                        target.setText(address);
                        target.setSelection(target.getText().length());
                        panel.setVisibility(View.GONE);
                    });
                    panel.addView(item);
                }
            });
        }, "lan-adb-scan");
        scanThread.start();
    }

    /** 返回当前设备所在子网中开放 TCP/5555 的 IPv4 地址。 */
    private List<String> findAdbHosts() {
        final Set<String> hosts = new LinkedHashSet<>();
        final List<String> addresses = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            while (interfaces != null && interfaces.hasMoreElements()) {
                NetworkInterface network = interfaces.nextElement();
                try {
                    if (!network.isUp() || network.isLoopback()) continue;
                } catch (Exception ignored) {
                    continue;
                }
                for (InterfaceAddress item : network.getInterfaceAddresses()) {
                    InetAddress inet = item.getAddress();
                    if (!(inet instanceof Inet4Address) || inet.isLoopbackAddress()
                            || inet.isLinkLocalAddress()) continue;
                    int prefix = item.getNetworkPrefixLength();
                    if (prefix < 16 || prefix > 30) continue;
                    byte[] raw = inet.getAddress();
                    int ip = ((raw[0] & 0xff) << 24) | ((raw[1] & 0xff) << 16)
                            | ((raw[2] & 0xff) << 8) | (raw[3] & 0xff);
                    int mask = (int) (0xffffffffL << (32 - prefix));
                    int networkAddress = ip & mask;
                    int broadcast = networkAddress | ~mask;
                    long count = (broadcast & 0xffffffffL) - (networkAddress & 0xffffffffL) - 1L;
                    // 避免误扫过大的企业网段；常见 /24 Wi-Fi 网段会完整扫描。
                    if (count > 2046) continue;
                    for (int offset = 1; offset <= count; offset++) {
                        int value = networkAddress + offset;
                        String host = ((value >>> 24) & 0xff) + "." + ((value >>> 16) & 0xff)
                                + "." + ((value >>> 8) & 0xff) + "." + (value & 0xff);
                        if (!host.equals(inet.getHostAddress())) addresses.add(host);
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Cannot enumerate LAN interfaces", e);
        }

        ExecutorService pool = Executors.newFixedThreadPool(32);
        try {
            List<Future<String>> tasks = new ArrayList<>();
            for (String host : addresses) {
                tasks.add(pool.submit(() -> {
                    if (Thread.currentThread().isInterrupted()) return null;
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(host, 5555), 300);
                        return host;
                    } catch (Exception ignored) {
                        return null;
                    }
                }));
            }
            for (Future<String> task : tasks) {
                if (Thread.currentThread().isInterrupted()) break;
                try {
                    String host = task.get(10, TimeUnit.SECONDS);
                    if (!TextUtils.isEmpty(host)) hosts.add(host);
                } catch (Exception ignored) {
                    task.cancel(true);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new ArrayList<>(hosts);
    }

    // ---- 连接过的手机（历史记录）

    private List<String> getHistory() {
        List<String> list = new ArrayList<>();
        for (String line : prefs.getString("history", "").split("\n")) {
            String t = line.trim();
            if (!t.isEmpty() && !list.contains(t)) {
                list.add(t);
            }
        }
        return list;
    }

    private void saveHistory(List<String> list) {
        prefs.edit().putString("history", TextUtils.join("\n", list)).apply();
    }

    /** 连接成功的地址放到历史记录最前面。 */
    private void addHistory(String addr) {
        List<String> list = getHistory();
        list.remove(addr);
        list.add(0, addr);
        while (list.size() > HISTORY_MAX) {
            list.remove(list.size() - 1);
        }
        saveHistory(list);
    }

    /** 以前保存的地址（旧版本只记了最近一台）补进历史记录，不改变顺序。 */
    private void ensureInHistory(String addr) {
        if (TextUtils.isEmpty(addr)) {
            return;
        }
        List<String> list = getHistory();
        if (!list.contains(addr)) {
            list.add(addr);
            saveHistory(list);
        }
    }

    private void removeHistory(String addr) {
        List<String> list = getHistory();
        list.remove(addr);
        saveHistory(list);
    }

    private String historyLabel(String addr) {
        String serial = computeSerial(addr);
        String name = serial == null ? "" : prefs.getString("name_" + serial, "");
        StringBuilder sb = new StringBuilder();
        if (!name.isEmpty()) {
            sb.append(name).append("   ");
        }
        sb.append(addr);
        if (serial != null) {
            for (Slot other : slots) {
                if (other.active && serial.equals(other.serial)) {
                    sb.append("   （已在窗口").append(other.index + 1).append("）");
                    break;
                }
            }
        }
        return sb.toString();
    }

    private boolean addPhone(Slot slot, String addr) {
        if (TextUtils.isEmpty(addr)) {
            toast("请输入手机地址");
            return false;
        }
        String serial = computeSerial(addr);
        if (serial == null) {
            toast("地址格式不对，应该像 192.168.1.20:5555");
            return false;
        }
        for (Slot other : slots) {
            if (other != slot && other.active && serial.equals(other.serial)) {
                toast("这台手机已经在窗口 " + (other.index + 1) + " 里了");
                return false;
            }
        }
        slot.addr = addr;
        slot.serial = serial;
        slot.displayName = prefs.getString("display_name_" + serial, "");
        slot.active = true;
        slot.rotation = prefs.getInt("rot_" + serial, 0);
        slot.state = 1;
        slot.retries = 0;
        slot.lastSize = null;
        slot.infoTitle = "";
        slot.infoSub = "";
        slot.infoDetail = "";
        slot.infoTime = 0;
        prefs.edit().putString("addr" + slot.index, addr).putString("last_addr", addr).apply();
        addHistory(addr);

        // 主窗口还是空的，就让新加的手机成为主窗口
        if (!slots[focusIndex].active) {
            focusIndex = slot.index;
        }
        layoutStage();
        refreshTopBar();
        refreshApps();
        startConnection(slot);
        return true;
    }

    /** 移除前二次确认；主窗口设置菜单和设备长按菜单共用此入口。 */
    private void removePhone(final Slot slot) {
        if (!slot.active) return;
        showConfirmDialog("移除设备？",
                "确定从当前控制界面移除“" + slotTitle(slot) + "”吗？\n\n"
                        + "这会停止该设备的 Scrcpy 连接，但不会删除已保存的设备名称和常用应用设置。",
                "移除", () -> {
                    removePhoneNow(slot);
                    return true;
                });
    }

    private void removePhoneNow(Slot slot) {
        Session s = slot.session;
        slot.session = null;
        if (s != null) s.stop();
        // 即使仍处于连接阶段、尚未创建 Session，也清理该窗口使用的 ADB forward。
        final int port = slot.localPort;
        new Thread(() -> AdbHelper.adbCmd(App.mContext, "forward", "--remove", "tcp:" + port),
                "multi-cleanup").start();
        slot.active = false;
        slot.rotation = 0;
        slot.state = 0;
        slot.addr = "";
        slot.displayName = "";
        slot.serial = null;
        slot.lastSize = null;
        slot.infoTitle = "";
        slot.infoSub = "";
        slot.infoDetail = "";
        resetInfoCardFace();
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
        showMenuDialog(slotTitle(slot) + "  ·  " + slot.addr,
                new String[]{"修改设备名称", "重新连接", "移除这台手机"}, which -> {
                    if (which == 0) editSlotName(slot);
                    else if (which == 1) reconnect(slot);
                    else removePhone(slot);
                });
    }

    private void editSlotName(final Slot slot) {
        final EditText input = styledEdit("留空则恢复显示设备型号");
        input.setText(slotTitle(slot));
        input.setSelection(input.getText().length());
        TextView help = new TextView(this);
        help.setText("名称会显示在该手机窗口左上角，并按设备保存。");
        help.setTextColor(COLOR_MUTED);
        help.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        help.setPadding(dp(2), 0, dp(2), dp(10));
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(help);
        content.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46)));
        showCardDialog("自定义窗口名称", content, "保存", () -> {
            String name = input.getText().toString().trim();
            // 空名称表示不使用自定义名称，自动回退到设备型号。
            slot.displayName = name;
            if (slot.serial != null) {
                if (TextUtils.isEmpty(name)) prefs.edit().remove("display_name_" + slot.serial).apply();
                else prefs.edit().putString("display_name_" + slot.serial, name).apply();
            }
            refreshStatus();
            refreshTopBar();
            return true;
        });
    }

    private void showMainMenu() {
        final Slot f = slots[focusIndex];
        if (!f.active) {
            toast("先点窗口里的 + 添加一台手机");
            return;
        }
        showMenuDialog("设置", new String[]{"修改主窗口设备名称", "编辑主窗口手机的常用应用",
                "重新连接主窗口手机", "移除主窗口手机", "重新连接全部手机"}, which -> {
            switch (which) {
                case 0:
                    editSlotName(f);
                    break;
                case 1:
                    showAppPicker();
                    break;
                case 2:
                    reconnect(f);
                    break;
                case 3:
                    removePhone(f);
                    break;
                default:
                    for (Slot other : slots) reconnect(other);
                    break;
            }
        });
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
