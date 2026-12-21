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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 蓝牙串口调试客户端：
 * 1) 优先支持项目固件的 NUS 服务 6E400001-B5A3-F393-E0A9-E50E24DCCA9E
 *    写 6E400002 / 通知 6E400005（兼容标准 Nordic TX 6E400003）
 * 2) 兼容 FFE0/FFE1 旧串口服务
 * 3) 其它 BLE 模块自动寻找第一个可写特征和第一个可通知特征
 */
public class BleSerialClient {
    public interface Listener {
        void onLog(String message);
        void onState(String message);
        void onScanCleared();
        void onDeviceFound(String label, String address);
        void onScanFinished();
        void onConnected(String message);
        void onReceive(String text);
        void onDisconnected(String message);
    }

    private static final UUID NUS_SERVICE_UUID = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NUS_RX_UUID = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NUS_TX_STD_UUID = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID NUS_TX_UUID = UUID.fromString("6e400005-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID LEGACY_SERVICE_UUID = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb");
    private static final UUID LEGACY_CHAR_UUID = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb");
    private static final UUID AMBIENT_SERVICE_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0001");
    private static final UUID AMBIENT_WRITE_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0002");
    private static final UUID TFL_OTA_SERVICE_UUID = UUID.fromString("6e4f0001-7a2b-4c3d-9e8f-1a2b3c4d5e6f");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private final Map<String, BluetoothDevice> scannedDevices = new LinkedHashMap<>();
    private final Map<String, String> scannedLabels = new LinkedHashMap<>();

    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic txChar;
    private volatile boolean connected = false;
    private volatile boolean ready = false;
    private volatile boolean mtuReady = false;
    private volatile boolean notifyReady = false;
    private volatile int negotiatedMtu = 23;
    private volatile boolean connectorNotified = false;
    private String charType = "通用 BLE 串口";
    private int writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;

    private volatile CountDownLatch writeLatch;
    private volatile int lastWriteStatus = -1;

