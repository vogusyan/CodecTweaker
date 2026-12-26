package com.lhdcprobe;

import android.Manifest;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Field;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;

/**
 * 协议定向连接实验页。
 *
 * 背景：A2DP 里是"手机（Source）单方面选编码器"，耳机（Sink）从不主动挑协议。
 * 所以"让耳机只能连 LHDC"不需要（免 root 也做不到）关闭其他协议——
 * 只要让手机在协商那一刻的偏好是 LHDC 即可。本页面用实验回答三个问题：
 *
 *  A1 断开状态下写入 LHDC 偏好 → 重连后第一次协商是否直接 LHDC（偏好是否被预加载）
 *  A2 ACL 刚连上（A2DP 协商前后）立刻写偏好 → 多久能切到 LHDC（对比无障碍 UI 流程的耗时）
 *  A3 只观察一次重连 → 判断 MIUI 是在哪个环节把编码器拉回 AAC 的
 *
 * 另附"停用可选编解码器"演示：证明免 root 能碰到的唯一"关闭协议"开关是
 * all-or-nothing（关掉后只剩 SBC，LHDC 一起消失），不能用于定向。
 */
public class CodecDirectorActivity extends AppCompatActivity {

    private static final String TAG = "LHDCDirector";

    // 隐藏广播：编码器配置变化（协商/重配发生的确切时刻）
    private static final String ACTION_CODEC_CONFIG_CHANGED =
            "android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED";
    private static final String EXTRA_CODEC_STATUS =
            "android.bluetooth.a2dp.extra.CODEC_STATUS";

    // BluetoothA2dp 可选编解码器偏好（隐藏常量，写死避免编译依赖）
    private static final int OPTIONAL_CODECS_PREF_DISABLED = 0;
    private static final int OPTIONAL_CODECS_PREF_ENABLED = 1;

    private static final long POLL_MS = 200;          // 连接监听的采样周期
    private static final long POLL_TOTAL_MS = 25000;  // 监听总时长

    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 用户动作与广播触发的写入走这里（串行，保证写偏好不被阻塞）。 */
    private final ExecutorService apiExecutor = Executors.newSingleThreadExecutor();
    /** 连接监听的轮询循环单独占用一个线程。 */
    private final ExecutorService watchExecutor = Executors.newSingleThreadExecutor();
    private final List<String> logs = new ArrayList<>();

    private BluetoothAdapter adapter;
    private volatile BluetoothA2dp a2dp;
    private BluetoothDevice watchDevice;

    private Object shizukuService;
    private java.lang.reflect.Field mServiceField;

    private EditText addrEdit;
    private EditText codecTypeEdit;
    private EditText specific1Edit;
    private TextView logView;
    private ScrollView logScroll;
    private TextView watchStatus;

    // 连接监听状态机
    private static final int MODE_IDLE = 0;         // 不监听
    private static final int MODE_OBSERVE = 1;      // 只观察重连全过程
    private static final int MODE_WRITE_AT_ACL = 2; // ACL 连上瞬间写偏好
    private volatile int watchMode = MODE_IDLE;
    private volatile long watchGen;    // 会话代号：旧会话的定时器/循环借此自行退出
    private volatile long watchStart;  // 本次监听的 t0
    private volatile long tAcl;        // ACL_CONNECTED 时刻（相对 watchStart）
    private volatile long tA2dp;       // A2DP CONNECTED 时刻
    private int lastReportedCodec = Integer.MIN_VALUE;
    private final List<String> timeline = new ArrayList<>();

