/**
 * dsh-session-backup —— 会话导出 / 导入（agent 工具）。
 *
 * 注册两个工具：
 *   - sessions_export {note?}               → POST /device/sessions/export
 *   - sessions_import {path?, overwrite?}   → POST /device/sessions/import
 *
 * 真正的打包/解包由 App 的 DeviceServer 完成（tar.gz 写到 /sdcard/DSH/exports，
 * 包含 sessions、storages/workspace.json 与 attachments/v1；导入只接受白名单路径、
 * 拒绝 .. / 绝对路径 / 链接，先校验后合并、失败回滚）。
 * 这里按 dsh-island 的约定读 $DSH_HOME/device.port 与 $DSH_HOME/.device-token，
 * 带着 X-Device-Token 访问 127.0.0.1:<port> 的 loopback 桥。
 *
 * 只依赖 node 内置模块 + @deepseek-ai/dsh-tools（profile 里已有）。
 */
import { request } from 'node:http';
import { readFileSync } from 'node:fs';
import { join } from 'node:path';
import { defineTool } from '@deepseek-ai/dsh-tools';

export const name = 'session-backup';

/** 工具注册表由 @deepseek-ai/dsh-tools 的服务提供。 */
export const inject = ['tools'];

const DEFAULTS = {
	/** 显式指定桥端口；0 表示读 $DSH_HOME/device.port。 */
	port: 0,
	/** 显式指定桥 token；空字符串表示读 $DSH_HOME/.device-token。 */
	token: '',
	/** 附件一并打包后大归档可能很慢；10 分钟上限仍可中断。 */
	timeoutMs: 600000,
	/** 显式指定 DSH_HOME（测试用）。 */
	dshHome: '',
};

/** DSH_HOME 由 App 的 NodeServer 设成 `<files>/home/.dsh`；拿不到就退回约定路径。 */
function resolveHome(config = {}) {
	if (typeof config.dshHome === 'string' && config.dshHome !== '') return config.dshHome;
	if (process.env.DSH_HOME) return process.env.DSH_HOME;
	return '/data/user/0/com.dsh.android/files/home/.dsh';
}

