# Android TV Box 深度 OEM 经验手册

> 来源：将 B862AV3.2-M（MStar c2p / Android 9 / kernel 4.9.169+ aarch64）改造成 Apple TV 风格体验的实战项目。
> 适用于以后在其他电视盒子/投影/车机上做类似深度 OEM：自研系统设置替换原厂设置、驱动适配、去运营商、投屏、开机自启、特权权限等。
> 机型相关数值（uid、包名、分区、驱动、rc 路径）每次都先用第 1 节命令重新探测，不要直接照搬。

---

## 0. 相关产物索引

| 路径 | 内容 |
|---|---|
| `apple-tv-settings/` | 可直接复用的纯 Java Canvas 系统设置 App 模板（无 Gradle，`./build.sh` 一键构建） |
| `airplay-receiver/` | tvOS 深色中文 UI 的 AirPlay 2 接收器（fork 自 GPLv3 `jqssun/android-airplay-server` v0.0.36，复用 UxPlay 引擎与预编译 `armeabi-v7a` `.so`；`./build_apk.sh` 构建，产物 `TvBoxAirPlayReceiver.apk`） |
| `apple-tv-settings/src/com/tvbox/appletvsettings/MainActivity.java` | 所有设置逻辑、权限、数据读取、WiFi 连接流程、Intent 路由 |
| `apple-tv-settings/src/com/tvbox/appletvsettings/SettingsView.java` | tvOS 风格自绘 UI、焦点动画、圆角卡片、自研密码键盘 |
| `apple-tv-settings/src/com/tvbox/appletvsettings/DlnaServer.java` | 纯 Java UPnP/DLNA MediaRenderer（SSDP + HTTP + SOAP） |
| `apple-tv-settings/src/com/tvbox/appletvsettings/CastPlayerActivity.java` | DLNA 音乐/视频/图片全屏播放界面 |
| `apple-tv-settings/src/com/tvbox/appletvsettings/CastService.java` | DLNA 前台保活服务 |
| `apple-tv-settings/src/com/tvbox/appletvsettings/BootReceiver.java` | 开机启动广播接收器 |
| `apple-tv-settings/AndroidManifest.xml` | 权限声明、默认设置 Intent 路由、组件声明 |
| `apple-tv-settings/privapp-permissions-com.tvbox.appletvsettings.xml` | 特权应用白名单（`signature\|privileged` 权限） |
| `apple-tv-settings/tvbox-assign-permissions.xml` | 按 uid 授予 `signature` 级权限（如 `NETWORK_SETTINGS`） |
| `rtl8192cu-fix/` | RTL8192CU 驱动修复后的 `8192cu.ko`、原始备份、源码补丁与说明 |
| `docs/reference/` | 本项目在设备上使用的参考脚本与配置：`cast_boot.{sh,rc}`、`wifi_keep_req.{sh,rc}`、`wifi_list.conf`、`wifi.cfg` |

> 注意：设备上的 `/tmp/rtlwork`（内核源码、交叉编译 wrapper、驱动源码 `lwfinger/`）是临时目录，Mac 重启后可能被清掉；关键产物已复制到工作区。

---

## 1. 环境、工具与基本守则

### 1.1 本机（macOS）工具路径

```bash
ADB=/Users/simon/Library/Android/sdk/platform-tools/adb
BT=/Users/simon/Library/Android/sdk/build-tools/37.0.0
AJ=/Users/simon/Library/Android/sdk/platforms/android-36/android.jar
```

- 设备 ADB 地址随 DHCP 和接口变化（本项目遇到过 `192.168.2.119:5555` 无线、`192.168.2.114:5555` 有线）。**操作前必须确认机型**：

```bash
$ADB connect 192.168.2.114:5555
$ADB -s 192.168.2.114:5555 shell getprop ro.product.model   # 必须是目标机型，如 B862AV3.2-M
```

> 踩过的坑：同一局域网还有 `192.168.2.110:5555` 的另一台 `LB2204`，误操作会动到别的设备。

### 1.2 新机型开局侦察命令

```bash
S=192.168.2.114:5555
$ADB -s $S shell '
  getprop ro.product.model; getprop ro.build.fingerprint; uname -a; cat /proc/version
  getenforce; mount | grep -E " / | /system | /vendor | /data "
  id; which su; ls -l /system/xbin/su /system/bin/su 2>/dev/null
  pm list packages | sort | wc -l; pm list packages | sort
  cmd package resolve-activity --brief -a android.settings.SETTINGS
  dumpsys package com.android.settings | grep -E "userId=|enabled=" | head
  ip addr; getprop | grep -iE "wifi|wlan|bluetooth"
  ls /vendor/lib/modules /vendor/etc/init /vendor/etc/init/hw 2>/dev/null
'
```

同时把完整包列表、`/system/app`、`/system/priv-app`、`/vendor/etc/init`、`/system/etc/init` 清单保存到本地留档。

### 1.3 安全与持久化铁律

1. **先备份再删除**：APK、rc、脚本、配置都先复制到 `/data/local/<project>_backup/`，并在本地工作区保留一份。
2. **`/system`、`/vendor` 默认只读**，每次修改前：
   ```bash
   $ADB -s $S shell 'mount -o remount,rw /; mount -o remount,rw /vendor'
   ```
   重启后自动恢复只读，属于正常现象。
3. **最大的坑：只读分区上 `adb push` 仍可能显示 `1 file pushed` 但实际没写入！**
   每次 push 后必须校验：
   ```bash
   md5 -q local.apk
   $ADB -s $S shell 'sync; md5sum /system/priv-app/.../App.apk; ls -la /system/priv-app/.../App.apk'
   ```
   本项目曾因此连续测试了旧驱动，浪费多轮排查。
4. 修改系统文件后：
   ```bash
   $ADB -s $S shell 'chmod 644 <file>; chown root:root <file>; sync; reboot'
   ```
   等 50–60 秒再 `adb connect`，检查 `/proc/uptime` 确认真的重启过。
5. **测试 WiFi 时一定保留有线 ADB 作为生命线**（有线与无线同时在线也能工作，见 4.4）。
6. 设备 adb shell 是 uid 0（root），但 `/system/xbin/su` 是 toybox su，会拒绝普通 App 调用（`su: not allowed`）。App 不要依赖 su，改用特权系统权限或 root init 服务。
7. 杀进程/重启前注意：`am force-stop com.tvbox.appletvsettings` 会连 DLNA 前台服务一起杀掉；测试时用返回键退出 Activity 即可，服务还在。
8. 不要乱禁厂商设置入口（如 `com.mstar.stbsetting`），确认默认设置解析、恢复出厂等仍可用后再动。

---

## 2. 自研系统设置 App（tvOS / Apple TV 风格）

### 2.1 架构与设计要点

