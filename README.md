# apple-tv-settings — tvOS 风格 Android 9 电视盒设置 / DLNA 接收

面向 Android 9 电视盒子（实测机型 **B862AV3.2-M**）深度 OEM 的完整资料：

- **`apple-tv-settings/`**：纯 Java + Canvas 自绘的 tvOS 毛玻璃风格系统设置 App（无 Gradle，`./build.sh` 构建），内置 **DLNA MediaRenderer**（`DlnaServer` + `CastPlayerActivity`，基于 ExoPlayer 1.3.1）。
- **`docs/android-tv-deep-oem-playbook.md`**：盒子深度 OEM 完整实战手册（特权权限、WiFi、DLNA、开机自启、USB DAC 路由等）。
- **`docs/reference/`**：参考脚本与配置（`usb_dac/` 为 MTK PFW 补 `USB_HEADSET` 输出路由的配置文件）。
- **`ui-mockup/`**：5 屏 tvOS 毛玻璃设计稿（HTML + preview PNG）。
- **`AGENTS.md`**：经验速查表。

## 界面截图

### 系统设置页（实机）

| 设置主页（网络） | 推送与投屏（AirPlay / DLNA 联动） |
|---|---|
| ![设置主页](docs/screenshots/settings-network.png) | ![推送与投屏](docs/screenshots/settings-cast.png) |

### DLNA 推送接收界面（实机 1280×720）

| 01 等待投屏（默认页） | 02 音乐播放页 | 03 视频播放页（玻璃控制坞） |
|---|---|---|
| ![01 等待投屏](docs/screenshots/dlna-01-idle.png) | ![02 音乐](docs/screenshots/dlna-02-music.png) | ![03 视频](docs/screenshots/dlna-03-video.png) |

### 5 屏设计稿（`ui-mockup/preview/`：01 空状态 / 02 音乐 / 03 视频 / 04 镜像 / 05 设置）

| 01 等待投屏 | 02 音乐 | 03 视频 |
|---|---|---|
| ![01](ui-mockup/preview/01.png) | ![02](ui-mockup/preview/02.png) | ![03](ui-mockup/preview/03.png) |

| 04 AirPlay 镜像 | 05 AirPlay 设置 |
|---|---|
| ![04](ui-mockup/preview/04.png) | ![05](ui-mockup/preview/05.png) |

## 功能特性

### 系统设置（Canvas 自绘，遥控器操作）
- tvOS 风格深蓝渐变 + 毛玻璃卡片布局：网络 / 蓝牙与配件 / 推送与投屏 / 显示与声音 / 通用 / 应用 / 存储 / 安全与隐私 / 系统
- **网络**：WLAN 开关、WiFi 扫描/连接/忽略（Pie 的 `NETWORK_SETTINGS` 特权 + `assign-permission`）、有线/WiFi 信息、DNS、MAC
- **蓝牙与配件**：蓝牙开关、搜索附近设备、点击配对、**已配对设备解绑**（确认框默认焦点在「取消」+ 重复触发防抖）、USB 设备列表
- **推送与投屏**：AirPlay 接收开关（广播 `ControlReceiver` 启停服务）、实时服务状态/连接数/正在播放、设备名称（改名自动同步 AirPlay `CONTROL_SET_NAME`）、打开 AirPlay 界面；DLNA 接收开关、DLNA 设备名、DLNA 状态；「投屏接收界面 · 打开等待投屏页」入口

### DLNA MediaRenderer（`apple-tv-settings/src/.../DlnaServer.java` + `CastPlayerActivity.java`）
- SSDP 发现 + HTTP（端口 49494 起自动探测）+ SOAP：`AVTransport` / `RenderingControl` / `ConnectionManager`
- 支持音乐 / 视频 / 图片推送；App 内 DLNA 直链（网易云、B 站等）**秒开**（ExoPlayer，实测 0.6–0.7s READY）
- 5 屏 tvOS UI：01 空状态（默认页）/ 02 音乐（封面 + NOW PLAYING + 来源 pill + 渐变进度 + 5 键）/ 03 视频（全屏 + 底部玻璃控制坞自动隐藏）/ 背板（玻璃卡 + 呼吸光晕 + 错误态）；`Stop` 延迟 2s 回 01 避免切歌闪屏
- **安卓系统自带投屏 / 汽水音乐** `http://手机:8080/upnp.flv`（H.264+AAC FLV 镜像流）已打通：
  - 双网卡 IP 一致（`getLocalIp()` 优先 eth0）
  - `FlvFixupDataSource` 自动补 AAC Sequence Header（修复 media3 1.3.1 FLV NPE）
  - 快速失败提示「手机投屏服务无响应」
- 不再使用系统 `MediaPlayer`（该盒子 ZTE 定制 `MediaPlayer` prepare 固定 ~55 秒且主线程调用会 ANR），改用 **ExoPlayer（Media3 1.3.1）**，jar 已放在 `apple-tv-settings/libs/`（`build.sh` 一起 javac + d8）

### 系统级适配（`docs/reference/usb_dac/`）
- **USB DAC 无声修复**：为 MTK Parameter Framework 补 `usb_headset` 位/规则（`PolicySubsystem-CommonTypes.xml`、`PolicyConfigurableDomains.xml`、`audio_policy_criteria.conf`、`usb_audio_policy_configuration.xml`），接上 USB DAC 后媒体声音自动走 USB，拔掉自动回默认输出

## 构建

```bash
cd apple-tv-settings
./build.sh
# 输出 build/settings.apk（约 2.5MB，含 ExoPlayer/Media3 1.3.1 与 guava）
```

依赖：
- Android SDK `build-tools/37.0.0`、`platforms/android-36/android.jar`
- `libs/*.jar` 已随仓库提供（从 Gradle 缓存提取的 media3 1.3.1 + guava 32.1.3-android + failureaccess + androidx annotation/collection/core/exifinterface）
- 签名 keystore 不在仓库内；`build.sh` 会在缺失时自动生成一个（若要覆盖安装已装设备，请使用你原来的 keystore）。`build.sh` 会过滤 javac 报错，构建后请检查 APK 大小与 `classes.dex`（例如 `unzip -p build/settings.apk classes.dex | grep -ac ExoPlayer`）。

## 安装

普通安装：`adb install -r TvBoxSettings.apk`。
作为系统特权 App（授予 `DUMP`/`NETWORK_SETTINGS` 等）安装方法见 `docs/android-tv-deep-oem-playbook.md`（`/system/priv-app` + `privapp-permissions-*.xml` + `tvbox-assign-permissions.xml` 的 uid 授权）。

## 下载

- **APK**：见本仓库 [Releases](../../releases)（`TvBoxSettings.apk`）

## 相关仓库

- [geewe/airplay-receiver](https://github.com/geewe/airplay-receiver) — 配套的 AirPlay 2 / 屏幕镜像接收器（tvOS 中文 UI，基于 UxPlay）

## 说明

- 本项目为个人电视盒子 OEM 研究资料；`docs/reference/` 已排除运营商原版 APK、WiFi 密码配置等敏感文件。
- DLNA 协议实现参考 UPnP AVTransport/RenderingControl/ConnectionManager 规范；相关开源组件版权归各自作者所有。