    public BleSerialClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        BluetoothManager bm = (BluetoothManager) this.context.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm != null ? bm.getAdapter() : null;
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
        ready = false;
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                listener.onState("获取 BLE 扫描器失败");
                return;
            }
            scanning = true;
            scannedDevices.clear();
            scannedLabels.clear();
            listener.onScanCleared();
            listener.onState("正在扫描附近 BLE 设备（约4秒）...");
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            mainHandler.postDelayed(() -> {
                if (scanning) {
                    scanning = false;
                    try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
                    int n = scannedDevices.size();
                    if (n == 0) listener.onState("未发现 BLE 设备，请靠近设备后重试");
                    else listener.onState("扫描完成，发现 " + n + " 个 BLE 设备，请选择后点击连接");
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
            if ((name == null || name.trim().isEmpty()) && result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            final String addr = device.getAddress();
            if (addr == null) return;
            final String found = name != null && !name.trim().isEmpty() ? name.trim() : "未命名设备";
            String old = scannedLabels.get(addr);
            if (old != null) {
                if ("未命名设备".equals(old) && !"未命名设备".equals(found)) {
                    scannedLabels.put(addr, found);
                    mainHandler.post(() -> listener.onDeviceFound(found, addr));
                }
                return;
            }
            scannedDevices.put(addr, device);
            scannedLabels.put(addr, found);
            mainHandler.post(() -> listener.onDeviceFound(found, addr));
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
            listener.onState("请先扫描并选择串口设备");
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
        closeGatt();
        connected = false;
        ready = false;
        mtuReady = false;
        notifyReady = false;
        connectorNotified = false;
        negotiatedMtu = 23;
        writeChar = null;
        txChar = null;
        listener.onState("正在连接串口设备（" + address + "）...");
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
                mainHandler.post(() -> listener.onState("蓝牙已连接，正在查找串口特征..."));
                try {
                    g.requestMtu(512);
                    g.discoverServices();
                } catch (SecurityException ignored) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                ready = false;
                try { g.close(); } catch (Exception ignored) {}
                if (gatt == g) gatt = null;
                writeChar = null;
                txChar = null;
                mainHandler.post(() -> listener.onDisconnected("串口连接已断开"));
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            negotiatedMtu = (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) ? mtu : 23;
            mtuReady = true;
            maybeConnected();
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failAndClose("发现服务失败 status=" + status + "，该设备可能不支持串口调试");
                return;
            }
            writeChar = null;
            txChar = null;
            charType = "通用 BLE 串口";
            notifyReady = false;

            // 1) 项目固件的 NUS 串口服务
            BluetoothGattService nus = g.getService(NUS_SERVICE_UUID);
            if (nus != null) {
                BluetoothGattCharacteristic rx = nus.getCharacteristic(NUS_RX_UUID);
                if (rx == null) rx = findWritable(nus);
                BluetoothGattCharacteristic tx = nus.getCharacteristic(NUS_TX_UUID);
                if (tx == null) tx = nus.getCharacteristic(NUS_TX_STD_UUID);
                if (tx == null) tx = findNotifiable(nus);
                if (rx != null) {
                    writeChar = rx;
                    txChar = tx;
                    charType = "NUS 串口（6E400001）";
                }
            }

            // 2) 实体氛围灯固件（885CAA10，仅写无通知，用于 10/13 字节 HEX 帧调试）
            if (writeChar == null) {
                BluetoothGattService amb = g.getService(AMBIENT_SERVICE_UUID);
                if (amb != null) {
                    BluetoothGattCharacteristic ch = amb.getCharacteristic(AMBIENT_WRITE_UUID);
                    if (ch == null) ch = findWritable(amb);
                    if (ch != null) {
                        writeChar = ch;
                        txChar = null;
                        charType = "氛围灯 885CAA10（仅发送）";
                    }
                }
            }

            // 3) 旧款 FFE0/FFE1 串口
            if (writeChar == null) {
                BluetoothGattService legacy = g.getService(LEGACY_SERVICE_UUID);
                if (legacy != null) {
                    BluetoothGattCharacteristic ch = legacy.getCharacteristic(LEGACY_CHAR_UUID);
                    if (ch == null) ch = findWritable(legacy);
                    if (ch != null) {
                        writeChar = ch;
                        txChar = isNotifiable(ch) ? ch : findNotifiable(legacy);
                        charType = "FFE0/FFE1 串口";
                    }
                }
            }

            // 4) 通用 BLE 串口模块：自动选择可写/可通知特征（跳过专用 OTA 服务）
            if (writeChar == null) {
                for (BluetoothGattService svc : g.getServices()) {
                    if (TFL_OTA_SERVICE_UUID.equals(svc.getUuid())) continue;
                    if (writeChar == null) writeChar = findWritable(svc);
                    if (txChar == null) txChar = findNotifiable(svc);
                    if (writeChar != null && txChar != null) break;
                }
                if (writeChar != null) charType = "通用 BLE 串口";
            }

            if (writeChar == null) {
                failAndClose("该设备没有可写的串口特征，无法进行串口调试");
                return;
            }
            writeType = (writeChar.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                    ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                    : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;

            if (txChar != null) {
                enableNotify(g, txChar);
            } else {
                notifyReady = true;
            }
            if (!mtuReady) {
                mainHandler.postDelayed(() -> { mtuReady = true; maybeConnected(); }, 1200);
            } else {
                maybeConnected();
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor descriptor, int status) {
            if (descriptor != null && CCCD_UUID.equals(descriptor.getUuid())) {
                notifyReady = true;
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    mainHandler.post(() -> listener.onLog("开启接收通知失败（status=" + status + "），仍可发送数据"));
                }
                maybeConnected();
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
            handleIncoming(value);
        }

        @Override
        @SuppressWarnings("deprecation")
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic ch) {
            handleIncoming(ch.getValue());
        }
    };

    private static boolean isWritable(BluetoothGattCharacteristic c) {
        if (c == null) return false;
        int p = c.getProperties();
        return (p & (BluetoothGattCharacteristic.PROPERTY_WRITE
                | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0;
    }

    private static boolean isNotifiable(BluetoothGattCharacteristic c) {
        if (c == null) return false;
        int p = c.getProperties();
        return (p & (BluetoothGattCharacteristic.PROPERTY_NOTIFY
                | BluetoothGattCharacteristic.PROPERTY_INDICATE)) != 0;
    }

    private static BluetoothGattCharacteristic findWritable(BluetoothGattService svc) {
        if (svc == null) return null;
        for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
            if (isWritable(c)) return c;
        }
        return null;
    }

    private static BluetoothGattCharacteristic findNotifiable(BluetoothGattService svc) {
        if (svc == null) return null;
        for (BluetoothGattCharacteristic c : svc.getCharacteristics()) {
            if (isNotifiable(c)) return c;
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private void enableNotify(BluetoothGatt g, BluetoothGattCharacteristic c) {
        try {
            g.setCharacteristicNotification(c, true);
            BluetoothGattDescriptor desc = c.getDescriptor(CCCD_UUID);
            if (desc == null) {
                notifyReady = true;
                maybeConnected();
                return;
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(desc, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else {
                desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(desc);
            }
        } catch (SecurityException e) {
            mainHandler.post(() -> listener.onLog("开启接收通知缺少权限"));
            notifyReady = true;
            maybeConnected();
        }
    }

    private void maybeConnected() {
        if (!connectorNotified && connected && writeChar != null && mtuReady && notifyReady) {
            connectorNotified = true;
            ready = true;
            final String msg = "串口已就绪：" + charType + "，MTU=" + negotiatedMtu
                    + (txChar != null ? "（支持接收通知）" : "（仅发送，无通知特征）");
            mainHandler.post(() -> listener.onConnected(msg));
        }
    }

    private void handleIncoming(byte[] data) {
        if (data == null || data.length == 0) return;
        String text = new String(data, StandardCharsets.UTF_8);
        mainHandler.post(() -> listener.onReceive(text));
    }

    private void failAndClose(String message) {
        ready = false;
        closeGatt();
        mainHandler.post(() -> listener.onDisconnected(message));
    }

    public void sendText(String text) {
        if (text == null || text.isEmpty()) return;
        String shown = text.replace("\r", "\\r").replace("\n", "\\n");
        sendBytes(text.getBytes(StandardCharsets.UTF_8), "TX → " + shown);
    }

    /**
     * 发送原始字节，用于红绿灯/氛围灯二进制帧。
     * logLine 为 null 时不写 TX 日志（供定时重发使用，避免刷屏）。
     */
    public void sendBytes(byte[] payload, String logLine) {
        final BluetoothGatt g = gatt;
        final BluetoothGattCharacteristic ch = writeChar;
        if (!ready || g == null || ch == null) {
            if (logLine != null) {
                mainHandler.post(() -> listener.onState("串口未连接或未就绪，无法发送"));
            }
            return;
        }
        if (payload == null || payload.length == 0) return;
        final byte[] data = Arrays.copyOf(payload, payload.length);
        final String shown = logLine;
        new Thread(() -> {
            try {
                int chunk = Math.max(20, Math.min(244, negotiatedMtu - 3));
                int off = 0;
                while (off < data.length) {
                    int len = Math.min(chunk, data.length - off);
                    byte[] pkt = Arrays.copyOfRange(data, off, off + len);
                    writeChunk(g, ch, pkt);
                    off += len;
                }
                if (shown != null) mainHandler.post(() -> listener.onLog(shown));
            } catch (Exception e) {
                final String err = e.getMessage() != null ? e.getMessage() : "写入失败";
                if (shown != null) mainHandler.post(() -> listener.onLog("发送失败：" + err));
            }
        }, "ble-serial-tx").start();
    }

    @SuppressWarnings("deprecation")
    private void writeChunk(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] pkt) throws IOException {
        try {
            CountDownLatch latch = new CountDownLatch(1);
            writeLatch = latch;
            lastWriteStatus = -1;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int st = g.writeCharacteristic(ch, pkt, writeType);
                if (st != BluetoothStatusCodes.SUCCESS) {
                    writeLatch = null;
                    throw new IOException("写入返回状态 " + st);
                }
            } else {
                ch.setWriteType(writeType);
                ch.setValue(pkt);
                if (!g.writeCharacteristic(ch)) {
                    writeLatch = null;
                    throw new IOException("写入请求被拒绝");
                }
            }
            boolean ok = latch.await(1800, TimeUnit.MILLISECONDS);
            writeLatch = null;
            if (!ok) throw new IOException("等待写入回调超时");
            if (lastWriteStatus != BluetoothGatt.GATT_SUCCESS) {
                throw new IOException("写入失败 status=" + lastWriteStatus);
            }
            Thread.sleep(15);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("发送被中断");
        } catch (SecurityException e) {
            throw new IOException("缺少蓝牙写入权限");
        }
    }

    public void close() {
        try {
            if (scanning && scanner != null) {
                scanning = false;
                scanner.stopScan(scanCallback);
            }
        } catch (Exception ignored) {}
        closeGatt();
    }

    private void closeGatt() {
        connected = false;
        ready = false;
        if (gatt != null) {
            try { gatt.disconnect(); } catch (Exception ignored) {}
            try { gatt.close(); } catch (Exception ignored) {}
            gatt = null;
        }
    }
}