# tvbox-appletv-settings

Android 9 电视盒子（B862AV3.2-M）深度 OEM 的两部分资料之一：

- `apple-tv-settings/` — 纯 Java + Canvas 的 tvOS 风格系统设置 App（无 Gradle，`./build.sh`），内置 DLNA MediaRenderer（`DlnaServer` + `CastPlayerActivity`，ExoPlayer 1.3.1 播放引擎，jar 在 `libs/`）。
- `docs/android-tv-deep-oem-playbook.md` — 盒子深度 OEM 完整实战手册（WiFi 驱动、特权权限、DLNA、开机自启、USB DAC 等）。
- `docs/reference/` — 参考脚本与配置（`usb_dac/` 为 MTK PFW 补 USB_HEADSET 路由的配置文件）。
- `ui-mockup/` — 5 屏 tvOS 毛玻璃设计稿（HTML + preview PNG）。
- `AGENTS.md` — 经验速查（给 AI 协作者/开发者）。

> 已排除签名 keystore、WiFi 密码配置、运营商原版 APK 备份与编译产物。

姊妹仓库：`geewe/airplay-receiver`（AirPlay 2 接收器，基于 GPLv3 的 UxPlay 内核）。
