# DSH for Android 1.2.1（内嵌 DSH 0.4.0-rc.1）

1.2.1 是基于 1.2.0 的修复版：包含 1.2.0 的全部 0.4 适配变更，并修复侧边栏与设置页叠层。

- 包名：`com.dsh.android`
- versionCode：`10201`
- versionName：`1.2.1+dsh.0.4.0-rc.1`
- APK：`DSH-Android-v1.2.1-dsh0.4.0-rc.1.apk`，380,815,745 B
- SHA-256：`75fc3df5e4d84864714c4b95f29e45a4eb216822a0cc8bdb60237903b825591f`
- 签名证书 SHA-256：`39:A5:81:A1:97:43:29:1C:2E:38:8F:19:90:CF:0C:FF:5A:B9:DA:55:D6:34:5A:E0:B8:11:33:25:B9:67:66:58`（与 1.1.0 相同，可直接覆盖升级）

## 变更

### DSH 与界面

- 内嵌 DSH 升级到 `0.4.0-rc.1`，移动端适配 `dsh-web-mobile` 3.3.7。
- 修复模型/推理菜单在 Android WebView 中纵向落到屏幕顶部的问题。
- 修复从侧边栏右下角齿轮打开「设置」时，侧边栏抽屉未收起、与设置页重叠的问题。
- 修复 KSU root 自动识别需要手动点「提权通道」的问题。

### 启动与工作区

- 首次启动缺少「所有文件访问」权限时不再直接启动失败：自动进入系统授权页，授权返回后启动服务。
- 首次默认工作区改为指向 `/storage/emulated/0/DSH`（通过 `DSH_ANDROID_DEFAULT_WORKSPACE`），不再依赖 Android 上不存在的 `xdg-user-dir`。

### 插件

- 内置 `dsh-island` 0.1.3、`dsh-session-backup` 0.1.2、`dsh-attachment-maintenance` 0.1.2、`dsh-speech-sherpa` 0.1.3。
- 随包内置 `dsh-purge-community` 1.9.4（MIT）；升级时旧 `dsh-purge` bundle 自动迁移为 `dsh-purge-community`，旧插入行清理。
- `dsh-plugin-memory` **不随包发布**。已有本地 profile 可继续安装/升级（0.4 需 0.22.4）。
- 启用官方 `@deepseek-ai/dsh-experimental-voice-input-bundle`；`dsh-speech-sherpa` 不再 pending，输入栏显示麦克风。
- 侧载收件箱按包名隔离：正式包用 `/sdcard/DSH/plugins`，beta 包用 `/sdcard/DSH/plugins-beta2`。

## 升级注意

- 从 1.1.0 覆盖安装不需要卸载；登录/会话/记忆/工作区数据应保留。
- 升级后进入 Purge 面板重新点一次「应用」并重启 DSH 服务；新 runtime 解包后补丁需要重新落盘。
- 1.2.1 重新解包 runtime，覆盖安装后 Purge 同样需要重新应用并重启。
- 本地 memory 建议使用 0.22.4（不随包）。
- 首次安装会要求「所有文件访问」权限，授权后自动继续。

## 许可

`dsh-purge-community` 的 MIT 许可、NOTICE、CONTRIBUTORS 以及内嵌 LiangShen（Apache-2.0）与 redteam 上游声明已随包保留，并写入 `THIRD-PARTY.md`、`payload/THIRD-PARTY-NOTICES.md` 与运行时 `THIRD-PARTY-NOTICES.md`。
