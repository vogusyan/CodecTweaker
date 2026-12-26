package com.lhdcprobe;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothCodecConfig;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.companion.AssociationRequest;
import android.companion.BluetoothDeviceFilter;
import android.companion.CompanionDeviceManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuBinderWrapper;

/**
 * A2DP 隐藏 API 通道测试：
 *  1. 直接调用（试试 CDM 关联后是否免特权）
 *  2. Shizuku 调用（ADB shell 身份持有 BLUETOOTH_PRIVILEGED）
 *  目标指令：LHDC codecType=8，codecSpecific1=7（900kbps），96kHz/24bit
 */
public class A2dpTestActivity extends AppCompatActivity {

    private static final int SHIZUKU_REQUEST_CODE = 2333;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<String> logs = new ArrayList<>();

    private TextView statusView;
    private TextView logView;
    private ScrollView logScroll;
    private EditText addressEdit;
    private EditText codecTypeEdit;
    private EditText specific1Edit;

    private BluetoothAdapter adapter;
    private BluetoothA2dp a2dp;
    private Object rawService;
    private Object shizukuService;
    private java.lang.reflect.Field mServiceField;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_a2dp_test);

        statusView = findViewById(R.id.status);
        logView = findViewById(R.id.log);
        logScroll = findViewById(R.id.log_scroll);
        addressEdit = findViewById(R.id.addr);
        codecTypeEdit = findViewById(R.id.codec_type);
        specific1Edit = findViewById(R.id.specific1);
        if (savedInstanceState == null) {
            List<BluetoothDevice> connected = DirectorCore.get(this).connectedDevices();
            String address = connected.size() == 1
                    ? connected.get(0).getAddress() : Config.getActiveMac(this);
            if (address != null) addressEdit.setText(address);
        }

        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        adapter = bm != null ? bm.getAdapter() : null;

        findViewById(R.id.btn_cdm).setOnClickListener(v -> cdmAssociate());
        findViewById(R.id.btn_cdm_list).setOnClickListener(v -> cdmList());
        findViewById(R.id.btn_direct_read).setOnClickListener(v ->
                withProxy(() -> quiet(this::directRead)));
        findViewById(R.id.btn_direct_write).setOnClickListener(v -> {
            if (android.os.Build.VERSION.SDK_INT >= 33) withProxy(() -> quiet(this::directWrite));
            else toast(getString(R.string.api_unavailable));
        });
        findViewById(R.id.btn_shizuku).setOnClickListener(v -> shizukuSetup());
        findViewById(R.id.btn_shizuku_read).setOnClickListener(v ->
                withProxy(() -> quiet(this::shizukuRead)));
        findViewById(R.id.btn_shizuku_write).setOnClickListener(v -> {
            if (android.os.Build.VERSION.SDK_INT >= 33) withProxy(() -> quiet(this::shizukuWrite));
            else toast(getString(R.string.api_unavailable));
        });
        findViewById(R.id.btn_shizuku_one).setOnClickListener(v -> {
            if (android.os.Build.VERSION.SDK_INT >= 33) withProxy(() -> quiet(this::shizukuOneShot));
            else toast(getString(R.string.api_unavailable));
        });
        findViewById(R.id.btn_copy_log).setOnClickListener(v -> copyLog());

        try {
            Shizuku.addRequestPermissionResultListener(this::onShizukuPermissionResult);
            Shizuku.addBinderReceivedListenerSticky(() ->
                    log(getString(R.string.binder_connected) + Shizuku.getUid() + getString(R.string.close_bracket)));
        } catch (Throwable t) {
            log(getString(R.string.shizuku_init) + t);
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        Shizuku.removeRequestPermissionResultListener(this::onShizukuPermissionResult);
    }

    // ---------- 工具 ----------

    private BluetoothDevice device() {
        String addr = normalize(addressEdit.getText().toString());
        return addr == null ? null : adapter.getRemoteDevice(addr);
    }

    private boolean btReady() {
        if (android.os.Build.VERSION.SDK_INT >= 31 && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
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

    private void withProxy(Runnable action) {
        if (!btReady()) return;
        if (device() == null) {
            toast(getString(R.string.invalid_address));
            return;
        }
        if (a2dp == null) {
            setStatus(getString(R.string.getting_proxy));
            adapter.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.A2DP) {
                        a2dp = (BluetoothA2dp) proxy;
                        setStatus(getString(R.string.proxy_ready));
                        runBg(action);
                    }
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    a2dp = null;
                    setStatus(getString(R.string.proxy_lost));
                }
            }, BluetoothProfile.A2DP);
        } else {
            runBg(action);
        }
    }

    private void runBg(Runnable action) {
        new Thread(() -> {
            try {
                action.run();
            } catch (Throwable t) {
                log(getString(R.string.exception) + t);
            }
        }).start();
    }

    private void quiet(ThrowingAction action) {
        try {
            action.run();
        } catch (Throwable t) {
            logChain(getString(R.string.error), t);
        }
    }

    private void logChain(String tag, Throwable t) {
        Throwable x = t;
        while (x != null) {
            log(tag + ": " + x);
            if (x.getCause() == null || x.getCause() == x) break;
            x = x.getCause();
        }
    }

    private interface ThrowingAction {
        void run() throws Exception;
    }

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
    private Object wrapService() throws Exception {
        if (shizukuService != null) return shizukuService;
        rawService = findServiceField().get(a2dp);
        Class<?> iface = rawService.getClass().getInterfaces()[0];
        log(getString(R.string.service_interface) + iface.getName());
        IBinder raw = ((IInterface) rawService).asBinder();
        IBinder wrapped = new ShizukuBinderWrapper(raw);
        Class<?> stub = Class.forName(iface.getName() + "$Stub");
        shizukuService = HiddenApiBypass.invoke(stub, null, "asInterface", wrapped);
        log(getString(R.string.shizuku_uid) + Shizuku.getUid());
        return shizukuService;
    }

    private interface ThrowingCallable {
        Object call() throws Exception;
    }

    private void withShizuku(ThrowingCallable action) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return;
        }
        Field f = findServiceField();
        Object orig = f.get(a2dp);
        f.set(a2dp, wrapService());
        try {
            action.call();
        } finally {
            f.set(a2dp, orig);
        }
    }

    private boolean ensureShizuku() {
        if (!Shizuku.pingBinder()) {
            log(getString(R.string.start_wireless));
            return false;
        }
        if (Shizuku.isPreV11()) {
            log(getString(R.string.shizuku_old));
            return false;
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            log(getString(R.string.request_shizuku));
            Shizuku.requestPermission(SHIZUKU_REQUEST_CODE);
            return false;
        }
        return true;
    }

    private void onShizukuPermissionResult(int requestCode, int grantResult) {
        if (requestCode == SHIZUKU_REQUEST_CODE) {
            log(getString(R.string.shizuku_result) + (grantResult == PackageManager.PERMISSION_GRANTED ? getString(R.string.granted) : getString(R.string.denied)));
        }
    }

    private void shizukuSetup() {
        ensureShizuku();
    }

    // ---------- 直接调用 ----------

    private void directRead() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return;
        }
        Object status = HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp, "getCodecStatus", device());
        log(getString(R.string.direct_success));
        dumpStatus(status, getString(R.string.direct_label));
    }

    @androidx.annotation.RequiresApi(33)
    private void directWrite() throws Exception {
        BluetoothCodecConfig config = buildConfig();
        Object ok = HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp,
                "setCodecConfigPreference", device(), config);
        log(getString(R.string.direct_result) + ok);
    }

    // ---------- Shizuku 调用 ----------

    private void shizukuRead() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 28) {
            log(getString(R.string.api_unavailable));
            return;
        }
        if (!ensureShizuku()) return;
        withShizuku(() -> {
            Object status = HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp, "getCodecStatus", device());
            log(getString(R.string.read_success));
            dumpStatus(status, getString(R.string.shizuku_read));
            return null;
        });
    }

    @androidx.annotation.RequiresApi(33)
    private void shizukuWrite() throws Exception {
        if (!ensureShizuku()) return;
        BluetoothCodecConfig config = buildConfig();
        withShizuku(() -> {
            Object ok = HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp,
                    "setCodecConfigPreference", device(), config);
            log(getString(R.string.write_result) + ok);
            return null;
        });
    }

    @androidx.annotation.RequiresApi(33)
    private void shizukuOneShot() throws Exception {
        if (!ensureShizuku()) return;
        dumpCodecMethods();
        BluetoothCodecConfig config = buildConfig();
        withShizuku(() -> {
            try {
                log(getString(R.string.before_state));
                dumpStatus(HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp, "getCodecStatus", device()), getString(R.string.before_write));
            } catch (Throwable t) {
                logChain(getString(R.string.before_error), t);
            }
            try {
                Object ok = HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp,
                        "setCodecConfigPreference", device(), config);
                log(getString(R.string.set_result) + ok);
            } catch (Throwable t) {
                logChain(getString(R.string.write_error), t);
            }
            Thread.sleep(3000);
            try {
                log(getString(R.string.after_state));
                dumpStatus(HiddenApiBypass.invoke(BluetoothA2dp.class, a2dp, "getCodecStatus", device()), getString(R.string.after_write));
            } catch (Throwable t) {
                logChain(getString(R.string.after_error), t);
            }
            return null;
        });
    }

    @androidx.annotation.RequiresApi(28)
    private void dumpCodecMethods() throws Exception {
        StringBuilder sb = new StringBuilder(getString(R.string.codec_methods));
        for (java.lang.reflect.Executable e : HiddenApiBypass.getDeclaredMethods(BluetoothA2dp.class)) {
            String n = e.getName().toLowerCase(Locale.US);
            if (n.contains("codec") || n.contains("optional")) {
                sb.append(e.getName()).append(" ");
            }
        }
        log(sb.toString());
        Object raw = findServiceField().get(a2dp);
        Class<?> iface = raw.getClass().getInterfaces()[0];
        StringBuilder sb2 = new StringBuilder(iface.getName() + getString(R.string.methods));
        for (java.lang.reflect.Executable e : HiddenApiBypass.getDeclaredMethods(iface)) {
            sb2.append(e.getName()).append(" ");
        }
        log(sb2.toString());
    }

    @androidx.annotation.RequiresApi(33)
    private BluetoothCodecConfig buildConfig() {
        int codecType = parseInt(codecTypeEdit, 13);
        long specific1 = parseInt(specific1Edit, 7);
        return new BluetoothCodecConfig.Builder()
                .setCodecType(codecType)               // 红米 K90 Pro Max 上 LHDC_V3 = 13
                .setCodecPriority(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
                .setSampleRate(BluetoothCodecConfig.SAMPLE_RATE_96000)
                .setBitsPerSample(BluetoothCodecConfig.BITS_PER_SAMPLE_24)
                .setChannelMode(BluetoothCodecConfig.CHANNEL_MODE_STEREO)
                .setCodecSpecific1(specific1)          // 7 = 900 kbps
                .build();
    }

    private static int parseInt(EditText edit, int fallback) {
        try {
            return Integer.parseInt(edit.getText().toString().trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    @SuppressWarnings("unchecked")
    private void dumpStatus(Object status, String tag) throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            log(tag + " " + String.valueOf(status));
            return;
        }
        if (status == null) {
            setStatus(getString(R.string.no_codec));
            log(tag + getString(R.string.no_status));
            return;
        }
        Method getCfg = HiddenApiBypass.getDeclaredMethod(status.getClass(), "getCodecConfig");
        Object cfg = getCfg.invoke(status);
        if (cfg instanceof BluetoothCodecConfig) {
            BluetoothCodecConfig c = (BluetoothCodecConfig) cfg;
            if (c.getCodecType() == BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) {
                String mode = Ldac.nominal(c.getCodecSpecific1(), c.getSampleRate());
                if (mode != null) {
                    setStatus("LDAC · " + mode + getString(R.string.kbps));
                } else if (c.getCodecSpecific1() == 0 || c.getCodecSpecific1() == Ldac.ADAPTIVE) {
                    setStatus("LDAC · " + getString(R.string.adaptive));
                } else {
                    setStatus("LDAC");
                }
            } else {
                setStatus(tag + " · codecType=" + c.getCodecType());
            }
            log(tag + ": codecType=" + c.getCodecType()
                    + " rate=" + c.getSampleRate()
                    + " bits=" + c.getBitsPerSample()
                    + " ch=" + c.getChannelMode()
                    + " specific1=" + Long.toHexString(c.getCodecSpecific1()) + "h");
        }
        Method sel = HiddenApiBypass.getDeclaredMethod(status.getClass(), "getCodecsSelectableCapabilities");
        Object list = sel.invoke(status);
        if (list instanceof List) {
            for (Object o : (List<?>) list) {
                if (o instanceof BluetoothCodecConfig) {
                    BluetoothCodecConfig c = (BluetoothCodecConfig) o;
                    log(getString(R.string.available_type) + c.getCodecType()
                            + " rate=" + c.getSampleRate()
                            + " bits=" + c.getBitsPerSample()
                            + " ch=" + c.getChannelMode()
                            + " s1=" + Long.toHexString(c.getCodecSpecific1()) + "h");
                }
            }
        }
    }

    // ---------- CDM ----------

    private void cdmAssociate() {
        if (!btReady()) return;
        BluetoothDevice device = device();
        if (device == null) {
            toast(getString(R.string.invalid_address));
            return;
        }
        CompanionDeviceManager cdm = (CompanionDeviceManager) getSystemService(Context.COMPANION_DEVICE_SERVICE);
        if (cdm == null) {
            log(getString(R.string.cdm_unsupported));
            return;
        }
        AssociationRequest request = requestForDevice(device);
        log(getString(R.string.cdm_start) + device.getAddress());
        try {
            cdm.associate(request, new CompanionDeviceManager.Callback() {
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
                    log(getString(R.string.cdm_ok) + info.getId());
                    setStatus(getString(R.string.cdm_retry));
                }

                @Override
                public void onFailure(CharSequence error) {
                    setStatus(getString(R.string.cdm_hint));
                    log(getString(R.string.cdm_failed) + error);
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (Throwable t) {
            log(getString(R.string.cdm_error) + t);
        }
    }

    static AssociationRequest requestForDevice(BluetoothDevice device) {
        // An exact MAC plus single-device mode also searches already bonded devices.
        return new AssociationRequest.Builder()
                .setSingleDevice(true)
                .addDeviceFilter(new BluetoothDeviceFilter.Builder()
                        .setAddress(device.getAddress())
                        .build())
                .build();
    }

    private void cdmList() {
        CompanionDeviceManager cdm = (CompanionDeviceManager) getSystemService(Context.COMPANION_DEVICE_SERVICE);
        if (cdm == null) {
            log(getString(R.string.no_cdm));
            return;
        }
        List<String> list = cdm.getAssociations();
        log(getString(R.string.cdm_count) + list.size() + " " + list);
    }

    // ---------- UI ----------

    private static String normalize(String raw) {
        return Config.normalizeMac(raw);
    }

    private void setStatus(final String s) {
        ui.post(() -> statusView.setText(s));
    }

    private void log(final String s) {
        android.util.Log.i("LHDCProbe", s);
        ui.post(() -> {
            String time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date());
            logs.add(time + " " + s);
            while (logs.size() > 500) logs.remove(0);
            logView.setText(TextUtils.join("\n", logs));
            logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
        });
    }

    private void copyLog() {
        String content = TextUtils.join("\n", logs);
        if (content.isEmpty()) {
            toast(getString(R.string.empty_log));
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(getString(R.string.a2dp_log), content));
        toast(getString(R.string.copied));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
