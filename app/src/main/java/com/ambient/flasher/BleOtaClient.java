package com.ambient.flasher;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.BluetoothStatusCodes;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;

/**
 * 蓝牙 OTA 客户端，兼容三种圆屏蓝牙名称：
 *   1. CarDash-Ambient（氛围灯）：service 885caa10-...0001，写 0004 / 状态通知 0005
 *   2. TflLamp 与 Traffic Light（高德相关固件）：service 6e4f0001-...，控制 6e4f0002-... / 数据 6e4f0003-...
 *
 * 氛围灯协议：01+size(4LE) 开始；02+seq(2LE)+data 数据块；03 结束；04 中止。
 * TflLamp / Traffic Light 协议：01+size(4LE)+crc32(4LE) 开始；数据直接 offset(4LE)+data；
 *                              02 结束；03 中止；两者通过控制特征 notify 应答（81/82/83/84）。
 */
public class BleOtaClient {
    public interface Listener {
        void onLog(String message);
        void onState(String message);
        void onScanCleared();
        void onDeviceFound(String label, String address, boolean otaHint);
        void onScanFinished();
        void onOtaUnsupported(String message);
        void onReady(boolean ready);
        void onProgress(int percent);
        void onDone(boolean success, String message);
    }

    private static final String NAME_PREFIX = "CarDash-Ambient";
    private static final String[] EXTRA_NAMES = {"TflLamp", "Traffic Light"};

    private static final UUID SERVICE_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0001");
    private static final UUID OTA_WRITE_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0004");
    private static final UUID OTA_STATUS_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0005");

    private static final UUID TFL_OTA_SERVICE_UUID = UUID.fromString("6e4f0001-7a2b-4c3d-9e8f-1a2b3c4d5e6f");
    private static final UUID TFL_OTA_CTRL_UUID = UUID.fromString("6e4f0002-7a2b-4c3d-9e8f-1a2b3c4d5e6f");
    private static final UUID TFL_OTA_DATA_UUID = UUID.fromString("6e4f0003-7a2b-4c3d-9e8f-1a2b3c4d5e6f");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int PROTO_NONE = 0;
    private static final int PROTO_AMBIENT = 1;
    private static final int PROTO_TFL = 2;

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private final Map<String, BluetoothDevice> scannedDevices = new LinkedHashMap<>();
    private final Map<String, String> scannedLabels = new LinkedHashMap<>();
    private final Map<String, Boolean> scannedOtaHints = new LinkedHashMap<>();
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic statusChar;
    private BluetoothGattCharacteristic tflCtrlChar;
    private BluetoothGattCharacteristic tflDataChar;
    private volatile int protocol = PROTO_NONE;
    private String connectedLabel = "设备";
    private volatile boolean connected = false;
    private volatile boolean readyNotified = false;
    private volatile boolean charsFound = false;
    private volatile boolean mtuReady = false;
    private volatile boolean notifyReady = false;
    private volatile int negotiatedMtu = 23;
    private volatile boolean otaRunning = false;

    private volatile CountDownLatch writeLatch;
    private volatile CountDownLatch ackLatch;
    private volatile int ackCmd = -1;
    private volatile int ackStatus = -1;
    private volatile int lastWriteStatus = 0;

