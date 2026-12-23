package com.ambient.flasher;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/**
 * 纯 Java 的 ESP32-C3 ROM Bootloader 串口烧录实现（USB OTG / 串口转接器）。
 * 采用 SLIP + esptool 串口协议：SYNC -> SPI_ATTACH -> FLASH_BEGIN -> FLASH_DATA -> FLASH_END。
 */
public class UsbEspFlasher {
    public interface Callback {
        void onLog(String message);
        void onProgress(int percent);
        void onDone(boolean success, String message);
    }

    private static final String ACTION_USB_PERMISSION = "com.ambient.flasher.USB_PERMISSION";
    private static final int FLASH_BLOCK_SIZE = 4096;

    private final Context context;
    private final UsbManager usbManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private UsbSerialDriver pendingDriver;
    private byte[] pendingData;
    private int pendingAddress;
    private Callback pendingCallback;
    private boolean receiverRegistered = false;

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent intent) {
            if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
            boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
            UsbSerialDriver driver = pendingDriver;
            byte[] data = pendingData;
            int address = pendingAddress;
            Callback cb = pendingCallback;
            pendingDriver = null;
            pendingData = null;
            pendingCallback = null;
            if (driver == null || data == null || cb == null) return;
            if (!granted) {
                postDone(cb, false, "USB 权限未授予（系统回调 granted=false）");
                return;
            }
            if (usbManager.hasPermission(driver.getDevice())) {
                startThread(driver, data, address, cb);
            } else {
                postDone(cb, false, "系统已允许，但 USB 权限尚未生效，请重新插拔 OTG 线后再试");
            }
        }
    };

    public UsbEspFlasher(Context context) {
        this.context = context.getApplicationContext();
        this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            this.context.registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            this.context.registerReceiver(permissionReceiver, filter);
        }
        receiverRegistered = true;
    }

    public void close() {
        if (receiverRegistered) {
            try { context.unregisterReceiver(permissionReceiver); } catch (Exception ignored) {}
            receiverRegistered = false;
        }
    }

    public void start(byte[] data, int address, Callback callback) {
        if (data == null || data.length == 0) {
            callback.onDone(false, "没有可烧录的固件");
            return;
        }
        if ((address & 0xFFF) != 0) {
            callback.onDone(false, "烧录地址必须按 0x1000 对齐");
            return;
        }
        List<UsbSerialDriver> drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
        if (drivers == null || drivers.isEmpty()) {
            callback.onDone(false, "未发现 USB 串口设备。请用 OTG 线连接 ESP32-C3，或接 CH340/CP2102 转接器");
            return;
        }
        UsbSerialDriver driver = drivers.get(0);
        UsbDevice device = driver.getDevice();
        if (!usbManager.hasPermission(device)) {
            pendingDriver = driver;
            pendingData = data;
            pendingAddress = address;
            pendingCallback = callback;
            callback.onLog("等待 USB 权限，请在弹窗中点“确定”...");
            Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(context.getPackageName());
            PendingIntent pi = PendingIntent.getBroadcast(
                    context, 0, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
            usbManager.requestPermission(device, pi);
            return;
        }
        startThread(driver, data, address, callback);
    }

    private void startThread(UsbSerialDriver driver, byte[] data, int address, Callback callback) {
        Thread t = new Thread(() -> flashThread(driver, data, address, callback), "esp-otg-flash");
        t.start();
    }

    private void postLog(Callback cb, String msg) {
        mainHandler.post(() -> cb.onLog(msg));
    }

    private void postProgress(Callback cb, int p) {
        mainHandler.post(() -> cb.onProgress(p));
    }

    private void postDone(Callback cb, boolean ok, String msg) {
        mainHandler.post(() -> cb.onDone(ok, msg));
    }

    private void doUsbJtagReset(UsbSerialPort port) throws Exception {
        // 与 esptool USBJTAGSerialReset 一致：ESP32-C3 原生 USB Serial/JTAG 由外设解释 RTS/DTR
        port.setRTS(false);
        port.setDTR(false);
        Thread.sleep(100);
        port.setDTR(true);
        port.setRTS(false);
        Thread.sleep(100);
        port.setRTS(true);
        port.setDTR(false);
        port.setRTS(true);
        Thread.sleep(100);
        port.setDTR(false);
        port.setRTS(false);
    }

    private void doClassicReset(UsbSerialPort port) throws Exception {
        port.setDTR(false);
        port.setRTS(true);
        Thread.sleep(100);
        port.setDTR(true);
        port.setRTS(false);
        Thread.sleep(100);
        port.setDTR(false);
    }

    private void drainInput(UsbSerialPort port) {
        try {
            byte[] dump = new byte[256];
            for (int i = 0; i < 8; i++) {
                int n = port.read(dump, 20);
                if (n <= 0) break;
            }
        } catch (Exception ignored) {}
    }

    private void disableWatchdogs(UsbSerialPort port) throws IOException {
        // ESP32-C3 原生 USB Serial/JTAG 下，复位进入 ROM 后看门狗不会自动清除，需按 esptool 的方式关闭/自动喂狗
        writeReg(port, 0x600080A8, 0x50D83AA1, -1, 0); // WDTWPROTECT unlock
        writeReg(port, 0x60008090, 0, -1, 0);          // WDTCONFIG0 = 0
        writeReg(port, 0x600080A8, 0, -1, 0);          // relock
        writeReg(port, 0x600080B0, 0x8F1D312A, -1, 0); // SWD unlock
        int swdConf = readReg(port, 0x600080AC, 3000);
        writeReg(port, 0x600080AC, swdConf | 0x80000000, -1, 0); // enable auto feed
        writeReg(port, 0x600080B0, 0, -1, 0);          // relock
    }

    private void writeReg(UsbSerialPort port, int addr, int value, int mask, int delayUs) throws IOException {
        byte[] d = new byte[16];
        put32(d, 0, addr);
        put32(d, 4, value);
        put32(d, 8, mask);
        put32(d, 12, delayUs);
        command(port, 0x09, d, 0, 3000);
    }

    private int readReg(UsbSerialPort port, int addr, int timeoutMs) throws IOException {
        byte[] d = new byte[4];
        put32(d, 0, addr);
        command(port, 0x0A, d, 0, timeoutMs);
        return lastResponseValue;
    }

    private void flashThread(UsbSerialDriver driver, byte[] data, int address, Callback cb) {
        UsbSerialPort port = null;
        try {
            postLog(cb, "发现 USB 设备：" + safeName(driver.getDevice()));
            UsbDevice device = driver.getDevice();
            List<UsbSerialPort> ports = driver.getPorts();
            if (ports == null || ports.isEmpty()) throw new IOException("设备没有可用串口");
            port = ports.get(0);

            android.hardware.usb.UsbDeviceConnection connection = usbManager.openDevice(device);
            if (connection == null) throw new IOException("无法打开 USB 设备");
            port.open(connection);
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
            boolean usbJtag = device.getVendorId() == 0x303A && device.getProductId() == 0x1001;
            postLog(cb, usbJtag ? "检测到 ESP32 原生 USB Serial/JTAG，使用 USB 专用复位时序" : "使用 USB 转串口经典复位时序");

            postLog(cb, "正在握手 SYNC... 若一直无响应：请按住 BOOT 后按一下 RST/重新上电");
            boolean synced = false;
            byte[] syncPayload = new byte[36];
            syncPayload[0] = 0x07;
            syncPayload[1] = 0x07;
            syncPayload[2] = 0x12;
            syncPayload[3] = 0x20;
            for (int i = 4; i < 36; i++) syncPayload[i] = 0x55;
            for (int attempt = 0; attempt < 10 && !synced; attempt++) {
                try {
                    if (usbJtag) doUsbJtagReset(port); else doClassicReset(port);
                    Thread.sleep(usbJtag ? 300 : 120);
                    drainInput(port);
                    byte[] resp = command(port, 0x08, syncPayload, 0, 600);
                    if (resp == null || resp.length == 0 || resp[0] == 0) synced = true;
                } catch (Exception e) {
                    postLog(cb, "SYNC 重试 " + (attempt + 1) + "/10: " + e.getClass().getSimpleName());
                    try { Thread.sleep(150); } catch (InterruptedException ignored) {}
                }
            }
            if (!synced) throw new IOException("无法进入 ESP32 下载模式，请确认已按住 BOOT 再复位，或检查 TX/RX 接线");

            if (usbJtag) {
                postLog(cb, "握手成功，关闭 RTC/SWD 看门狗...");
                disableWatchdogs(port);
            }
            postLog(cb, "握手成功，配置 SPI Flash...");
            byte[] attach = new byte[8];
            command(port, 0x0D, attach, 0, 3000);
            try {
                byte[] flashParams = new byte[24];
                put32(flashParams, 0, 0);             // flash ID
                put32(flashParams, 4, 4 * 1024 * 1024); // 4MB
                put32(flashParams, 8, 64 * 1024);     // block size
                put32(flashParams, 12, 4 * 1024);     // sector size
                put32(flashParams, 16, 256);          // page size
                put32(flashParams, 20, 0xFFFF);       // status mask
                command(port, 0x0B, flashParams, 0, 3000);
            } catch (IOException e) {
                postLog(cb, "SPI 参数设置被忽略：" + e.getMessage());
            }

            int totalSize = data.length;
            int blockSize = FLASH_BLOCK_SIZE;
            int eraseSize = ((totalSize + blockSize - 1) / blockSize) * blockSize;
            int numBlocks = eraseSize / blockSize;

            postLog(cb, "擦除 Flash 区域：" + eraseSize + " 字节，地址 0x" + Integer.toHexString(address));
            byte[] begin = new byte[20];
            put32(begin, 0, eraseSize);
            put32(begin, 4, numBlocks);
            put32(begin, 8, blockSize);
            put32(begin, 12, address);
            put32(begin, 16, 0); // encrypted_write = false
            command(port, 0x02, begin, 0, 120000);

            postLog(cb, "开始写入，共 " + numBlocks + " 块...");
            byte[] payload = new byte[16 + blockSize];
            for (int seq = 0; seq < numBlocks; seq++) {
                put32(payload, 0, blockSize);
                put32(payload, 4, seq);
                put32(payload, 8, 0);
                put32(payload, 12, 0);
                Arrays.fill(payload, 16, payload.length, (byte) 0xFF);
                int off = seq * blockSize;
                int len = Math.min(blockSize, totalSize - off);
                System.arraycopy(data, off, payload, 16, len);
                int checksum = 0xEF;
                for (int i = 16; i < payload.length; i++) {
                    checksum ^= (payload[i] & 0xFF);
                }
                command(port, 0x03, payload, checksum, 12000);
                int pct = (int) ((seq + 1L) * 100L / numBlocks);
                postProgress(cb, pct);
            }

            postLog(cb, "写入完成，发送重启命令...");
            try {
                byte[] end = new byte[4];
                command(port, 0x04, end, 0, 2500);
            } catch (IOException e) {
                // 设备重启时可能来不及回包，数据已写完时视为成功
                postLog(cb, "设备已重启（未收到结束回包）");
            }
            postProgress(cb, 100);
            postDone(cb, true, "OTG 烧录成功，设备正在重启");
        } catch (Exception e) {
            postDone(cb, false, "OTG 烧录失败：" + e.getMessage());
        } finally {
            if (port != null) {
                try { port.close(); } catch (Exception ignored) {}
            }
        }
    }

    private String safeName(UsbDevice d) {
        if (d == null) return "USB";
        String n = d.getProductName();
        if (n == null || n.isEmpty()) n = d.getDeviceName();
        return n + " (" + String.format("%04X:%04X", d.getVendorId(), d.getProductId()) + ")";
    }

    // -------------------------------------------------------------------------
    // esptool SLIP 协议
    // -------------------------------------------------------------------------

    private byte[] rxBuf = new byte[256];
    private int rxPos = 0;
    private int rxLen = 0;
    private int lastResponseValue = 0;

    private int readByte(UsbSerialPort port, int timeoutMs) throws IOException {
        if (rxPos < rxLen) return rxBuf[rxPos++] & 0xFF;
        rxPos = 0;
        rxLen = 0;
        int n = port.read(rxBuf, timeoutMs);
        if (n <= 0) return -1;
        rxLen = n;
        rxPos = 1;
        return rxBuf[0] & 0xFF;
    }

    private byte[] readSlipPacket(UsbSerialPort port, int timeoutMs) throws IOException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        boolean inPacket = false;
        while (System.currentTimeMillis() < deadline) {
            int b = readByte(port, 40);
            if (b < 0) continue;
            if (b == 0xC0) {
                if (!inPacket) {
                    inPacket = true;
                    raw.reset();
                    continue;
                }
                if (raw.size() == 0) continue;
                byte[] enc = raw.toByteArray();
                ByteArrayOutputStream dec = new ByteArrayOutputStream(enc.length);
                boolean esc = false;
                for (byte x : enc) {
                    int v = x & 0xFF;
                    if (esc) {
                        if (v == 0xDC) dec.write(0xC0);
                        else if (v == 0xDD) dec.write(0xDB);
                        else dec.write(v);
                        esc = false;
                    } else if (v == 0xDB) {
                        esc = true;
                    } else {
                        dec.write(v);
                    }
                }
                return dec.toByteArray();
            }
            if (inPacket) raw.write(b);
        }
        return null;
    }

    private byte[] command(UsbSerialPort port, int cmd, byte[] data, int checksum, int timeoutMs) throws IOException {
        int size = (data == null) ? 0 : data.length;
        byte[] pkt = new byte[8 + size];
        pkt[0] = 0x00;
        pkt[1] = (byte) cmd;
        pkt[2] = (byte) (size & 0xFF);
        pkt[3] = (byte) ((size >> 8) & 0xFF);
        pkt[4] = (byte) (checksum & 0xFF);
        pkt[5] = (byte) ((checksum >> 8) & 0xFF);
        pkt[6] = 0;
        pkt[7] = 0;
        if (data != null && size > 0) System.arraycopy(data, 0, pkt, 8, size);

        byte[] encoded = slipEncode(pkt);
        port.write(encoded, 3000);

        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            int remain = (int) Math.max(30, deadline - System.currentTimeMillis());
            byte[] resp = readSlipPacket(port, Math.min(remain, 120));
            if (resp == null || resp.length < 8) continue;
            int dir = resp[0] & 0xFF;
            if (dir != 0x01) continue;
            int rcmd = resp[1] & 0xFF;
            if (rcmd != cmd) continue;
            int rsize = (resp[2] & 0xFF) | ((resp[3] & 0xFF) << 8);
            lastResponseValue = (resp[4] & 0xFF) | ((resp[5] & 0xFF) << 8) | ((resp[6] & 0xFF) << 16) | ((resp[7] & 0xFF) << 24);
            if (resp.length < 8 + rsize) continue;
            byte[] payload = Arrays.copyOfRange(resp, 8, 8 + rsize);
            if (payload.length >= 2 && payload[0] != 0) {
                throw new IOException("命令 0x" + Integer.toHexString(cmd) + " 失败：status="
                        + (payload[0] & 0xFF) + " error=" + (payload[1] & 0xFF));
            }
            if (payload.length == 1 && payload[0] != 0) {
                throw new IOException("命令 0x" + Integer.toHexString(cmd) + " 返回错误 status=" + (payload[0] & 0xFF));
            }
            return payload;
        }
        throw new IOException("等待命令 0x" + Integer.toHexString(cmd) + " 响应超时");
    }

    private byte[] slipEncode(byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(data.length + 16);
        out.write(0xC0);
        for (byte x : data) {
            int v = x & 0xFF;
            if (v == 0xC0) {
                out.write(0xDB);
                out.write(0xDC);
            } else if (v == 0xDB) {
                out.write(0xDB);
                out.write(0xDD);
            } else {
                out.write(v);
            }
        }
        out.write(0xC0);
        return out.toByteArray();
    }

    private static void put32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >> 8) & 0xFF);
        b[off + 2] = (byte) ((v >> 16) & 0xFF);
        b[off + 3] = (byte) ((v >> 24) & 0xFF);
    }
}