- **零 Gradle，纯 Java + Canvas 自绘**：
  - `MainActivity`：状态、数据加载、焦点/滚动索引、按键处理、`exec` 线程池做耗时操作、`ui` Handler 回主线程刷新、overlay（确认框/选项/消息/键盘）、`root()` 在本 App uid 下执行 `/system/bin/sh -c`。
  - `SettingsView`：继承 `View`，全屏 `onDraw`，所有 UI 无 Android 控件（除了根 View）。深蓝渐变背景 + 左侧分类栏图标 + 右侧圆角分组卡片 + 焦点高亮/平滑滚动/旋转动画 + 自绘密码键盘。
  - `Models`：`Category / Group / Row`，行类型 `ROW_TOGGLE / ROW_ACTION / ROW_NAV / ROW_SLIDER / ROW_WIFI / ROW_APP`。
- **九个分类**：网络、蓝牙与配件、推送与投屏、显示与声音、通用、应用、存储、安全与隐私、系统。
- **遥控器全功能 D-pad**：`KEYCODE_DPAD_UP/DOWN/LEFT/RIGHT/CENTER/ENTER/BACK`；左右切分类、上下移行、中心激活；overlay 内单独按键逻辑；自研键盘支持大写、符号、空格、删除、取消、连接。
- **真实功能而非 UI 空壳**：
  - 网络：`WifiManager` 扫描/连接/忽略、IP/网关/DNS/MAC、有线状态。
  - 蓝牙：`BluetoothAdapter` 开关/扫描/已配对 + USB 设备 sysfs 列表。
  - 显示声音：`wm size`、屏幕休眠、`AudioManager` 音量/静音。
  - 通用：设备型号/内核/序列号/运行时间、时区/24h/自动时间。
  - 应用：PackageManager 枚举/图标/大小，打开、强停、停用/启用、卸载。
  - 存储：`StatFs`、清理缓存。
  - 安全与隐私：未知来源、SELinux、ADB、运营商清理列表。
  - 系统：休眠、重启、关机、返回桌面、截屏。

### 2.2 构建流程（手工工具链）

`apple-tv-settings/build.sh`：

1. `javac -source 8 -target 8` 编译辅助类（如果还保留 `ConnectTool`）→ `d8` → `assets/connect.dex`
2. `aapt2 compile --dir res -o build/res.zip`
3. `aapt2 link -o build/base.apk -I android.jar --manifest AndroidManifest.xml -A assets --java build/gen build/res.zip`
4. `javac -source 8 -target 8 -cp android.jar -d build/classes @sources.txt`
5. `d8 --lib android.jar --min-api 28 --output build/dex @classes.txt`
6. Python `zipfile` 把 `classes.dex` 塞进 `base.apk`
7. `zipalign -p 4` → `apksigner sign --v1 --v2`（密钥 `keystore.jks`，口令 `android`）
8. 输出 `build/settings.apk`（本项目约 93KB）

**构建脚本坑**：原 `build.sh` 用 `javac ... 2>&1 | grep -v '警告\|warning' || true`，`javac` 失败时也可能打印 `BUILT` 并产出异常小 APK。每次构建后必须检查：
```bash
ls -lh build/settings.apk     # 正常约 90–95KB
```
最好改成先写日志、检查 `javac` 退出码再继续。

### 2.3 安装为系统特权应用

```bash
$ADB -s $S shell 'mount -o remount,rw /'
$ADB -s $S push build/settings.apk /system/priv-app/TvBoxSettings/TvBoxSettings.apk
$ADB -s $S push privapp-permissions-com.tvbox.appletvsettings.xml \
  /system/etc/permissions/privapp-permissions-com.tvbox.appletvsettings.xml
$ADB -s $S push tvbox-assign-permissions.xml \
  /system/etc/permissions/tvbox-assign-permissions.xml
$ADB -s $S shell '
  chmod 644 /system/priv-app/TvBoxSettings/TvBoxSettings.apk \
    /system/etc/permissions/privapp-permissions-com.tvbox.appletvsettings.xml \
    /system/etc/permissions/tvbox-assign-permissions.xml
  chown root:root /system/priv-app/TvBoxSettings/TvBoxSettings.apk \
    /system/etc/permissions/privapp-permissions-com.tvbox.appletvsettings.xml \
    /system/etc/permissions/tvbox-assign-permissions.xml
  sync; reboot
'
```

### 2.4 替换为默认系统设置

1. 停用原设置主界面：
   ```bash
   $ADB -s $S shell 'pm disable --user 0 com.android.settings/com.android.settings.SettingsMain'
   ```
   （新机型先用 `dumpsys package com.android.settings | grep -i activity` 或 `cmd package resolve-activity --brief -a android.settings.SETTINGS` 确认主 Activity 名。）
2. 新 App 的 `MainActivity` 声明高优先级 intent-filter（`priority=1000`）：
   `android.settings.SETTINGS`、`WIFI_SETTINGS`、`WIRELESS_SETTINGS`、`BLUETOOTH_SETTINGS`、`DISPLAY_SETTINGS`、`SOUND_SETTINGS`、`DEVICE_INFO_SETTINGS`、`DATE_SETTINGS`、`LOCALE_SETTINGS`、`APPLICATION_SETTINGS`、`INTERNAL_STORAGE_SETTINGS`、`SECURITY_SETTINGS` 等，并在 `applyIntentCategory()` 路由到对应分类。
3. 验证：
   ```bash
   $ADB -s $S shell 'cmd package resolve-activity --brief -a android.settings.SETTINGS'
   # 期望输出：com.tvbox.appletvsettings/.MainActivity
   ```
4. 测试按键：`am start -a android.settings.SETTINGS` 后截图确认。

### 2.5 App 内的“伪 root”能力

`root(cmd)` 实际只是 `new ProcessBuilder("/system/bin/sh", "-c", cmd)`，运行身份是 App 自己的 uid（本项目 u0_a11 = 10011）。之所以能做 `wm size`、`pm`、`svc wifi`、`settings`、截屏、重启、关机，全靠特权权限（见第 3 节）。换机型后要逐项实测，不能假设命令都支持。

---

## 3. Android 9 特权权限体系（核心经验）

### 3.1 三种权限来源

| 权限类型 | 获取方式 | 例子 |
|---|---|---|
| normal / dangerous | `pm grant <pkg> <perm>` + `appops set`，或在系统镜像中预置授权 | `ACCESS_FINE_LOCATION`、`CHANGE_WIFI_STATE` |
| `signature\|privileged` | 应用放 `/system/priv-app`，并在 `/system/etc/permissions/privapp-permissions-<pkg>.xml` 白名单中声明 | `WRITE_SECURE_SETTINGS`、`DEVICE_POWER`、`REBOOT`、`CHANGE_COMPONENT_ENABLED_STATE`、`FORCE_STOP_PACKAGES`、`DELETE_PACKAGES`、`CLEAR_APP_CACHE`、`DUMP`、`READ_FRAME_BUFFER`、`INJECT_EVENTS`、`SET_TIME_ZONE`、`OVERRIDE_WIFI_CONFIG` |
| `signature`（仅平台签名） | **privapp 白名单无效**。方法 A：用 `<assign-permission name="..." uid="<appUid>"/>` 放进 `/system/etc/permissions/任意名称.xml`（SystemConfig 会读目录下所有 XML）。方法 B：用平台私钥签名 APK。方法 C：root 服务代做。 | 本项目 ROM 上的 `NETWORK_SETTINGS`（`prot=signature`） |

### 3.2 assign-permission 按 uid 授权