    public BleOtaClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : null;
    }

    private static boolean matchesName(String n) {
        if (n == null) return false;
        String t = n.trim();
        if (t.startsWith(NAME_PREFIX)) return true;
        for (String dn : EXTRA_NAMES) {
            if (dn.equalsIgnoreCase(t)) return true;
        }
        return false;
    }

    private static String matchNameInRaw(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        if (raw.contains(NAME_PREFIX)) return NAME_PREFIX;
        for (String dn : EXTRA_NAMES) {
            if (raw.contains(dn)) return dn;
        }
        return null;
    }

    private static String protocolLabel(int p) {
        if (p == PROTO_TFL) return "TflLamp / Traffic Light";
        if (p == PROTO_AMBIENT) return "CarDash-Ambient";
        return "未识别";
    }

    public void startScan() {
        if (adapter == null) {
            listener.onState("本机不支持蓝牙 BLE");
            return;
        }
        if (!adapter.isEnabled()) {
            listener.onState("请先打开手机蓝牙");
            return;
        }
        closeGatt();
        connected = false;
        readyNotified = false;
        charsFound = false;
        mtuReady = false;
        notifyReady = false;
        protocol = PROTO_NONE;
        writeChar = null;
        statusChar = null;
        tflCtrlChar = null;
        tflDataChar = null;
        listener.onReady(false);
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                listener.onState("获取 BLE 扫描器失败");
                return;
            }
            scanning = true;
            scannedDevices.clear();
            scannedLabels.clear();
            scannedOtaHints.clear();
            listener.onScanCleared();
            listener.onState("正在扫描附近全部 BLE 设备（约4秒），扫到后请在列表里手动选择要连接的设备...");
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            mainHandler.postDelayed(() -> {
                if (scanning) {
                    scanning = false;
                    try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
                    int n = scannedDevices.size();
                    int otaCount = 0;
                    for (Boolean b : scannedOtaHints.values()) if (Boolean.TRUE.equals(b)) otaCount++;
                    if (n == 0) {
                        listener.onState("未发现附近 BLE 设备，确认设备已上电并靠近手机后重试");
                    } else {
                        listener.onState("扫描完成，发现 " + n + " 个 BLE 设备（其中 " + otaCount + " 个检测到 OTA 服务），请在列表中选择后点“连接所选蓝牙设备”");
                    }
                    listener.onScanFinished();
                }
            }, 4500);
        } catch (SecurityException e) {
            scanning = false;
            listener.onState("缺少蓝牙扫描权限");
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            if (device == null) return;
            String name = null;
            try { name = device.getName(); } catch (SecurityException ignored) {}
            String advName = result.getScanRecord() != null ? result.getScanRecord().getDeviceName() : null;
            String rawAscii = "";
            boolean serviceOk = false;
            if (result.getScanRecord() != null) {
                if (name == null && advName != null) name = advName;
                byte[] raw = result.getScanRecord().getBytes();
                if (raw != null) rawAscii = new String(raw, StandardCharsets.ISO_8859_1);
                List<ParcelUuid> uuids = result.getScanRecord().getServiceUuids();
                if (uuids != null) {
                    for (ParcelUuid pu : uuids) {
                        UUID u = pu.getUuid();
                        if (SERVICE_UUID.equals(u) || TFL_OTA_SERVICE_UUID.equals(u)) {
                            serviceOk = true;
                            break;
                        }
                    }
                }
            }
            boolean nameOk = matchesName(name) || matchesName(advName);
            if (!nameOk) {
                String rawMatch = matchNameInRaw(rawAscii);
                if (rawMatch != null) {
                    nameOk = true;
                    if (name == null || name.trim().isEmpty()) name = rawMatch;
                }
            }
            // 方案2：不再过滤名称，附近所有 BLE 设备都返回；otaHint 仅用于“只显示带 OTA 服务的设备”开关
            final boolean otaHint = nameOk || serviceOk;
            final String addr = device.getAddress();
            if (addr == null) return;
            final String found = name != null && !name.trim().isEmpty() ? name.trim() : "未命名设备";
            String oldLabel = scannedLabels.get(addr);
            if (oldLabel != null) {
                boolean oldOta = Boolean.TRUE.equals(scannedOtaHints.get(addr));
                boolean newOta = oldOta || otaHint;
                String newLabel = ("未命名设备".equals(oldLabel) && !"未命名设备".equals(found)) ? found : oldLabel;
                if (newOta == oldOta && newLabel.equals(oldLabel)) return;
                scannedLabels.put(addr, newLabel);
                scannedOtaHints.put(addr, newOta);
                mainHandler.post(() -> listener.onDeviceFound(newLabel, addr, newOta));
                return;
            }
            scannedDevices.put(addr, device);
            scannedLabels.put(addr, found);
            scannedOtaHints.put(addr, otaHint);
            mainHandler.post(() -> {
                listener.onDeviceFound(found, addr, otaHint);
                if (otaHint) listener.onLog("发现带 OTA 提示的设备：" + found + "（" + addr + "）");
            });
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            mainHandler.post(() -> listener.onState("扫描失败，错误码 " + errorCode));
        }
    };

    public void connectTo(String address) {
        if (adapter == null) {
            listener.onState("本机不支持蓝牙 BLE");
            return;
        }
        if (address == null || address.trim().isEmpty()) {
            listener.onState("请先在列表中选择设备");
            return;
        }
        if (scanning) {
            scanning = false;
            try { if (scanner != null) scanner.stopScan(scanCallback); } catch (Exception ignored) {}
            mainHandler.post(() -> listener.onScanFinished());
        }
        BluetoothDevice device = scannedDevices.get(address);
        if (device == null) {
            try { device = adapter.getRemoteDevice(address); } catch (Exception e) { device = null; }
        }
        if (device == null) {
            listener.onState("设备地址无效，请重新扫描");
            return;
        }
        String label = scannedLabels.get(address);
        connectedLabel = (label != null && !label.isEmpty()) ? label : "圆屏设备";
        closeGatt();
        connected = false;
        readyNotified = false;
        charsFound = false;
        mtuReady = false;
        notifyReady = false;
        protocol = PROTO_NONE;
        writeChar = null;
        statusChar = null;
        tflCtrlChar = null;
        tflDataChar = null;
        listener.onReady(false);
        listener.onState("正在连接 " + connectedLabel + "（" + address + "）...");
        connectDevice(device);
    }

    private void connectDevice(BluetoothDevice device) {
        try {
            gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (SecurityException e) {
            listener.onState("缺少蓝牙连接权限");
        }
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true;
                mainHandler.post(() -> listener.onState("蓝牙已连接，正在协商 MTU 和查找 OTA 服务..."));
                try {
                    // OTA 提速：高连接优先级（Android 用更短连接间隔）+ 最大 MTU
                    g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                    g.requestMtu(517);
                    g.discoverServices();
                } catch (SecurityException ignored) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                readyNotified = false;
                charsFound = false;
                mainHandler.post(() -> listener.onReady(false));
                failLatches();
                if (otaRunning) {
                    mainHandler.post(() -> listener.onDone(false, "蓝牙连接已断开，OTA 中止"));
                } else {
                    mainHandler.post(() -> listener.onState("蓝牙已断开"));
                }
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            negotiatedMtu = (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) ? mtu : 23;
            mtuReady = true;
            maybeReady();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                mainHandler.post(() -> listener.onState("发现服务失败 status=" + status));
                return;
            }
            protocol = PROTO_NONE;
            charsFound = false;
            notifyReady = false;
            writeChar = null;
            statusChar = null;
            tflCtrlChar = null;
            tflDataChar = null;

            // 1) 先尝试旧氛围灯 OTA 服务（CarDash-Ambient）
            BluetoothGattService ambientSvc = g.getService(SERVICE_UUID);
            if (ambientSvc != null) {
                BluetoothGattCharacteristic wc = ambientSvc.getCharacteristic(OTA_WRITE_UUID);
                BluetoothGattCharacteristic sc = ambientSvc.getCharacteristic(OTA_STATUS_UUID);
                if (wc != null && sc != null) {
                    protocol = PROTO_AMBIENT;
                    writeChar = wc;
                    statusChar = sc;
                    charsFound = true;
                    enableNotify(g, sc);
                }
            }

            // 2) 再尝试 TflLamp / Traffic Light 新 OTA 服务
            if (protocol == PROTO_NONE) {
                BluetoothGattService tflSvc = g.getService(TFL_OTA_SERVICE_UUID);
                if (tflSvc != null) {
                    BluetoothGattCharacteristic cc = tflSvc.getCharacteristic(TFL_OTA_CTRL_UUID);
                    BluetoothGattCharacteristic dc = tflSvc.getCharacteristic(TFL_OTA_DATA_UUID);
                    if (cc != null && dc != null) {
                        protocol = PROTO_TFL;
                        tflCtrlChar = cc;
                        tflDataChar = dc;
                        charsFound = true;
                        enableNotify(g, cc);
                    }
                }
            }

            if (protocol == PROTO_NONE) {
                closeGatt();
                mainHandler.post(() -> {
                    listener.onReady(false);
                    listener.onOtaUnsupported("该设备没有 OTA 服务，不支持蓝牙 OTA 烧录");
                });
                return;
            }

            if (!mtuReady) {
                mainHandler.postDelayed(() -> { mtuReady = true; maybeReady(); }, 1200);
            } else {
                maybeReady();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (descriptor != null && CCCD_UUID.equals(descriptor.getUuid())) {
                notifyReady = status == BluetoothGatt.GATT_SUCCESS;
                if (!notifyReady) {
                    mainHandler.post(() -> listener.onState("开启 OTA 通知失败，请重试扫描连接"));
                }
                maybeReady();
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
            lastWriteStatus = status;
            CountDownLatch l = writeLatch;
            if (l != null) l.countDown();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value) {
            handleNotification(value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            handleNotification(ch.getValue());
        }
    };

    private void handleNotification(byte[] value) {
        if (value == null || value.length < 2) return;
        int cmd = value[0] & 0xFF;
        int st = value[1] & 0xFF;
        ackCmd = cmd;
        ackStatus = st;
        if (protocol == PROTO_TFL && cmd == 0x83) {
            long a = value.length >= 6 ? getLe32(value, 2) : 0;
            long b = value.length >= 10 ? getLe32(value, 6) : 0;
            mainHandler.post(() -> listener.onLog("设备 OTA 错误：错误码 " + st + "（已收 " + a + " / " + b + "）"));
        } else if (protocol == PROTO_TFL && cmd == 0x84) {
            mainHandler.post(() -> listener.onLog("设备状态应答：state=" + st));
        }
        CountDownLatch l = ackLatch;
        if (l != null) l.countDown();
    }

    @SuppressWarnings("deprecation")
    private void enableNotify(BluetoothGatt g, BluetoothGattCharacteristic sc) {
        try {
            g.setCharacteristicNotification(sc, true);
            BluetoothGattDescriptor desc = sc.getDescriptor(CCCD_UUID);
            if (desc == null) {
                notifyReady = true;
                maybeReady();
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else {
                desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(desc);
            }
        } catch (SecurityException e) {
            mainHandler.post(() -> listener.onState("开启 OTA 通知失败：无蓝牙权限"));
        }
    }

    private void maybeReady() {
        if (!readyNotified && connected && charsFound && mtuReady && notifyReady) {
            readyNotified = true;
            mainHandler.post(() -> {
                listener.onReady(true);
                listener.onState("已连接 " + connectedLabel + "（" + protocolLabel(protocol) + "），MTU="
                        + negotiatedMtu + "，可以开始蓝牙 OTA");
            });
        }
    }

    public void startOta(byte[] firmware) {
        if (firmware == null || firmware.length < 1024) {
            listener.onDone(false, "请选择有效的 APP 固件（.bin）");
            return;
        }
        if (firmware.length > 0x180000) {
            listener.onDone(false, "APP 固件超过 1.5MB 分区上限，请确认选的是 app.bin 而不是合并固件");
            return;
        }
        boolean ready = connected && readyNotified && charsFound;
        if (ready) {
            if (protocol == PROTO_TFL) ready = (tflCtrlChar != null && tflDataChar != null);
            else if (protocol == PROTO_AMBIENT) ready = (writeChar != null && statusChar != null);
            else ready = false;
        }
        if (!ready) {
            listener.onDone(false, "蓝牙尚未连接/就绪，请先扫描并在列表中选择设备，再点击“连接所选蓝牙设备”");
            return;
        }
        if (otaRunning) return;
        otaRunning = true;
        final int proto = protocol;
        new Thread(() -> {
            if (proto == PROTO_TFL) otaThreadTfl(firmware);
            else otaThreadAmbient(firmware);
        }, "ble-ota").start();
    }

    private void otaThreadAmbient(byte[] firmware) {
        try {
            int chunk = Math.max(20, Math.min(400, negotiatedMtu - 3));
            mainHandler.post(() -> {
                listener.onProgress(0);
                listener.onLog("开始 BLE OTA（CarDash-Ambient）：固件 " + firmware.length + " 字节，MTU="
                        + negotiatedMtu + "，每包 " + chunk + " 字节");
            });
            byte[] start = new byte[5];
            start[0] = 0x01;
            put32(start, 1, firmware.length);
            sendAndWait(0x01, start);

            int seq = 0;
            int off = 0;
            while (off < firmware.length) {
                int len = Math.min(chunk, firmware.length - off);
                byte[] pkt = new byte[3 + len];
                pkt[0] = 0x02;
                pkt[1] = (byte) (seq & 0xFF);
                pkt[2] = (byte) ((seq >> 8) & 0xFF);
                System.arraycopy(firmware, off, pkt, 3, len);
                sendAndWait(0x02, pkt);
                off += len;
                seq++;
                final int pct = (int) (off * 100L / firmware.length);
                mainHandler.post(() -> listener.onProgress(pct));
            }

            mainHandler.post(() -> listener.onLog("数据发送完毕，等待设备校验固件..."));
            sendAndWait(0x03, new byte[]{0x03});
            mainHandler.post(() -> listener.onProgress(100));
            mainHandler.post(() -> listener.onDone(true, "蓝牙 OTA 成功，设备正在重启"));
        } catch (Exception e) {
            try { sendAmbientAbort(); } catch (Exception ignored) {}
            mainHandler.post(() -> listener.onDone(false, "蓝牙 OTA 失败：" + e.getMessage()));
        } finally {
            otaRunning = false;
        }
    }

    private void otaThreadTfl(byte[] firmware) {
        try {
            // Android 单次 writeCharacteristic 的 value 上限是 512 字节（BluetoothGatt.MAX_ATTRIBUTE_LEN），
            // TflLamp 数据包前还有 4 字节 offset，所以单包 payload 最多 508；取 500 留余量。
            int chunk = Math.max(16, Math.min(500, negotiatedMtu - 3 - 4));
            CRC32 crc32 = new CRC32();
            crc32.update(firmware);
            long crcValue = crc32.getValue() & 0xFFFFFFFFL;
            mainHandler.post(() -> {
                listener.onProgress(0);
                listener.onLog("开始 BLE OTA（" + protocolLabel(PROTO_TFL) + "）：固件 " + firmware.length
                        + " 字节，CRC32 " + Long.toHexString(crcValue) + "，MTU=" + negotiatedMtu
                        + "，每包 " + chunk + " 字节");
            });

            byte[] start = new byte[9];
            start[0] = 0x01;
            put32(start, 1, firmware.length);
            put32(start, 5, crcValue);
            sendTflCtrlWaitNotify(start, 0x81);

            int off = 0;
            int packets = 0;
            while (off < firmware.length) {
                int len = Math.min(chunk, firmware.length - off);
                byte[] pkt = new byte[4 + len];
                put32(pkt, 0, off);
                System.arraycopy(firmware, off, pkt, 4, len);
                writeTflDataWait(pkt);
                off += len;
                packets++;
                if ((packets & 7) == 0 || off >= firmware.length) {
                    final int pct = (int) (off * 100L / firmware.length);
                    mainHandler.post(() -> listener.onProgress(pct));
                }
            }

            mainHandler.post(() -> listener.onLog("数据发送完毕，等待设备校验固件..."));
            sendTflCtrlWaitNotify(new byte[]{0x02}, 0x82);
            mainHandler.post(() -> listener.onProgress(100));
            mainHandler.post(() -> listener.onDone(true, "蓝牙 OTA 成功，设备正在重启"));
        } catch (Exception e) {
            try { sendTflAbort(); } catch (Exception ignored) {}
            mainHandler.post(() -> listener.onDone(false, "蓝牙 OTA 失败：" + e.getMessage()));
        } finally {
            otaRunning = false;
        }
    }

    @SuppressWarnings("deprecation")
    private boolean writeCharRaw(BluetoothGattCharacteristic ch, byte[] payload) {
        BluetoothGatt g = gatt;
        if (g == null || ch == null) return false;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                    == BluetoothStatusCodes.SUCCESS;
        } else {
            ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            ch.setValue(payload);
            return g.writeCharacteristic(ch);
        }
    }

    private void sendTflCtrlWaitNotify(byte[] payload, int expectedNotify) throws IOException {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = tflCtrlChar;
        if (g == null || ch == null || !connected) throw new IOException("蓝牙未连接");
        writeLatch = new CountDownLatch(1);
        ackLatch = new CountDownLatch(1);
        ackCmd = -1;
        ackStatus = -1;
        lastWriteStatus = BluetoothGatt.GATT_FAILURE;
        try {
            if (!writeCharRaw(ch, payload)) throw new IOException("控制命令发送失败");
            // 以设备 notify 应答为准：固件处理 END 时会写最后一块 Flash 并准备重启，
            // GATT write 回调可能被拖到 5 秒后才到，不能把“写入回调超时”直接判失败。
            if (!ackLatch.await(20, TimeUnit.SECONDS)) {
                if (expectedNotify == 0x82) {
                    throw new IOException("等待设备校验应答超时；若进度已 100% 且圆屏已重启，则实际已升级成功");
                }
                throw new IOException("等待设备确认超时（期望 0x" + Integer.toHexString(expectedNotify) + "）");
            }
            if (ackCmd != expectedNotify || ackStatus != 0) {
                throw new IOException("设备返回失败：应答=0x" + Integer.toHexString(ackCmd)
                        + " status=" + ackStatus);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("OTA 线程被中断");
        } catch (SecurityException e) {
            throw new IOException("没有蓝牙写入权限");
        }
    }

    @SuppressWarnings("deprecation")
    private boolean writeTflDataRaw(BluetoothGattCharacteristic ch, byte[] payload) {
        BluetoothGatt g = gatt;
        if (g == null || ch == null) return false;
        // OTA 数据走 Write Without Response：省掉每包 ATT 响应往返，速度约可翻倍
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                    == BluetoothStatusCodes.SUCCESS;
        } else {
            ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            ch.setValue(payload);
            return g.writeCharacteristic(ch);
        }
    }

    private void writeTflDataWait(byte[] payload) throws IOException {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = tflDataChar;
        if (g == null || ch == null || !connected) throw new IOException("蓝牙未连接");
        writeLatch = new CountDownLatch(1);
        lastWriteStatus = BluetoothGatt.GATT_FAILURE;
        try {
            if (!writeTflDataRaw(ch, payload)) throw new IOException("蓝牙发送固件数据失败");
            if (!writeLatch.await(5, TimeUnit.SECONDS)) throw new IOException("等待数据写入回调超时");
            if (!connected) throw new IOException("蓝牙连接已断开");
            if (lastWriteStatus != BluetoothGatt.GATT_SUCCESS) {
                throw new IOException("固件数据写入失败（状态 " + lastWriteStatus + "）");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("OTA 线程被中断");
        } catch (SecurityException e) {
            throw new IOException("没有蓝牙写入权限");
        }
    }

    @SuppressWarnings("deprecation")
    private void sendAndWait(int cmd, byte[] payload) throws IOException {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = writeChar;
        if (g == null || ch == null || !connected) throw new IOException("蓝牙未连接");
        writeLatch = new CountDownLatch(1);
        ackLatch = new CountDownLatch(1);
        ackCmd = -1;
        ackStatus = -1;
        lastWriteStatus = BluetoothGatt.GATT_FAILURE;
        try {
            if (!writeCharRaw(ch, payload)) throw new IOException("GATT 写请求发送失败");
            if (!writeLatch.await(5, TimeUnit.SECONDS)) throw new IOException("等待写入回调超时");
            if (lastWriteStatus != BluetoothGatt.GATT_SUCCESS) {
                throw new IOException("蓝牙写入失败（状态 " + lastWriteStatus + "）");
            }
            if (!ackLatch.await(15, TimeUnit.SECONDS)) throw new IOException("等待设备确认超时，cmd=" + cmd);
            if (ackCmd != cmd || ackStatus != 0) {
                throw new IOException("设备返回失败：cmd=" + ackCmd + " status=" + ackStatus);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("OTA 线程被中断");
        } catch (SecurityException e) {
            throw new IOException("没有蓝牙写入权限");
        }
    }

    private void sendAmbientAbort() {
        try {
            BluetoothGattCharacteristic ch = writeChar;
            if (gatt == null || ch == null) return;
            writeCharRaw(ch, new byte[]{0x04});
        } catch (Exception ignored) {}
    }

    private void sendTflAbort() {
        try {
            BluetoothGattCharacteristic ch = tflCtrlChar;
            if (gatt == null || ch == null) return;
            writeCharRaw(ch, new byte[]{0x03});
        } catch (Exception ignored) {}
    }

    private void failLatches() {
        CountDownLatch w = writeLatch;
        CountDownLatch a = ackLatch;
        ackCmd = -1;
        ackStatus = -2;
        if (w != null) w.countDown();
        if (a != null) a.countDown();
    }

    public void close() {
        try {
            if (scanning && scanner != null) {
                scanning = false;
                scanner.stopScan(scanCallback);
            }
        } catch (Exception ignored) {}
        closeGatt();
        failLatches();
    }

    private void closeGatt() {
        connected = false;
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Exception ignored) {}
            try { gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
    }

    private static void put32(byte[] b, int off, long v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static long getLe32(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }
}
