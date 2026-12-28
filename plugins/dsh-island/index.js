/**
 * dsh-island —— DSH on Android 的灵动岛/胶囊工作状态源。
 *
 * 订阅 harness 的 agent 生命周期事件（`agent/status`、`agent/request`、
 * `agent/assistant-stream`、`agent/pre-step`、`agent/turn-stopping`、`agent/error`、
 * `agent/request-finish`（DSH 0.4.0+；旧宿主仍保留 `agent/request-error`）、`session/event`），
 * 归并成一个简单的状态机：
 *
 *   idle → thinking（请求/流式/无工具在跑）
 *        → tool（tool/call 开始，detail 带工具名与命令摘要；tool/result 结束回 thinking）
 *        → reconnecting（request-finish 的 error/aborted 失败 / 流断开）
 *        → done（turn/end 成功） / error（agent/error）
 *
 * 每次状态变化 POST 到 App 的 loopback 桥：
 *   POST http://127.0.0.1:<$DSH_HOME/device.port>/device/island
 *   X-Device-Token: <$DSH_HOME/.device-token>（或 $DSH_DEVICE_TOKEN）
 *   body: {"state":"thinking|tool|reconnecting|done|error","text":"…","detail":"…","ts":…}
 *
 * 端口或令牌缺失时静默跳过（不抛错、不刷日志）；App 的 loopback 桥不可达也吞掉，
 * 插件绝不能因为 UI 状态推送失败而影响 agent 主循环。
 *
 * 只依赖 node 内置模块（node:http / node:fs / node:path）—— 手机上没有 npm。
 */
import { request } from 'node:http';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';

export const name = 'island';

/** 没有服务依赖：事件都挂在根 ctx 上，根上下文能收到全部 agent 的 scope-filtered 事件。 */
export const inject = [];

export const STATES = ['idle', 'thinking', 'tool', 'reconnecting', 'done', 'error'];

/** 与 App 的 DeviceServer.PORTS 一致，只用于显式给出 port 的测试替身；正式路径读 device.port。 */
const PORTS = [3090, 3091, 3092, 3093, 3094, 3095, 3096];

const DEFAULTS = {
	/** 显式指定桥端口；0 表示读 $DSH_HOME/device.port。 */
	port: 0,
	/** 显式指定桥 token；空字符串表示读 $DSH_HOME/.device-token。 */
	token: '',
	/** 单次 HTTP 推送超时（毫秒）。 */
	timeoutMs: 1500,
	/** 调试日志：默认关闭。 */
	debug: false,
};

const TOOL_LABELS = {
	bash: '执行命令',
	shell: '执行命令',
	terminal: '执行命令',
	read: '读取文件',
	write: '写入文件',
	edit: '修改文件',
	apply_patch: '应用补丁',
	glob: '查找文件',
	grep: '搜索内容',
	read_image: '读取图片',
	ask_user_question: '等待回答',
	web_search: '搜索网页',
	web_fetch: '抓取网页',
	send_message: '发送消息',
	spawn_agent: '启动子代理',
	wait_agent: '等待子代理',
};

const SUMMARY_KEYS = [
	'command', 'cmd', 'script', 'code',
	'path', 'file_path', 'filePath', 'target',
	'pattern', 'query', 'url', 'prompt', 'question', 'description', 'title', 'text',
];

/** DSH_HOME 由 App 的 NodeServer 设成 `<files>/home/.dsh`；拿不到就退回约定路径。 */
function dshHome(config = {}) {
	if (typeof config.dshHome === 'string' && config.dshHome !== '') return config.dshHome;
	if (process.env.DSH_HOME) return process.env.DSH_HOME;
	return '/data/user/0/com.dsh.android/files/home/.dsh';
}

/** 令牌在 `$DSH_HOME/.device-token`（App 也会写到 `<files>/.device-token`）。 */
function readToken(config = {}) {
	if (typeof config.token === 'string' && config.token !== '') return config.token;
	const home = dshHome(config);
	const candidates = [
		join(home, '.device-token'),
		join(home, '..', '..', '.device-token'),
	];
	for (const path of candidates) {
		try {
			const token = readFileSync(path, 'utf8').trim();
			if (token) return token;
		} catch {
			// 下一个候选
		}
	}
	if (process.env.DSH_DEVICE_TOKEN) return process.env.DSH_DEVICE_TOKEN.trim();
	return '';
}