检查权限定义：
```bash
$ADB -s $S shell 'dumpsys package | grep -A 3 "Permission \[android.permission.NETWORK_SETTINGS\]"'
# 输出 prot=signature → 只能 assign-permission 或平台签名
```

查看 App uid：
```bash
$ADB -s $S shell 'dumpsys package com.tvbox.appletvsettings | grep -E "userId=|appId="'
# 本项目：userId=10011
```

`/system/etc/permissions/tvbox-assign-permissions.xml`：
```xml
<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <assign-permission name="android.permission.NETWORK_SETTINGS" uid="10011" />
</permissions>
```

同时 manifest 里要有 `<uses-permission android:name="android.permission.NETWORK_SETTINGS" />`，重启后验证：
```bash
$ADB -s $S shell 'dumpsys package com.tvbox.appletvsettings | grep -E "NETWORK_SETTINGS|OVERRIDE_WIFI_CONFIG"'
# 期望：granted=true
```
> **注意**：`uid="10011"` 与新机型/恢复出厂后的应用安装顺序有关，换机型必须重新查 uid；如果系统是多用户或后续装了新包导致 appId 变化，需要同步改 XML。

### 3.3 为什么 `OVERRIDE_WIFI_CONFIG` 不够

Android 9（Pie）`WifiConfigManager.canModifyNetwork(config, uid)` 的实际逻辑（AOSP `pie-release`）：

```java
if (uid == Process.SYSTEM_UID) return true;
if (isUidDeviceOwner) return true;
boolean isCreator = (config.creatorUid == uid);
...
if (!isConfigEligibleForLockdown) {
    return isCreator || mWifiPermissionsUtil.checkNetworkSettingsPermission(uid);
}
```

`checkNetworkSettingsPermission(uid)` 检查的是 `android.permission.NETWORK_SETTINGS`。所以：
- 修改/更新已保存网络（例如系统 `cuid=1000` 创建的配置）→ 必须有 `NETWORK_SETTINGS`（或平台签名/系统 uid/改配置 creatorUid，后者不现实）。
- 只授 `OVERRIDE_WIFI_CONFIG` 不会通过这个检查。

### 3.4 权限相关踩坑速记

- 日志大量 `W AppOps: at com.android.server.wifi.WifiServiceImpl.enforceChangePermission(...)` 是警告，只要 appops `CHANGE_WIFI_STATE: allow`、`WIFI_SCAN: allow` 且功能正常可忽略。
- `pm grant` Android 9 的运行时权限（FINE/COARSE_LOCATION）后仍要保证 `settings get secure location_mode` = 3（打开定位），否则扫描结果为空。
- `dumpsys package` 的 `runtime permissions:` 可能看起来为空，但 `dumpsys package pkg | grep -E 'LOCATION|CHANGE_WIFI'` 里能看到 `granted=true`，以那个为准。
- SELinux 在本机是 Disabled，所以 `app_process`、文件权限等不受 SELinux 限制；其他机型若 Enforcing，需要额外适配 sepolicy，不能照搬。

---

## 4. WiFi 全链路经验

### 4.1 USB WiFi 驱动适配（以 RTL8192CU 0bda:8178 为例）

1. 拿到设备内核版本（`uname -r` 是 `4.9.169+` 但模块 vermagic 需精确匹配）、架构（aarch64 kernel / 用户态有 32 位 app_process）、`/proc/kallsyms` 或 boot 分区导出符号 CRC。
2. 从源码（lwfinger/rtl8192cu）适配：
   - 生成与设备内核一致的 `Module.symvers`（从 boot 镜像提取导出符号 CRC 生成 `__versions`）。
   - 修复 ABI：`CONFIG_WIRELESS_EXT`、`CONFIG_THREAD_INFO_IN_TASK`、`cfg80211_get_bss()` 新参数等。
3. 构建环境（本项目曾在 `/tmp/rtlwork`）：
   - wrapper `aarch64-linux-gnu-gcc` → `clang --target=aarch64-linux-gnu`（去掉 `-no-integrated-as`、`-fconserve-stack`）
   - `aarch64-linux-gnu-ld` → `zig ld.lld -m aarch64linux`
   - 内核树 `/tmp/rtlwork/linux-4.9.169`（`.config` 为设备配置，已 `modules_prepare`，`Module.symvers` 已含 `cfg80211` 导出符号 CRC）
   - 编译命令（在 lwfinger 源码目录）：
   ```bash
   make ARCH=arm64 CROSS_COMPILE=/tmp/rtlwork/bin/aarch64-linux-gnu- \
     KSRC=/tmp/rtlwork/linux-4.9.169 \
     USER_EXTRA_CFLAGS="-fno-builtin-memcmp -fno-builtin-bcmp -DCONFIG_IOCTL_CFG80211 -DCONFIG_CONCURRENT_MODE -Wno-strict-prototypes" \
     KBUILD_MODPOST_WARN=1
   ```
   - `-fno-builtin-memcmp -fno-builtin-bcmp` 必须带，否则 clang 会把 `_rtw_memcmp` 降级成 `bcmp` 调用，而内核不导出 bcmp（modpost 报 `WARNING: "bcmp" undefined!`，insmod 失败）。
   - 检查：`xcrun nm -u rtl8192cu.ko | grep -E 'bcmp|cfg80211_disconnected'`；`strings rtl8192cu.ko | grep vermagic`。
   - 若新增引用了 `cfg80211.ko` 导出符号，确认内核树 `Module.symvers` 里的 CRC 与设备上 `cfg80211.ko` 一致（本项目 `cfg80211_disconnected` CRC `0xd40c6211` 可用）。
4. 持久化：
   - 放入 `/vendor/lib/modules/8192cu.ko`（remount rw + md5 校验）。
   - 在 `/vendor/etc/wifi/wifi_list.conf` 和 `/vendor/etc/wifi/wifi.cfg` 增加该芯片条目的 `idVendor`/`idProduct`，让开机 `wifi_boot` 自动识别并 `insmod`（本项目 `RTL8192CU` 对应 `0bda:8178` / `0x8176`）。
   - 原厂文件备份到 `/data/local/carrier_backup/etc` 与 `.bak`。
   - 验证：`lsmod | grep -E '8192|cfg80211'`、`ip link show wlan0`、`dmesg | grep -E 'rtl8192|wlan0'`。

### 4.2 关键 Bug：WiFi 断开/关闭后再也连不上

**现象**：开机 WiFi 正常连接；一旦在设置里关 WiFi 再开，或路由器断开，扫描正常但 wpa_supplicant 反复打印：
```
wlan0: Trying to associate with xx:xx...
wlan0: Association request to the driver failed
wlan0: CTRL-EVENT-SSID-TEMP-DISABLED ... reason=CONN_FAILED
```
`iw dev wlan0 connect <ssid>` 返回 `Operation already in progress (-114 = EALREADY)`，且根本没进驱动的 `cfg80211_rtw_connect()`（驱动 printk 不出现）。

