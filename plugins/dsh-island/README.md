# dsh-island 0.1.3 — 灵动岛 / 胶囊工作状态

把 DSH 的干活状态推到 Android 顶部胶囊/灵动岛：

| harness 事件 | 状态 | 胶囊显示 |
|---|---|---|
| `agent/status` running / `agent/pre-step` / `agent/request` / `agent/assistant-stream` | `thinking` | 鲸鱼尾巴 + `正在干活 · mm:ss`，第二行 `正在处理…` |
| `session/event` → `tool/call` | `tool` | 第二行显示工具名与参数摘要（如 `执行命令 bash · ls -la`） |
| `session/event` → `tool/result` | 回到 `thinking` | 全部 tool/result 到齐后回思考中 |
| `agent/request-finish`（DSH 0.4.0+；`reason.kind` 为 `error` / `aborted` 时；旧 0.2.x 的 `agent/request-error` 仍兼容） | `reconnecting` | `正在重连` + 连接中断提示；下一次 `assistant-stream` start 自动恢复 |
| `agent/turn-stopping` | `thinking`（收尾） | `正在收尾…` |
| `session/event` → `turn/end`（completed / aborted） | `done` | `已完成` / `已停止`，App 显示约 2 秒后收起消失 |
| `session/event` → `turn/end`（error） / `agent/error` | `error` | `出错了` + 错误摘要 |

每次状态变化（去重后）POST：

```
POST http://127.0.0.1:<$DSH_HOME/device.port>/device/island
X-Device-Token: <$DSH_HOME/.device-token>
Content-Type: application/json

{"state":"thinking|tool|reconnecting|done|error","text":"正在干活","detail":"正在处理…","ts":1766...}
```

- `agent/pre-step`、`agent/request`、`agent/request-finish`（以及旧宿主的 `agent/request-error`）都是 waterfall：必须调用 `next()` 并把结果原样返回，本插件不改变 agent 行为。
- 端口文件或令牌缺失、桥不可达时静默跳过；UI 推送失败不会影响 agent 主循环。
- 可通过 config 覆盖 `port` / `token` / `dshHome`（测试用）；默认按 `$DSH_HOME` 约定查找。

## 离线自测

```bash
/data/user/0/com.dsh.android/files/runtime/usr/bin/node check.mjs
```

覆盖事件映射、waterfall 透传、chunk 去重、端口/令牌缺失静默跳过、HTTP 头与 body 字段。

## 0.1.3：适配 DSH 0.4.0

- DSH 0.4.0 移除了 `agent/request-error`，改为每次请求尝试结束都派发 `agent/request-finish`（payload 带 `reason`，失败尝试为 `reason.kind = error | aborted` 且 `reason.failure` 带失败信息）。
- 新订阅 `agent/request-finish`：仅 `reason.kind` 为 `error` / `aborted` 时进入 `reconnecting`，其余结束原因不改状态；仍调用 `next()` 并透传返回值。旧 `agent/request-error` 监听保留给 0.2.x 宿主。
- 放宽 `peerDependencies` 到 `>=0.2.2-0 <0.5.0-0`，覆盖 DSH 0.4.0-rc.1。

## 0.1.2：错误只作为一次性通知

- `agent/error` 与 `turn/end(error)` 在发生的当下直接发布一次 `error`，不再把 `errorDetail`
  放进 `refresh()` 的全局优先级。已结束会话留下的旧错误不会再压住其他会话的 thinking/tool 更新。
- `agent/status running`、`agent/pre-step`、`agent/request`、`agent/request-error`、
  `assistant-stream start`、`tool/call`、`turn/start` 和 `agent/status idle` 都会清掉对应
  agent 的 `errorDetail`；`turn/end` 的 completed / aborted / blocked 同样清理。
- 回归用例见 `check.mjs` 的 2c、2d。

## 1.1.0：计时口径

- `POST /device/island` 的 JSON 增加 `startedAt`（毫秒 epoch）：取本轮 `session/event` → `turn/start` 的 `event.time`（缺失时退回当前时间），`tool/call`、`tool/result`、thinking↔tool 切换、`turn/end` 都沿用同一个 `startedAt`。
- 去重比较同时包含 `startedAt`：新一轮哪怕 state/text/detail 相同也会重发。
- App 侧 `IslandController` 把 `startedAt` 换算成 `uptimeMillis` 基数，标题计时、进度条与通知 `setShortCriticalText` 都从本轮用户消息开始算；`startedAt<=0` 时保持旧逻辑。
