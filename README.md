# 双模烧录器 (dual-flasher-app)

ESP32-C3 手机端烧录工具，Android 原生 Java 实现，无需电脑即可给圆屏/氛围灯模块刷固件。

## 功能

- **USB OTG 烧录**：ESP32-C3 Super Mini 直插手机，支持 ESP32-C3 原生 USB 或 CH340/CP2102；地址可填 `0x0`（合并整包）或 `0x10000`（app-only）
- **BLE 蓝牙 OTA**：扫描附近 BLE 设备，勾选“只显示带 OTA 服务的设备”过滤；连接后自动校验 OTA 服务，支持 CarDash-Ambient / TflLamp / Traffic Light 三种固件
- **固件类型自动识别**：读入 bin 后自动判断 OTG 合并包还是 app-only，并切到对应页面
- 进度条带百分比，日志区分发送与写入进度

## v2.4 变更

- 去掉 App 内置固件（原红绿灯/99 灯/高德三个 OTG 整包按钮），只能选择外部 bin，APK 体积 2.8 MB → 788 KB
- 去掉“串口调试”工作台（第三个 Tab、设备扫描连接、JSON/HEX 预设、定时重发、接收日志），只保留烧录能力

## 编译

```bash
./gradlew assembleDebug
# 产物 app/build/outputs/apk/debug/app-debug.apk
```

需要 JDK 17、Android SDK 34（`local.properties` 里写 `sdk.dir`）。

## BLE OTA 协议

升级协议详见固件仓库文档：

- https://github.com/cyy-max/tfl-lamp-c3/blob/main/docs/BLE_OTA_PROTOCOL.md
- https://github.com/cyy-max/trafficlight-bridge-c3/blob/main/docs/BLE_OTA_PROTOCOL.md
