# DSH for Android 1.2.0（内嵌 DSH 0.4.0-rc.1）

- 包名：`com.dsh.android`
- versionCode：`10200`
- versionName：`1.2.0+dsh.0.4.0-rc.1`
- APK：`DSH-Android-v1.2.0-dsh0.4.0-rc.1.apk`
- SHA-256：`dd9755508e3ba40b56493c7a41ae560314a897d5b7683c1c8a4edc2dd959b522`
- 签名证书 SHA-256：`39:A5:81:A1:97:43:29:1C:2E:38:8F:19:90:CF:0C:FF:5A:B9:DA:55:D6:34:5A:E0:B8:11:33:25:B9:67:66:58`（与 1.1.0 相同，可直接覆盖升级）

## 本次变化

- 内嵌 DSH 升级到 `0.4.0-rc.1`，移动端适配 `dsh-web-mobile` 3.3.7。
- 修复模型/推理菜单在 Android WebView 中纵向落到屏幕顶部的问题。
- 修复 KSU root 自动识别需要手动点「提权通道」的问题。
- 首次启动缺少「所有文件访问」权限时不再直接启动失败：自动进入系统授权页，授权返回后启动服务。
- 首次默认工作区改为指向 `/storage/emulated/0/DSH`（通过 `DSH_ANDROID_DEFAULT_WORKSPACE`），不再依赖 Android 上不存在的 `xdg-user-dir`。
- 开启官方 voice-input bundle，`dsh-speech-sherpa` 不再 pending；输入栏显示麦克风按钮（实际 ASR 需用户自行测试）。
- beta 侧载收件箱按包名隔离：正式包仍用 `/sdcard/DSH/plugins`，beta 包用 `/sdcard/DSH/plugins-beta2`，旧侧载插件不再混入 beta profile。
- 正式包随包自带 `dsh-purge-community` 1.9.4（MIT）；`dsh-plugin-memory` **不随包分发**。

## 升级注意

- 从 1.1.0 覆盖安装不需要卸载；登录/会话/记忆/工作区数据应保留。
- 旧 profile 的 `dsh-purge` bundle 会自动迁移为 `dsh-purge-community`，旧 `dsh-purge` 插入行会被清理；进入 Purge 面板后需要重新点一次「应用」并重启 DSH 服务让补丁落到新 runtime。
- `dsh-plugin-memory` 不随 1.2.0 发布包提供。之前本地装过 memory 的用户，如继续使用建议换成适配 0.4 的 0.22.4；本机（用户指定）保留本地安装。
- 首次安装会要求「所有文件访问」权限，授权后自动继续。

## 内置插件

- 自有插件：`dsh-island` 0.1.3、`dsh-session-backup` 0.1.2、`dsh-attachment-maintenance` 0.1.2、`dsh-speech-sherpa` 0.1.3
- 随包第三方：`dsh-purge-community` 1.9.4（MIT）
- 运行时载荷：`dsh-screen-operate` 0.1.5、`dsh-web-mobile` 3.3.7
- 未随包：`dsh-plugin-memory`

## 许可与声明

`dsh-purge-community` 的 MIT 许可、NOTICE、CONTRIBUTORS 以及内嵌 LiangShen（Apache-2.0）与 redteam 上游声明已随包保留，并写入 `THIRD-PARTY.md`、`payload/THIRD-PARTY-NOTICES.md` 与运行时 `THIRD-PARTY-NOTICES.md`。