/** device.port 由 DeviceServer 绑定成功后写入；读不到就返回 0（静默跳过）。 */
function readPort(config = {}) {
	if (Number.isInteger(config.port) && config.port > 0 && config.port < 65536) return config.port;
	try {
		const raw = readFileSync(join(dshHome(config), 'device.port'), 'utf8').trim();
		const port = Number.parseInt(raw, 10);
		if (Number.isInteger(port) && port > 0 && port < 65536 && String(port) === raw) return port;
	} catch {
		// 端口文件还没写或读不到
	}
	return 0;
}

/** 一次 POST。`agent: false` 不复用连接：桥对每个请求都回 Connection: close。 */
function postIsland(port, token, payload, timeoutMs) {
	return new Promise((resolve) => {
		let settled = false;
		const done = (ok) => {
			if (settled) return;
			settled = true;
			resolve(ok);
		};
		try {
			const body = Buffer.from(JSON.stringify(payload), 'utf8');
			const req = request({
				host: '127.0.0.1',
				port,
				path: '/device/island',
				method: 'POST',
				agent: false,
				headers: {
					'Content-Type': 'application/json; charset=utf-8',
					'Content-Length': body.length,
					'X-Device-Token': token,
					'Connection': 'close',
				},
			}, (res) => {
				res.resume();
				res.on('end', () => done(res.statusCode >= 200 && res.statusCode < 300));
				res.on('error', () => done(false));
			});
			req.setTimeout(timeoutMs, () => {
				try { req.destroy(); } catch { /* ignore */ }
				done(false);
			});
			req.on('error', () => done(false));
			req.end(body);
		} catch {
			done(false);
		}
	});
}

/** 把一段文本收成单行并截断，避免 detail 撑爆胶囊。 */
function clip(value, max) {
	const text = String(value == null ? '' : value).replace(/\s+/g, ' ').trim();
	if (text.length <= max) return text;
	return text.slice(0, Math.max(1, max - 1)) + '…';
}

/** 从 tool/call 的原始 arguments JSON 里取一句人能看懂的摘要。 */
export function summarizeToolArguments(rawArguments) {
	let args = rawArguments;
	if (typeof rawArguments === 'string') {
		const trimmed = rawArguments.trim();
		if (trimmed.startsWith('{') || trimmed.startsWith('[')) {
			try { args = JSON.parse(trimmed); } catch { args = rawArguments; }
		}
	}
	if (args && typeof args === 'object' && !Array.isArray(args)) {
		for (const key of SUMMARY_KEYS) {
			const value = args[key];
			if (typeof value === 'string' && value.trim()) return clip(value, 52);
		}
		const keys = Object.keys(args);
		if (keys.length > 0) return clip(keys.join(', '), 40);
		return '';
	}
	if (typeof args === 'string') return clip(args, 52);
	return '';
}

/** 组装“执行 bash · pnpm test”这样的 detail。 */
export function describeTool(name, rawArguments) {
	const tool = clip(name || 'tool', 24);
	const label = TOOL_LABELS[tool];
	const summary = summarizeToolArguments(rawArguments);
	let detail;
	if (label && summary) detail = `${label} ${tool} · ${summary}`;
	else if (label) detail = `${label} ${tool}`;
	else if (summary) detail = `${tool} · ${summary}`;
	else detail = tool;
	return clip(detail, 72);
}

/** 从异常/失败对象里拿一句可读消息。 */
function errorMessage(error) {
	if (error == null) return '未知错误';
	if (typeof error === 'string') return clip(error, 64);
	if (typeof error === 'object') {
		if (typeof error.message === 'string' && error.message.trim()) return clip(error.message, 64);
		if (typeof error.reason === 'string' && error.reason.trim()) return clip(error.reason, 64);
		if (typeof error.code === 'string' && error.code.trim()) return clip(error.code, 64);
		if (error.failure && typeof error.failure === 'object') {
			if (typeof error.failure.message === 'string') return clip(error.failure.message, 64);
			if (typeof error.failure.code === 'string') return clip(error.failure.code, 64);
		}
	}
	return '未知错误';
}

/** 请求失败时判断是不是连接层问题（用来给 detail 一个更贴切的中文）。 */
function reconnectDetail(failure) {
	const raw = failure && typeof failure === 'object'
		? `${failure.code || ''} ${failure.message || ''}`
		: String(failure || '');
	const net = /ECONN|ETIMEDOUT|ENOTFOUND|EPIPE|socket|network|reset|disconnect|timeout|abort|fetch failed|连接|超时|重置|断开/i.test(raw);
	if (net) return '连接中断，正在重连…';
	const code = failure && typeof failure.code === 'string' ? failure.code : '';
	return code ? `请求失败（${clip(code, 24)}），正在重试…` : '请求失败，正在重试…';
}