**根因**：`lwfinger/rtl8192cu` 是 Realtek 老驱动移植，`rtw_cfg80211_indicate_disconnect()` 在 `LINUX_VERSION_CODE >= 3.11` 分支是空的 `/* TODO */`，从不调用 `cfg80211_disconnected()`；`cfg80211_rtw_disconnect()` 又用 `not_indic_disco=TRUE` 抑制通知。结果 cfg80211 的 `wdev->current_bss` / `ssid_len` 残留，`cfg80211_connect()` 开头直接返回 `-EALREADY`，请求到不了驱动。

**修复**（补丁见 `rtl8192cu-fix/`）：
1. `include/rtw_mlme.h`：`struct mlme_priv` 增加 `u8 locally_generated_disco;`。
2. `os_dep/ioctl_cfg80211.c`：
   - `rtw_cfg80211_indicate_disconnect()` 在 `>= 3.11` 分支始终调用：
     ```c
     cfg80211_disconnected(padapter->pnetdev, 0, NULL, 0,
         padapter->mlmepriv.locally_generated_disco ? _TRUE : _FALSE, GFP_ATOMIC);
     ```
   - `cfg80211_rtw_disconnect()` 在调用 `rtw_indicate_disconnect()` 前后设置/清除 `locally_generated_disco`，区分用户请求断开（`true`）与 AP 掉线（`false`，会让 wpa_supplicant 自动重连）。
3. 构建、部署（注意 remount + md5 校验）、重启验证：
   - 开机自动连接；
   - 设置中 WLAN 关→开自动重连；
   - `wpa_cli disconnect` / `reconnect` 正常；
   - 掉线模拟：`iw dev wlan0 disconnect` 后再次 connect 不再 EALREADY。

> 排查方法：给驱动临时加 `printk(KERN_INFO "RTWDBG ...")` 并编译调试版，`dmesg | grep RTWDBG` 看 `cfg80211_rtw_connect` 是否被调用及 `fw_state`。排查完记得恢复干净源码重新编译并校验 md5。

### 4.3 App 内连接/切换 WiFi（重点踩坑）

**旧方案失败**：设置 App 曾经把 `ConnectTool` 打成 dex，用 `/system/bin/app_process` 运行，通过 `ActivityThread.systemMain()` 获取 Context/WifiManager。Android 9 上启动后立即崩溃：
```
Fatal signal 31 (SIGSYS), code 1 (SYS_SECCOMP)
Cause: seccomp prevented call to disallowed arm system call 214
backtrace: setgid -> NativeVerifySystemIdmaps -> AssetManager.createSystemAssetsInZygoteLocked -> ActivityThread.systemMain
```
`systemMain()` 初始化系统资源触发 `setgid`，被 app_process 的 seccomp 拦截。**不要在 App 外 app_process 里走 systemMain()。**

**新方案（本项目最终实现）**：
1. 在 App 自己的进程里直接操作 `WifiManager`（已经通过 Activity 获得 Context，权限也齐全）。
2. 连接方法（`MainActivity.connectWifiNow`）：
   - 确保 WiFi 已开启（`wm.setWifiEnabled(true)`）。
   - 构造 `WifiConfiguration`（`SSID="\"ssid\""`，WPA2 PSK 时填 `preSharedKey` + `allowedKeyManagement WPA_PSK` + RSN/WPA + CCMP/TKIP；开放网络 KeyMgmt NONE）。
   - 通过反射调用框架隐藏但运行时 public 的方法：
     ```java
     Class<?> alCls = Class.forName("android.net.wifi.WifiManager$ActionListener");
     Method conn = WifiManager.class.getMethod("connect", WifiConfiguration.class, alCls);
     Object listener = Proxy.newProxyInstance(..., new Class<?>[]{alCls}, (p,m,a) -> { Log.d("TvWifi", ...); return null; });
     conn.invoke(wm, cfg, listener);
     ```
     注意现代 SDK `android.jar` 里没有这个 public 方法，所以用反射；监听器只是打印日志。
   - 轮询 `WifiInfo.getSSID()` 直到等于目标 SSID（本项目 24×600ms ≈ 14.4s）判定成功。
   - 失败回退（`fallbackConnect`）：`getConfiguredNetworks()` 找同 SSID → `updateNetwork(existing)` 或 `addNetwork(cfg)` → 禁用其他网络 → `disconnect()` → `enableNetwork(netId, true)` → `reconnect()`。
3. **关键权限**：如果没有 `NETWORK_SETTINGS`，`connect(cfg)` 在 `WifiConfigManager` 里报：
   ```
   E WifiConfigManager: UID 10011 does not have permission to update configuration "WiFi"NONE
   E WifiStateMachine: ... failed
   D TvWifi: connect listener onFailure [0]
   ```
   原因是 `canModifyNetwork()` 见 3.3。解决：manifest 声明 + `/system/etc/permissions/tvbox-assign-permissions.xml` 给 uid 10011 分配 `NETWORK_SETTINGS`（见 3.2）。
4. 实测日志（成功）：
   ```
   TvWifi: connect WiFi invoked=true
   WifiService: CONNECT nid=-1 config=... SSID: "WiFi" ...
   WifiStateMachine: connectToUserSelectNetwork netId 1, uid 10011, forceReconnect = false
   TvWifi: connect listener onSuccess null
   wpa_supplicant: wlan0: CTRL-EVENT-CONNECTED ... "WiFi" ...
   DhcpClient: ... ACK ...
   ```
   错误密码时：`CTRL-EVENT-SSID-TEMP-DISABLED ... reason=WRONG_KEY`，可据此在 UI 提示“检查密码”。
5. 扫描相关：
   - `WifiManager.startScan()` + 轮询 `getScanResults()`（异步，前几次可能为空，本项目最多重试 8×600ms）。
   - 需要 `ACCESS_FINE_LOCATION`/`COARSE_LOCATION` 已授权（`pm grant`）、`location_mode=3`；否则 Pie 上系统不返回扫描结果。
   - 系统扫描为空时回退解析 `iw dev wlan0 scan`（root shell 或 App 内 shell，只要权限允许）。
6. UI 小提示：
   - WiFi 列表在关闭 WLAN 后仍会残留旧的扫描项和“已连接”标记（`wifiList` 未清空），属于待打磨的小问题；换机型重做时在 `setWifiEnabled(false)` 分支清空 `wifiList` 即可。
   - 测试时用 `input keyevent 22/20/21/23/4` 模拟遥控器；`screencap` 偶发拿到旧帧/旧对话框，可稍后重截一次确认。
   - 密码键盘支持数字/字母/符号；`DPAD` 移动到“连接”按中心键触发 `connectWifiNow`。

### 4.4 有线已连接时 WiFi 也要保持可用

**现象**：插网线（eth0 成为默认网络）后，`WifiConnectivityManager` 可能被禁用：`dumpsys wifi` 里 `wifiConnectivityManagerEnabled=false`、`mConnectionReqCount` 为 0，导致 WiFi 只保存配置不自动连接，或 App 调 `setWifiEnabled` 后不连接。

**解决**（本项目）：
- `/vendor/etc/init/wifi_keep_req.rc`：
  ```
  service wifi_keep_req /vendor/bin/wifi_keep_req.sh
      class late_start
      user root
      group root system
  ```
