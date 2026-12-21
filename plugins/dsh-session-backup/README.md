# dsh-session-backup 0.1.1 — 会话导出 / 导入

给 AI 两个工具，不碰终端也能备份/恢复会话与附件：

| 工具 | 参数 | 调用的 App 接口 | 返回 |
|---|---|---|---|
| `sessions_export` | `note?`（写进 manifest） | `POST /device/sessions/export` | `{path, bytes, sessions, attachments, attachmentBytes, exportedAt, summary}` |
| `sessions_import` | `path?`（省略=最新导出）、`overwrite?`（默认 false） | `POST /device/sessions/import` | `{imported, skipped, total, path, overwrite, workspaceRestored, restartRequired, attachmentsTotal, attachmentsImported, attachmentsSkipped, attachmentBytes, note, summary}` |

插件只做转发：按 `dsh-island` 的约定读 `$DSH_HOME/device.port` 与
`$DSH_HOME/.device-token`，带 `X-Device-Token` 请求 `127.0.0.1:<port>` 上的 loopback
桥；单次桥请求超时 **10 分钟**（`timeoutMs` 默认 `600000`，可在插件 config 覆盖）。
真正的 tar.gz 打包/解包、路径与内容校验、回滚在 App 的 `SessionBackup.java` 里：

- 归档布局（`dsh-sessions-v2`）：
  - `manifest.json` — `{format, exportedAt, sessions, attachments, attachmentBytes, appVersion, dshVersion, note}`，`format` 为 `dsh-sessions-v2`
  - `sessions/<project-slug>/session-<id>/...` — 主会话 `session-<uuid>` 与子代理 `<uuid>` 目录；跳过 `session.lock` / `session.lock.d`
  - `storages/workspace.json` — 归档 / 置顶 / 顺序（如果存在）
  - `attachments/v1/objects/<2hex>/<64hex>` — 图片等对象
  - `attachments/v1/file-objects/<2hex>/<64hex>` — 文件对象
  - `attachments/v1/files/<2hex>/<64hex>/<name>` — 文件别名（导出时按普通文件内容写出，不写链接）
- 附件导出：把 `attachments/v1` 下的 objects / file-objects / files 全部打包，**不按会话引用筛选**；
  `files/` 别名与对象各算一个文件，`attachments` / `attachmentBytes` 即归档中附件文件数与字节数。
  附件根、objects/file-objects/files 及哈希目录必须是真实目录；目录符号链接跳过，文件级符号链接
  只跟随指向附件库内部的目标（库外或损坏的跳过）。每个附件写归档时都会重新计算 SHA-256 并与
  路径哈希比对；任一不符就导出失败并清理临时归档，不会产出一个导入时才失败的包。
- 导出落盘：`/sdcard/DSH/exports/dsh-sessions-<yyyyMMdd-HHmmss>.tar.gz`（共享存储
  不可写时退到 App 私有 `files/exports/`）。
- 导入兼容：`dsh-sessions-v2`、无附件的 `dsh-sessions-v1`，以及旧扁平布局
  `--<slug>--/session-<id>/...`（自动映射到 `sessions/<slug>/...`）。
- 导入校验：拒绝绝对路径、`..`、反斜杠、符号/硬链接、未识别条目与重复条目；只接受
  `sessions/<slug>/session-<id>/...`、旧扁平布局、`storages/workspace.json`、`manifest.json`，
  以及附件白名单 `attachments/v1/{objects,file-objects}/<2hex>/<64hex>` 与
  `attachments/v1/files/<2hex>/<64hex>/<name>`（两位前缀须等于哈希前两位）。附件文件按
  **内容 SHA-256 与路径哈希比对**，不一致整包拒绝（400）；解压总量上限 16 GB、条目上限 200000。
  `session.lock` / `session.lock.d` 条目会被剥离（与导出一致）。先解到临时目录并全部校验，
  再合并进 `~/.dsh`；附件写入目标的规范路径必须位于 DSH_HOME 内且不经过目标机已有的符号链接
  目录，否则整包失败并回滚。失败自动回滚（新会话、覆盖前的旧会话、本次新增的附件与 `workspace.json`）。
- 会话与 workspace：默认跳过已存在会话，`overwrite:true` 覆盖；归档含 `workspace.json`
  时写回。附件始终**只补缺失、不覆盖已有**（不受 `overwrite` 影响）；`attachmentsTotal`
  为归档附件数，`attachmentsImported` / `attachmentsSkipped` 为本次新增 / 已存在跳过的数量，
  `attachmentBytes` 为本次实际写入的附件字节数。导入写回的是普通文件，不重建 `files/` 的
  相对符号链接（别名去重仍归 `dsh-attachment-maintenance`）。
- 权限/属主：导入目录 0700、文件 0600，属主是当前 App uid（由导入进程创建）。
- 会话可见性：`dsh-session-persistence` 的 `list()` 每次扫盘并读每个会话的头部帧，
  所以导入的新会话无需重启就会出现在会话列表。`storages/workspace.json` 由运行中的
  workspace 注册表在内存持有，恢复后接口返回 `restartRequired:true`，重启 harness 生效。
- `path` 必须是绝对路径且为 `.tar.gz` / `.tgz`；省略时取 `/sdcard/DSH/exports` 中最新的
  `dsh-sessions-*.tar.gz`（若导出落在 App 私有目录，请显式传 `path`）。

## 离线自测

```bash
node check.mjs
```

目录需能解析 `@deepseek-ai/dsh-tools`（已装进 profile，或临时提供 `node_modules`）。
覆盖：工具注册与 schema（含附件返回字段）、读端口/token、请求头与 body、返回值与 summary 渲染、
400/500 错误透传、缺配置报错。假桥 + 临时目录，不碰真实 `~/.dsh`。

## 0.1.1：附件备份与 10 分钟超时

- 导出把 `attachments/v1`（图片对象、文件对象、文件别名）一并打进归档，返回新增
  `attachments` / `attachmentBytes`；summary 有附件时带附件数与大小。
- 导入合并附件（按内容哈希校验、只补缺失、不覆盖已有），返回新增 `attachmentsTotal` /
  `attachmentsImported` / `attachmentsSkipped` / `attachmentBytes`，summary 带附件导入统计；
  归档兼容 v1 与旧扁平布局。
- 单次桥请求超时从 120 秒放宽到 10 分钟（`600000` ms）；超时后请求被中断并报错。