function defaultLabel(state) {
	switch (state) {
		case 'thinking': return '正在干活';
		case 'tool': return '正在干活';
		case 'reconnecting': return '正在重连';
		case 'done': return '已完成';
		case 'error': return '出错了';
		default: return '';
	}
}

/**
 * 状态机本体（与 cordis 解耦，方便离线单测）。
 *
 * @param {object} options
 * @param {(payload: {state:string,text:string,detail:string,ts:number,startedAt:number}) => any} options.send
 * @param {() => number} [options.now]
 */
export function createIslandCore({ send, now = Date.now }) {
	/** 每个 agent/session 一条记录；key 是 agent.id（等于 session.id）。 */
	const agents = new Map();
	/** 最近一次发布出去的快照（用于去重；startedAt 也参与比较，新一轮必须重发）。 */
	let last = { state: 'idle', text: '', detail: '', startedAt: 0 };
	/** done/error 之后 agent/status idle 不能把“已完成/出错了”覆盖掉。 */
	let resting = false;
	let lastToolCallId = '';
	let toolSerial = 0;

	function record(id) {
		const key = id == null ? 'default' : String(id);
		let rec = agents.get(key);
		if (!rec) {
			rec = {
				active: false,
				startedAt: 0,
				tools: new Map(), // callId -> {name, detail, order}
				latestTool: '',
				reconnect: false,
				reconnectDetail: '',
				errorDetail: '',
				finishing: false,
			};
			agents.set(key, rec);
		}
		return rec;
	}

	/** 发布快照；相同内容（含 startedAt）不重复 POST。 */
	function publish(state, detail, text, startedAt) {
		const next = {
			state,
			text: text == null ? defaultLabel(state) : String(text),
			detail: clip(detail == null ? '' : detail, 80),
			startedAt: Number.isFinite(startedAt) && startedAt > 0 ? Math.round(startedAt) : 0,
		};
		if (state === last.state && next.text === last.text && next.detail === last.detail
			&& next.startedAt === last.startedAt) return false;
		last = next;
		const payload = {
			state: next.state,
			text: next.text,
			detail: next.detail,
			ts: now(),
			startedAt: next.startedAt,
		};
		try {
			const result = send(payload);
			if (result && typeof result.catch === 'function') result.catch(() => {});
		} catch {
			// UI 推送永远不能反向影响 agent
		}
		return true;
	}

	/**
	 * 错误只在出错事件发生的此刻发布一次（见 publishError），不进入 refresh 的全局优先级。
	 *
	 * 旧实现每次 refresh 都优先扫描所有 agent 的 errorDetail，已结束会话留下的错误会
	 * 永久压住之后所有会话的 thinking/tool 更新。错误不是可查询的历史状态，而是一次
	 * 通知：下一次活跃事件（running/请求/工具）会清掉它并接管岛屿。
	 */
	function publishError(rec) {
		if (!rec || !rec.errorDetail) return;
		resting = true;
		publish('error', rec.errorDetail, '出错了', rec.startedAt);
	}

	/** 进入重连态；下一次 assistant-stream start / request / tool 会清掉它。 */
	function markReconnect(agent, failure) {
		const rec = record(agent && agent.id);
		rec.reconnect = true;
		rec.reconnectDetail = reconnectDetail(failure);
		rec.active = true;
		rec.errorDetail = '';
		refresh();
	}

	/** 按优先级把当前活跃 agent 的现状折成一个状态并发布；历史错误不参与。 */
	function refresh() {
		const all = [...agents.values()];
		const reconnecting = all.find((r) => r.reconnect);
		if (reconnecting) {
			resting = false;
			publish('reconnecting', reconnecting.reconnectDetail || '连接中断，正在重连…', '正在重连',
				reconnecting.startedAt);
			return;
		}
		let latest = null;
		let latestRec = null;
		for (const r of all) {
			if (!r.latestTool) continue;
			const tool = r.tools.get(r.latestTool);
			if (tool && (!latest || tool.order > latest.order)) {
				latest = tool;
				latestRec = r;
			}
		}
		if (latest && latestRec) {
			resting = false;
			publish('tool', latest.detail, '正在干活', latestRec.startedAt);
			return;
		}
		const active = all.find((r) => r.active);
		if (active) {
			resting = false;
			const detail = active.finishing ? '正在收尾…' : '正在处理…';
			publish('thinking', detail, '正在干活', active.startedAt);
			return;
		}
		// 没有任何 active：保留 done/error 让 App 自己定时收起；只有从未进入过工作态才回到 idle。
		if (!resting) publish('idle', '', '', 0);
	}

	function resetAgent(id, startedAt) {
		const rec = record(id);
		rec.active = true;
		rec.startedAt = Number.isFinite(startedAt) && startedAt > 0 ? Math.round(startedAt) : now();
		rec.tools.clear();
		rec.latestTool = '';
		rec.reconnect = false;
		rec.reconnectDetail = '';
		rec.errorDetail = '';
		rec.finishing = false;
		return rec;
	}

	return {
		/** 仅测试/诊断用：当前快照。 */
		get snapshot() { return { ...last }; },

		onStatus(payload) {
			const { agent, status } = payload || {};
			const id = agent && agent.id;
			if (status === 'running') {
				const rec = record(id);
				const wasResting = resting;
				if (!rec.active || wasResting) resetAgent(id);
				rec.errorDetail = '';
				resting = false;
				// 新的一轮开始前清掉旧的错误/完成态（同一 agent 上一次 error 的记录）。
				refresh();
				return;
			}
			if (status === 'idle') {
				const rec = agents.get(id == null ? 'default' : String(id));
				if (rec) {
					rec.active = false;
					rec.tools.clear();
					rec.latestTool = '';
					rec.reconnect = false;
					rec.finishing = false;
					// 错误是“刚发生”的一次性通知：idle 后清掉 detail，岛屿停在 error 靠 resting 保持。
					rec.errorDetail = '';
				}
				// 如果 turn/end 已发布 done/error，这里不会覆盖它；若没有 turn/end（被丢弃的唤醒）则回 idle。
				if (!resting) refresh();
			}
		},

		onPreStep(payload, next) {
			const rec = record(payload && payload.agent && payload.agent.id);
			if (!rec.startedAt) rec.startedAt = now();
			rec.active = true;
			rec.finishing = false;
			rec.errorDetail = '';
			refresh();
			return next();
		},

		onRequest(payload, next) {
			const rec = record(payload && payload.agent && payload.agent.id);
			if (!rec.startedAt) rec.startedAt = now();
			rec.active = true;
			rec.reconnect = false;
			rec.finishing = false;
			rec.errorDetail = '';
			refresh();
			return next();
		},

		onAssistantStream(payload) {
			const frame = payload && payload.frame;
			const rec = record(payload && payload.agent && payload.agent.id);
			if (!rec.startedAt) rec.startedAt = now();
			rec.active = true;
			if (frame && frame.type === 'start') {
				rec.reconnect = false;
				rec.finishing = false;
				rec.errorDetail = '';
			}
			// chunk 帧非常密，refresh 有去重，不会每条都发 HTTP。
			if (!frame || frame.type === 'start' || frame.type === 'end') refresh();
		},

		/**
		 * DSH 0.4.0：`agent/request-finish` 取代 `agent/request-error`，每次请求尝试结束都会
		 * 派发（不管成功失败）。只有 `reason.kind` 为 `error` / `aborted` 的失败尝试才进入重连态，
		 * 错误信息在 `reason.failure`（失败尝试必带）；其余结束原因原样把控制权交还后续策略。
		 */
		onRequestFinish(payload, next) {
			const reason = payload && payload.reason;
			if (reason && (reason.kind === 'error' || reason.kind === 'aborted')) {
				markReconnect(payload && payload.agent, reason.failure);
			}
			// waterfall：必须调用 next() 并把结果原样返回，不能吞掉重试/恢复策略。
			return next();
		},

		/** 兼容 DSH 0.2.x 宿主；0.4.0 起该事件已移除，不会触发。 */
		onRequestError(payload, next) {
			markReconnect(payload && payload.agent, payload && payload.failure);
			// 必须把控制权交还给 waterfall 上后续的恢复策略（默认 undefined = 终止并走 agent/error）。
			return next();
		},

		onTurnStopping(payload) {
			const rec = record(payload && payload.agent && payload.agent.id);
			if (rec.active && rec.tools.size === 0) {
				rec.finishing = true;
				refresh();
			}
		},

		onError(payload) {
			const rec = record(payload && payload.agent && payload.agent.id);
			rec.active = false;
			rec.tools.clear();
			rec.latestTool = '';
			rec.reconnect = false;
			rec.finishing = false;
			rec.errorDetail = errorMessage(payload && payload.error);
			// 只在此刻发布，不调用 refresh：否则会把别的活跃会话状态当成本次错误之后的覆盖。
			publishError(rec);
		},

		onSessionEvent(session, event) {
			if (!event || typeof event.type !== 'string') return;
			const id = session && session.id;
			const rec = record(id);
			switch (event.type) {
				case 'turn/start': {
					const fresh = resetAgent(id,
						event && typeof event.time === 'number' && event.time > 0 ? event.time : now());
					resting = false;
					refresh();
					void fresh;
					break;
				}
				case 'tool/call': {
					const data = event.data || {};
					const callId = data.callId == null ? `call-${++toolSerial}` : String(data.callId);
					const detail = describeTool(data.name, data.arguments);
					rec.tools.set(callId, { name: data.name, detail, order: ++toolSerial });
					rec.latestTool = callId;
					rec.finishing = false;
					rec.active = true;
					rec.errorDetail = '';
					lastToolCallId = callId;
					refresh();
					break;
				}
				case 'tool/result': {
					const data = event.data || {};
					const message = data.message || {};
					const source = message.source || {};
					const rawCallId = message.toolCallId != null ? message.toolCallId
						: (source.callId != null ? source.callId
							: (data.callId != null ? data.callId : null));
					const callId = rawCallId != null ? String(rawCallId) : '';
					if (callId) rec.tools.delete(callId);
					else rec.tools.delete(lastToolCallId);
					if (!rec.tools.has(rec.latestTool)) {
						// 选剩下最新的一个（并行工具调用时继续显示）
						let newest = '';
						let order = -1;
						for (const [key, value] of rec.tools) {
							if (value.order > order) { order = value.order; newest = key; }
						}
						rec.latestTool = newest;
					}
					refresh();
					break;
				}
				case 'turn/end': {
					const reason = (event.data && event.data.reason) || {};
					rec.active = false;
					rec.tools.clear();
					rec.latestTool = '';
					rec.reconnect = false;
					rec.finishing = false;
					if (reason.kind === 'error') {
						if (!rec.errorDetail) rec.errorDetail = errorMessage(reason.error || '本轮出错');
						publishError(rec);
					} else if (reason.kind === 'aborted') {
						rec.errorDetail = '';
						resting = true;
						publish('done', '已停止', '已停止', rec.startedAt);
					} else if (reason.kind === 'blocked') {
						rec.errorDetail = '';
						resting = false;
						publish('idle', '', '', 0);
					} else {
						rec.errorDetail = '';
						resting = true;
						publish('done', '本轮已完成', '已完成', rec.startedAt);
					}
					break;
				}
				default:
					break;
			}
		},
	};
}