- `/vendor/bin/wifi_keep_req.sh`：循环用 `app_process` 运行 `/data/local/wifi_keep_req/wifireq.dex` 里的 `WifiReq`，保持一个 `TRANSPORT_WIFI` 的请求（或定期触发扫描）让 `mConnectionReqCount` 保持 ≥1，`wifiConnectivityManagerEnabled=true`。
- 参考文件：`docs/reference/wifi_keep_req.{rc,sh}`。
- 其他机型替代思路：用特权 App 申请并保持一个 WiFi 网络请求（`ConnectivityManager.requestNetwork`/`requestNetwork` with `TRANSPORT_WIFI`）或使用 `WifiManager.connect(cfg, listener)` 显式连接可绕过自动选网。

---

## 5. AirPlay 2 + DLNA 投屏

### 5.1 AirPlay 2（UxPlay 内核接收器 + 自研 tvOS UI）

> **重要决策**：AirPlay 2 协议（HAP 配对、FairPlay、RTSP/RAOP、HLS、DACP、mDNS）非常复杂，从零自写不可能保证稳定。正确做法是保留成熟开源内核 **UxPlay**（本项目用 `jqssun/android-airplay-server` v0.0.36，GPLv3），只重写 UI/主题/中文字符串，引擎（`service/AirPlayService.kt`、`renderer/`、`bridge/NativeBridge`、预编译 `libairplay_native.so`）保持原样，稳定性与原版一致。

**本项目的 `airplay-receiver/` fork 实现**：
- 包名仍为 `io.github.jqssun.airplay`，`MainActivity` 入口、`SettingsReceiver`、SharedPreferences 键名、`BootReceiver` 完全兼容原版及设置 App（`server_name` 广播同步继续有效）。
- UI 重写（`ui/MainScreen.kt` + `ui/theme/Theme.kt` + `values/strings.xml`）：
  - 深蓝渐变 tvOS 风格待机页：蓝色圆角大图标 + 脉冲光晕、设备名（如「客厅电视」）、绿色状态点「等待连接…」、「AirPlay 2 · 屏幕镜像 · 音乐投放」说明、底部圆角玻璃操作条（停止/启动接收、设置），D-pad 焦点蓝框与默认焦点。
  - AirPlay 音乐播放页 `TvNowPlayingContent`：左侧 366dp 圆角专辑封面 + 脉冲光圈（无封面时显示音符占位卡），右侧绿色「AirPlay 正在播放」、歌名/歌手/专辑、进度条、上一曲/播放暂停/下一曲/快进快退圆形按钮、电视音量与手机音量滑条。
  - 设置页 `TvSettingsPage`：深色玻璃圆角面板包裹原 `SettingsScreen`（原 70+ 项参数全部保留，仅翻译为中文），顶部「返回」按钮 + 返回键退出；去掉底部 Overview/Logs/Settings 三个 Tab。
  - 屏幕镜像 / AirPlay 视频仍使用原 `VideoSurfaceView` / `VideoPlayback` / `FullscreenVideo` / 手势与遥控器逻辑，仅套用深色主题；`launch_on_connect=true` 时连接会自动打开此 tvOS 页面，镜像尺寸就绪后自动全屏。
  - 窗口主题（`values*/themes.xml`）改为深色背景 `#070B16`，避免启动白闪。
- 构建要点（复刻步骤）：
  1. 复制 `jqssun/android-airplay-server` 源码（`/tmp/rtlwork/jq` 或 GitHub），`third_party` 子模块为空时不重编 native：从原版 APK 解包 `lib/armeabi-v7a/*.so`（`libairplay_native.so`、`libc++_shared.so`、`libcrypto.so`、`liboboe.so` 等）放进 `app/src/main/jniLibs/armeabi-v7a/`，删除 `app/build.gradle.kts` 中的 `externalNativeBuild` 与 `applyUxplayPatches` 依赖，`abiFilters` 只留 `armeabi-v7a`（本机是 zygote32/armv7）。
  2. SDK 只有 android-36，把 `compileSdk/targetSdk` 从 37 改 36；用自定义常量替换 SDK 37 才有的 `Manifest.permission.ACCESS_LOCAL_NETWORK`（字符串 `android.permission.ACCESS_LOCAL_NETWORK`）与 `Build.VERSION_CODES.CINNAMON_BUN`（数值 37）。
  3. 本机系统代理 `192.168.2.24:7890` 会让 Gradle 访问 dl.google.com 报 `NoHttpResponseException`；在项目 `gradle.properties` 写 `systemProp.http.nonProxyHosts=*`、`systemProp.https.nonProxyHosts=*` 绕过（curl 不受影响）。
  4. `local.properties` 配置 `sdk.dir` 与签名（`storeFile=../keystore.jks` 相对 app 模块目录解析；注意 .properties 按 ISO-8859-1 读取，路径不要含中文！）；`./gradlew assembleRelease`（R8 + Compose）→ 约 8.3MB APK。`ui/MainScreen.kt` 重写后保留 `FullscreenVideo`、手势与视频播放分支即可。
- 安装/升级坑：换了签名（原版是 jqssun 发布 key，现在是自定义 keystore）必须 `pm uninstall io.github.jqssun.airplay` 后全新安装（`pm uninstall -k` 保留 data 仍会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`）；装完用广播恢复名称：
  ```bash
  am broadcast -n io.github.jqssun.airplay/.SettingsReceiver -a io.github.jqssun.airplay.SET_SETTING --es key server_name --es value '客厅电视'
  ```
  默认 `auto_start`、`boot_auto_start`、`run_in_background`、`advertise_*`、`launch_on_connect` 均为 true，无需额外配置；重启后进程自动拉起、7000 端口监听、NsdManager 注册 `_airplay._tcp` 与 `_raop._tcp`。
- 验证：`am start -n io.github.jqssun.airplay/.MainActivity` 查看新 UI；`dns-sd -B _airplay._tcp local.` / `_raop._tcp`；`printf 'OPTIONS * RTSP/1.0\r\nCSeq: 1\r\n\r\n' | nc -w 3 <设备IP> 7000` 返回 `RTSP/1.0 200 OK`；模拟遥控器输入 `input keyevent 22/23/4` 验证焦点/设置页/停止启动按钮。
- 与系统设置 App 联动（v0.0.37+）：`ControlReceiver`（导出，`android:permission="android.permission.DUMP"`）处理 `io.github.jqssun.airplay.CONTROL_START/STOP/SET_NAME`；`StatusProvider`（`content://io.github.jqssun.airplay.status`，`readPermission=DUMP`）返回一行 `json`（`running, connections, serverName, title, artist, album, playing, audioOnly, mirroring, videoPlayback, port`）。设置 App（uid 10011 已在 privapp 白名单获得 DUMP）在「推送与投屏」页：开关 AirPlay 接收、显示实时状态/连接数/正在播放、设备名称、打开 AirPlay 界面；DLNA 改名自动同步 AirPlay 名称（`CONTROL_SET_NAME` + prefs 重启服务），并在打开页面时自动纠正两处名称不一致；服务重启约 1–2 秒后再刷新 UI。可用 `content query --uri content://io.github.jqssun.airplay.status` 验证状态。
- 备注：使用 pyatv 的旧版 RAOP 测试客户端可能收到 `501 Not Implemented`（UxPlay 面向 AirPlay 2 发送端），真实验证请用 iPhone/iPad/Mac 控制中心；引擎本身未改，与原版行为一致。
- 原版 APK 位置（备用）：`/tmp/rtlwork/airplay-receiver.apk`（需长期保留可复制到工作区）。
- 关键 SharedPreferences 配置：`boot_auto_start=true`、`run_in_background=true`、`advertise_mirroring=true`、`advertise_audio=true`、`advertise_video=true`、`server_name=客厅电视`（设置 App 通过 `am broadcast` 同步名称）。
- 验证：
  ```bash
  $ADB -s $S shell 'netstat -tlnp | grep :7000; ps -A | grep jqssun'
  # Mac 上：
  (dns-sd -B _airplay._tcp local. > /tmp/dnssd.txt 2>&1 &); sleep 3; pkill -f "dns-sd -B _airplay"
  # 或 RTSP OPTIONS 测试 7000 端口返回 200
  ```
