package com.mikudeck.beta;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.role.RoleManager;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.ContentObserver;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.util.Log;
import android.webkit.ConsoleMessage;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_RECORD_AUDIO = 1001;
    private static final int REQ_BLUETOOTH_CONNECT = 1002;
    private static final int REQ_HOME_ROLE = 1003;
    private static final String PERM_BLUETOOTH_CONNECT = "android.permission.BLUETOOTH_CONNECT";
    private static final int ENCODING_PCM_24BIT_PACKED_VAL = 21;
    private static final int ENCODING_PCM_32BIT_VAL = 22;
    private static final int ENCODING_DSD_VAL = 31;

    private WebView webView;
    private AudioManager audioManager;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothA2dp bluetoothA2dp;
    private MikuMediaBridge mediaBridge;
    private MikuAudioVisualizer audioVisualizer;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean webReady = false;
    private int batteryPct = 100;
    private boolean isCharging = false;

    private final BluetoothProfile.ServiceListener a2dpProfileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) {
                bluetoothA2dp = (BluetoothA2dp) proxy;
                pushSystemStatus();
            }
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.A2DP) {
                bluetoothA2dp = null;
                pushSystemStatus();
            }
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (mediaBridge != null) {
                mediaBridge.syncActiveSessionAndEmit();
            }
            pushSystemStatus();
            mainHandler.postDelayed(this, 500);
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            if (level >= 0 && scale > 0) {
                batteryPct = Math.round((level * 100f) / scale);
            }
            isCharging = (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
            pushSystemStatus();
        }
    };

    private final ContentObserver volumeObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            pushSystemStatus();
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "JavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        try {
            BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm != null) {
                bluetoothAdapter = bm.getAdapter();
            }
        } catch (Exception ignored) {
        }

        webView = new WebView(this);
        webView.setBackgroundColor(0xFF1C2023);
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        webView.setVerticalScrollBarEnabled(false);
        webView.setHorizontalScrollBarEnabled(false);
        webView.setLongClickable(false);
        webView.setHapticFeedbackEnabled(false);
        webView.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                return true;
            }
        });

        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowFileAccessFromFileURLs(true);
        ws.setMediaPlaybackRequiresUserGesture(false);
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        ws.setTextZoom(100);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm != null && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Log.e("MikuDeckJS", cm.message() + " (" + cm.sourceId() + ":" + cm.lineNumber() + ")");
                }
                return super.onConsoleMessage(cm);
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                webReady = true;
                pushSystemStatus();
                if (mediaBridge != null) {
                    mediaBridge.emitCurrentState();
                }
            }
        });

        webView.addJavascriptInterface(new NativeBridge(), "MikuNative");
        setContentView(webView);
        applyImmersiveMode();

        mediaBridge = new MikuMediaBridge(this, new MikuMediaBridge.Listener() {
            @Override
            public void onMediaStateChanged(final JSONObject stateJson) {
                if (!webReady) return;
                final String js = "window.mikuOnMedia && window.mikuOnMedia(" + stateJson.toString() + ");";
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (webView != null) {
                            webView.evaluateJavascript(js, null);
                        }
                    }
                });
            }
        });

        MikuNotificationListener.setConnectionCallback(new MikuNotificationListener.ConnectionCallback() {
            @Override
            public void onNotificationListenerConnected() {
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (mediaBridge != null) mediaBridge.start();
                        pushSystemStatus();
                    }
                });
            }
        });

        audioVisualizer = new MikuAudioVisualizer(new MikuAudioVisualizer.Listener() {
            @Override
            public void onSpectrumBands(final String csvBands, final boolean hasRealSignal, final float kickEnergy, final float vocalEnergy) {
                if (!webReady) return;
                final String js = String.format(
                        Locale.US,
                        "window.mikuOnSpectrum && window.mikuOnSpectrum([%s],%s,%.4f,%.4f);",
                        csvBands,
                        hasRealSignal ? "true" : "false",
                        kickEnergy,
                        vocalEnergy
                );
                mainHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (webView != null) {
                            webView.evaluateJavascript(js, null);
                        }
                    }
                });
            }
        });

        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveMode();

        IntentFilter bf = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(batteryReceiver, bf, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(batteryReceiver, bf);
        }
        getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, volumeObserver);

        if (mediaBridge != null) {
            mediaBridge.start();
        }
        if (hasAudioPermission() && audioVisualizer != null) {
            audioVisualizer.start();
        }
        bindBluetoothA2dpProxy();

        mainHandler.removeCallbacks(ticker);
        mainHandler.post(ticker);
        pushSystemStatus();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mainHandler.removeCallbacks(ticker);
        unbindBluetoothA2dpProxy();
        try {
            unregisterReceiver(batteryReceiver);
        } catch (Exception ignored) {
        }
        try {
            getContentResolver().unregisterContentObserver(volumeObserver);
        } catch (Exception ignored) {
        }
        if (audioVisualizer != null) {
            audioVisualizer.stop();
        }
        if (mediaBridge != null) {
            mediaBridge.stop();
        }
    }

    @Override
    protected void onDestroy() {
        MikuNotificationListener.setConnectionCallback(null);
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            mainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    pushSystemStatus();
                }
            }, 60);
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public void onBackPressed() {
        if (webReady && webView != null) {
            webView.evaluateJavascript("window.mikuCloseOverlay && window.mikuCloseOverlay();", null);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_RECORD_AUDIO) {
            if (hasAudioPermission() && audioVisualizer != null) {
                audioVisualizer.start();
            }
            pushSystemStatus();
        } else if (requestCode == REQ_BLUETOOTH_CONNECT) {
            if (hasBluetoothPermission()) {
                bindBluetoothA2dpProxy();
            }
            pushSystemStatus();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_HOME_ROLE) {
            pushSystemStatus();
        }
    }

    private void applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            View decor = getWindow().getDecorView();
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            );
        }
    }

    private boolean hasNotificationAccess() {
        String enabled = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
        return enabled != null && enabled.contains(getPackageName());
    }

    private boolean hasAudioPermission() {
        return checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBluetoothPermission() {
        if (Build.VERSION.SDK_INT < 31) return true;
        return checkSelfPermission(PERM_BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean isDefaultHomeApp() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                RoleManager rm = (RoleManager) getSystemService(Context.ROLE_SERVICE);
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME)) {
                    return rm.isRoleHeld(RoleManager.ROLE_HOME);
                }
            }
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = getPackageManager().resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY);
            if (ri != null && ri.activityInfo != null) {
                return getPackageName().equals(ri.activityInfo.packageName);
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    @SuppressLint("MissingPermission")
    private void bindBluetoothA2dpProxy() {
        if (bluetoothAdapter == null || bluetoothA2dp != null || !hasBluetoothPermission()) return;
        try {
            if (bluetoothAdapter.isEnabled()) {
                bluetoothAdapter.getProfileProxy(this, a2dpProfileListener, BluetoothProfile.A2DP);
            }
        } catch (Exception ignored) {
        }
    }

    private void unbindBluetoothA2dpProxy() {
        if (bluetoothAdapter != null && bluetoothA2dp != null) {
            try {
                bluetoothAdapter.closeProfileProxy(BluetoothProfile.A2DP, bluetoothA2dp);
            } catch (Exception ignored) {
            }
            bluetoothA2dp = null;
        }
    }

    private boolean expandSystemStatusBar() {
        try {
            @SuppressLint("WrongConstant")
            Object sbService = getSystemService("statusbar");
            if (sbService == null) return false;
            Class<?> statusBarManager = Class.forName("android.app.StatusBarManager");
            Method expandMethod;
            try {
                expandMethod = statusBarManager.getMethod("expandNotificationsPanel");
            } catch (NoSuchMethodException e) {
                expandMethod = statusBarManager.getMethod("expand");
            }
            expandMethod.invoke(sbService);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static class OutputPortInfo {
        final String label;
        final String kind;
        final boolean exact;

        OutputPortInfo(String label, String kind, boolean exact) {
            this.label = label;
            this.kind = kind;
            this.exact = exact;
        }
    }

    private boolean looksBalancedDevice(AudioDeviceInfo d) {
        if (d == null) return false;
        try {
            StringBuilder sb = new StringBuilder();
            if (d.getProductName() != null) sb.append(d.getProductName()).append(' ');
            if (Build.VERSION.SDK_INT >= 28 && d.getAddress() != null) sb.append(d.getAddress());
            String s = sb.toString().toLowerCase(Locale.US);
            return s.contains("balance") || s.contains("4.4") || s.contains("bal");
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasUsbAudioDevice() {
        try {
            UsbManager um = (UsbManager) getSystemService(Context.USB_SERVICE);
            if (um == null) return false;
            HashMap<String, UsbDevice> list = um.getDeviceList();
            if (list == null || list.isEmpty()) return false;
            for (UsbDevice dev : list.values()) {
                if (dev == null) continue;
                int count = dev.getInterfaceCount();
                for (int i = 0; i < count; i++) {
                    UsbInterface intf = dev.getInterface(i);
                    if (intf != null && intf.getInterfaceClass() == UsbConstants.USB_CLASS_AUDIO) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private String getGlobalSetting(String key) {
        try {
            String v = Settings.Global.getString(getContentResolver(), key);
            return v != null ? v.trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private boolean isHiByDevice() {
        String prop = getSystemProp("ro.vendor.hibytest_support");
        if ("true".equalsIgnoreCase(prop) || "1".equals(prop)) return true;
        String sw = getGlobalSetting("vendor.audio.hiby.hw.bal_po_lo_switch");
        if (!sw.isEmpty()) return true;
        String lo = getGlobalSetting("current_is_lo_out");
        return !lo.isEmpty();
    }

    private AudioDeviceInfo findPrimaryOutputDevice(AudioDeviceInfo[] devices) {
        if (devices == null) return null;
        AudioDeviceInfo usbDev = null;
        AudioDeviceInfo lineDev = null;
        AudioDeviceInfo wiredDev = null;
        AudioDeviceInfo btDev = null;
        AudioDeviceInfo spkDev = null;

        for (AudioDeviceInfo d : devices) {
            int type = d.getType();
            if (type == AudioDeviceInfo.TYPE_USB_DEVICE
                    || type == AudioDeviceInfo.TYPE_USB_HEADSET
                    || type == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
                if (usbDev == null) usbDev = d;
            } else if (type == AudioDeviceInfo.TYPE_LINE_ANALOG
                    || type == AudioDeviceInfo.TYPE_LINE_DIGITAL
                    || type == AudioDeviceInfo.TYPE_AUX_LINE) {
                if (lineDev == null || looksBalancedDevice(d)) lineDev = d;
            } else if (type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    || type == AudioDeviceInfo.TYPE_WIRED_HEADSET) {
                if (wiredDev == null || looksBalancedDevice(d)) wiredDev = d;
            } else if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                    || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                    || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                if (btDev == null) btDev = d;
            } else if (type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                if (spkDev == null) spkDev = d;
            }
        }
        if (usbDev != null) return usbDev;
        if (lineDev != null) return lineDev;
        if (wiredDev != null) return wiredDev;
        if (btDev != null) return btDev;
        return spkDev;
    }

    private String readSysfsText(String path) {
        BufferedReader br = null;
        try {
            File f = new File(path);
            if (!f.exists() || !f.canRead()) return "";
            br = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line).append(' ');
            }
            return sb.toString().trim();
        } catch (Exception ignored) {
            return "";
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private String getSystemProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object val = get.invoke(null, key, "");
            return val != null ? val.toString().trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private String collectDeviceLabelHints(AudioDeviceInfo[] allOutputs, AudioDeviceInfo primary) {
        StringBuilder sb = new StringBuilder();
        if (primary != null) {
            try {
                if (primary.getProductName() != null) sb.append(primary.getProductName()).append(' ');
                if (Build.VERSION.SDK_INT >= 28 && primary.getAddress() != null) {
                    sb.append(primary.getAddress()).append(' ');
                }
            } catch (Exception ignored) {
            }
        }
        if (allOutputs != null) {
            for (AudioDeviceInfo d : allOutputs) {
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES || t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_LINE_ANALOG || t == AudioDeviceInfo.TYPE_AUX_LINE) {
                    try {
                        if (d.getProductName() != null) sb.append(d.getProductName()).append(' ');
                        if (Build.VERSION.SDK_INT >= 28 && d.getAddress() != null) {
                            sb.append(d.getAddress()).append(' ');
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        }
        return sb.toString().toLowerCase(Locale.US);
    }

    private String collectHalJackHints() {
        StringBuilder hints = new StringBuilder();
        if (audioManager != null) {
            try {
                String halParams = audioManager.getParameters(
                        "output_port;headphone_type;bal_state;balance_out;po_bal;lo_mode;lineout;jack_type;dac_out;"
                                + "hiby_bal_state;hiby_po_bal;hiby_jack;headset_type;earphone_type;h2w_state;bal_out;po_mode;output_mode"
                );
                if (halParams != null) hints.append(halParams).append(' ');
            } catch (Exception ignored) {
            }
        }

        String[] balSwitchPaths = new String[]{
                "/sys/class/switch/bal_h2w/state",
                "/sys/class/switch/h2w_bal/state",
                "/sys/class/switch/balanced/state",
                "/sys/class/switch/bal/state",
                "/sys/class/switch/po_bal/state"
        };
        for (String p : balSwitchPaths) {
            String v = readSysfsText(p);
            if ("1".equals(v) || "2".equals(v)) {
                hints.append(" bal_sysfs=1 ");
            }
        }
        for (int i = 0; i < 6; i++) {
            String ext = readSysfsText("/sys/class/extcon/extcon" + i + "/state");
            if (!ext.isEmpty()) hints.append(' ').append(ext).append(' ');
        }

        String[] propKeys = new String[]{
                "persist.sys.hiby.bal_state",
                "sys.hiby.bal_state",
                "vendor.audio.jack_type",
                "sys.audio.jack_type",
                "persist.vendor.audio.output_port"
        };
        for (String k : propKeys) {
            String pv = getSystemProp(k);
            if (!pv.isEmpty()) hints.append(' ').append(k).append('=').append(pv).append(' ');
        }

        return hints.toString().toLowerCase(Locale.US);
    }

    private OutputPortInfo detectAudioOutputInfo(AudioDeviceInfo[] allOutputs, AudioDeviceInfo primary) {
        if (hasUsbAudioDevice()) {
            return new OutputPortInfo("USB DAC", "usb", true);
        }
        if (primary == null) return new OutputPortInfo("SPK", "spk", true);
        int type = primary.getType();

        if (type == AudioDeviceInfo.TYPE_USB_DEVICE
                || type == AudioDeviceInfo.TYPE_USB_HEADSET
                || type == AudioDeviceInfo.TYPE_USB_ACCESSORY) {
            return new OutputPortInfo("USB DAC", "usb", true);
        }
        if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                || (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
            return new OutputPortInfo("BT", "bt", true);
        }

        String primaryAddr = "";
        String primaryName = "";
        try {
            if (Build.VERSION.SDK_INT >= 28 && primary.getAddress() != null) {
                primaryAddr = primary.getAddress().toLowerCase(Locale.US);
            }
            if (primary.getProductName() != null) {
                primaryName = primary.getProductName().toString().toLowerCase(Locale.US);
            }
        } catch (Exception ignored) {
        }

        String devStr = collectDeviceLabelHints(allOutputs, primary);
        String halStr = collectHalJackHints();

        String loOutSetting = getGlobalSetting("current_is_lo_out").toLowerCase(Locale.US);
        String balPoLoSwitch = getGlobalSetting("vendor.audio.hiby.hw.bal_po_lo_switch").toLowerCase(Locale.US);
        boolean isHiBy = isHiByDevice();

        boolean settingLo = "yes".equals(loOutSetting) || "1".equals(loOutSetting) || "true".equals(loOutSetting);
        boolean balSwitchLo = balPoLoSwitch.contains("bal_lo") || "lo".equals(balPoLoSwitch) || "lineout".equals(balPoLoSwitch);

        // HiBy DAP mapping verified from dumpsys audio:
        // 4.4mm -> TYPE_WIRED_HEADPHONES (0x8), addr="Balance", name="balance"
        // 3.5mm -> TYPE_WIRED_HEADSET    (0x4), addr="Headphone", name="h2w"
        boolean isBalanced = primaryAddr.contains("balance")
                || primaryAddr.contains("4.4")
                || primaryName.contains("balance")
                || primaryName.contains("4.4")
                || devStr.contains("balance")
                || devStr.contains("4.4")
                || halStr.contains("4.4")
                || halStr.contains("bal_state=1")
                || halStr.contains("balance_out=1")
                || halStr.contains("po_bal=1")
                || halStr.contains("bal_out=1")
                || halStr.contains("bal_sysfs=1")
                || halStr.contains("bal_headphone=1")
                || halStr.contains("=balanced")
                || (isHiBy && type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                    && !primaryAddr.contains("headphone") && !primaryName.contains("h2w"));

        boolean isSingleEnded = !isBalanced && (
                primaryAddr.contains("headphone")
                || primaryAddr.contains("3.5")
                || primaryName.contains("h2w")
                || primaryName.contains("3.5")
                || devStr.contains("headphone")
                || devStr.contains("3.5")
                || halStr.contains("3.5")
                || halStr.contains("se_headphone=1")
                || (isHiBy && type == AudioDeviceInfo.TYPE_WIRED_HEADSET)
        );

        boolean isLineOut = type == AudioDeviceInfo.TYPE_LINE_ANALOG
                || type == AudioDeviceInfo.TYPE_LINE_DIGITAL
                || type == AudioDeviceInfo.TYPE_AUX_LINE
                || settingLo
                || (isBalanced && balSwitchLo)
                || halStr.contains("lineout=1")
                || halStr.contains("lo_mode=1")
                || halStr.contains("line_out=1");

        if (isLineOut) {
            if (isBalanced) return new OutputPortInfo("4.4 LO", "lineout", true);
            if (isSingleEnded) return new OutputPortInfo("3.5 LO", "lineout", true);
            return new OutputPortInfo("LINE OUT", "lineout", true);
        }

        if (type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
                || type == AudioDeviceInfo.TYPE_WIRED_HEADSET) {
            if (isBalanced) return new OutputPortInfo("4.4 BAL", "wired", true);
            if (devStr.contains("2.5") || halStr.contains("2.5")) {
                return new OutputPortInfo("2.5 BAL", "wired", true);
            }
            if (isSingleEnded) return new OutputPortInfo("3.5 SE", "wired", true);
            return new OutputPortInfo("WIRED", "wired", false);
        }

        // Unknown non-speaker external wired/analog types fall back to WIRED; internal speaker falls back to SPK
        if (type != AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                && type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE) {
            return new OutputPortInfo("WIRED", "wired", false);
        }

        return new OutputPortInfo("SPK", "spk", true);
    }

    private int parseIntParamInRange(String raw, int minVal, int maxVal) {
        if (raw == null || raw.isEmpty()) return 0;
        String[] parts = raw.split(";");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq > 0 && eq < part.length() - 1) {
                String val = part.substring(eq + 1).trim();
                try {
                    int num = Integer.parseInt(val);
                    if (num >= minVal && num <= maxVal) return num;
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return 0;
    }

    private String formatSampleRateKhz(int hz) {
        if (hz <= 0) return "48k";
        if (hz % 1000 == 0) {
            return (hz / 1000) + "k";
        }
        return String.format(Locale.US, "%.1fk", hz / 1000.0);
    }

    private int mapBtSampleRateMask(int mask) {
        if ((mask & 0x20) != 0) return 192000;
        if ((mask & 0x10) != 0) return 176400;
        if ((mask & 0x08) != 0) return 96000;
        if ((mask & 0x04) != 0) return 88200;
        if ((mask & 0x02) != 0) return 48000;
        if ((mask & 0x01) != 0) return 44100;
        return 0;
    }

    private int mapBtBitsMask(int mask) {
        if ((mask & 0x04) != 0) return 32;
        if ((mask & 0x02) != 0) return 24;
        if ((mask & 0x01) != 0) return 16;
        return 0;
    }

    private String normalizeCodecName(int codecType, String rawName) {
        String upper = rawName != null ? rawName.toUpperCase(Locale.US) : "";
        if (upper.contains("LDAC")) return "LDAC";
        if (upper.contains("LHDC") || upper.contains("LLAC")) return "LHDC";
        if (upper.contains("APTX ADAPTIVE") || upper.contains("APTX_ADAPTIVE")) return "aptX Adp";
        if (upper.contains("APTX HD") || upper.contains("APTX_HD")) return "aptX HD";
        if (upper.contains("APTX LOSSLESS")) return "aptX LL";
        if (upper.contains("APTX")) return "aptX";
        if (upper.contains("LC3")) return "LC3";
        if (upper.contains("OPUS")) return "OPUS";
        if (upper.contains("AAC")) return "AAC";
        if (upper.contains("SBC")) return "SBC";

        switch (codecType) {
            case 0: return "SBC";
            case 1: return "AAC";
            case 2: return "aptX";
            case 3: return "aptX HD";
            case 4: return "LDAC";
            case 5: return "LC3";
            case 6: return "OPUS";
            default: return "";
        }
    }

    @SuppressLint("MissingPermission")
    private String detectBluetoothCodecLabel() {
        if (bluetoothA2dp != null && hasBluetoothPermission()) {
            try {
                BluetoothDevice activeDev = null;
                try {
                    Method getActive = BluetoothA2dp.class.getMethod("getActiveDevice");
                    Object res = getActive.invoke(bluetoothA2dp);
                    if (res instanceof BluetoothDevice) activeDev = (BluetoothDevice) res;
                } catch (Exception ignored) {
                }
                if (activeDev == null) {
                    List<BluetoothDevice> connected = bluetoothA2dp.getConnectedDevices();
                    if (connected != null && !connected.isEmpty()) {
                        activeDev = connected.get(0);
                    }
                }

                Object codecStatus = null;
                try {
                    Method m = BluetoothA2dp.class.getMethod("getCodecStatus", BluetoothDevice.class);
                    codecStatus = m.invoke(bluetoothA2dp, activeDev);
                } catch (Exception e) {
                    try {
                        Method m0 = BluetoothA2dp.class.getMethod("getCodecStatus");
                        codecStatus = m0.invoke(bluetoothA2dp);
                    } catch (Exception ignored) {
                    }
                }

                if (codecStatus != null) {
                    Method getCfg = codecStatus.getClass().getMethod("getCodecConfig");
                    Object cfg = getCfg.invoke(codecStatus);
                    if (cfg != null) {
                        int codecType = -1;
                        int srMask = 0;
                        int bitsMask = 0;
                        String rawName = cfg.toString();
                        try {
                            codecType = (Integer) cfg.getClass().getMethod("getCodecType").invoke(cfg);
                        } catch (Exception ignored) {
                        }
                        try {
                            Object n = cfg.getClass().getMethod("getCodecName").invoke(cfg);
                            if (n != null) rawName = n.toString() + " " + rawName;
                        } catch (Exception ignored) {
                        }
                        try {
                            srMask = (Integer) cfg.getClass().getMethod("getSampleRate").invoke(cfg);
                        } catch (Exception ignored) {
                        }
                        try {
                            bitsMask = (Integer) cfg.getClass().getMethod("getBitsPerSample").invoke(cfg);
                        } catch (Exception ignored) {
                        }

                        String codec = normalizeCodecName(codecType, rawName);
                        if (!codec.isEmpty()) {
                            int sr = mapBtSampleRateMask(srMask);
                            int bits = mapBtBitsMask(bitsMask);
                            if (sr > 0 && bits > 0) {
                                return codec + " " + bits + "/" + formatSampleRateKhz(sr);
                            }
                            if (sr > 0) {
                                return codec + " " + formatSampleRateKhz(sr);
                            }
                            return codec;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }

        if (audioManager != null) {
            try {
                String halCodec = audioManager.getParameters("bt_a2dp_codec;a2dp_codec;bluetooth_codec");
                String codec = normalizeCodecName(-1, halCodec);
                if (!codec.isEmpty()) return codec;
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private String detectAudioQualityLabel(AudioDeviceInfo primary, OutputPortInfo portInfo) {
        if (audioManager == null || portInfo == null) return "";

        if ("bt".equals(portInfo.kind)) {
            String btCodec = detectBluetoothCodecLabel();
            return (btCodec != null && !btCodec.isEmpty()) ? btCodec : "";
        }

        if ("spk".equals(portInfo.kind)) {
            return "";
        }

        int sampleRate = 0;
        int bitDepth = 0;
        boolean isDsd = false;

        try {
            sampleRate = parseIntParamInRange(
                    audioManager.getParameters("music_sample_rate;audio_sample_rate;sample_rate;hiby_sample_rate;dac_sample_rate"),
                    8000, 768000
            );
            bitDepth = parseIntParamInRange(
                    audioManager.getParameters("audio_bit_width;bit_width;bit_depth;music_bit_width"),
                    16, 32
            );
            String fmtParams = audioManager.getParameters("dsd_mode;audio_format;output_format");
            if (fmtParams != null && fmtParams.toLowerCase(Locale.US).contains("dsd")) {
                isDsd = true;
            }
        } catch (Exception ignored) {
        }

        if (!isDsd && sampleRate <= 0) {
            // Quality cannot be reliably determined on this device/route -> hide quality label
            return "";
        }

        String rateStr = formatSampleRateKhz(sampleRate);
        if ("usb".equals(portInfo.kind)) {
            if (isDsd) return "USB DSD";
            return bitDepth > 0 ? ("USB " + bitDepth + "/" + rateStr) : ("USB " + rateStr);
        }
        if (isDsd) return "WIRED DSD";
        return bitDepth > 0 ? ("WIRED " + bitDepth + "/" + rateStr) : ("WIRED " + rateStr);
    }

    private void pushSystemStatus() {
        if (!webReady || webView == null) return;
        try {
            int vol = 0;
            int maxVol = 15;
            AudioDeviceInfo[] allOutputs = null;
            if (audioManager != null) {
                vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                maxVol = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                allOutputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            }
            int vol100 = Math.round((vol * 100f) / maxVol);
            String timeStr = new SimpleDateFormat("HH:mm", Locale.US).format(new Date());

            AudioDeviceInfo primaryDevice = findPrimaryOutputDevice(allOutputs);
            OutputPortInfo outputInfo = detectAudioOutputInfo(allOutputs, primaryDevice);
            String qualityLabel = detectAudioQualityLabel(primaryDevice, outputInfo);

            JSONObject obj = new JSONObject();
            obj.put("time", timeStr);
            obj.put("battery", batteryPct);
            obj.put("charging", isCharging);
            obj.put("volume", vol);
            obj.put("volumeMax", maxVol);
            obj.put("volumePct", vol100);
            obj.put("output", outputInfo.label);
            obj.put("outputKind", outputInfo.kind);
            obj.put("outputExact", outputInfo.exact);
            obj.put("audioQuality", qualityLabel);
            obj.put("hasNotificationAccess", hasNotificationAccess());
            obj.put("hasAudioPermission", hasAudioPermission());
            obj.put("hasBluetoothPermission", hasBluetoothPermission());
            obj.put("isDefaultHome", isDefaultHomeApp());

            final String js = "window.mikuOnSystem && window.mikuOnSystem(" + obj.toString() + ");";
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (webView != null) {
                        webView.evaluateJavascript(js, null);
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    private String queryInstalledAppsJson() {
        PackageManager pm = getPackageManager();
        Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
        mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> list = pm.queryIntentActivities(mainIntent, 0);

        List<AppEntry> entries = new ArrayList<>();
        String selfPkg = getPackageName();
        for (ResolveInfo ri : list) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (selfPkg.equals(pkg)) continue;
            String label = ri.loadLabel(pm).toString().trim();
            if (label.isEmpty()) label = pkg;
            entries.add(new AppEntry(label, pkg));
        }

        Collections.sort(entries, new Comparator<AppEntry>() {
            @Override
            public int compare(AppEntry a, AppEntry b) {
                int pa = musicPriority(a.pkg);
                int pb = musicPriority(b.pkg);
                if (pa != pb) return Integer.compare(pa, pb);
                return a.label.compareToIgnoreCase(b.label);
            }
        });

        JSONArray arr = new JSONArray();
        for (AppEntry e : entries) {
            try {
                JSONObject o = new JSONObject();
                o.put("label", e.label);
                o.put("pkg", e.pkg);
                arr.put(o);
            } catch (Exception ignored) {
            }
        }
        return arr.toString();
    }

    private int musicPriority(String pkg) {
        if (pkg == null) return 10;
        String low = pkg.toLowerCase(Locale.US);
        if (low.contains("music")
                || low.contains("spotify")
                || low.contains("poweramp")
                || low.contains("hiby")
                || low.contains("fiio")
                || low.contains("shanling")
                || low.contains("tidal")
                || low.contains("qobuz")
                || low.contains("soundcloud")
                || low.contains("bandcamp")
                || low.contains("foobar")
                || low.contains("neutron")
                || low.contains("uapp")
                || low.contains("symfonium")
                || low.contains("plexamp")
                || low.contains("musicolet")
                || low.contains("aimp")
                || low.contains("amazon.mp3")
                || low.contains("awa")
                || low.contains("vlc")) {
            return 1;
        }
        return 10;
    }

    private Intent resolveLaunchIntent(String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) return null;
        PackageManager pm = getPackageManager();
        return pm.getLaunchIntentForPackage(pkg);
    }

    private static class AppEntry {
        final String label;
        final String pkg;
        AppEntry(String label, String pkg) {
            this.label = label;
            this.pkg = pkg;
        }
    }

    public class NativeBridge {
        @JavascriptInterface
        public void playPause() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mediaBridge != null) mediaBridge.playPause();
                }
            });
        }

        @JavascriptInterface
        public void nextTrack() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mediaBridge != null) mediaBridge.next();
                }
            });
        }

        @JavascriptInterface
        public void prevTrack() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mediaBridge != null) mediaBridge.previous();
                }
            });
        }

        @JavascriptInterface
        public void seekTo(final long posMs) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (mediaBridge != null) mediaBridge.seekTo(posMs);
                }
            });
        }

        @JavascriptInterface
        public void expandNotifications() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!expandSystemStatusBar() && webReady && webView != null) {
                        webView.evaluateJavascript(
                                "var el=document.getElementById('overlay-notif');if(el)el.classList.add('open');",
                                null
                        );
                    }
                }
            });
        }

        @JavascriptInterface
        public String getInstalledApps() {
            return queryInstalledAppsJson();
        }

        @JavascriptInterface
        public void launchApp(final String pkg) {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent intent = resolveLaunchIntent(pkg);
                        if (intent != null) {
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                            startActivity(intent);
                        }
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void openNotificationListenerSettings() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
                    } catch (Exception ignored) {
                    }
                }
            });
        }

        @JavascriptInterface
        public void requestAudioPermission() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!hasAudioPermission()) {
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
                    } else if (audioVisualizer != null) {
                        audioVisualizer.start();
                    }
                }
            });
        }

        @JavascriptInterface
        public void requestBluetoothPermission() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (Build.VERSION.SDK_INT >= 31 && !hasBluetoothPermission()) {
                        requestPermissions(new String[]{PERM_BLUETOOTH_CONNECT}, REQ_BLUETOOTH_CONNECT);
                    } else {
                        bindBluetoothA2dpProxy();
                        pushSystemStatus();
                    }
                }
            });
        }

        @JavascriptInterface
        public void openHomeSettings() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        try {
                            RoleManager rm = (RoleManager) getSystemService(Context.ROLE_SERVICE);
                            if (rm != null
                                    && rm.isRoleAvailable(RoleManager.ROLE_HOME)
                                    && !rm.isRoleHeld(RoleManager.ROLE_HOME)) {
                                startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), REQ_HOME_ROLE);
                                return;
                            }
                        } catch (Exception ignored) {
                        }
                    }
                    try {
                        startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
                    } catch (Exception e) {
                        try {
                            startActivity(new Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS));
                        } catch (Exception e2) {
                            try {
                                startActivity(new Intent(Settings.ACTION_SETTINGS));
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            });
        }

        @JavascriptInterface
        public void openSystemSettings() {
            mainHandler.post(new Runnable() {
                @Override
                public void run() {
                    try {
                        startActivity(new Intent(Settings.ACTION_SETTINGS));
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }
}
