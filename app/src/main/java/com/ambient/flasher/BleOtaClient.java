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
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class BleOtaClient {
    public interface Listener {
        void onLog(String message);
        void onState(String message);
        void onReady(boolean ready);
        void onProgress(int percent);
        void onDone(boolean success, String message);
    }

    private static final String NAME_PREFIX = "CarDash-Ambient";
    private static final UUID SERVICE_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0001");
    private static final UUID OTA_WRITE_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0004");
    private static final UUID OTA_STATUS_UUID = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0005");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private final Context context;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic writeChar;
    private BluetoothGattCharacteristic statusChar;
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

    public BleOtaClient(Context context, Listener listener) {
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
        connected = false;
        readyNotified = false;
        charsFound = false;
        mtuReady = false;
        notifyReady = false;
        writeChar = null;
        statusChar = null;
        listener.onReady(false);
        try {
            scanner = adapter.getBluetoothLeScanner();
            if (scanner == null) {
                listener.onState("获取 BLE 扫描器失败");
                return;
            }
            scanning = true;
            listener.onState("正在扫描 CarDash-Ambient...");
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            mainHandler.postDelayed(() -> {
                if (scanning) {
                    scanning = false;
                    try { scanner.stopScan(scanCallback); } catch (Exception ignored) {}
                    listener.onState("10秒内未发现设备，确认设备已上电并靠近手机");
                }
            }, 10000);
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
            if (name == null && result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            boolean nameOk = name != null && name.startsWith(NAME_PREFIX);
            boolean serviceOk = false;
            if (result.getScanRecord() != null) {
                List<ParcelUuid> uuids = result.getScanRecord().getServiceUuids();
                if (uuids != null) {
                    for (ParcelUuid pu : uuids) {
                        if (SERVICE_UUID.equals(pu.getUuid())) { serviceOk = true; break; }
                    }
                }
            }
            if (!nameOk && !serviceOk) return;
            if (scanning) {
                scanning = false;
                try { scanner.stopScan(this); } catch (Exception ignored) {}
            }
            final String found = name != null ? name : NAME_PREFIX;
            mainHandler.post(() -> listener.onState("发现 " + found + "，正在连接..."));
            connectDevice(device);
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            mainHandler.post(() -> listener.onState("扫描失败，错误码 " + errorCode));
        }
    };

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
                    g.requestMtu(512);
                    g.discoverServices();
                } catch (SecurityException ignored) {}
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                readyNotified = false;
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
            BluetoothGattService svc = g.getService(SERVICE_UUID);
            if (svc == null) {
                mainHandler.post(() -> listener.onState("未找到氛围灯服务 UUID"));
                return;
            }
            BluetoothGattCharacteristic wc = svc.getCharacteristic(OTA_WRITE_UUID);
            BluetoothGattCharacteristic sc = svc.getCharacteristic(OTA_STATUS_UUID);
            if (wc == null || sc == null) {
                mainHandler.post(() -> listener.onState("设备不支持 BLE OTA，请先烧录带 OTA 的固件（v3.1+）"));
                return;
            }
            writeChar = wc;
            statusChar = sc;
            charsFound = true;
            enableNotify(g, sc);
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
                maybeReady();
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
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
        ackCmd = value[0] & 0xFF;
        ackStatus = value[1] & 0xFF;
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
                listener.onState("已连接，MTU=" + negotiatedMtu + "，可以开始蓝牙 OTA");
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
        if (!connected || !readyNotified || writeChar == null || statusChar == null) {
            listener.onDone(false, "蓝牙尚未连接/就绪，请先扫描连接 CarDash-Ambient");
            return;
        }
        if (otaRunning) return;
        otaRunning = true;
        new Thread(() -> otaThread(firmware), "ble-ota").start();
    }

    private void otaThread(byte[] firmware) {
        try {
            int chunk = Math.max(20, Math.min(400, negotiatedMtu - 3));
            mainHandler.post(() -> {
                listener.onProgress(0);
                listener.onLog("开始 BLE OTA：固件 " + firmware.length + " 字节，MTU="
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
                final int pct = (int) (off * 100L / firmware.length);
                final int sentSeq = seq;
                mainHandler.post(() -> listener.onProgress(pct));
                if (seq % 50 == 0) {
                    mainHandler.post(() -> listener.onLog("已发送 " + sentSeq + " 包 / " + pct + "%"));
                }
                seq++;
            }

            mainHandler.post(() -> listener.onLog("数据发送完毕，等待设备校验固件..."));
            sendAndWait(0x03, new byte[]{0x03});
            mainHandler.post(() -> listener.onProgress(100));
            mainHandler.post(() -> listener.onDone(true, "蓝牙 OTA 成功，设备正在重启"));
        } catch (Exception e) {
            try { sendAbort(); } catch (Exception ignored) {}
            mainHandler.post(() -> listener.onDone(false, "蓝牙 OTA 失败：" + e.getMessage()));
        } finally {
            otaRunning = false;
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
        try {
            boolean ok;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ok = g.writeCharacteristic(ch, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
                        == BluetoothStatusCodes.SUCCESS;
            } else {
                ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                ch.setValue(payload);
                ok = g.writeCharacteristic(ch);
            }
            if (!ok) throw new IOException("GATT 写请求发送失败");
            if (!writeLatch.await(5, TimeUnit.SECONDS)) throw new IOException("等待写入回调超时");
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

    @SuppressWarnings("deprecation")
    private void sendAbort() {
        try {
            BluetoothGatt g = gatt;
            BluetoothGattCharacteristic ch = writeChar;
            if (g == null || ch == null) return;
            byte[] pkt = new byte[]{0x04};
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(ch, pkt, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            } else {
                ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                ch.setValue(pkt);
                g.writeCharacteristic(ch);
            }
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

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }
}
