# VLC Android 3.7.2 + IPTV（arm64-v8a / armeabi-v7a）

基于 VideoLAN 官方 vlc-android 正式版 tag `3.7.2` 修改，编译 `arm64-v8a` 与 `armeabi-v7a` 两个独立安装包。

## 使用方法

1. 打开应用 → 设置（Settings）→ 网络（Network）→ **IPTV**。无论是手机模式还是 Android TV 模式，点击 **IPTV** 都会进入 IPTV 设置页（不会直接播放），可随时重新填写/修改 **M3U 下载地址** 并保存（未设置地址无法打开 IPTV）。Android TV 模式支持遥控器编辑地址。
2. 配置完成后：
   - 每次打开应用（手机模式或 Android TV 模式均生效，默认开启“打开应用时自动进入 IPTV”），会自动重新下载该 M3U 文件并立即全屏播放流媒体；也可在 IPTV 设置页点“立即播放 IPTV”进入。
   - 下载总超时 **2 秒**；超时或失败则放弃新文件，使用本地已缓存的旧 M3U 直接播放。
   - 全屏播放流媒体，播放期间保持屏幕常亮（不自动息屏/待机）；按遥控器 **OK / 确认键**（或手机点一下屏幕）弹出频道列表与更新状态：**正在播放的频道显示黄字，遥控器当前选中的频道带高亮底框，其余待选频道保持灰色文字与默认底色**，遥控器 **上下键移动焦点 + 确认键** 选台，选中后自动收起列表回到全屏。
   - 列表未弹出时，遥控器 **上/下键** 直接切到上/下一个频道（±1，不弹出列表）；**右键加音量、左键减音量**（Android TV 走系统/电视 HDMI-CEC 音量通道并显示应用内提示，手机走系统音量条）。
   - 按遥控器 **返回键**（或手机返回键）：列表打开时先收起列表，列表关闭时停止播放并返回打开 IPTV 前的原本界面（手机普通模式或 Android TV 模式）。
3. IPTV 设置页还提供：立即播放 IPTV、立即更新 M3U、清除缓存、关闭开机自动进入 IPTV（关闭后仍会在每次打开应用时后台更新 M3U 缓存）。

## 主要改动文件

- `application/vlc-android/src/org/videolan/vlc/iptv/IptvManager.kt`：M3U 下载（2s 超时+旧缓存回退）、原子缓存写入、M3U/#EXTINF 解析（UTF-8/GB18030）。
- `application/vlc-android/src/org/videolan/vlc/iptv/IptvActivity.kt`：嵌入式 LibVLC 播放界面、频道列表、TV/手机音量控制、退出返回主界面。
- `application/vlc-android/res/drawable/iptv_channel_background.xml`、`res/layout/iptv_channel_item.xml`、`res/layout/activity_iptv.xml`：频道列表底色/焦点高亮框与播放器界面（常亮、音量提示）。
- `application/vlc-android/src/org/videolan/vlc/gui/preferences/PreferencesIptv.kt`、`application/television/src/main/java/org/videolan/television/ui/preferences/PreferencesIptv.kt`、`res/xml/preferences_iptv.xml`：手机与 Android TV 两种模式的 IPTV 设置页（TV 模式支持遥控器输入 URL）。
- `application/vlc-android/res/xml/preferences.xml`、`PreferencesFragment.kt`、`application/television/src/main/java/org/videolan/television/ui/preferences/PreferencesFragment.kt`：设置 → 网络 → IPTV 入口（统一进入设置页，不直接播放）。
- `application/vlc-android/src/org/videolan/vlc/gui/MainActivity.kt`、`application/television/src/main/java/org/videolan/television/ui/MainTvActivity.kt`：手机与 Android TV 模式下应用启动时更新 M3U 并按需直接进入 IPTV 播放。
- `application/vlc-android/AndroidManifest.xml`：注册 `IptvActivity`。
- `application/app/build.gradle`：ABI split 保留 `arm64-v8a` 与 `armeabi-v7a`。
- `application/vlc-android/build.gradle`：关闭 release vital lint（规避 AGP 9.1.1 + Kotlin 2.2.10 的 lint UAST 崩溃）。

## 编译

```bash
cd /root/vlc-android
gradle --no-daemon :application:app:assembleRelease
```

产物（ABI split 同时生成 `arm64-v8a` 和 `armeabi-v7a` 两个独立 APK）：
- `application/app/build/outputs/apk/release/VLC-Android-3.7.2-arm64-v8a.apk` → `/root/VLC-Android-3.7.2-IPTV-arm64-v8a.apk`
- `application/app/build/outputs/apk/release/VLC-Android-3.7.2-armeabi-v7a.apk` → `/root/VLC-Android-3.7.2-IPTV-armeabi-v7a.apk`