    private BroadcastReceiver btReceiver;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        androidx.activity.EdgeToEdge.enable(this);
        buildUi();

        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;
        fillConnectedDevice();
        registerBtReceiver();
    }

    @Override
    protected void onDestroy() {
        watchMode = MODE_IDLE;
        watchGen++;
        if (btReceiver != null) {
            try {
                unregisterReceiver(btReceiver);
            } catch (Exception ignored) {
            }
        }
        super.onDestroy();
    }

    // ---------- UI ----------

    private Button addButton(LinearLayout root, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        root.addView(b);
        return b;
    }

    private EditText addEdit(LinearLayout root, String hint, String value) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        e.setSingleLine();
        root.addView(e);
        return e;
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(14);
        root.setPadding(p, p, p, p);
        scroll.addView(root);
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText(getString(R.string.experiment));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        root.addView(title);

        addrEdit = addEdit(root, getString(R.string.mac), "");
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        codecTypeEdit = addEdit(row, getString(R.string.local_codec), "13");
        codecTypeEdit.setLayoutParams(lp);
        specific1Edit = addEdit(row, getString(R.string.local_specific), "7");
        specific1Edit.setLayoutParams(lp);
        root.addView(row);

        addButton(root, getString(R.string.fill_device), v -> fillConnectedDevice());
        addButton(root, getString(R.string.link_device),
                v -> cdmAssociate());
        addButton(root, getString(R.string.read_codec), v -> api(this::readStatus));
        addButton(root, getString(R.string.write_narrow), v -> {
            if (Build.VERSION.SDK_INT >= 33) api(() -> writePreference(buildConfig(false)));
            else toast(getString(R.string.api_unavailable));
        });
        addButton(root, getString(R.string.write_hyper), v -> {
            if (Build.VERSION.SDK_INT >= 33) api(() -> writePreference(buildHyperOsConfig()));
            else toast(getString(R.string.api_unavailable));
        });
        addButton(root, getString(R.string.write_wide), v -> {
            if (Build.VERSION.SDK_INT >= 33) api(() -> writePreference(buildConfig(true)));
            else toast(getString(R.string.api_unavailable));
        });
        addButton(root, getString(R.string.watch_observe),
                v -> startWatch(MODE_OBSERVE));
        addButton(root, getString(R.string.watch_write),
                v -> startWatch(MODE_WRITE_AT_ACL));
        addButton(root, getString(R.string.read_optional), v -> api(this::readOptionalCodecs));
        addButton(root, getString(R.string.disable_optional), v ->
                api(() -> setOptionalCodecs(OPTIONAL_CODECS_PREF_DISABLED)));
        addButton(root, getString(R.string.enable_optional), v ->
                api(() -> setOptionalCodecs(OPTIONAL_CODECS_PREF_ENABLED)));
        addButton(root, getString(R.string.copy_logs), v -> copyLog());

        watchStatus = new TextView(this);
        watchStatus.setText(getString(R.string.idle));
        watchStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        root.addView(watchStatus);

        logView = new TextView(this);
        logView.setBackgroundResource(R.drawable.bg_log);
        logView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        logView.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(logView);
        LinearLayout.LayoutParams lpp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(320));
        lpp.topMargin = dp(8);
        logScroll.setLayoutParams(lpp);
        root.addView(logScroll);
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                getResources().getDisplayMetrics());
    }

    // ---------- 蓝牙基础 ----------

    private boolean btReady() {
        if (android.os.Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT}, 1);
            toast(getString(R.string.grant_bt));
            return false;
        }
        if (adapter == null || !adapter.isEnabled()) {
            toast(getString(R.string.enable_bt));
            return false;
        }
        return true;
    }

    private BluetoothDevice device() {
        String addr = normalize(addrEdit.getText().toString());
        if (addr == null) {
            toast(getString(R.string.bad_mac));
            return null;
        }
        return adapter.getRemoteDevice(addr);
    }

    private void fillConnectedDevice() {
        if (!btReady()) return;
        if (a2dp != null) {
            List<BluetoothDevice> list;
            try {
                list = a2dp.getConnectedDevices();
            } catch (SecurityException e) {
                toast(getString(R.string.permission_denied));
                return;
            }
            if (!list.isEmpty()) {
                addrEdit.setText(list.get(0).getAddress());
                log(getString(R.string.filled) + list.get(0).getAddress());
            } else {
                log(getString(R.string.no_a2dp));
            }
            return;
        }
        adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (profile != BluetoothProfile.A2DP) return;
                a2dp = (BluetoothA2dp) proxy;
                ui.post(() -> fillConnectedDevice());
            }

            @Override
            public void onServiceDisconnected(int profile) {
                a2dp = null;
            }
        }, BluetoothProfile.A2DP);
    }

    /** 发起 CompanionDeviceManager 关联（HyperOS 限制编解码器 API 的前置条件）。 */
    private void cdmAssociate() {
        if (!btReady()) return;
        BluetoothDevice device = device();
        if (device == null) return;
        android.companion.CompanionDeviceManager cdm =
                (android.companion.CompanionDeviceManager)
                        getSystemService(Context.COMPANION_DEVICE_SERVICE);
        if (cdm == null) {
            log(getString(R.string.cdm_unsupported));
            return;
        }
        log(getString(R.string.links) + cdm.getAssociations().size());
        android.companion.AssociationRequest request =
                new android.companion.AssociationRequest.Builder()
                        .addDeviceFilter(new android.companion.BluetoothDeviceFilter.Builder()
                                .setAddress(device.getAddress())
                                .build())
                        .build();
        log(getString(R.string.cdm_start) + device.getAddress() + getString(R.string.confirm_system));
        try {
            cdm.associate(request, new android.companion.CompanionDeviceManager.Callback() {
                @Override
                public void onAssociationPending(android.content.IntentSender sender) {
                    try {
                        startIntentSenderForResult(sender, 101, null, 0, 0, 0);
                    } catch (android.content.IntentSender.SendIntentException e) {
                        log(getString(R.string.cdm_error) + e);
                    }
                }

                @Override
                @androidx.annotation.RequiresApi(33)
                public void onAssociationCreated(android.companion.AssociationInfo info) {
                    DirectorCore.get(getApplicationContext()).observeCompanionPresence();
                    log(getString(R.string.cdm_ok) + info.getId() + getString(R.string.retry_steps));
                }

                @Override
                public void onFailure(CharSequence error) {
                    log(getString(R.string.cdm_failed) + error);
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            log(getString(R.string.cdm_error) + chain(t));
        }
    }

    private static String normalize(String raw) {
        return Config.normalizeMac(raw);
    }

    // ---------- 隐藏 API 调用（直调优先，被拒时经 Shizuku 以 shell 身份重试） ----------

    @androidx.annotation.RequiresApi(28)
    private java.lang.reflect.Field findServiceField() throws Exception {
        if (mServiceField != null) return mServiceField;
        for (Field f : HiddenApiBypass.getInstanceFields(BluetoothA2dp.class)) {
            if ("mService".equals(f.getName())) {
                f.setAccessible(true);
                mServiceField = f;
                break;
            }
        }
        if (mServiceField == null) throw new IllegalStateException(getString(R.string.missing_service));
        return mServiceField;
    }

    @androidx.annotation.RequiresApi(28)
    private Object wrapShizukuService() throws Exception {
        if (shizukuService != null) return shizukuService;
        Object raw = findServiceField().get(a2dp);
        Class<?> iface = raw.getClass().getInterfaces()[0];
        IBinder binder = new ShizukuBinderWrapper(((IInterface) raw).asBinder());
        Class<?> stub = Class.forName(iface.getName() + "$Stub");
        shizukuService = HiddenApiBypass.invoke(stub, null, "asInterface", binder);
        return shizukuService;
    }

    /** 直调 → SecurityException 等失败时临时换成 Shizuku 服务再试。 */
    private boolean invokeA2dp(String resultMarker, Invokable call) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return false;
        }
        Field f = findServiceField();
        try {
            call.run(a2dp);
            log(resultMarker + getString(R.string.direct_ok));
            return true;
        } catch (Throwable directErr) {
            if (!Shizuku.pingBinder()) {
                log(resultMarker + getString(R.string.direct_failed) + chain(directErr));
                return false;
            }
            Object orig = f.get(a2dp);
            try {
                f.set(a2dp, wrapShizukuService());
                call.run(a2dp);
                log(resultMarker + getString(R.string.via_shizuku));
                return true;
            } catch (Throwable shizukuErr) {
                log(resultMarker + getString(R.string.both_failed) + chain(directErr)
                        + " | Shizuku: " + chain(shizukuErr));
                return false;
            } finally {
                f.set(a2dp, orig);
            }
        }
    }

    /** 解包 InvocationTargetException 等包装异常，打印根因链。 */
    private static String chain(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable x = t;
        int depth = 0;
        while (x != null && depth < 4) {
            if (depth > 0) sb.append(" ← ");
            String cls = x.getClass().getSimpleName();
            sb.append(cls).append(": ").append(x.getMessage());
            if (x.getCause() == x) break;
            x = x.getCause();
            depth++;
        }
        return sb.toString();
    }

    private interface Invokable {
        void run(BluetoothA2dp proxy) throws Exception;
    }

    // ---------- 实验动作 ----------

    // The wide diagnostic deliberately passes a vendor capability mask.
    @android.annotation.SuppressLint("WrongConstant")
    @androidx.annotation.RequiresApi(33)
    private BluetoothCodecConfig buildConfig(boolean wideMask) {
        int codecType = parse(codecTypeEdit, 13);
        long specific1 = parse(specific1Edit, 7);
        int sampleRate = wideMask
                ? BluetoothCodecConfig.SAMPLE_RATE_44100
                | BluetoothCodecConfig.SAMPLE_RATE_48000
                | BluetoothCodecConfig.SAMPLE_RATE_88200
                | BluetoothCodecConfig.SAMPLE_RATE_96000
                : BluetoothCodecConfig.SAMPLE_RATE_96000;
        int bits = wideMask
                ? BluetoothCodecConfig.BITS_PER_SAMPLE_16
                | BluetoothCodecConfig.BITS_PER_SAMPLE_24
                | BluetoothCodecConfig.BITS_PER_SAMPLE_32
                : BluetoothCodecConfig.BITS_PER_SAMPLE_24;
        return new BluetoothCodecConfig.Builder()
                .setCodecType(codecType)
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(sampleRate)
                .setBitsPerSample(bits)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_STEREO)
                .setCodecSpecific1(specific1)
                .build();
    }

    /**
     * 实测 HyperOS Settings 切换编码器时发送的参数（来自 A2dpCodecConfig 日志）：
     * prio=1000000（本 ROM 的 HIGHEST，注意 AOSP 常量 1000 在这里比 SBC 的 1001 还低），
     * 采样率/位深窄配置（48k/24bit），s1 按小米码率编码（0x8003=900kbps）。
     */
    @androidx.annotation.RequiresApi(33)
    private BluetoothCodecConfig buildHyperOsConfig() {
        return new BluetoothCodecConfig.Builder()
                .setCodecType(parse(codecTypeEdit, 13))
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(BluetoothCodecConfig.SAMPLE_RATE_48000)
                .setBitsPerSample(BluetoothCodecConfig.BITS_PER_SAMPLE_24)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_STEREO)
                .setCodecSpecific1(0x8003L) // 900kbps
                .build();
    }

    private static int parse(EditText e, int fallback) {
        try {
            return Integer.parseInt(e.getText().toString().trim());
        } catch (Exception ex) {
            return fallback;
        }
    }

    private boolean ensureProxy() {
        if (a2dp == null) {
            fillConnectedDevice();
            log(getString(R.string.proxy_retry));
            return false;
        }
        return true;
    }

    private void readStatus() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return;
        }
        BluetoothDevice d = device();
        if (d == null || !ensureProxy()) return;
        invokeA2dp(getString(R.string.read_status), proxy ->
                dumpStatusFull(HiddenApiBypass.invoke(BluetoothA2dp.class, proxy,
                        "getCodecStatus", d), getString(R.string.status)));
    }

    @androidx.annotation.RequiresApi(33)
    private void writePreference(BluetoothCodecConfig cfg) throws Exception {
        BluetoothDevice d = device();
        if (d == null || !ensureProxy()) return;
        log(getString(R.string.pref_type) + cfg.getCodecType()
                + " rate=0x" + Long.toHexString(cfg.getSampleRate())
                + " bits=0x" + Long.toHexString(cfg.getBitsPerSample())
                + " s1=0x" + Long.toHexString(cfg.getCodecSpecific1())
                + " prio=HIGHEST");
        invokeA2dp(getString(R.string.write_pref), proxy ->
                HiddenApiBypass.invoke(BluetoothA2dp.class, proxy,
                        "setCodecConfigPreference", d, cfg));
    }

    private void readOptionalCodecs() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return;
        }
        BluetoothDevice d = device();
        if (d == null || !ensureProxy()) return;
        invokeA2dp(getString(R.string.read_switch), proxy -> {
            Object v = HiddenApiBypass.invoke(BluetoothA2dp.class, proxy,
                    "isOptionalCodecsEnabled", d);
            log(getString(R.string.optional_state) + v + getString(R.string.switch_values));
        });
    }

    private void setOptionalCodecs(int pref) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return;
        }
        BluetoothDevice d = device();
        if (d == null || !ensureProxy()) return;
        boolean disable = pref == OPTIONAL_CODECS_PREF_DISABLED;
        log(disable
                ? getString(R.string.disable_notice)
                  + getString(R.string.disable_reason)
                : getString(R.string.enable_notice));
        boolean ok = invokeA2dp(getString(R.string.write_switch), proxy ->
                HiddenApiBypass.invoke(BluetoothA2dp.class, proxy,
                        "setOptionalCodecsEnabled", d, pref));
        if (!ok) {
            invokeA2dp(getString(R.string.write_legacy), proxy -> HiddenApiBypass.invoke(
                    BluetoothA2dp.class, proxy,
                    disable ? "disableOptionalCodecs" : "enableOptionalCodecs", d));
        }
    }

    private void dumpStatusFull(Object status, String tag) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            log(tag + " " + String.valueOf(status));
            return;
        }
        if (status == null) {
            log(tag + getString(R.string.null_status));
            return;
        }
        Object cfg = HiddenApiBypass.getDeclaredMethod(status.getClass(), "getCodecConfig")
                .invoke(status);
        if (cfg instanceof BluetoothCodecConfig) {
            BluetoothCodecConfig c = (BluetoothCodecConfig) cfg;
            long t = watchMode == MODE_IDLE ? -1
                    : SystemClock.elapsedRealtime() - watchStart;
            log(tag + (t >= 0 ? " [+" + t + "ms]" : "") + getString(R.string.current_codec)
                    + c.getCodecType() + " (" + codecName(c.getCodecType()) + ")"
                    + " rate=0x" + Long.toHexString(c.getSampleRate())
                    + " bits=0x" + Long.toHexString(c.getBitsPerSample())
                    + " s1=0x" + Long.toHexString(c.getCodecSpecific1()));
        }
        Object list = HiddenApiBypass.getDeclaredMethod(status.getClass(),
                "getCodecsSelectableCapabilities").invoke(status);
        if (list instanceof List) {
            StringBuilder sb = new StringBuilder(getString(R.string.selectable));
            for (Object o : (List<?>) list) {
                if (o instanceof BluetoothCodecConfig) {
                    sb.append(codecName(((BluetoothCodecConfig) o).getCodecType()))
                            .append(" ");
                }
            }
            log(sb.toString());
        }
    }

    // ---------- 连接监听 ----------

    private void registerBtReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(ACTION_CODEC_CONFIG_CHANGED);
        btReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (watchMode == MODE_IDLE) return;
                String action = intent.getAction();
                BluetoothDevice d = Build.VERSION.SDK_INT >= 33
                        ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE,
                                BluetoothDevice.class)
                        : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d == null || watchDevice == null
                        || !watchDevice.getAddress().equals(d.getAddress())) return;
                long t = SystemClock.elapsedRealtime() - watchStart;
                if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                    tAcl = t;
                    log("[+" + t + getString(R.string.acl_connected));
                    if (watchMode == MODE_WRITE_AT_ACL && Build.VERSION.SDK_INT >= 33) {
                        api(() -> writePreference(buildConfig(true)));
                    }
                } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                    log("[+" + t + getString(R.string.acl_disconnected));
                } else if (BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                    int state = intent.getIntExtra(
                            "android.bluetooth.profile.extra.STATE", -1);
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        tA2dp = t;
                        log("[+" + t + getString(R.string.a2dp_connected));
                    } else {
                        log("[+" + t + "ms] A2DP state=" + state);
                    }
                } else if (ACTION_CODEC_CONFIG_CHANGED.equals(action)) {
                    log("[+" + t + getString(R.string.codec_broadcast));
                    Object status = Build.VERSION.SDK_INT >= 33
                            ? intent.getParcelableExtra(EXTRA_CODEC_STATUS,
                                    android.os.Parcelable.class)
                            : intent.getParcelableExtra(EXTRA_CODEC_STATUS);
                    if (status != null) {
                        api(() -> {
                            try {
                                dumpStatusFull(status, getString(R.string.broadcast));
                            } catch (Throwable e) {
                                log(getString(R.string.parse_error) + e);
                            }
                        });
                    }
                }
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btReceiver, filter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(btReceiver, filter);
            }
        } catch (Throwable t) {
            log(getString(R.string.register_error) + t);
        }
    }

    private void startWatch(int mode) {
        if (!btReady()) return;
        BluetoothDevice d = device();
        if (d == null) return;
        if (!ensureProxy()) return;
        synchronized (timeline) {
            timeline.clear();
        }
        watchDevice = d;
        watchGen++;
        final long gen = watchGen;
        watchMode = mode;
        watchStart = SystemClock.elapsedRealtime();
        tAcl = -1;
        tA2dp = -1;
        lastReportedCodec = Integer.MIN_VALUE;
        watchStatus.setText(mode == MODE_WRITE_AT_ACL
                ? getString(R.string.watching_write)
                : getString(R.string.watching));
        log(getString(R.string.watch_start) + d.getAddress() + getString(R.string.open_bracket)
                + (mode == MODE_WRITE_AT_ACL ? getString(R.string.acl_write) : getString(R.string.observe)) + getString(R.string.watch_separator));
        if (mode == MODE_OBSERVE) {
            log(getString(R.string.preload_tip));
        }
        watchExecutor.execute(() -> pollLoop(gen));
        ui.postDelayed(() -> {
            if (gen == watchGen && watchMode != MODE_IDLE) {
                watchMode = MODE_IDLE;
                watchStatus.setText(getString(R.string.watch_end));
                log(getString(R.string.watch_ended) + POLL_TOTAL_MS / 1000 + getString(R.string.seconds_end));
                if (tAcl >= 0 && tA2dp >= 0) {
                    log(getString(R.string.acl_time) + (tA2dp - tAcl) + "ms");
                }
                synchronized (timeline) {
                    if (!timeline.isEmpty()) {
                        log(getString(R.string.codec_changes) + timeline.size() + getString(R.string.first_change)
                                + timeline.get(0));
                    } else {
                        log(getString(R.string.no_changes));
                    }
                }
            }
        }, POLL_TOTAL_MS);
    }

    /** 监听线程：每 200ms 读一次编码器状态，只在发生变化时记录。 */
    private void pollLoop(long gen) {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            log(getString(R.string.api_unavailable));
            return;
        }
        long deadline = SystemClock.elapsedRealtime() + POLL_TOTAL_MS;
        while (gen == watchGen && watchMode != MODE_IDLE
                && SystemClock.elapsedRealtime() < deadline) {
            BluetoothA2dp proxy = a2dp;
            BluetoothDevice d = watchDevice;
            if (proxy != null && d != null) {
                try {
                    Object status = HiddenApiBypass.invoke(BluetoothA2dp.class, proxy,
                            "getCodecStatus", d);
                    if (status != null) {
                        Object cfg = HiddenApiBypass.getDeclaredMethod(
                                status.getClass(), "getCodecConfig").invoke(status);
                        if (cfg instanceof BluetoothCodecConfig) {
                            BluetoothCodecConfig c = (BluetoothCodecConfig) cfg;
                            synchronized (this) {
                                int reportedCodec = c.getCodecType();
                                if (reportedCodec != lastReportedCodec) {
                                    lastReportedCodec = reportedCodec;
                                    long t = SystemClock.elapsedRealtime() - watchStart;
                                    String line = "[+" + t + getString(R.string.codec_to)
                                            + codecName(c.getCodecType())
                                            + " rate=0x" + Long.toHexString(c.getSampleRate())
                                            + " s1=0x" + Long.toHexString(c.getCodecSpecific1());
                                    log(line);
                                    synchronized (timeline) {
                                        timeline.add(line);
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private static String codecName(int type) {
        switch (type) {
            case 0: return "SBC";
            case 1: return "AAC";
            case 2: return "aptX";
            case 3: return "aptX-HD";
            case 4: return "LDAC";
            case 7: return "aptX-Adaptive";
            case 12: return "LHDC_V2";
            case 13: return "LHDC_V3";
            case 19: return "LHDCv5";
            case 20: return "MIHC";
            default: return "vendor(" + type + ")";
        }
    }

    // ---------- 后台执行与日志 ----------

    private void api(ThrowingAction action) {
        apiExecutor.execute(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                log(getString(R.string.exception) + t);
            }
        });
    }

    private interface ThrowingAction {
        void run() throws Exception;
    }

    private void log(String s) {
        android.util.Log.i(TAG, s);
        ui.post(() -> {
            String time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
                    .format(new Date());
            logs.add(time + " " + s);
            while (logs.size() > 500) logs.remove(0);
            logView.setText(TextUtils.join("\n", logs));
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void copyLog() {
        Object systemService = getSystemService(CLIPBOARD_SERVICE);
        if (systemService instanceof android.content.ClipboardManager) {
            ((android.content.ClipboardManager) systemService).setPrimaryClip(
                    android.content.ClipData.newPlainText(getString(R.string.experiment_log),
                            TextUtils.join("\n", logs)));
            toast(getString(R.string.copied));
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
