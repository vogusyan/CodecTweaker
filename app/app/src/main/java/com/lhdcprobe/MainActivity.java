package com.lhdcprobe;

import android.Manifest;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.companion.CompanionDeviceManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputLayout;

import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;


/**
 * 音质助手主界面（v8 泛用版）：
 * 默认对任意耳机生效并自动记忆设备；选择协议与码率；授权引导；测试与日志。
 */
public class MainActivity extends AppCompatActivity {

    private static final String TAG = "LHDCProbe";
    private static final int REQ_BT_PERMS = 100;
    private static final int REQ_SHIZUKU = 1001;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final List<BluetoothDevice> pickerDevices = new ArrayList<>();
    private final Map<String, BluetoothDevice> pickerSeen = new LinkedHashMap<>();
    private ArrayAdapter<String> pickerAdapter;

    private boolean loadingUi = false;
    private BluetoothAdapter btAdapter;

    private LinearLayout rememberedList;
    private TextView shizukuStatus;
    private TextView a11yStatus;
    private TextView logView;
    private android.widget.ScrollView logScroll;
    private TextView fixStatus;
    private TextView liveName;
    private TextView liveCodec;
    private TextView liveBitrate;
    private TextView liveSelectable;
    private View linkConnected;
    private String linkAddress;
    private String pendingLink;
    private DirectorCore.Snapshot deviceSnapshot;
    private String renderedDevices;
    private MaterialSwitch swAuto;
    private MaterialAutoCompleteTextView spCodec;
    private MaterialAutoCompleteTextView spQuality;
    private TextInputLayout tilCodec;
    private TextInputLayout tilQuality;
    private boolean codecDropdownOpen;
    private boolean qualityDropdownOpen;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            refreshFixStatus();
            refreshLive();
            ui.postDelayed(this, 2000);
        }
    };

    private final BroadcastReceiver discoveryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!BluetoothDevice.ACTION_FOUND.equals(intent.getAction())) return;
            BluetoothDevice d = Build.VERSION.SDK_INT >= 33
                    ? intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class)
                    : intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            if (d == null || d.getAddress() == null) return;
            if (pickerSeen.containsKey(d.getAddress())) return;
            pickerSeen.put(d.getAddress(), d);
            pickerDevices.add(d);
            pickerAdapter.add(deviceLabel(d));
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EdgeToEdge.enable(this);
        setContentView(R.layout.activity_main);

        rememberedList = findViewById(R.id.remembered_list);
        fixStatus = findViewById(R.id.tv_fix_status);
        liveName = findViewById(R.id.tv_live_name);
        liveCodec = findViewById(R.id.tv_live_codec);
        liveBitrate = findViewById(R.id.tv_live_bitrate);
        liveSelectable = findViewById(R.id.tv_live_selectable);
        linkConnected = findViewById(R.id.btn_link_connected);
        linkConnected.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= 33 && linkAddress != null) linkConnectedDevice(linkAddress);
        });
        swAuto = findViewById(R.id.sw_auto);
        spCodec = findViewById(R.id.sp_codec);
        spQuality = findViewById(R.id.sp_quality);
        tilCodec = findViewById(R.id.til_codec);
        tilQuality = findViewById(R.id.til_quality);

        BluetoothManager bm = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        btAdapter = bm != null ? bm.getAdapter() : null;
        pickerAdapter = new ArrayAdapter<>(
                this, R.layout.item_device_picker, android.R.id.text1);

        spCodec.setAdapter(new ArrayAdapter<>(
                this, R.layout.item_dropdown, android.R.id.text1, Config.displayOptions(this, Config.CODECS)));
        spQuality.setAdapter(new ArrayAdapter<>(
                this, R.layout.item_dropdown, android.R.id.text1, new String[0]));

        swAuto.setOnCheckedChangeListener((v, isChecked) -> {
            if (loadingUi) return;
            if (isChecked && !hasBtPermissions()) {
                loadingUi = true;
                swAuto.setChecked(false);
                loadingUi = false;
                requestBtPermissions();
                return;
            }
            Config.setEnabled(this, isChecked);
            toast(isChecked ? getString(R.string.auto_on) : getString(R.string.auto_off));
        });
        spCodec.setOnItemClickListener((parent, view, position, id) -> {
            if (loadingUi) return;
            String codec = Config.CODECS[position];
            String mac = Config.getActiveMac(this);
            if (mac == null) {
                Config.setCodecLabel(this, codec);
            } else {
                String quality = Config.presetQuality(this, mac);
                Config.setDevicePreset(this, mac, codec,
                        quality != null && Config.isQualityValidFor(this, codec, quality)
                                ? quality : Config.defaultQualityFor(codec));
            }
            codecDropdownOpen = false;
            updateQualitySpinner();
            scheduleProfileApply();
        });
        spQuality.setOnItemClickListener((parent, view, position, id) -> {
            if (loadingUi) return;
            String q = Config.qualityOptionsFor(selectedCodec())[position];
            String mac = Config.getActiveMac(this);
            if (mac != null) {
                Config.setDevicePreset(this, mac,
                        selectedCodec(), q);
            } else {
                Config.setQualityLabel(this, q);
            }
            qualityDropdownOpen = false;
            scheduleProfileApply();
        });
        setupDropdownToggle(spCodec, tilCodec);
        setupDropdownToggle(spQuality, tilQuality);

        findViewById(R.id.btn_scan_devices).setOnClickListener(v -> showDevicePicker());
        findViewById(R.id.btn_manual_entry).setOnClickListener(v -> showManualEntry());
        findViewById(R.id.btn_remember_connected).setOnClickListener(v -> showConnectedDevices());
        findViewById(R.id.btn_tools).setOnClickListener(v ->
                startActivity(new Intent(this, ToolsActivity.class)));

        loadConfigIntoUi();
        refreshFixStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        loadConfigIntoUi();
        renderRememberedDevices();
        ui.removeCallbacks(refreshRunnable);
        ui.post(refreshRunnable);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refreshRunnable);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacks(refreshRunnable);
    }

    // ---------- 配置 UI ----------

    private String selectedCodec() {
        return Config.effectiveCodecLabel(this, Config.getActiveMac(this));
    }

    private void loadConfigIntoUi() {
        loadingUi = true;
        swAuto.setChecked(Config.isEnabled(this));
        int ci = indexOf(Config.CODECS, selectedCodec());
        if (ci < 0) ci = indexOf(Config.CODECS, Config.CODEC_CUSTOM);
        spCodec.setText(Config.display(this, Config.CODECS[ci]), false);
        updateQualitySpinner();
        loadingUi = false;
    }

    private void updateQualitySpinner() {
        String codec = selectedCodec();
        String[] opts = Config.qualityOptionsFor(codec);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(
                this, R.layout.item_dropdown, android.R.id.text1, Config.displayOptions(this, opts));
        spQuality.setAdapter(adapter);
        if (opts.length == 0) {
            spQuality.setText(getString(R.string.no_quality), false);
            spQuality.setEnabled(false);
        } else {
            spQuality.setEnabled(true);
            String cur = Config.effectiveQualityLabel(this, Config.getActiveMac(this));
            int qi = indexOf(opts, cur);
            spQuality.setText(Config.display(this, opts[qi < 0 ? 0 : qi]), false);
        }
    }

    private void showCodecDropdown() {
        fitDropDownBelow(spCodec);
        spCodec.showDropDown();
        codecDropdownOpen = true;
    }

    private void dismissCodecDropdown() {
        spCodec.dismissDropDown();
        codecDropdownOpen = false;
    }

    private void showQualityDropdown() {
        fitDropDownBelow(spQuality);
        spQuality.showDropDown();
        qualityDropdownOpen = true;
    }

    private void dismissQualityDropdown() {
        spQuality.dismissDropDown();
        qualityDropdownOpen = false;
    }

    /**
     * 完全接管下拉交互，保证“点一下开、再点一下关”：
     * 1. 替换掉 Material 自带的 OnTouchListener（它会在 ACTION_UP 自作主张开关一次，
     *    和我们的点击逻辑打架，导致第一次点击“弹出又立刻收起”）。
     * 2. 消费全部触摸事件，避免 AutoCompleteTextView 自身的聚焦/弹出逻辑介入。
     * 3. 用“手势开始时是否已打开”来判断本次点击是开还是关，而不是依赖
     *    isPopupShowing()：因为弹窗打开后，点击输入框会先触发弹窗的
     *    “点击外部自动收起”（onDismiss），此时 isPopupShowing 已经是 false，
     *    如果按它判断就会把刚收起的弹窗又打开，看起来永远关不掉。
     * 无障碍/键盘触发的 performClick 仍由 OnClickListener 接管。
     */
    private void setupDropdownToggle(MaterialAutoCompleteTextView v,
                                     TextInputLayout til) {
        v.setThreshold(0);
        final boolean[] gestureStartedOpen = {false};
        Runnable closeIfOpen = () -> {
            if (v == spCodec) dismissCodecDropdown();
            else dismissQualityDropdown();
        };
        Runnable openIfClosed = () -> {
            if (v == spCodec) showCodecDropdown();
            else if (v.isEnabled()) showQualityDropdown();
        };
        v.setOnTouchListener((view, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                gestureStartedOpen[0] = v == spCodec ? codecDropdownOpen : qualityDropdownOpen;
            } else if (action == MotionEvent.ACTION_UP) {
                // 手势开始时是打开状态 → 本次点击负责收起（哪怕弹窗已被“点击外部”提前收起，
                // 这里也只是把状态归位，不会重新打开）
                if (gestureStartedOpen[0]) closeIfOpen.run();
                else openIfClosed.run();
            }
            return true;
        });
        View endIcon = getEndIconView(til);
        if (endIcon != null) {
            endIcon.setOnTouchListener((view, event) -> {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    gestureStartedOpen[0] = v == spCodec ? codecDropdownOpen : qualityDropdownOpen;
                } else if (action == MotionEvent.ACTION_UP) {
                    if (gestureStartedOpen[0]) closeIfOpen.run();
                    else openIfClosed.run();
                }
                return true;
            });
        }
        v.setOnClickListener(ignored -> {
            if (v == spCodec) {
                if (codecDropdownOpen) dismissCodecDropdown();
                else showCodecDropdown();
            } else if (v.isEnabled()) {
                if (qualityDropdownOpen) dismissQualityDropdown();
                else showQualityDropdown();
            }
        });
        til.setEndIconOnClickListener(ignored -> {
            if (til == tilCodec) {
                if (codecDropdownOpen) dismissCodecDropdown();
                else showCodecDropdown();
            } else if (v.isEnabled()) {
                if (qualityDropdownOpen) dismissQualityDropdown();
                else showQualityDropdown();
            }
        });
        // 弹窗被外部点击/选择/返回键收起时，同步我们的状态
        v.setOnDismissListener(() -> {
            if (v == spCodec) codecDropdownOpen = false;
            else qualityDropdownOpen = false;
        });
    }

    /** TextInputLayout.getEndIconView() 是包内方法，这里通过反射拿，拿不到就只靠点击事件。 */
    private View getEndIconView(TextInputLayout til) {
        try {
            java.lang.reflect.Method m = TextInputLayout.class
                    .getDeclaredMethod("getEndIconView");
            m.setAccessible(true);
            return (View) m.invoke(til);
        } catch (Throwable t) {
            return null;
        }
    }

    /** 限制弹出高度为输入框下方剩余空间，避免系统自动改成向上弹出。 */
    private void fitDropDownBelow(MaterialAutoCompleteTextView v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        int fieldBottom = loc[1] + v.getHeight();
        int screenH = getResources().getDisplayMetrics().heightPixels;
        // 底部手势条/导航栏会占用屏幕底部空间，PopupWindow 计算“下方放不放得下”时
        // 用的是扣除 inset 后的区域；不扣掉就会误判，导致明明下方有空间却向上弹出。
        int bottomInset = 0;
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(v);
        if (insets != null) {
            bottomInset = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
        }
        int below = screenH - bottomInset - fieldBottom;
        if (below > 0) {
            v.setDropDownHeight(Math.max(below - 8, 1));
            v.setDropDownVerticalOffset(0);
        }
    }

    private int indexOf(String[] arr, String v) {
        for (int i = 0; i < arr.length; i++) {
            if (arr[i].equals(v)) return i;
        }
        return -1;
    }

    // ---------- 记忆设备 ----------

    private void scheduleProfileApply() {
        DirectorCore.get(this).applyConnectedProfile(Config.getActiveMac(this),
                () -> ui.post(this::refreshLive));
    }

    private void renderRememberedDevices() {
        List<JSONObject> list = Config.rememberedList(this);
        List<BluetoothDevice> connected = deviceSnapshot == null ? null : deviceSnapshot.connected;
        Set<String> associated = deviceSnapshot == null ? null : deviceSnapshot.associated;
        Map<String, BluetoothDevice> online = new LinkedHashMap<>();
        if (connected != null) {
            for (BluetoothDevice device : connected) online.put(device.getAddress(), device);
        }
        String activeMac = Config.getActiveMac(this);
        String state = list.toString() + "|" + (connected == null ? "?" : online.keySet())
                + "|" + associated + "|" + activeMac + "|" + pendingLink;
        if (state.equals(renderedDevices)) return;
        renderedDevices = state;
        rememberedList.removeAllViews();
        for (JSONObject entry : list) {
            String mac = entry.optString("mac").toUpperCase(Locale.ROOT);
            renderDevice(mac, entry.optString("name"), entry.optLong("ts"), online.remove(mac),
                    connected != null, associated, activeMac);
        }
        for (BluetoothDevice device : online.values()) {
            String name;
            try {
                name = device.getName();
            } catch (SecurityException ignored) {
                name = null;
            }
            renderDevice(device.getAddress(), name, 0, device, true, associated, activeMac);
        }
        if (rememberedList.getChildCount() == 0) {
            TextView tv = new TextView(this);
            tv.setText(getString(R.string.empty_devices));
            tv.setTextSize(13);
            tv.setPadding(0, 6, 0, 6);
            rememberedList.addView(tv);
        }
    }

    private void renderDevice(String mac, String name, long savedAt, BluetoothDevice connected,
                              boolean connectionKnown, Set<String> associated, String activeMac) {
        View row = getLayoutInflater().inflate(R.layout.item_remembered_device, rememberedList, false);
        String label = name == null || name.isEmpty() ? getString(R.string.unnamed) : name;
        boolean active = mac.equalsIgnoreCase(activeMac);
        TextView title = row.findViewById(R.id.device_title);
        title.setText(label + (active ? getString(R.string.active) : ""));
        if (active) row.setBackgroundResource(R.drawable.bg_card);
        TextView details = row.findViewById(R.id.device_details);
        details.setText(savedAt == 0 ? mac : mac + getString(R.string.saved_time)
                + new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(savedAt)));
        row.findViewById(R.id.device_profile).setOnClickListener(v -> {
            if (savedAt == 0 && connected != null) Config.rememberDevice(this, connected);
            selectRememberedDevice(mac);
        });
        View remove = row.findViewById(R.id.device_remove);
        remove.setVisibility(savedAt == 0 ? View.INVISIBLE : View.VISIBLE);
        remove.setOnClickListener(v -> confirmRemove(mac));

        TextView status = row.findViewById(R.id.device_status);
        boolean needsLink = associated != null && !associated.contains(mac);
        boolean canLink = needsLink && connected != null && Build.VERSION.SDK_INT >= 33;
        int text = R.string.device_unknown;
        int color = R.color.device_idle;
        if (needsLink) {
            text = connectionKnown && connected == null
                    ? R.string.device_link_offline : R.string.device_needs_link;
            color = R.color.device_attention;
        } else if (associated != null && connectionKnown) {
            text = connected == null ? R.string.device_idle : R.string.device_ready;
            color = connected == null ? R.color.device_idle : R.color.device_ready;
        }
        android.graphics.drawable.Drawable dot = getDrawable(R.drawable.device_indicator).mutate();
        dot.setTint(getColor(color));
        status.setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null);
        status.setText(text);
        com.google.android.material.button.MaterialButton link = row.findViewById(R.id.device_link);
        if (canLink) {
            link.setVisibility(View.VISIBLE);
            link.setEnabled(pendingLink == null);
            if (mac.equals(pendingLink)) link.setText(R.string.device_linking);
            else link.setText(getString(R.string.link_headset, label));
            link.setOnClickListener(v -> {
                if (Build.VERSION.SDK_INT >= 33) linkConnectedDevice(mac);
            });
        }
        rememberedList.addView(row);
    }

    /** 点击记忆设备：加载其预设；再点一次取消选择，回到全局方案。 */
    private void selectRememberedDevice(String mac) {
        if (mac == null) return;
        String active = Config.getActiveMac(this);
        if (mac.equalsIgnoreCase(active)) {
            Config.setActiveMac(this, null);
            loadConfigIntoUi();
            renderRememberedDevices();
            toast(getString(R.string.global_profile));
            return;
        }
        Config.setActiveMac(this, mac);
        String codec = Config.presetCodec(this, mac);
        String quality = Config.presetQuality(this, mac);
        if (codec == null && quality == null) {
            // 第一次点：把当前方案存成这个耳机的预设
            codec = Config.getCodecLabel(this);
            quality = Config.getQualityLabel(this);
            Config.setDevicePreset(this, mac, codec, quality);
        }
        loadConfigIntoUi();
        renderRememberedDevices();
        toast(getString(R.string.device_profile));
    }

    private void confirmRemove(String mac) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.forget_title))
                .setMessage(getString(R.string.forget_prompt) + mac + getString(R.string.question))
                .setPositiveButton(getString(R.string.remove), (d, w) -> {
                    Config.removeRemembered(this, mac);
                    loadConfigIntoUi();
                    renderRememberedDevices();
                    toast(getString(R.string.removed) + mac);
                })
                .setNegativeButton(getString(R.string.cancel), null)
                .show();
    }

    /** 列出当前已连接的蓝牙设备（A2DP + 耳机），选一个加入记忆；读不到时回退到已配对列表。 */
    private void showConnectedDevices() {
        if (btAdapter == null) {
            toast(getString(R.string.no_bluetooth));
            return;
        }
        if (hasBtPermissions() && !btAdapter.isEnabled()) {
            toast(getString(R.string.enable_bt));
            return;
        }
        if (!hasBtPermissions()) {
            toast(getString(R.string.permission_required));
            requestBtPermissions();
            return;
        }
        final List<BluetoothDevice> found = new ArrayList<>();
        final Map<String, BluetoothDevice> seen = new LinkedHashMap<>();
        final boolean[] done = {false};
        final Runnable[] connectedTimeout = {null};
        final Runnable finish = () -> {
            if (done[0]) return;
            done[0] = true;
            if (connectedTimeout[0] != null) ui.removeCallbacks(connectedTimeout[0]);
            if (seen.isEmpty()) {
                try {
                    for (BluetoothDevice d : btAdapter.getBondedDevices()) {
                        if (d != null && d.getAddress() != null
                                && !seen.containsKey(d.getAddress())) {
                            seen.put(d.getAddress(), d);
                            found.add(d);
                        }
                    }
                } catch (SecurityException ignored) {
                }
                if (found.isEmpty()) {
                    toast(getString(R.string.no_devices));
                    return;
                }
                showConnectedDialog(found, true);
            } else {
                showConnectedDialog(found, false);
            }
        };
        final int[] pending = {2};
        BluetoothProfile.ServiceListener listener = new BluetoothProfile.ServiceListener() {
            @Override
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                if (proxy != null) {
                    try {
                        List<BluetoothDevice> list = null;
                        if (profile == BluetoothProfile.A2DP) {
                            list = ((BluetoothA2dp) proxy).getConnectedDevices();
                        } else if (profile == BluetoothProfile.HEADSET) {
                            list = ((BluetoothHeadset) proxy).getConnectedDevices();
                        }
                        if (list != null) {
                            for (BluetoothDevice d : list) {
                                if (d != null && d.getAddress() != null
                                        && !seen.containsKey(d.getAddress())) {
                                    seen.put(d.getAddress(), d);
                                    found.add(d);
                                }
                            }
                        }
                        // 2) 代理拿到了但列表为空时，逐个检查已配对设备的连接状态
                        if (list == null || list.isEmpty()) {
                            for (BluetoothDevice d : btAdapter.getBondedDevices()) {
                                if (d == null || d.getAddress() == null) continue;
                                boolean connected = false;
                                if (profile == BluetoothProfile.A2DP) {
                                    connected = ((BluetoothA2dp) proxy)
                                            .getConnectionState(d) == BluetoothProfile.STATE_CONNECTED;
                                } else if (profile == BluetoothProfile.HEADSET) {
                                    connected = ((BluetoothHeadset) proxy)
                                            .getConnectionState(d) == BluetoothProfile.STATE_CONNECTED;
                                }
                                if (connected && !seen.containsKey(d.getAddress())) {
                                    seen.put(d.getAddress(), d);
                                    found.add(d);
                                }
                            }
                        }
                    } catch (SecurityException revoked) {
                        toast(getString(R.string.permission_denied));
                    }
                    try {
                        btAdapter.closeProfileProxy(profile, proxy);
                    } catch (Throwable ignored) {
                    }
                }
                if (--pending[0] <= 0) finish.run();
            }

            @Override
            public void onServiceDisconnected(int profile) {
                if (--pending[0] <= 0) finish.run();
            }
        };
        try {
            btAdapter.getProfileProxy(this, listener, BluetoothProfile.A2DP);
            btAdapter.getProfileProxy(this, listener, BluetoothProfile.HEADSET);
        } catch (Throwable t) {
            finish.run();
        }
        connectedTimeout[0] = finish;
        ui.postDelayed(connectedTimeout[0], 6000);
    }

    private void addDevices(List<BluetoothDevice> list,
                            Map<String, BluetoothDevice> seen,
                            List<BluetoothDevice> found) {
        if (list == null) return;
        for (BluetoothDevice d : list) {
            if (d != null && d.getAddress() != null && !seen.containsKey(d.getAddress())) {
                seen.put(d.getAddress(), d);
                found.add(d);
            }
        }
    }

    private void showConnectedDialog(List<BluetoothDevice> devices, boolean fallback) {
        String[] labels = new String[devices.size()];
        for (int i = 0; i < devices.size(); i++) labels[i] = deviceLabel(devices.get(i));
        new MaterialAlertDialogBuilder(this)
                .setTitle(fallback ? getString(R.string.paired)
                        : getString(R.string.connected))
                .setItems(labels, (d, w) -> {
                    BluetoothDevice dev = devices.get(w);
                    Config.rememberDevice(this, dev);
                    renderRememberedDevices();
                    toast(getString(R.string.remembered) + deviceLabel(dev));
                })
                .setNegativeButton(getString(R.string.cancel), null)
                .show();
    }

    // ---------- 设备扫描 / 手动添加 ----------

    private List<String> neededPermissions() {
        List<String> perms = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            perms.add(Manifest.permission.BLUETOOTH_SCAN);
            perms.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            perms.add(Manifest.permission.ACCESS_COARSE_LOCATION);
            perms.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        return perms;
    }

    private boolean hasBtPermissions() {
        for (String p : neededPermissions()) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        }
        return true;
    }

    private void requestBtPermissions() {
        requestPermissions(neededPermissions().toArray(new String[0]), REQ_BT_PERMS);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BT_PERMS) {
            boolean ok = grantResults.length > 0;
            for (int r : grantResults) ok = ok && r == PackageManager.PERMISSION_GRANTED;
            if (ok) DirectorCore.get(this).onPermissionGranted();
            toast(ok ? getString(R.string.permission_ok) : getString(R.string.permission_denied));
        }
    }

    private void showDevicePicker() {
        if (btAdapter == null) {
            toast(getString(R.string.no_bluetooth));
            return;
        }
        if (hasBtPermissions() && !btAdapter.isEnabled()) {
            toast(getString(R.string.enable_bt));
            return;
        }
        if (!hasBtPermissions()) {
            toast(getString(R.string.permission_required));
            requestBtPermissions();
            return;
        }
        pickerDevices.clear();
        pickerSeen.clear();
        pickerAdapter.clear();
        try {
            Set<BluetoothDevice> bonded = btAdapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d != null && d.getAddress() != null && !pickerSeen.containsKey(d.getAddress())) {
                        pickerSeen.put(d.getAddress(), d);
                        pickerDevices.add(d);
                        pickerAdapter.add(deviceLabel(d));
                    }
                }
            }
        } catch (SecurityException e) {
            toast(getString(R.string.connect_denied));
            return;
        }

        androidx.appcompat.app.AlertDialog dlg = new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.scanning))
                .setNegativeButton(getString(R.string.cancel), null)
                .setAdapter(pickerAdapter, (d, pos) -> {
                    if (pos >= 0 && pos < pickerDevices.size()) {
                        Config.rememberDevice(this, pickerDevices.get(pos));
                        renderRememberedDevices();
                        toast(getString(R.string.remembered) + deviceLabel(pickerDevices.get(pos)));
                    }
                })
                .create();
        dlg.setOnDismissListener(d -> {
            try {
                btAdapter.cancelDiscovery();
            } catch (SecurityException ignored) {
            }
            try {
                unregisterReceiver(discoveryReceiver);
            } catch (Throwable ignored) {
            }
        });
        dlg.show();
        try {
            ContextCompat.registerReceiver(this, discoveryReceiver,
                    new IntentFilter(BluetoothDevice.ACTION_FOUND),
                    ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Throwable t) {
            Log.w(TAG, getString(R.string.discovery_error), t);
        }
        try {
            btAdapter.startDiscovery();
        } catch (SecurityException e) {
            toast(getString(R.string.scan_denied));
        } catch (Throwable t) {
            Log.w(TAG, getString(R.string.scan_error), t);
        }
    }

    private void showManualEntry() {
        View dialogView = getLayoutInflater().inflate(
                R.layout.dialog_manual_entry, null);
        EditText input = dialogView.findViewById(R.id.et_manual_mac);
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.manual_add))
                .setMessage(getString(R.string.manual_note))
                .setView(dialogView)
                .setPositiveButton(getString(R.string.ok), (d, w) -> {
                    String mac = Config.normalizeMac(input.getText().toString());
                    if (mac == null) {
                        toast(getString(R.string.mac_example));
                        return;
                    }
                    BluetoothDevice dev = null;
                    try {
                        dev = btAdapter.getRemoteDevice(mac);
                    } catch (Throwable ignored) {
                    }
                    if (dev == null) {
                        toast(getString(R.string.unknown_device));
                        return;
                    }
                    Config.rememberDevice(this, dev);
                    renderRememberedDevices();
                    toast(getString(R.string.remembered) + mac);
                })
                .setNegativeButton(getString(R.string.cancel), null)
                .show();
    }

    private String deviceLabel(BluetoothDevice d) {
        String name = null;
        try {
            name = d.getName();
        } catch (SecurityException ignored) {
        }
        return (name == null || name.isEmpty() ? getString(R.string.unnamed) : name) + "\n" + d.getAddress();
    }

    // ---------- 权限与状态 ----------

    /** 实时状态面板：耳机、编码器/采样率/位深、码率模式、自适应时的实际码率探测。 */
    @androidx.annotation.RequiresApi(33)
    private void linkConnectedDevice(String mac) {
        if (pendingLink != null || btAdapter == null) return;
        CompanionDeviceManager cdm = getSystemService(CompanionDeviceManager.class);
        if (cdm == null) {
            toast(getString(R.string.cdm_unsupported));
            return;
        }
        android.location.LocationManager location = getSystemService(android.location.LocationManager.class);
        if (location != null && !location.isLocationEnabled()) {
            new MaterialAlertDialogBuilder(this)
                    .setMessage(R.string.cdm_location)
                    .setPositiveButton(R.string.cdm_location_open, (dialog, which) ->
                            startActivity(new Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)))
                    .setNegativeButton(R.string.cancel, null).show();
            return;
        }
        pendingLink = mac;
        linkConnected.setEnabled(false);
        renderRememberedDevices();
        try {
            BluetoothDevice device = btAdapter.getRemoteDevice(mac);
            if (!DirectorCore.get(this).connectedDevices().contains(device)) {
                finishLink();
                refreshLive();
                return;
            }
            cdm.associate(A2dpTestActivity.requestForDevice(device), getMainExecutor(),
                    new CompanionDeviceManager.Callback() {
                @Override
                public void onAssociationPending(android.content.IntentSender sender) {
                    if (isDestroyed() || isFinishing()) return;
                    try {
                        startIntentSenderForResult(sender, 101, null, 0, 0, 0);
                    } catch (android.content.IntentSender.SendIntentException e) {
                        onFailure(e.getMessage());
                    }
                }

                @Override
                public void onAssociationCreated(android.companion.AssociationInfo info) {
                    DirectorCore core = DirectorCore.get(getApplicationContext());
                    core.observeCompanionPresence();
                    if (info.getDeviceMacAddress() != null
                            && mac.equalsIgnoreCase(info.getDeviceMacAddress().toString())
                            && core.connectedDevices().contains(device)) {
                        core.scheduleAutoFix(mac, null);
                    }
                    if (!isDestroyed() && !isFinishing()) {
                        finishLink();
                        refreshLive();
                    }
                }

                @Override
                public void onFailure(CharSequence error) {
                    if (!isDestroyed() && !isFinishing() && mac.equals(pendingLink)) showLinkError(error);
                }
            });
        } catch (RuntimeException e) {
            showLinkError(e.getMessage());
        }
    }

    private void finishLink() {
        pendingLink = null;
        linkConnected.setEnabled(true);
        renderRememberedDevices();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 101 && resultCode != RESULT_OK && pendingLink != null) {
            finishLink();
            refreshLive();
        }
    }

    private void showLinkError(CharSequence error) {
        finishLink();
        new MaterialAlertDialogBuilder(this).setTitle(R.string.associate)
                .setMessage(getString(R.string.cdm_hint) + (android.text.TextUtils.isEmpty(error)
                        ? "" : "\n\n" + error))
                .setPositiveButton(R.string.ok, null).show();
    }

    private void refreshLive() {
        if (isDestroyed() || isFinishing()) return;
        DirectorCore.get(this).requestStatus(sn -> ui.post(() -> {
            if (isDestroyed() || isFinishing()) return;
            deviceSnapshot = sn;
            renderRememberedDevices();
            linkAddress = sn.missingAssociation ? sn.mac : null;
            linkConnected.setVisibility(sn.missingAssociation ? View.VISIBLE : View.GONE);
            boolean blocked = sn.missingAssociation || sn.deniedWithAssociation;
            liveBitrate.setVisibility(blocked ? View.GONE : View.VISIBLE);
            liveSelectable.setVisibility(blocked ? View.GONE : View.VISIBLE);
            if (!sn.error.isEmpty()) {
                liveName.setText(sn.error);
                liveCodec.setText(getString(R.string.no_codec));
                liveBitrate.setText(getString(R.string.no_bitrate));
                liveSelectable.setText(getString(R.string.no_choices));
                return;
            }
            liveName.setText(getString(R.string.device_label) + sn.name + getString(R.string.open_bracket) + sn.mac + getString(R.string.close_bracket));
            if (blocked) {
                liveCodec.setText(sn.codec);
                return;
            }
            liveCodec.setText(getString(R.string.codec_label) + sn.codec
                    + (sn.rate.isEmpty() ? "" : " · " + sn.rate)
                    + (sn.bits.isEmpty() ? "" : " · " + sn.bits));
            String bitrate = getString(R.string.bitrate_label) + (sn.bitrate.isEmpty() ? "—" : sn.bitrate);
            if (!sn.adaptive.isEmpty()) bitrate += "\n        " + sn.adaptive;
            liveBitrate.setText(bitrate);
            liveSelectable.setText(getString(R.string.choices_label) + (sn.selectable.isEmpty() ? "—" : sn.selectable));
        }));
    }

    /** 主界面状态行：自动修复总开关 + 最近一条 API 修复日志。 */
    private void refreshFixStatus() {
        fixStatus.setText(getString(R.string.auto_label) + (Config.isEnabled(this) ? getString(R.string.on) : getString(R.string.off))
                + "\n" + DirectorCore.lastLog(this));
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }
}