- 限制：DRM 内容（Apple TV App 等）不支持，属开源协议限制。

### 5.2 自研 DLNA MediaRenderer（纯 Java，内置于设置 App）

- 组件：`DlnaServer`（SSDP + HTTP + SOAP）、`CastPlayerActivity`（全屏 NowPlayingView）、`CastService`（前台保活服务）、`BootReceiver`。
- 协议：SSDP UDP 1900 组播/单播发现；设备描述 HTTP 端口 49494；SOAP `AVTransport`、`RenderingControl`、`ConnectionManager`（`SetAVTransportURI`/`Play`/`Pause`/`Stop`/`GetTransportInfo`/`GetPositionInfo`/`SetVolume`/`GetVolume` 等）。
- 支持音乐/视频/图片推送；音乐全屏界面与 AirPlay 新 UI 统一为深蓝渐变 tvOS 风格：左侧圆角专辑封面卡（无封面时显示音符占位，支持从 DIDL-Lite `albumArtURI` 加载封面，支持相对地址解析）+ 脉冲光晕，右侧绿色状态条（含迷你跳动条）、大号标题、来源、进度条/时间与遥控器提示；遥控器确定键播放/暂停、左右键 ±10s、返回键退出。旧版紫色唱片/均衡器界面已废弃删除。
- 视频/图片左上角使用半透明圆角玻璃 pill 显示 `DLNA 视频/图片 · 标题`（视频 5 秒后自动隐藏，播放成功后才隐藏）。
- 视频加载/错误背景 `BackdropView`：`VideoView` 必须保持可见/已附着（Android `VideoView.openVideo()` 在 `mSurfaceHolder==null` 时直接 return；设为 GONE 永远不会 prepare），把渐变背景 View 叠在 VideoView 上层，`onPrepared`/渲染开始后隐藏背景；连接失败自动重试 2 次（间隔 1.5s，状态“正在重新连接（n/2）…”），最终显示「无法播放此视频」与提示“确认手机与电视同一 WiFi 并保持手机投屏界面开启”，绝不黑屏。
- 中文元数据兼容：部分手机 App 的 DIDL-Lite 标题用 XML 数字实体（`&#21322;&#28857;&#24515;` 或二次转义 `&amp;#21322;`）表示中文，`DlnaServer.xmlUnesc()` 必须额外用正则解码 `&#十进制;` / `&#x十六进制;`（`Character.toChars` 支持非 BMP），并做多轮（3 次）去转义；修复后标题能正确显示「半点心 (DJ WEAPON Remix)」，封面 `albumArtURI` 也能正常加载。
- 异步命令竞态：`SetAVTransportURI` 触发启动 Activity，紧随其后的 SOAP `Play` 可能在 `onCreate` 前执行导致 `play()` 找不到实例而丢失；用 `static volatile boolean pendingPlay` 暂存，`onCreate` 时应用到 `wantPlay`，并在 `onPrepared` 按 `wantPlay` 启动播放（已验证 60s 测试视频播放位置随 SOAP `GetPositionInfo` 递增）。
- 验证：
  ```bash
  $ADB -s $S shell 'netstat -ulnp | grep 1900; netstat -tlnp | grep 49494'
  ```
  Mac 端用 SSDP 单播/组播搜索 `urn:schemas-upnp-org:device:MediaRenderer:1`，再用 SOAP `SetAVTransportURI` + `Play` 指向测试 HTTP 文件（如 `python3 -m http.server 8765` 提供 WAV）。
- **2026-12 更新：换皮 5 屏 + ExoPlayer 播放引擎（重要）**
  - UI：`CastPlayerActivity` 的 Canvas 绘制层按 `ui-mockup/` 五屏重写——01 空状态 `IdleView`（默认页）、02 音乐 `NowPlayingView`（NOW PLAYING/来源 pill/渐变进度/5 键/底部提示）、03 视频 `VideoDockView`（底部玻璃控制坞，自动隐藏）、`BackdropView`（玻璃卡+呼吸光晕+「正在缓冲视频 · xx%（x / y MB）」进度条+琥珀「!」错误态）。`MainActivity` 新增「投屏接收界面 · 打开等待投屏页」入口。Stop/断开回 01。
  - **系统 MediaPlayer 不可用**：此盒子 ZTE 定制 `MediaPlayer` 每次 prepare 固定等 ~55 秒（`MediaPlayerZplayerAgent` 反复 bind 不存在的 `IVodRemoteService`，装回 `carrier_backup/apks/ZTEPlayer.apk` 提供 `VodRemoteService` 也无效），且 `prepareAsync()/prepare()/isPlaying()/getDuration()` 在主线程调用会阻塞 binder → 按遥控器就 ANR 被杀。已全部换成 ExoPlayer（Media3 1.3.1）：`libs/` 放从 Gradle 缓存提取的 jar（media3-exoplayer/common/datasource/decoder/extractor/container/database + guava 32.1.3-android/failureaccess + androidx annotation/collection/core/exifinterface），`build.sh` 的 javac classpath 与 d8 输入都加 `libs/*.jar`（APK ~2.6MB）。`ExoPlayer.Builder` + `DefaultLoadControl(2000,8000,500,1000)` + `DefaultHttpDataSource.Factory` 超时 2.5s/4s；`Player.Listener`：`STATE_READY`≈onPrepared、`STATE_ENDED`=完成回 01、`onPlayerError` 保留重试（连接类错 `isConnError` 不重试，提示「手机投屏服务无响应」）、`onVideoSizeChanged` 调 `resizeVideoSurface` 保比例；`setVideoSurfaceView(videoSurface)` 直接输出到 SurfaceView。实测音乐 0.6s、视频 0.7s 就绪。
  - 原地重建：`finish()+startActivity()` 会叠多个 CastPlayerActivity 并让后到 intent 冲掉内容 → 用 `readIntent()`/`buildViews()`/`teardownViews()` + `gen` 代数守卫，`onNewIntent` 里 `setIntent` 后原地重建。`onNewIntent` 里 `ActivityManager.moveTaskToFront(getTaskId(),0)`（需 `REORDER_TASKS` 权限）把被 AirPlay 压在下面的投屏页提到前台。
  - 手机投屏两类：App 内 DLNA（网易云/B 站直链 mp3/mp4，ExoPlayer 秒开）；安卓系统自带投屏/汽水音乐推 `http://手机IP:8080/upnp.flv`（class 常为 `videoItem`，实为 H.264+AAC 的 FLV 镜像流，画面即手机汽水音乐界面）。`upnp.flv` 已打通，两个关键坑：(a) 双网卡 IP 不一致——`DlnaServer.getLocalIp()` 原优先 wlan0 广播 .118，但盒子上网走 eth0（源 .105），手机流服务只认广播 IP → 表现为 accept 后 0 字节超时；改 `getLocalIp()` 优先 eth0（双网在线广播 .105 与出站一致，纯 WiFi 自动 .118）。(b) 手机 FLV 的 AAC 标签全是 raw 帧无 Sequence Header → media3 1.3.1 FlvExtractor NPE（`SampleQueue.commitSample` checkNotNull(upstreamFormat)）；新增 `FlvFixupDataSource` 在首个 raw AAC 帧前插入合成 AAC-LC Sequence Header（按 FLV audio header 采样率/声道算 AudioSpecificConfig）。另外 `setupVideo` 不再对视频调 `startProgressWatcher`（`Range: bytes=0-1` 会多开连接干扰 `upnp.flv`）。实测汽水音乐投屏 ~1s READY、画面+声音正常。
  - 调试：`adb shell getprop ro.product.model` 必须 `B862AV3.2-M`；`screencap` 常出 5KB 黑帧，先 `input keyevent 19` 再截；SOAP 实测：`curl -H 'SOAPAction: "urn:schemas-upnp-org:service:AVTransport:1#SetAVTransportURI"' --data-binary @set.xml http://<box>:49494/upnp/control/AVTransport`（配合 Mac 上支持 Range 的 HTTP 服务器与 DIDL-Lite 元数据）；`GetMediaInfo` 可查当前 `CurrentURI`。