/** 令牌在 `$DSH_HOME/.device-token`（App 也会写到 `<files>/.device-token`）。 */
function readToken(config = {}) {
	if (typeof config.token === 'string' && config.token !== '') return config.token;
	const home = resolveHome(config);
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

/** device.port 由 DeviceServer 绑定成功后写入；读不到就返回 0。 */
function readPort(config = {}) {
	if (Number.isInteger(config.port) && config.port > 0 && config.port < 65536) return config.port;
	try {
		const raw = readFileSync(join(resolveHome(config), 'device.port'), 'utf8').trim();
		const port = Number.parseInt(raw, 10);
		if (Number.isInteger(port) && port > 0 && port < 65536 && String(port) === raw) return port;
	} catch {
		// 端口文件还没写或读不到
	}
	return 0;
}

/** 一次 loopback 请求；返回 {status, text, json}，网络错误以 Error 抛出。 */
function deviceRequest(method, path, payload, config = {}) {
	const port = readPort(config);
	if (!port) {
		return Promise.reject(new Error('device bridge unavailable: 读不到 $DSH_HOME/device.port'));
	}
	const token = readToken(config);
	if (!token) {
		return Promise.reject(new Error('device bridge unavailable: 读不到 $DSH_HOME/.device-token'));
	}
	const timeoutMs = Number.isFinite(config.timeoutMs) && config.timeoutMs > 0
		? config.timeoutMs
		: DEFAULTS.timeoutMs;
	const body = Buffer.from(JSON.stringify(payload ?? {}), 'utf8');
	return new Promise((resolve, reject) => {
		let settled = false;
		const finish = (fn, value) => {
			if (settled) return;
			settled = true;
			fn(value);
		};
		let req;
		try {
			req = request({
				host: '127.0.0.1',
				port,
				path,
				method,
				agent: false,
				headers: {
					'Content-Type': 'application/json; charset=utf-8',
					'Content-Length': body.length,
					'X-Device-Token': token,
					'Connection': 'close',
				},
			}, (res) => {
				const chunks = [];
				res.on('data', (chunk) => chunks.push(chunk));
				res.on('end', () => {
					const text = Buffer.concat(chunks).toString('utf8');
					let json = null;
					try { json = JSON.parse(text); } catch { /* 非 JSON 响应 */ }
					if (res.statusCode < 200 || res.statusCode >= 300) {
						const reason = json && typeof json.error === 'string' && json.error
							? json.error
							: text.trim().slice(0, 300);
						finish(reject, new Error(`device bridge ${res.statusCode}: ${reason || 'request failed'}`));
						return;
					}
					if (json === null) {
						finish(reject, new Error(`device bridge returned non-JSON (${res.statusCode}): ${text.slice(0, 200)}`));
						return;
					}
					finish(resolve, { status: res.statusCode, text, json });
				});
				res.on('error', (error) => finish(reject, error));
			});
			req.setTimeout(timeoutMs, () => {
				try { req.destroy(); } catch { /* ignore */ }
				finish(reject, new Error(`device bridge timeout after ${timeoutMs}ms: ${path}`));
			});
			req.on('error', (error) => finish(reject, error));
			req.end(body);
		} catch (error) {
			finish(reject, error);
		}
	});
}

/** sessions_export 的实现：POST /device/sessions/export。 */
export async function exportSessions(config = {}, note) {
	const payload = {};
	if (typeof note === 'string' && note.trim() !== '') payload.note = note.trim().slice(0, 500);
	const res = await deviceRequest('POST', '/device/sessions/export', payload, config);
	return res.json;
}

/** sessions_import 的实现：POST /device/sessions/import。 */
export async function importSessions(config = {}, archivePath, overwrite) {
	const payload = {};
	if (typeof archivePath === 'string' && archivePath.trim() !== '') payload.path = archivePath.trim();
	if (overwrite === true) payload.overwrite = true;
	const res = await deviceRequest('POST', '/device/sessions/import', payload, config);
	return res.json;
}

function formatBytes(bytes) {
	const n = Number(bytes) || 0;
	if (n >= 1024 * 1024) return `${(n / 1048576).toFixed(1)} MB`;
	if (n >= 1024) return `${(n / 1024).toFixed(1)} KB`;
	return `${n} B`;
}

export function apply(ctx, config = {}) {
	const merged = { ...DEFAULTS, ...config };

	ctx.tools.register(defineTool({
		name: 'sessions_export',
		description: 'Export every local DeepSeek Harness session directory (~/.dsh/sessions), '
			+ 'storages/workspace.json (archived / pinned / order state), and the attachment store '
			+ '(attachments/v1: image objects, file objects and file aliases) into one tar.gz under '
			+ '/sdcard/DSH/exports/dsh-sessions-<yyyyMMdd-HHmmss>.tar.gz (falls back to the app '
			+ 'private exports dir when shared storage is not writable). Lock files are excluded. '
			+ 'Returns {path, bytes, sessions, attachments, attachmentBytes, exportedAt}; pass the '
			+ 'returned path to sessions_import to restore on this or another install.',
		parameters: {
			note: {
				type: 'string',
				description: 'Optional short note stored in the archive manifest (e.g. "before 1.1.0 upgrade").',
			},
		},
		output: {
			schema: {
				type: 'object',
				additionalProperties: false,
				properties: {
					path: { type: 'string', required: true },
					bytes: { type: 'integer', required: true },
					sessions: { type: 'integer', required: true },
					attachments: { type: 'integer', required: true },
					attachmentBytes: { type: 'integer', required: true },
					exportedAt: { type: 'string', required: true },
					summary: { type: 'string', required: true },
				},
			},
			render: (_args, value) => [{ type: 'text', text: value.summary }],
		},
		async execute(args) {
			const res = await exportSessions(merged, args.note);
			const path = String(res.path ?? '');
			const sessions = Number(res.sessions) || 0;
			const bytes = Number(res.bytes) || 0;
			const attachments = Number(res.attachments) || 0;
			const attachmentBytes = Number(res.attachmentBytes) || 0;
			const exportedAt = String(res.exportedAt ?? '');
			return {
				path,
				bytes,
				sessions,
				attachments,
				attachmentBytes,
				exportedAt,
				summary: `已导出 ${sessions} 个会话${attachments > 0 ? `、${attachments} 个附件（${formatBytes(attachmentBytes)}）` : ''}（${formatBytes(bytes)}）到 ${path}`,
			};
		},
		presentCall: () => ({ card: 'generic', title: '导出会话', kind: 'other' }),
	}));

	ctx.tools.register(defineTool({
		name: 'sessions_import',
		description: 'Import sessions and attachments from a tar.gz produced by sessions_export (or a '
			+ 'compatible archive with sessions/<slug>/session-<id>/..., optional '
			+ 'storages/workspace.json, and optional attachments/v1/{objects,file-objects,files}). '
			+ 'Existing sessions are skipped by default; pass overwrite:true to replace them. '
			+ 'Attachments are content-addressed: only missing objects are added, existing files are '
			+ 'kept. Rejects path traversal, absolute paths, links, bad content hashes and '
			+ 'unrecognized entries, validates the whole archive before merging, and rolls back on '
			+ 'failure. Returns {imported, skipped, total, path, workspaceRestored, restartRequired, '
			+ 'attachmentsTotal, attachmentsImported, attachmentsSkipped, attachmentBytes, note}; '
			+ 'when workspace.json was restored, restart the harness for workspace state to apply.',
		parameters: {
			path: {
				type: 'string',
				description: 'Absolute path to the .tar.gz archive. Omit to use the newest dsh-sessions-*.tar.gz in /sdcard/DSH/exports.',
			},
			overwrite: {
				type: 'boolean',
				description: 'true: replace sessions that already exist; false (default): skip them.',
			},
		},
		output: {
			schema: {
				type: 'object',
				additionalProperties: false,
				properties: {
					imported: { type: 'integer', required: true },
					skipped: { type: 'integer', required: true },
					total: { type: 'integer', required: true },
					path: { type: 'string', required: true },
					overwrite: { type: 'boolean', required: true },
					workspaceRestored: { type: 'boolean', required: true },
					restartRequired: { type: 'boolean', required: true },
					attachmentsTotal: { type: 'integer', required: true },
					attachmentsImported: { type: 'integer', required: true },
					attachmentsSkipped: { type: 'integer', required: true },
					attachmentBytes: { type: 'integer', required: true },
					note: { type: 'string', required: true },
					summary: { type: 'string', required: true },
				},
			},
			render: (_args, value) => [{ type: 'text', text: value.summary }],
		},
		async execute(args) {
			const res = await importSessions(merged, args.path, args.overwrite === true);
			const imported = Number(res.imported) || 0;
			const skipped = Number(res.skipped) || 0;
			const total = Number(res.total) || 0;
			const path = String(res.path ?? '');
			const overwrite = res.overwrite === true;
			const workspaceRestored = res.workspaceRestored === true;
			const restartRequired = res.restartRequired === true;
			const attachmentsTotal = Number(res.attachmentsTotal) || 0;
			const attachmentsImported = Number(res.attachmentsImported) || 0;
			const attachmentsSkipped = Number(res.attachmentsSkipped) || 0;
			const attachmentBytes = Number(res.attachmentBytes) || 0;
			const note = String(res.note ?? '');
			return {
				imported,
				skipped,
				total,
				path,
				overwrite,
				workspaceRestored,
				restartRequired,
				attachmentsTotal,
				attachmentsImported,
				attachmentsSkipped,
				attachmentBytes,
				note,
				summary: `导入 ${imported} / 跳过 ${skipped}（共 ${total}）：${path}`
					+ (attachmentsTotal > 0
						? `；附件导入 ${attachmentsImported} / 跳过 ${attachmentsSkipped}（共 ${attachmentsTotal}，${formatBytes(attachmentBytes)}）`
						: '')
					+ (restartRequired ? '；workspace.json 已恢复，重启 harness 后生效' : '')
					+ (note ? `。${note}` : ''),
			};
		},
		presentCall: () => ({ card: 'generic', title: '导入会话', kind: 'other' }),
	}));
}

export const __test = {
	resolveHome,
	readToken,
	readPort,
	deviceRequest,
	exportSessions,
	importSessions,
	DEFAULTS,
};
