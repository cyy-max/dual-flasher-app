package com.ambient.flasher;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final int REQ_BLE = 100;
    private static final int REQ_SER = 101;
    private static final int REQ_FILE = 200;
    private static final int COL_BLUE = Color.rgb(0, 120, 200);
    private static final int COL_GREEN = Color.rgb(0, 155, 95);
    private static final int COL_GRAY = Color.rgb(90, 104, 118);
    private static final int COL_DARK = Color.rgb(20, 32, 44);
    private static final int SER_MODE_GENERAL = 0;
    private static final int SER_MODE_TFL = 1;
    private static final int SER_MODE_AMBIENT = 2;
    private static final long SER_REPEAT_MS = 1500L;

    private TextView tvFile;
    private Button btnPickFile;
    private final List<Button> builtinFirmwareButtons = new ArrayList<>();
    private boolean builtinLoading = false;
    private Button btnTabOtg;
    private Button btnTabBle;
    private LinearLayout fileCard;
    private LinearLayout panelOtg;
    private LinearLayout panelBle;
    private LinearLayout panelSerial;
    private Button btnTabSerial;
    private EditText etAddress;
    private Button btnOtgFlash;
    private ProgressBar pbOtg;
    private TextView tvOtgPct;
    private TextView tvOtgLog;
    private Button btnBleScan;
    private CheckBox cbOnlyOta;
    private Spinner spBleDevices;
    private Button btnBleConnect;
    private final List<String> allBleLabels = new ArrayList<>();
    private final List<String> allBleAddresses = new ArrayList<>();
    private final List<Boolean> allBleOtaHints = new ArrayList<>();
    private final List<String> bleDeviceLabels = new ArrayList<>();
    private final List<String> bleDeviceAddresses = new ArrayList<>();
    private ArrayAdapter<String> bleDeviceAdapter;
    private boolean bleScanning = false;
    private TextView tvBleStatus;
    private Button btnBleOta;
    private ProgressBar pbBle;
    private TextView tvBlePct;
    private TextView tvBleLog;

    private Button btnSerScan;
    private Spinner spSerDevices;
    private Button btnSerConnect;
    private final List<String> serDeviceLabels = new ArrayList<>();
    private final List<String> serDeviceAddresses = new ArrayList<>();
    private ArrayAdapter<String> serDeviceAdapter;
    private boolean serScanning = false;
    private volatile boolean serReady = false;
    private TextView tvSerStatus;
    private EditText etSerSend;
    private CheckBox cbSerNewline;
    private CheckBox cbSerRepeat;
    private Spinner spSerMode;
    private TextView tvSerModeTip;
    private LinearLayout llTflPresets;
    private LinearLayout llAmbientPresets;
    private final List<Button> serPresetButtons = new ArrayList<>();
    private int serMode = SER_MODE_GENERAL;
    private byte[] lastSerialFrame = null;
    private Handler repeatHandler;
    private Runnable repeatTask;
    private Button btnSerSend;
    private Button btnSerClear;
    private TextView tvSerLog;

    private volatile byte[] selectedData = null;
    private volatile String selectedName = "";
    private UsbEspFlasher usbFlasher;
    private BleOtaClient bleClient;
    private BleSerialClient serialClient;
    private boolean otgBusy = false;
    private boolean bleReady = false;
    private boolean bleBusy = false;

    private static final int FW_UNKNOWN = 0;
    private static final int FW_BLE = 1;
    private static final int FW_OTG = 2;
    private int detectedFwType = FW_UNKNOWN;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        repeatHandler = new Handler(Looper.getMainLooper());
        repeatTask = new Runnable() {
            @Override public void run() {
                if (serReady && serMode != SER_MODE_GENERAL && lastSerialFrame != null
                        && cbSerRepeat != null && cbSerRepeat.isChecked()) {
                    serialClient.sendBytes(lastSerialFrame, null);
                    repeatHandler.postDelayed(this, SER_REPEAT_MS);
                }
            }
        };
        buildUi();
        usbFlasher = new UsbEspFlasher(this);
        bleClient = new BleOtaClient(this, bleListener);
        serialClient = new BleSerialClient(this, serListener);
        updateButtons();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(242, 246, 250));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(16), dp(18), dp(16), dp(24));
        scroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));

        // 顶部图标 + 标题
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(0, 0, 0, dp(12));
        root.addView(header);

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_flasher);
        icon.setLayoutParams(new LinearLayout.LayoutParams(dp(68), dp(68)));
        header.addView(icon);

        LinearLayout titleBox = new LinearLayout(this);
        titleBox.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        tlp.setMargins(dp(12), 0, 0, 0);
        titleBox.setLayoutParams(tlp);
        header.addView(titleBox);

        TextView title = new TextView(this);
        title.setText("ESP32 双模烧录器");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 23);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(COL_DARK);
        titleBox.addView(title);

        TextView sub = new TextView(this);
        sub.setText("USB OTG 烧录 + BLE 蓝牙 OTA + 蓝牙串口调试");
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sub.setTextColor(COL_GRAY);
        titleBox.addView(sub);

        // Tab
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(tabs);

        btnTabOtg = new Button(this);
        btnTabOtg.setText("OTG 烧录");
        btnTabOtg.setAllCaps(false);
        btnTabOtg.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btnTabOtg.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp1.setMargins(0, 0, dp(3), 0);
        btnTabOtg.setLayoutParams(lp1);
        btnTabOtg.setOnClickListener(v -> switchTab(0));
        tabs.addView(btnTabOtg);

        btnTabBle = new Button(this);
        btnTabBle.setText("蓝牙 OTA");
        btnTabBle.setAllCaps(false);
        btnTabBle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btnTabBle.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp2.setMargins(dp(3), 0, dp(3), 0);
        btnTabBle.setLayoutParams(lp2);
        btnTabBle.setOnClickListener(v -> switchTab(1));
        tabs.addView(btnTabBle);

        btnTabSerial = new Button(this);
        btnTabSerial.setText("串口调试");
        btnTabSerial.setAllCaps(false);
        btnTabSerial.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btnTabSerial.setTextColor(Color.WHITE);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp3.setMargins(dp(3), 0, 0, 0);
        btnTabSerial.setLayoutParams(lp3);
        btnTabSerial.setOnClickListener(v -> switchTab(2));
        tabs.addView(btnTabSerial);

        // 文件选择 + 内置转蓝牙固件
        fileCard = makeCard();

        TextView builtinTitle = new TextView(this);
        builtinTitle.setText("内置转蓝牙固件（OTG 整包）");
        builtinTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        builtinTitle.setTypeface(Typeface.DEFAULT_BOLD);
        builtinTitle.setTextColor(COL_DARK);
        builtinTitle.setPadding(dp(2), 0, dp(2), dp(2));
        fileCard.addView(builtinTitle);

        TextView builtinTip = new TextView(this);
        builtinTip.setText("只内置 3 个把设备刷成蓝牙版的 OTG 整包（地址 0x0）：红绿灯、高德均为语音+蜂鸣器保留版；不含蓝牙 OTA 包。点按钮载入后，再点下方“开始 OTG USB 烧录”。");
        builtinTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        builtinTip.setTextColor(COL_GRAY);
        builtinTip.setLineSpacing(dp(2), 1f);
        builtinTip.setPadding(dp(2), 0, dp(2), dp(6));
        fileCard.addView(builtinTip);

        Button btnBuiltinTfl = makeBuiltInButton(
                "红绿灯 TflLamp · 转蓝牙整包",
                v -> selectBuiltInFirmware("tfl_otg.bin", "红绿灯 TflLamp 转蓝牙整包"));
        fileCard.addView(btnBuiltinTfl);

        Button btnBuiltinAmbient = makeBuiltInButton(
                "99 灯氛围灯 · 转蓝牙整包",
                v -> selectBuiltInFirmware("ambient99_otg.bin", "99 灯氛围灯转蓝牙整包"));
        fileCard.addView(btnBuiltinAmbient);

        Button btnBuiltinAmap = makeBuiltInButton(
                "高德转发 · 转蓝牙整包",
                v -> selectBuiltInFirmware("amap_otg.bin", "高德转发转蓝牙整包"));
        fileCard.addView(btnBuiltinAmap);

        View divider = new View(this);
        divider.setBackgroundColor(Color.rgb(220, 228, 236));
        LinearLayout.LayoutParams dividerLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        dividerLp.setMargins(0, dp(10), 0, dp(8));
        divider.setLayoutParams(dividerLp);
        fileCard.addView(divider);

        TextView externalLabel = new TextView(this);
        externalLabel.setText("或选择外部固件文件（可选）");
        externalLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        externalLabel.setTypeface(Typeface.DEFAULT_BOLD);
        externalLabel.setTextColor(COL_DARK);
        externalLabel.setPadding(dp(2), 0, dp(2), dp(2));
        fileCard.addView(externalLabel);

        tvFile = new TextView(this);
        tvFile.setText("未选择固件文件");
        tvFile.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvFile.setTextColor(COL_DARK);
        tvFile.setPadding(dp(4), dp(2), dp(4), dp(8));
        fileCard.addView(tvFile);

        btnPickFile = makeFullButton("选择固件文件 (.bin)", COL_BLUE);
        btnPickFile.setOnClickListener(v -> pickFile());
        fileCard.addView(btnPickFile);
        root.addView(fileCard);

        // OTG 面板
        panelOtg = makeCard();
        TextView otgInfo = new TextView(this);
        otgInfo.setText("OTG 烧录说明：\n• 合并固件 / USB 烧录包：地址填 0x0\n• APP 固件 app.bin：地址填 0x10000\n• ESP32-C3 未响应时：按住 BOOT 再复位/上电进入下载模式\n• 支持 ESP32-C3 原生 USB 或 CH340/CP2102 转接器");
        otgInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        otgInfo.setTextColor(COL_GRAY);
        otgInfo.setLineSpacing(dp(2), 1f);
        otgInfo.setPadding(dp(2), dp(2), dp(2), dp(8));
        panelOtg.addView(otgInfo);

        LinearLayout addrRow = new LinearLayout(this);
        addrRow.setOrientation(LinearLayout.HORIZONTAL);
        addrRow.setGravity(Gravity.CENTER_VERTICAL);
        panelOtg.addView(addrRow);

        TextView addrLabel = new TextView(this);
        addrLabel.setText("烧录地址：");
        addrLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        addrLabel.setTextColor(COL_DARK);
        addrRow.addView(addrLabel);

        etAddress = new EditText(this);
        etAddress.setText("0x0");
        etAddress.setHint("0x0 或 0x10000");
        etAddress.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        etAddress.setSingleLine(true);
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(0, dp(48), 1f);
        etAddress.setLayoutParams(al);
        addrRow.addView(etAddress);

        btnOtgFlash = makeFullButton("开始 OTG USB 烧录", COL_GREEN);
        btnOtgFlash.setOnClickListener(v -> startOtgFlash());
        panelOtg.addView(btnOtgFlash);

        pbOtg = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        tvOtgPct = addProgressRow(panelOtg, pbOtg, COL_BLUE);

        tvOtgLog = makeLogView();
        panelOtg.addView(tvOtgLog);
        root.addView(panelOtg);

        // BLE 面板
        panelBle = makeCard();
        TextView bleInfo = new TextView(this);
        bleInfo.setText("蓝牙 OTA 说明：\n• 扫描附近全部 BLE 设备，在列表里手动选择；勾选“只显示带 OTA 服务的设备”可按广播服务/已知设备名过滤\n• 支持 CarDash-Ambient（氛围灯）、TflLamp、Traffic Light（高德相关固件）协议\n• 仅选择 APP 固件 app.bin（≤1.5MB），不能选 merged 合并固件\n• 设备端需已烧录带 BLE OTA 的固件；连接后会自动校验 OTA 服务，不支持会提示无法升级");
        bleInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        bleInfo.setTextColor(COL_GRAY);
        bleInfo.setLineSpacing(dp(2), 1f);
        bleInfo.setPadding(dp(2), dp(2), dp(2), dp(8));
        panelBle.addView(bleInfo);

        btnBleScan = makeFullButton("扫描附近蓝牙设备（约4秒）", COL_BLUE);
        btnBleScan.setOnClickListener(v -> ensureBlePermissionsAndScan());
        panelBle.addView(btnBleScan);

        cbOnlyOta = new CheckBox(this);
        cbOnlyOta.setText("只显示带 OTA 服务的设备");
        cbOnlyOta.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        cbOnlyOta.setTextColor(COL_DARK);
        cbOnlyOta.setPadding(dp(2), dp(2), dp(2), dp(2));
        cbOnlyOta.setOnCheckedChangeListener((buttonView, isChecked) -> refreshBleDeviceList(true));
        panelBle.addView(cbOnlyOta);

        spBleDevices = new Spinner(this);
        spBleDevices.setBackgroundColor(Color.WHITE);
        bleDeviceAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, bleDeviceLabels);
        bleDeviceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spBleDevices.setAdapter(bleDeviceAdapter);
        spBleDevices.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { updateButtons(); }
            @Override public void onNothingSelected(AdapterView<?> parent) { updateButtons(); }
        });
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        splp.setMargins(0, dp(4), 0, dp(2));
        panelBle.addView(spBleDevices, splp);

        btnBleConnect = makeFullButton("连接所选蓝牙设备", COL_BLUE);
        btnBleConnect.setOnClickListener(v -> connectSelectedBle());
        panelBle.addView(btnBleConnect);

        tvBleStatus = new TextView(this);
        tvBleStatus.setText("未连接");
        tvBleStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvBleStatus.setTextColor(COL_DARK);
        tvBleStatus.setGravity(Gravity.CENTER);
        tvBleStatus.setPadding(dp(4), dp(8), dp(4), dp(6));
        panelBle.addView(tvBleStatus);

        btnBleOta = makeFullButton("开始蓝牙 OTA 烧录", COL_GREEN);
        btnBleOta.setOnClickListener(v -> startBleOta());
        panelBle.addView(btnBleOta);

        pbBle = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        tvBlePct = addProgressRow(panelBle, pbBle, COL_BLUE);

        tvBleLog = makeLogView();
        panelBle.addView(tvBleLog);
        root.addView(panelBle);

        // 蓝牙串口调试面板
        panelSerial = makeCard();
        TextView serInfo = new TextView(this);
        serInfo.setText("蓝牙串口调试说明：\n• 红绿灯模式：NUS 写特征 6E400002 发送 tfl JSON，支持快捷指令与定时重发（固件 2 秒无帧会无信号）\n• 氛围灯模式：885CAA10 写特征 0002 发送 10/13 字节 HEX 帧（首字节 A2），支持预设帧与定时重发（固件 2.5 秒无帧转待机）\n• 通用模式：UTF-8 文本收发，兼容 FFE0/FFE1 等 BLE 串口模块；本 App 仅发送，接收区显示设备通知");
        serInfo.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        serInfo.setTextColor(COL_GRAY);
        serInfo.setLineSpacing(dp(2), 1f);
        serInfo.setPadding(dp(2), dp(2), dp(2), dp(8));
        panelSerial.addView(serInfo);

        btnSerScan = makeFullButton("扫描附近蓝牙设备（约4秒）", COL_BLUE);
        btnSerScan.setOnClickListener(v -> ensureBlePermissionsAndSerialScan());
        panelSerial.addView(btnSerScan);

        spSerDevices = new Spinner(this);
        spSerDevices.setBackgroundColor(Color.WHITE);
        serDeviceAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, serDeviceLabels);
        serDeviceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spSerDevices.setAdapter(serDeviceAdapter);
        spSerDevices.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) { updateButtons(); }
            @Override public void onNothingSelected(AdapterView<?> parent) { updateButtons(); }
        });
        LinearLayout.LayoutParams serSpLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        serSpLp.setMargins(0, dp(4), 0, dp(2));
        panelSerial.addView(spSerDevices, serSpLp);

        btnSerConnect = makeFullButton("连接所选串口设备", COL_BLUE);
        btnSerConnect.setOnClickListener(v -> connectSelectedSerial());
        panelSerial.addView(btnSerConnect);

        tvSerStatus = new TextView(this);
        tvSerStatus.setText("未连接");
        tvSerStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvSerStatus.setTextColor(COL_DARK);
        tvSerStatus.setGravity(Gravity.CENTER);
        tvSerStatus.setPadding(dp(4), dp(8), dp(4), dp(6));
        panelSerial.addView(tvSerStatus);

        // 调试模式选择
        TextView tvSerModeLabel = new TextView(this);
        tvSerModeLabel.setText("调试模式");
        tvSerModeLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        tvSerModeLabel.setTypeface(Typeface.DEFAULT_BOLD);
        tvSerModeLabel.setTextColor(COL_DARK);
        tvSerModeLabel.setPadding(dp(2), dp(4), dp(2), dp(2));
        panelSerial.addView(tvSerModeLabel);

        spSerMode = new Spinner(this);
        spSerMode.setBackgroundColor(Color.WHITE);
        ArrayAdapter<String> modeAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                new String[]{"通用串口（UTF-8 文本）", "红绿灯 TflLamp（JSON 调试）", "氛围灯 885CAA10（HEX 帧调试）"});
        modeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spSerMode.setAdapter(modeAdapter);
        panelSerial.addView(spSerMode, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));

        tvSerModeTip = new TextView(this);
        tvSerModeTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tvSerModeTip.setTextColor(COL_GRAY);
        tvSerModeTip.setLineSpacing(dp(2), 1f);
        tvSerModeTip.setPadding(dp(2), dp(4), dp(2), dp(4));
        panelSerial.addView(tvSerModeTip);

        // 红绿灯快捷 JSON 按钮
        llTflPresets = new LinearLayout(this);
        llTflPresets.setOrientation(LinearLayout.VERTICAL);
        addPresetRow(llTflPresets,
                makePresetButton("左转绿 12s", v -> applySerialPreset("{\"t\":\"tfl\",\"ls\":2,\"lsec\":12,\"ss\":0,\"ssec\":0,\"dist\":86}", false)),
                makePresetButton("直行绿 9s", v -> applySerialPreset("{\"t\":\"tfl\",\"ls\":0,\"lsec\":0,\"ss\":2,\"ssec\":9,\"dist\":86}", false)));
        addPresetRow(llTflPresets,
                makePresetButton("左转+直行绿", v -> applySerialPreset("{\"t\":\"tfl\",\"ls\":2,\"lsec\":12,\"ss\":2,\"ssec\":9,\"dist\":86}", false)),
                makePresetButton("双红灯", v -> applySerialPreset("{\"t\":\"tfl\",\"ls\":1,\"lsec\":9,\"ss\":1,\"ssec\":9,\"dist\":86}", false)));
        addPresetRow(llTflPresets,
                makePresetButton("黄灯闪烁", v -> applySerialPreset("{\"t\":\"tfl\",\"ls\":4,\"lsec\":3,\"ss\":4,\"ssec\":3,\"dist\":86}", false)),
                makePresetButton("返回红绿灯界面", v -> applySerialPreset("{\"mode\":1}", false)));
        panelSerial.addView(llTflPresets);

        // 氛围灯快捷 HEX 帧按钮
        llAmbientPresets = new LinearLayout(this);
        llAmbientPresets.setOrientation(LinearLayout.VERTICAL);
        addPresetRow(llAmbientPresets,
                makePresetButton("常亮·青蓝", v -> applySerialPreset("A2 00 00 00 00 00 00 00 00 00 3C 00 88", true)),
                makePresetButton("彩虹波浪", v -> applySerialPreset("A2 00 00 00 00 00 00 00 00 00 46 02 00", true)));
        addPresetRow(llAmbientPresets,
                makePresetButton("左转向", v -> applySerialPreset("A2 02 01 00 00 00 00 00 00 00 4B 00 88", true)),
                makePresetButton("右转向", v -> applySerialPreset("A2 02 02 00 00 00 00 00 00 00 4B 00 88", true)));
        addPresetRow(llAmbientPresets,
                makePresetButton("双闪", v -> applySerialPreset("A2 01 00 00 00 00 00 00 00 00 50 00 00", true)),
                makePresetButton("刹车", v -> applySerialPreset("A2 10 00 00 00 00 50 00 00 00 55 00 00", true)));
        addPresetRow(llAmbientPresets,
                makePresetButton("音乐律动", v -> applySerialPreset("A2 40 00 00 00 00 00 46 00 00 50 00 88", true)),
                makePresetButton("低亮青蓝", v -> applySerialPreset("A2 00 00 00 00 00 00 00 00 00 14 00 88", true)));
        panelSerial.addView(llAmbientPresets);

        LinearLayout sendRow = new LinearLayout(this);
        sendRow.setOrientation(LinearLayout.HORIZONTAL);
        sendRow.setGravity(Gravity.CENTER_VERTICAL);
        etSerSend = new EditText(this);
        etSerSend.setHint("输入要发送的内容（UTF-8）");
        etSerSend.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        etSerSend.setSingleLine(true);
        sendRow.addView(etSerSend, new LinearLayout.LayoutParams(0, dp(48), 1f));
        btnSerSend = new Button(this);
        btnSerSend.setText("发送");
        btnSerSend.setAllCaps(false);
        btnSerSend.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        btnSerSend.setTextColor(Color.WHITE);
        btnSerSend.setBackgroundColor(COL_GREEN);
        btnSerSend.setOnClickListener(v -> sendSerialText());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(dp(84), dp(48));
        sendLp.setMargins(dp(6), 0, 0, 0);
        sendRow.addView(btnSerSend, sendLp);
        panelSerial.addView(sendRow);

        cbSerNewline = new CheckBox(this);
        cbSerNewline.setText("发送时自动加回车换行 (\\r\\n)");
        cbSerNewline.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cbSerNewline.setTextColor(COL_DARK);
        cbSerNewline.setChecked(true);
        cbSerNewline.setPadding(dp(2), dp(2), dp(2), dp(2));
        panelSerial.addView(cbSerNewline);

        cbSerRepeat = new CheckBox(this);
        cbSerRepeat.setText("定时重发当前帧（约1.5秒，防止固件超时）");
        cbSerRepeat.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cbSerRepeat.setTextColor(COL_DARK);
        cbSerRepeat.setChecked(false);
        cbSerRepeat.setPadding(dp(2), dp(2), dp(2), dp(2));
        cbSerRepeat.setOnCheckedChangeListener((buttonView, isChecked) -> {
            if (isChecked) startSerialRepeatIfNeeded();
            else stopSerialRepeat();
        });
        panelSerial.addView(cbSerRepeat);

        spSerMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position == serMode) {
                    applySerModeUi();
                    return;
                }
                serMode = position;
                stopSerialRepeat();
                lastSerialFrame = null;
                if (etSerSend != null) etSerSend.setText("");
                if (cbSerRepeat != null) cbSerRepeat.setChecked(serMode != SER_MODE_GENERAL);
                applySerModeUi();
                if (tvSerLog != null && serMode != SER_MODE_GENERAL) appendLog(tvSerLog, "已切换调试模式：" + (serMode == SER_MODE_TFL ? "红绿灯 TflLamp" : "氛围灯 885CAA10"));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        btnSerClear = makeFullButton("清空接收记录", Color.rgb(120, 132, 145));
        btnSerClear.setOnClickListener(v -> { if (tvSerLog != null) tvSerLog.setText(""); });
        panelSerial.addView(btnSerClear);

        tvSerLog = makeLogView();
        panelSerial.addView(tvSerLog);
        root.addView(panelSerial);

        applySerModeUi();
        setContentView(scroll);
        switchTab(0);
    }

    private TextView addProgressRow(LinearLayout parent, ProgressBar pb, int color) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rlp.setMargins(0, dp(8), 0, dp(4));
        row.setLayoutParams(rlp);

        pb.setMax(100);
        pb.setProgress(0);
        pb.setProgressDrawable(getResources().getDrawable(R.drawable.progress_bar_custom, getTheme()));
        row.addView(pb, new LinearLayout.LayoutParams(0, dp(26), 1f));

        TextView tv = new TextView(this);
        tv.setText("0%");
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(color);
        tv.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        tv.setPadding(dp(10), 0, dp(2), 0);
        row.addView(tv, new LinearLayout.LayoutParams(dp(72), dp(26)));

        parent.addView(row);
        return tv;
    }

    private void setProgressUi(ProgressBar pb, TextView pctView, int percent) {
        if (percent < 0) percent = 0;
        if (percent > 100) percent = 100;
        if (pb != null) pb.setProgress(percent);
        if (pctView != null) pctView.setText(percent + "%");
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(Color.WHITE);
        card.setPadding(dp(14), dp(14), dp(14), dp(14));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(10), 0, 0);
        card.setLayoutParams(lp);
        card.setElevation(dp(2));
        return card;
    }

    private TextView makeLogView() {
        TextView tv = new TextView(this);
        tv.setText("");
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextColor(Color.rgb(35, 52, 68));
        tv.setBackgroundColor(Color.rgb(236, 243, 249));
        tv.setPadding(dp(8), dp(8), dp(8), dp(8));
        tv.setLineSpacing(dp(1), 1f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, dp(8), 0, 0);
        tv.setLayoutParams(lp);
        return tv;
    }

    private Button makeFullButton(String text, int bg) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTextColor(Color.WHITE);
        b.setBackgroundColor(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(52));
        lp.setMargins(0, dp(6), 0, dp(6));
        b.setLayoutParams(lp);
        return b;
    }

    private Button makeBuiltInButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setTextColor(Color.rgb(0, 92, 158));
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackgroundColor(Color.rgb(226, 241, 252));
        b.setPadding(dp(6), 0, dp(6), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(50));
        lp.setMargins(0, dp(4), 0, dp(2));
        b.setLayoutParams(lp);
        b.setOnClickListener(listener);
        builtinFirmwareButtons.add(b);
        return b;
    }

    private Button makePresetButton(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTextColor(COL_DARK);
        b.setBackgroundColor(Color.rgb(231, 241, 250));
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setOnClickListener(listener);
        serPresetButtons.add(b);
        return b;
    }

    private void addPresetRow(LinearLayout parent, Button left, Button right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.setMargins(0, dp(2), 0, dp(2));
        row.setLayoutParams(rowLp);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        lp1.setMargins(0, 0, dp(3), 0);
        row.addView(left, lp1);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, dp(44), 1f);
        lp2.setMargins(dp(3), 0, 0, 0);
        row.addView(right, lp2);
        parent.addView(row);
    }

    private void applySerModeUi() {
        if (llTflPresets != null) llTflPresets.setVisibility(serMode == SER_MODE_TFL ? View.VISIBLE : View.GONE);
        if (llAmbientPresets != null) llAmbientPresets.setVisibility(serMode == SER_MODE_AMBIENT ? View.VISIBLE : View.GONE);
        if (cbSerNewline != null) cbSerNewline.setVisibility(serMode == SER_MODE_GENERAL ? View.VISIBLE : View.GONE);
        if (cbSerRepeat != null) cbSerRepeat.setVisibility(serMode == SER_MODE_GENERAL ? View.GONE : View.VISIBLE);
        if (etSerSend != null) {
            if (serMode == SER_MODE_TFL) etSerSend.setHint("输入 tfl JSON，例如 {\"t\":\"tfl\",...}");
            else if (serMode == SER_MODE_AMBIENT) etSerSend.setHint("输入 HEX 帧，例如 A2 00 ...（10或13字节）");
            else etSerSend.setHint("输入要发送的内容（UTF-8）");
        }
        if (tvSerModeTip != null) {
            if (serMode == SER_MODE_TFL) {
                tvSerModeTip.setText("红绿灯模式：写特征 6E400002 发送 JSON；勾选定时重发可保持显示（2 秒无帧会无信号）");
            } else if (serMode == SER_MODE_AMBIENT) {
                tvSerModeTip.setText("氛围灯模式：写特征 885CAA10-...-0002 发送 10/13 字节 HEX 帧，首字节 A2；勾选定时重发可保持效果（2.5 秒无帧转待机）");
            } else {
                tvSerModeTip.setText("通用模式：UTF-8 文本收发，自动识别 NUS / FFE0 / 通用可写通知特征");
            }
        }
        updateButtons();
    }

    private void stopSerialRepeat() {
        if (repeatHandler != null && repeatTask != null) repeatHandler.removeCallbacks(repeatTask);
    }

    private void startSerialRepeatIfNeeded() {
        stopSerialRepeat();
        if (repeatHandler == null || repeatTask == null) return;
        if (serReady && serMode != SER_MODE_GENERAL && lastSerialFrame != null
                && cbSerRepeat != null && cbSerRepeat.isChecked()) {
            repeatHandler.postDelayed(repeatTask, SER_REPEAT_MS);
        }
    }

    private byte[] parseHexBytes(String input) throws Exception {
        String cleaned = input.trim()
                .replace("0x", "").replace("0X", "")
                .replaceAll("[\\s,;:_-]+", "");
        if (cleaned.isEmpty()) throw new Exception("HEX 内容为空");
        if ((cleaned.length() & 1) != 0) throw new Exception("HEX 字符数必须是偶数");
        byte[] out = new byte[cleaned.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(cleaned.charAt(i * 2), 16);
            int lo = Character.digit(cleaned.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) throw new Exception("包含非法 HEX 字符");
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private String bytesToHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < data.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }

    private void applySerialPreset(String payload, boolean hexMode) {
        if (etSerSend != null) etSerSend.setText(payload);
        sendSerialPayload(payload, hexMode, true);
    }

    private void switchTab(boolean otg) {
        switchTab(otg ? 0 : 1);
    }

    private void switchTab(int tab) {
        panelOtg.setVisibility(tab == 0 ? View.VISIBLE : View.GONE);
        panelBle.setVisibility(tab == 1 ? View.VISIBLE : View.GONE);
        if (panelSerial != null) panelSerial.setVisibility(tab == 2 ? View.VISIBLE : View.GONE);
        if (fileCard != null) fileCard.setVisibility(tab == 2 ? View.GONE : View.VISIBLE);
        int gray = Color.rgb(120, 132, 145);
        btnTabOtg.setBackgroundColor(tab == 0 ? COL_BLUE : gray);
        btnTabBle.setBackgroundColor(tab == 1 ? COL_BLUE : gray);
        if (btnTabSerial != null) btnTabSerial.setBackgroundColor(tab == 2 ? COL_BLUE : gray);
        if (tab == 2) startSerialRepeatIfNeeded();
        else stopSerialRepeat();
    }

    private void pickFile() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        startActivityForResult(intent, REQ_FILE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri == null) return;
            tvFile.setText("正在读取固件...");
            updateButtons();
            new Thread(() -> loadFile(uri), "load-firmware").start();
        }
    }

    private void loadFile(Uri uri) {
        String name = "firmware.bin";
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null) name = n;
                }
            }
        } catch (Exception ignored) {}
        try (InputStream in = getContentResolver().openInputStream(uri);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            if (in == null) throw new Exception("无法打开文件");
            byte[] buf = new byte[8192];
            int n;
            int total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > 4 * 1024 * 1024) throw new Exception("文件超过 4MB，不是 ESP32-C3 固件");
                out.write(buf, 0, n);
            }
            byte[] bytes = out.toByteArray();
            if (bytes.length == 0) throw new Exception("文件为空");
            handleLoadedFirmware(name, bytes, false);
        } catch (Exception e) {
            final String err = e.getMessage();
            detectedFwType = FW_UNKNOWN;
            runOnUiThread(() -> {
                tvFile.setText("读取失败：" + err);
                updateButtons();
            });
        }
    }

    private void selectBuiltInFirmware(final String assetName, final String displayName) {
        if (otgBusy || bleBusy || bleScanning || builtinLoading) return;
        builtinLoading = true;
        tvFile.setText("正在载入内置固件：" + displayName + " ...");
        updateButtons();
        new Thread(() -> {
            try (InputStream in = getAssets().open("firmware/" + assetName);
                 ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[8192];
                int n;
                int total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > 4 * 1024 * 1024) throw new Exception("内置文件超过 4MB");
                    out.write(buf, 0, n);
                }
                byte[] bytes = out.toByteArray();
                if (bytes.length == 0) throw new Exception("内置文件为空");
                handleLoadedFirmware(displayName + "（内置）", bytes, true);
            } catch (Exception e) {
                final String err = e.getMessage() == null ? "未知错误" : e.getMessage();
                runOnUiThread(() -> {
                    builtinLoading = false;
                    tvFile.setText("内置固件载入失败：" + err + "\n请检查 assets/firmware/" + assetName);
                    Toast.makeText(MainActivity.this, "内置固件载入失败：" + err, Toast.LENGTH_LONG).show();
                    updateButtons();
                });
            }
        }, "load-builtin-firmware").start();
    }

    private void handleLoadedFirmware(final String name, final byte[] bytes, final boolean builtIn) {
        final int fwType = detectFirmwareType(bytes);
        if (builtIn && fwType != FW_OTG) {
            selectedData = null;
            selectedName = "";
            detectedFwType = FW_UNKNOWN;
            final String err = "内置固件校验失败：" + name + " 不是有效的 OTG 整包，请检查 assets/firmware/ 是否放错文件";
            runOnUiThread(() -> {
                builtinLoading = false;
                tvFile.setText(err);
                Toast.makeText(MainActivity.this, err, Toast.LENGTH_LONG).show();
                updateButtons();
            });
            return;
        }
        selectedData = bytes;
        selectedName = name;
        detectedFwType = fwType;
        final String typeText;
        if (fwType == FW_OTG) typeText = builtIn ? "OTG 转蓝牙整包（USB 烧录，地址 0x0）" : "OTG 合并固件（USB 烧录，地址 0x0）";
        else if (fwType == FW_BLE) typeText = "蓝牙 OTA 固件（app-only）";
        else typeText = "未知固件（可能是普通 app 固件，无法自动判断）";
        final String msg = "已选择：" + name + "  （" + bytes.length + " 字节）\n"
                + (builtIn ? "来源：App 内置\n" : "") + "自动识别：" + typeText;
        runOnUiThread(() -> {
            builtinLoading = false;
            tvFile.setText(msg);
            if (fwType == FW_OTG) {
                switchTab(0);
                etAddress.setText("0x0");
                Toast.makeText(MainActivity.this,
                        builtIn ? "已载入内置固件，切到 OTG 烧录（地址 0x0）" : "识别为 OTG 固件，已自动切换到 OTG 烧录",
                        Toast.LENGTH_SHORT).show();
            } else if (fwType == FW_BLE) {
                switchTab(1);
                Toast.makeText(MainActivity.this, "识别为蓝牙固件，已自动切换到蓝牙 OTA", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(MainActivity.this, "无法自动识别固件类型，请手动选择烧录方式", Toast.LENGTH_LONG).show();
            }
            updateButtons();
        });
    }

    private boolean isValidPartitionTableAt0x8000(byte[] d) {
        if (d == null || d.length < 0x8000 + 32) return false;
        if ((d[0x8000] & 0xFF) != 0xAA || (d[0x8001] & 0xFF) != 0x50) return false;
        int valid = 0;
        for (int i = 0; i < 8; i++) {
            int p = 0x8000 + i * 32;
            if (p + 32 > d.length) break;
            if ((d[p] & 0xFF) != 0xAA || (d[p + 1] & 0xFF) != 0x50) continue;
            int type = d[p + 2] & 0xFF;
            int off = (d[p + 4] & 0xFF) | ((d[p + 5] & 0xFF) << 8) | ((d[p + 6] & 0xFF) << 16) | ((d[p + 7] & 0xFF) << 24);
            int size = (d[p + 8] & 0xFF) | ((d[p + 9] & 0xFF) << 8) | ((d[p + 10] & 0xFF) << 16) | ((d[p + 11] & 0xFF) << 24);
            if (type <= 0x7F && off >= 0x9000 && off <= 0x3F0000 && size > 0 && size <= 0x400000) valid++;
        }
        return valid >= 2;
    }

    private int detectFirmwareType(byte[] d) {
        if (d == null || d.length < 0x20 || (d[0] & 0xFF) != 0xE9) return FW_UNKNOWN;
        // OTG 合并包：0x0 是 bootloader，0x8000 是分区表，0x10000 是 app
        if (d.length > 0x10020 && (d[0x10000] & 0xFF) == 0xE9 && isValidPartitionTableAt0x8000(d)) {
            return FW_OTG;
        }
        // 蓝牙 OTA 包：只有 app 本体（app-only），没有 0x8000 分区表
        if (d.length <= 0x180000) return FW_BLE;
        return FW_UNKNOWN;
    }

    private void updateButtons() {
        boolean hasFile = selectedData != null;
        boolean idle = !otgBusy && !bleBusy && !bleScanning && !builtinLoading;
        if (btnOtgFlash != null) btnOtgFlash.setEnabled(hasFile && !otgBusy && !builtinLoading);
        if (btnBleScan != null) btnBleScan.setEnabled(!bleBusy && !bleScanning && !builtinLoading);
        if (btnBleConnect != null) btnBleConnect.setEnabled(!bleBusy && !bleScanning && !builtinLoading && !bleDeviceAddresses.isEmpty());
        if (btnBleOta != null) btnBleOta.setEnabled(hasFile && bleReady && !bleBusy && !builtinLoading);
        if (btnPickFile != null) btnPickFile.setEnabled(idle);
        for (Button b : builtinFirmwareButtons) if (b != null) b.setEnabled(idle);
        if (btnSerScan != null) btnSerScan.setEnabled(!serScanning);
        if (btnSerConnect != null) btnSerConnect.setEnabled(!serScanning && !serDeviceAddresses.isEmpty());
        if (btnSerSend != null) btnSerSend.setEnabled(serReady);
        for (Button b : serPresetButtons) if (b != null) b.setEnabled(serReady);
        if (cbSerRepeat != null) cbSerRepeat.setEnabled(serReady && serMode != SER_MODE_GENERAL);
    }

    private void startOtgFlash() {
        if (selectedData == null) {
            Toast.makeText(this, "请先选择固件文件", Toast.LENGTH_SHORT).show();
            return;
        }
        String addrText = etAddress.getText().toString().trim();
        int address;
        try {
            address = Integer.decode(addrText);
        } catch (Exception e) {
            Toast.makeText(this, "地址格式不对，例如 0x0 或 0x10000", Toast.LENGTH_SHORT).show();
            return;
        }
        if (address < 0 || address > 0x3F0000) {
            Toast.makeText(this, "地址超出范围", Toast.LENGTH_SHORT).show();
            return;
        }
        otgBusy = true;
        updateButtons();
        setProgressUi(pbOtg, tvOtgPct, 0);
        tvOtgLog.setText("");
        usbFlasher.start(selectedData, address, new UsbEspFlasher.Callback() {
            @Override public void onLog(String message) { appendLog(tvOtgLog, message); }
            @Override public void onProgress(int percent) { setProgressUi(pbOtg, tvOtgPct, percent); }
            @Override public void onDone(boolean success, String message) {
                otgBusy = false;
                appendLog(tvOtgLog, message);
                Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
                updateButtons();
            }
        });
    }

    private void ensureBlePermissionsAndScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, REQ_BLE);
                return;
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_BLE);
                return;
            }
        }
        setProgressUi(pbBle, tvBlePct, 0);
        tvBleLog.setText("");
        bleClient.startScan();
    }

    private void refreshBleDeviceList(boolean showEmptyToast) {
        bleDeviceLabels.clear();
        bleDeviceAddresses.clear();
        boolean onlyOta = cbOnlyOta != null && cbOnlyOta.isChecked();
        for (int i = 0; i < allBleAddresses.size(); i++) {
            boolean isOta = i < allBleOtaHints.size() && Boolean.TRUE.equals(allBleOtaHints.get(i));
            if (!onlyOta || isOta) {
                bleDeviceLabels.add(allBleLabels.get(i) + "  [" + allBleAddresses.get(i) + "]");
                bleDeviceAddresses.add(allBleAddresses.get(i));
            }
        }
        if (bleDeviceAdapter != null) bleDeviceAdapter.notifyDataSetChanged();
        if (spBleDevices != null && !bleDeviceAddresses.isEmpty()) spBleDevices.setSelection(0);
        if (showEmptyToast && onlyOta && bleDeviceAddresses.isEmpty() && !allBleAddresses.isEmpty()) {
            Toast.makeText(this, "当前扫描到的设备里没有检测到带 OTA 服务的设备", Toast.LENGTH_SHORT).show();
        }
        updateButtons();
    }

    private void ensureBlePermissionsAndSerialScan() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT
                }, REQ_SER);
                return;
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_SER);
                return;
            }
        }
        if (tvSerLog != null) tvSerLog.setText("");
        serialClient.startScan();
    }

    private void connectSelectedSerial() {
        if (serDeviceAddresses.isEmpty()) {
            Toast.makeText(this, "请先扫描附近蓝牙设备", Toast.LENGTH_SHORT).show();
            return;
        }
        int pos = spSerDevices.getSelectedItemPosition();
        if (pos < 0 || pos >= serDeviceAddresses.size()) pos = 0;
        serialClient.connectTo(serDeviceAddresses.get(pos));
    }

    private void sendSerialText() {
        String text = etSerSend.getText().toString();
        sendSerialPayload(text, serMode == SER_MODE_AMBIENT, false);
    }

    private void sendSerialPayload(String raw, boolean hexMode, boolean fromPreset) {
        if (!serReady) {
            Toast.makeText(this, "串口未连接或未就绪", Toast.LENGTH_SHORT).show();
            return;
        }
        String text = raw == null ? "" : raw.trim();
        if (text.isEmpty()) {
            Toast.makeText(this, "请输入要发送的内容", Toast.LENGTH_SHORT).show();
            return;
        }

        if (hexMode && serMode == SER_MODE_AMBIENT) {
            byte[] frame;
            try {
                frame = parseHexBytes(text);
            } catch (Exception e) {
                Toast.makeText(this, "HEX 格式错误：" + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            if (frame.length != 10 && frame.length != 13) {
                Toast.makeText(this, "氛围灯帧必须是 10 或 13 字节，当前 " + frame.length + " 字节", Toast.LENGTH_LONG).show();
                return;
            }
            if ((frame[0] & 0xFF) != 0xA2) {
                Toast.makeText(this, "氛围灯帧首字节必须是 A2", Toast.LENGTH_LONG).show();
                return;
            }
            lastSerialFrame = frame;
            String shown = bytesToHex(frame);
            if (etSerSend != null) etSerSend.setText(shown);
            serialClient.sendBytes(frame, "TX(HEX) → " + shown);
            if (cbSerRepeat != null && cbSerRepeat.isChecked()) startSerialRepeatIfNeeded();
            else stopSerialRepeat();
            return;
        }

        if (serMode == SER_MODE_TFL) {
            try {
                JSONObject obj = new JSONObject(text);
                if (!obj.has("tfl") && !obj.has("mode")) {
                    Toast.makeText(this, "JSON 里需要包含 tfl 或 mode 字段", Toast.LENGTH_LONG).show();
                    return;
                }
            } catch (Exception e) {
                Toast.makeText(this, "JSON 格式错误：" + e.getMessage(), Toast.LENGTH_LONG).show();
                return;
            }
            byte[] frame = text.getBytes(StandardCharsets.UTF_8);
            lastSerialFrame = frame;
            serialClient.sendBytes(frame, "TX(JSON) → " + text);
            if (cbSerRepeat != null && cbSerRepeat.isChecked()) startSerialRepeatIfNeeded();
            else stopSerialRepeat();
            return;
        }

        // 通用 UTF-8 文本模式
        if (cbSerNewline != null && cbSerNewline.isChecked()) text += "\r\n";
        serialClient.sendText(text);
        if (etSerSend != null) etSerSend.setText("");
    }

    private void connectSelectedBle() {
        if (bleDeviceAddresses.isEmpty()) {
            Toast.makeText(this, "请先扫描附近蓝牙设备", Toast.LENGTH_SHORT).show();
            return;
        }
        int pos = spBleDevices.getSelectedItemPosition();
        if (pos < 0 || pos >= bleDeviceAddresses.size()) pos = 0;
        String address = bleDeviceAddresses.get(pos);
        setProgressUi(pbBle, tvBlePct, 0);
        bleClient.connectTo(address);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_BLE) {
            boolean ok = grantResults.length > 0;
            for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok) bleClient.startScan();
            else tvBleStatus.setText("缺少蓝牙权限，无法扫描");
        } else if (requestCode == REQ_SER) {
            boolean ok = grantResults.length > 0;
            for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
            if (ok) serialClient.startScan();
            else if (tvSerStatus != null) tvSerStatus.setText("缺少蓝牙权限，无法扫描");
        }
    }

    private void startBleOta() {
        byte[] data = selectedData;
        if (data == null) {
            Toast.makeText(this, "请先选择 APP 固件 app.bin", Toast.LENGTH_SHORT).show();
            return;
        }
        if (data.length > 0x180000) {
            Toast.makeText(this, "固件超过 1.5MB，蓝牙 OTA 只能升级 app.bin", Toast.LENGTH_LONG).show();
            return;
        }
        bleBusy = true;
        setProgressUi(pbBle, tvBlePct, 0);
        tvBleLog.setText("");
        updateButtons();
        bleClient.startOta(data);
    }

    private final BleOtaClient.Listener bleListener = new BleOtaClient.Listener() {
        @Override public void onLog(String message) { appendLog(tvBleLog, message); }
        @Override public void onState(String message) {
            tvBleStatus.setText(message);
            appendLog(tvBleLog, message);
        }
        @Override public void onScanCleared() {
            bleScanning = true;
            allBleLabels.clear();
            allBleAddresses.clear();
            allBleOtaHints.clear();
            refreshBleDeviceList(false);
            bleReady = false;
            updateButtons();
        }
        @Override public void onDeviceFound(String label, String address, boolean otaHint) {
            int idx = allBleAddresses.indexOf(address);
            if (idx >= 0) {
                allBleLabels.set(idx, label);
                allBleOtaHints.set(idx, otaHint);
            } else {
                allBleLabels.add(label);
                allBleAddresses.add(address);
                allBleOtaHints.add(otaHint);
            }
            refreshBleDeviceList(false);
        }
        @Override public void onScanFinished() {
            bleScanning = false;
            refreshBleDeviceList(false);
            updateButtons();
        }
        @Override public void onOtaUnsupported(String message) {
            bleReady = false;
            tvBleStatus.setText(message);
            appendLog(tvBleLog, message);
            Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            updateButtons();
        }
        @Override public void onReady(boolean ready) {
            bleReady = ready;
            updateButtons();
        }
        @Override public void onProgress(int percent) { setProgressUi(pbBle, tvBlePct, percent); }
        @Override public void onDone(boolean success, String message) {
            bleBusy = false;
            appendLog(tvBleLog, message);
            Toast.makeText(MainActivity.this, message, Toast.LENGTH_LONG).show();
            updateButtons();
        }
    };

    private final BleSerialClient.Listener serListener = new BleSerialClient.Listener() {
        @Override public void onLog(String message) { appendLog(tvSerLog, message); }
        @Override public void onState(String message) {
            if (tvSerStatus != null) tvSerStatus.setText(message);
            appendLog(tvSerLog, message);
        }
        @Override public void onScanCleared() {
            stopSerialRepeat();
            lastSerialFrame = null;
            serScanning = true;
            serReady = false;
            serDeviceLabels.clear();
            serDeviceAddresses.clear();
            if (serDeviceAdapter != null) serDeviceAdapter.notifyDataSetChanged();
            updateButtons();
        }
        @Override public void onDeviceFound(String label, String address) {
            String item = label + "  [" + address + "]";
            if (!serDeviceLabels.contains(item)) {
                serDeviceLabels.add(item);
                serDeviceAddresses.add(address);
                if (serDeviceAdapter != null) serDeviceAdapter.notifyDataSetChanged();
                if (spSerDevices != null && spSerDevices.getSelectedItemPosition() < 0) spSerDevices.setSelection(0);
            }
            updateButtons();
        }
        @Override public void onScanFinished() {
            serScanning = false;
            updateButtons();
        }
        @Override public void onConnected(String message) {
            serReady = true;
            if (tvSerStatus != null) tvSerStatus.setText(message);
            appendLog(tvSerLog, message);
            Toast.makeText(MainActivity.this, "串口已连接，可以收发调试", Toast.LENGTH_SHORT).show();
            updateButtons();
            startSerialRepeatIfNeeded();
        }
        @Override public void onReceive(String text) {
            appendLog(tvSerLog, "RX ← " + text.replace("\r", "\\r").replace("\n", "\\n"));
        }
        @Override public void onDisconnected(String message) {
            stopSerialRepeat();
            serReady = false;
            if (tvSerStatus != null) tvSerStatus.setText(message);
            appendLog(tvSerLog, message);
            updateButtons();
        }
    };

    private void appendLog(TextView tv, String line) {
        if (tv == null || line == null) return;
        // 进度已在进度条右侧显示百分比，日志不再刷百分比行
        if (line.startsWith("已发送 ") || line.startsWith("写入进度 ")) return;
        String cur = tv.getText().toString();
        if (cur.length() > 7000) cur = cur.substring(cur.length() - 5000);
        tv.setText(cur.isEmpty() ? line : cur + "\n" + line);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopSerialRepeat();
        if (usbFlasher != null) usbFlasher.close();
        if (bleClient != null) bleClient.close();
        if (serialClient != null) serialClient.close();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}