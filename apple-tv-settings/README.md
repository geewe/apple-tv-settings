# TvBoxSettings — tvOS 风格 Android 系统设置模板

纯 Java + Canvas 自绘的 Android 系统设置 App（内置 DLNA MediaRenderer / ExoPlayer），无需 Gradle，适用于 Android 9 电视盒子的深度定制。
完整实战经验见上级目录 `../docs/android-tv-deep-oem-playbook.md`，工作区根目录 `AGENTS.md` 有要点摘要。

## 构建

```bash
./build.sh
# 输出 build/settings.apk，正常约 2.5MB（含 libs/ 里的 Media3 ExoPlayer 1.3.1）
```

依赖：`~/Library/Android/sdk/build-tools/37.0.0` 与 `~/Library/Android/sdk/platforms/android-36/android.jar`。
注意：`build.sh` 中的 `javac ... | grep -v` 会吞掉编译错误，若 APK 异常小需检查编译输出。

## 安装（需 root adb shell）

```bash
S=<设备IP>:5555
ADB=/Users/simon/Library/Android/sdk/platform-tools/adb
$ADB -s $S shell 'mount -o remount,rw /'
$ADB -s $S push build/settings.apk /system/priv-app/TvBoxSettings/TvBoxSettings.apk
$ADB -s $S push privapp-permissions-com.tvbox.appletvsettings.xml /system/etc/permissions/
$ADB -s $S push tvbox-assign-permissions.xml /system/etc/permissions/
$ADB -s $S shell 'chmod 644 /system/priv-app/TvBoxSettings/TvBoxSettings.apk /system/etc/permissions/*tvbox* /system/etc/permissions/privapp-permissions-com.tvbox.appletvsettings.xml; chown root:root /system/priv-app/TvBoxSettings/TvBoxSettings.apk /system/etc/permissions/*tvbox* /system/etc/permissions/privapp-permissions-com.tvbox.appletvsettings.xml; sync; reboot'
```

- `tvbox-assign-permissions.xml` 中的 `uid="10011"` 是本项目设备的 App uid（用 `dumpsys package com.tvbox.appletvsettings | grep userId=` 查询）。换机型或恢复出厂后需同步修改。
- 需要原生生成的 `assets/connect.dex` 仅用于旧版 ConnectTool；当前 WiFi 连接已改为 App 进程内直接调用 WifiManager，不再依赖 app_process。

## 源码结构

- `src/com/tvbox/appletvsettings/MainActivity.java`：所有业务逻辑、权限、Intent 路由、WiFi 连接/扫描、shell 工具。
- `src/com/tvbox/appletvsettings/SettingsView.java`：Canvas UI 渲染、D-pad 焦点、动画、自绘密码键盘。
- `src/com/tvbox/appletvsettings/Models.java`：Category / Group / Row 数据模型。
- `src/com/tvbox/appletvsettings/DlnaServer.java`：UPnP/DLNA MediaRenderer。
- `src/com/tvbox/appletvsettings/CastPlayerActivity.java`：DLNA 全屏播放界面。
- `src/com/tvbox/appletvsettings/CastService.java`：DLNA 前台保活服务（startForeground 失败时 stopSelf）。
- `src/com/tvbox/appletvsettings/BootReceiver.java`：开机广播（兜底由 `/vendor/bin/cast_boot.sh` 负责）。
- `src/com/tvbox/appletvsettings/tool/ConnectTool.java`：历史调试工具（已不使用，保留仅供参考）。

## 换机型适配要点

1. 查整机信息：`ro.product.model`、Android 版本、`wm size`、`svc wifi`、时区/音量/休眠接口等。
2. 修改 `MainActivity` 中对应命令和数据读取逻辑。
3. 查新 App uid，更新 `tvbox-assign-permissions.xml` 的 `uid`。
4. 安装后逐项实测：WLAN 开关、扫描、开放/加密网络连接与切换、密码键盘、蓝牙、显示、应用操作、截屏、重启/关机、DLNA/AirPlay 自启。