/** 正式推送器：每次读 device.port / .device-token；缺失或失败都静默跳过。 */
function makeBridgeSender(config) {
	return (payload) => {
		const port = readPort(config);
		if (!port) return Promise.resolve(false);
		const token = readToken(config);
		if (!token) return Promise.resolve(false);
		return postIsland(port, token, payload, config.timeoutMs || DEFAULTS.timeoutMs).then((ok) => {
			if (config.debug && !ok) console.error(`[dsh-island] POST /device/island failed (port ${port})`);
			return ok;
		});
	};
}

export function apply(ctx, config = {}) {
	const merged = { ...DEFAULTS, ...config };
	const send = makeBridgeSender(merged);
	const core = createIslandCore({ send });
	const disposers = [];
	const on = (event, fn) => {
		try {
			const dispose = ctx.on(event, fn);
			if (typeof dispose === 'function') disposers.push(dispose);
		} catch (error) {
			if (merged.debug) console.error(`[dsh-island] subscribe ${event} failed: ${error}`);
		}
	};
	on('agent/status', (payload) => core.onStatus(payload));
	on('agent/pre-step', (payload, next) => core.onPreStep(payload, next));
	on('agent/request', (payload, next) => core.onRequest(payload, next));
	on('agent/assistant-stream', (payload) => core.onAssistantStream(payload));
	on('agent/request-finish', (payload, next) => core.onRequestFinish(payload, next));
	on('agent/request-error', (payload, next) => core.onRequestError(payload, next));
	on('agent/turn-stopping', (payload) => core.onTurnStopping(payload));
	on('agent/error', (payload) => core.onError(payload));
	on('session/event', (session, event) => core.onSessionEvent(session, event));

	ctx.on('dispose', () => {
		for (const dispose of disposers) {
			try { dispose(); } catch { /* ignore */ }
		}
	});
	return core;
}

export const __test = {
	createIslandCore,
	makeBridgeSender,
	dshHome,
	readToken,
	readPort,
	postIsland,
	summarizeToolArguments,
	describeTool,
	reconnectDetail,
	PORTS,
};