### 5.3 开机自启与保活踩坑（非常重要）

1. **CastService 的 `startForeground()` 在开机早期失败**：
   ```
   W ActivityManager: Permission Denial: startForeground from pid=..., uid=10011 requires android.permission.FOREGROUND_SERVICE
   W CastService: startForeground failed -> SecurityException
   ```
   即使 manifest 声明了 `FOREGROUND_SERVICE` 且启动后 `granted=true`，开机很早时包权限尚未就绪，直接 `am start-foreground-service` 会失败，随后 `stopSelf()`。
   - 已在 `CastService.startService` 中捕获异常并 `stopSelf()` 防止服务卡死。
   - 用 `/vendor/etc/init/cast_boot.rc`（`service cast_boot /vendor/bin/cast_boot.sh`，`class late_start`，`user root`，`oneshot`）跑 `/vendor/bin/cast_boot.sh`：
     1. 等 `sys.boot_completed=1`（最多 120s）
     2. `sleep 30`
     3. 循环最多 8 次：`am start-foreground-service -n com.tvbox.appletvsettings/.CastService`，`sleep 12`，用 `ps -A -o NAME | grep -xq com.tvbox.appletvsettings` 判断成功才 break。
   - 参考：`docs/reference/cast_boot.{rc,sh}`。
2. **BootReceiver 的 `BOOT_COMPLETED` 权限拒绝**：日志出现过
   `W BroadcastQueue: Permission Denial: receiving Intent { act=BOOT_COMPLETED } to com.tvbox.appletvsettings/.BootReceiver requires android.permission.RECEIVE_BOOT_COMPLETED due to sender null (uid 1000)`，且安装为系统应用后首次重启进程未被拉起。根本解是上面的 root init 服务兜底（`cast_boot.sh`），比单靠 `BootReceiver` 稳。
3. 所有 init rc/脚本放 `/vendor` 都要先 `mount -o remount,rw /vendor`，push 后 md5 校验、`chmod 755`（脚本）/`644`（rc）、`chown root:root`、`sync`、重启验证。
4. 验证开机完成：
   ```bash
   $ADB -s $S shell 'ps -A | grep -E "appletvsettings|jqssun|WifiReq"; netstat -ulnp | grep 1900; netstat -tlnp | grep -E ":7000|:49494"'
   ```

---

## 6. 运营商（CMCC / 咪咕 / iCNTV / IPTV / ZTE 中间件）清理

本项目清理了 20 个运营商/定制套件 APK。通用步骤：

1. **先备份**：APK 从 `/system/app` 复制到 `/data/local/carrier_backup/apks/`，rc/脚本备份到 `/data/local/carrier_backup/{etc,bin}/`，原文件可留 `.bak`。
2. 列出并按特征筛选：
   ```bash
   pm list packages | grep -iE 'cmcc|migu|icntv|istv|iptv|zte|softdetector|xiri|chinamobile|andlink|mstarsms'
   ```
3. 移除 APK（remount rw，记录到 `/data/local/carrier_cleanup.list`，方便设置 App 安全页展示/一键清理）：
   - 删除 `/system/app/<CarrierApp>/` 或 `pm uninstall --user 0 <pkg>`。
4. 停用开机服务/脚本：
   - `/vendor/etc/init/hw/init.c2p.rc`：注释 carrier import、softdetector 启动。
   - `/vendor/etc/init/init.middleware.rc`：注释 `amtprox`、`rpcapd`、`ServiceAgent`、`XiRiSVCAll`、`IptvService`、`middwareShell`、`create_txt` 及其 trigger。
   - 删除 `/vendor/etc/init/hw/init.cmcc.rc`、`/system/etc/init/tr069.rc`。
   - 把 `/system/bin/{tr069,xiriservice_All,create_information_txt.sh,zte_middleware.sh,startsoftdetector.sh,...}` 移入 `/data/local/carrier_backup/bin/`。
5. 清数据目录：`/data/miguott` 及运营商数据目录。
6. 验证（重启后）：
   ```bash
   pm list packages | grep -iE 'migu|softdetector|xiri|icntv|istv|stbmc|zte.netmanager|homemedia|zte.zteplayer|zte.musicplayer|zte.videoplayer|android.dlna'
   ps -A | grep -iE 'stbmc|MAIN_CONTROL|softdetect|icntv|ztestb'   # 应无结果
   ```
7. 恢复：从 `/data/local/carrier_backup/` 拷回 APK/rc/bin，恢复 rc 改动，重启或 `pm install`。

> 不同机型运营商套件差异很大：先全量 `pm list packages` 和 `ls /system/app /system/priv-app /vendor/etc/init` 留档，再对照运营商关键词和 `/data` 目录逐个处理，避免误删系统基础组件。

---

## 7. 常见故障速查表

| 现象 | 根因 | 解决 |
|---|---|---|
| `adb push` 显示 pushed 但文件没变/功能没更新 | 分区只读，push 实际未写入 | `mount -o remount,rw /`（或 `/vendor`），push 后 `md5sum` 校验 |
| 重新编译模块后设备行为没变化 | 模块推送失败/未重载 | 校验 md5；换模块后重启，不要仅 `rmmod/insmod`（wificond 状态会错乱） |
| `WARNING: "bcmp" undefined!` / insmod 失败 | clang 把 memcmp 降成 bcmp 调用 | 编译加 `-fno-builtin-memcmp -fno-builtin-bcmp` |
| `app_process` 运行自写工具崩溃 `SIGSYS ... syscall 214` | `ActivityThread.systemMain()` 触发 `setgid` 被 seccomp 拦 | 不要在 app_process 里用 `systemMain()`；连接 WiFi 等直接放进特权 App 进程 |
| WiFi 断开后再也连不上，`Association request to the driver failed`、`connect` 返回 `-EALREADY` | 旧驱动缺 `cfg80211_disconnected()`，cfg80211 `current_bss` 残留 | 驱动补丁见 `rtl8192cu-fix/`（4.2 节） |
| 切换 WiFi 报 `UID xxxx does not have permission to update configuration` | Pie `WifiConfigManager.canModifyNetwork` 要 `NETWORK_SETTINGS` 或 creatorUid 匹配 | manifest 声明 + `/system/etc/permissions/...xml` 用 `<assign-permission ... uid="...">` 授予 `NETWORK_SETTINGS` |
| 特权权限在 XML 白名单里写了但 `granted=false` | 权限是 `signature` 而非 `signature\|privileged` | `dumpsys package` 看 `prot=`；signature 级用 assign-permission 按 uid 或平台签名 |
| 扫描结果为空 | 定位未开/未授权 | `pm grant` FINE/COARSE_LOCATION，`settings put secure location_mode 3`，重试 `getScanResults` |
| 开机后 AirPlay/DLNA 服务没起来 | 开机过早 `startForeground` 无 `FOREGROUND_SERVICE` 权限而自行停止 | 用 root init 脚本等 `sys.boot_completed` + 延迟重试（`cast_boot.sh`） |
| `BOOT_COMPLETED` 被拒 `Permission Denial ... RECEIVE_BOOT_COMPLETED` | 开机早期权限/stopped state 影响 | 用 init 服务兜底，不单依赖 BroadcastReceiver |
| 有线插上后 WiFi 不自动连/只保存不连 | `WifiConnectivityManager` 被禁用，`mConnectionReqCount=0` | 用 `wifi_keep_req` 保持 WiFi 请求，或显式 `WifiManager.connect(cfg, listener)` |

---

## 8. 新机型深度 OEM 落地清单（按顺序执行）

1. **侦察与备份**
   - 记录机型、Android 版本、内核、架构、SELinux、分区挂载、root 状态、su 行为、已有 Google/厂商服务。
   - 全量包列表、`/system/app`、`/system/priv-app`、`/vendor/etc/init`、`/system/etc/permissions` 备份/留档。
   - 确认默认设置包名/主 Activity、默认 Launcher、遥控器键值。
2. **驱动与网络**
   - 确认 WiFi 芯片型号/驱动（内置或 USB），内核版本与模块 vermagic；必要时交叉编译驱动并放 `/vendor/lib/modules`，配置开机自动加载。
   - 验证扫描/连接/断开重连/开关 WiFi/重启自动连接；有有线时确认是否自动连接失败，必要时加 keep request。
3. **搭建系统设置 App**
   - 复用 `apple-tv-settings` 模板，按新机型适配：
     - 分辨率/休眠/音量/时区/未知来源等命令或 API；
     - `wm size` 输出格式、`svc wifi` 是否可用、`input keyevent` 截屏权限；
     - 设备名称/AirPlay 名称同步方式（若装 UxPlay）。
   - `./build.sh` 后检查 APK 大小（~90KB）和 `classes.dex` 存在。
4. **安装与权限**
   - 安装到 `/system/priv-app/TvBoxSettings/`；
   - 写 `privapp-permissions-*.xml` 授予 `signature|privileged` 权限；
   - 查 `userId`，写 `<assign-permission>` XML 授予 `NETWORK_SETTINGS` 等 `signature` 权限；
   - 重启后逐项 `dumpsys package` 验证 `granted=true`，并实测每项功能（尤其是 WiFi 连接、蓝牙、重启/关机、截屏）。
5. **替换默认设置**
   - `pm disable --user 0 com.android.settings/<主Activity>`；
   - 验证 `cmd package resolve-activity --brief -a android.settings.SETTINGS` 与各子设置 action 路由；
   - 保留厂商其他设置入口作兜底。
6. **WiFi 应用内连接实测**
   - 开放网络选择→确认→连接→获取 IP；
   - 加密网络→自研键盘输入密码→连接成功；错误密码有失败提示；
   - 切换回原网络、关闭/打开 WLAN、断开重连均通过。
7. **投屏**
   - 安装 AirPlay 接收器（UxPlay APK），配置开机自启/后台/名称，验证 `dns-sd` 发现与 7000 端口；
   - 验证 DLNA 1900/49494、SOAP 播放音视频图片、全屏播放界面；
   - 部署 `cast_boot` 脚本并重启验证进程与端口。
8. **运营商清理**
   - 备份 → 移除/停用 APK、rc、脚本 → 清数据目录 → 重启验证包/进程无残留。
9. **最终验收重启**
   - 冷重启一次，等待 1–2 分钟，检查：WiFi 自动连接、DLNA/AirPlay 端口与进程、默认设置解析、运营商清理、权限状态、`logcat` 无 `Permission Denial`/`SIGSYS`/`FATAL` 等关键错误。
   - 截图留档，清理 `/sdcard` 测试截图与临时 dex/日志（`/data/local/tmp` 等）。

---

## 9. 本机（B862AV3.2-M）参考值（换机型请勿照搬）

- 机型：`ro.product.model=B862AV3.2-M`（`ro.product.device=B862AV3_2_M`），系统 `Android 9`（userdebug，ZTE 定制），内核 `4.9.169+ aarch64`，CPU MStar c2p（armv8l 用户态 32 位 app_process）。
- SELinux：Disabled；adb shell：root；`/system/xbin/su` 对 App 拒绝。
- 设置 App：包名 `com.tvbox.appletvsettings`，`userId=10011`，安装路径 `/system/priv-app/TvBoxSettings/TvBoxSettings.apk`。
- 权限文件：
  - `/system/etc/permissions/privapp-permissions-com.tvbox.appletvsettings.xml`
  - `/system/etc/permissions/tvbox-assign-permissions.xml`（`NETWORK_SETTINGS -> uid 10011`）
- WiFi：USB RTL8192CU（`0bda:8178`），驱动 `/vendor/lib/modules/8192cu.ko`，`wifi_list.conf`/`wifi.cfg` 增加条目；wpa 控制 socket `/data/vendor/wifi/wpa/sockets`，`wpa_cli` 在 `/vendor/bin/wpa_cli`。
- 开机自启：`/vendor/etc/init/cast_boot.rc` + `/vendor/bin/cast_boot.sh`；`wifi_keep_req.rc/sh` + `/data/local/wifi_keep_req/wifireq.dex`。
- AirPlay：`io.github.jqssun.airplay`（UxPlay 内核 v0.0.36）。
- 运营商清理：20 个 APK 备份在 `/data/local/carrier_backup/apks/`，清单 `/data/local/carrier_cleanup.list`。
- 原厂设置 `com.android.settings/.SettingsMain` 已 `pm disable --user 0`。
