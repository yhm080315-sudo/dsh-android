/**
 * dsh-session-backup 的离线自测：假 DeviceServer（本机 http）+ 临时 DSH_HOME。
 *
 * 覆盖：
 *   1. apply() 注册 sessions_export / sessions_import 两个工具，schema 可编译；
 *   2. 读 $DSH_HOME/device.port 与 .device-token，请求带 X-Device-Token；
 *   3. sessions_export 发送 {note}，正确渲染返回字段与 summary；
 *   4. sessions_import 发送 {path, overwrite}，处理 restartRequired 文案；
 *   5. 服务端 400 / 缺 token 时 execute 抛错，错误信息可读。
 *
 * 跑法（设备上，App 的 node；目录需能解析 @deepseek-ai/dsh-tools）：
 *   node check.mjs
 * 退出码 0 = 全过。
 */
import { createServer } from 'node:http';
import { mkdtempSync, mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { apply, exportSessions, __test } from './index.js';

let failed = 0;
let passed = 0;

function check(condition, good, bad) {
	if (condition) {
		passed += 1;
		console.log('  ok:', good);
	} else {
		failed += 1;
		console.log('  FAIL:', bad);
	}
}

function startFakeBridge(state) {
	return new Promise((resolve) => {
		const server = createServer((req, res) => {
			const chunks = [];
			req.on('data', (c) => chunks.push(c));
			req.on('end', () => {
				const raw = Buffer.concat(chunks).toString('utf8');
				let body = null;
				try { body = raw ? JSON.parse(raw) : null; } catch { body = raw; }
				state.requests.push({
					method: req.method,
					url: req.url,
					token: req.headers['x-device-token'] || '',
					body,
				});
				if (req.headers['x-device-token'] !== 'test-token-123') {
					res.writeHead(401, { 'Content-Type': 'application/json' });
					res.end(JSON.stringify({ error: 'unauthorized: bad or missing token' }));
					return;
				}
				if (req.url === '/device/sessions/export') {
					if (state.failExport) {
						res.writeHead(500, { 'Content-Type': 'application/json' });
						res.end(JSON.stringify({ error: 'disk full' }));
						return;
					}
					res.writeHead(200, { 'Content-Type': 'application/json' });
					res.end(JSON.stringify({
						ok: true,
						path: '/sdcard/DSH/exports/dsh-sessions-20261221-100000.tar.gz',
						bytes: 12345,
						sessions: 42,
						attachments: 7,
						attachmentBytes: 45678,
						exportedAt: '2026-12-21T02:00:00Z',
					}));
					return;
				}
				if (req.url === '/device/sessions/import') {
					if (state.failImport) {
						res.writeHead(400, { 'Content-Type': 'application/json' });
						res.end(JSON.stringify({ error: 'unsafe path in archive refused: ../x' }));
						return;
					}
					res.writeHead(200, { 'Content-Type': 'application/json' });
					res.end(JSON.stringify({
						ok: true,
						imported: 3,
						skipped: 1,
						total: 4,
						path: (body && body.path) || '/sdcard/DSH/exports/dsh-sessions-20261221-100000.tar.gz',
						overwrite: !!(body && body.overwrite),
						workspaceRestored: true,
						restartRequired: true,
						attachmentsTotal: 5,
						attachmentsImported: 4,
						attachmentsSkipped: 1,
						attachmentBytes: 9876,
						note: 'restart harness for workspace.json',
						sessions: [],
					}));
					return;
				}
				res.writeHead(404, { 'Content-Type': 'application/json' });
				res.end(JSON.stringify({ error: 'unknown endpoint' }));
			});
		});
		server.listen(0, '127.0.0.1', () => {
			resolve({ server, port: server.address().port });
		});
	});
}

console.log('== 工具注册 ==');
const registered = [];
const fakeCtx = {
	tools: {
		register(tool) {
			registered.push(tool);
		},
	},
};
apply(fakeCtx, { port: 1, token: 'x' });
check(registered.length === 2, 'apply() 注册了两个工具', `注册数量不对：${registered.length}`);
const byName = new Map(registered.map((t) => [t.name, t]));
const expTool = byName.get('sessions_export');
const impTool = byName.get('sessions_import');
check(!!expTool && expTool.parameters?.properties?.note?.type === 'string', 'sessions_export 有可选 note 参数', 'sessions_export schema 不对');
check(!!impTool && impTool.parameters?.properties?.path?.type === 'string'
	&& impTool.parameters?.properties?.overwrite?.type === 'boolean', 'sessions_import 有 path/overwrite 参数', 'sessions_import schema 不对');
check(impTool && !(impTool.parameters?.required || []).includes('path'), 'sessions_import 的 path 可省略（用最新导出）', 'path 不应为必填');
check(expTool?.output?.schema?.properties?.path && expTool?.output?.schema?.properties?.sessions
	&& expTool?.output?.schema?.properties?.attachments, '导出输出 schema 完整', '导出输出 schema 缺字段');
check(impTool?.output?.schema?.properties?.imported && impTool?.output?.schema?.properties?.restartRequired
	&& impTool?.output?.schema?.properties?.attachmentsImported, '导入输出 schema 完整', '导入输出 schema 缺字段');

console.log('== 桥请求 / 返回渲染 ==');
{
	const home = mkdtempSync(join(tmpdir(), 'dsh-sb-'));
	const state = { requests: [] };
	const { server, port } = await startFakeBridge(state);
	try {
		writeFileSync(join(home, 'device.port'), String(port));
		writeFileSync(join(home, '.device-token'), 'test-token-123\n');
		const config = { dshHome: home };
		check(__test.readPort(config) === port, 'readPort 读到 device.port', 'readPort 读错');
		check(__test.readToken(config) === 'test-token-123', 'readToken 去空白读 token', 'readToken 读错');

		const tools = [];
		apply({ tools: { register: (t) => tools.push(t) } }, config);
		const exp = tools.find((t) => t.name === 'sessions_export');
		const imp = tools.find((t) => t.name === 'sessions_import');

		const expValue = await exp.execute({ note: 'before upgrade' });
		check(expValue.sessions === 42 && expValue.bytes === 12345, 'export 返回值透传', `export 返回不对：${JSON.stringify(expValue)}`);
		check(expValue.attachments === 7 && expValue.attachmentBytes === 45678, 'export 附件字段透传', `export 附件字段不对：${JSON.stringify(expValue)}`);
		check(expValue.summary.includes('42') && expValue.summary.includes('7 个附件')
			&& expValue.summary.includes('dsh-sessions-20261221-100000.tar.gz'), 'export summary 可读', `summary 不对：${expValue.summary}`);
		const expReq = state.requests[0];
		check(expReq.method === 'POST' && expReq.url === '/device/sessions/export', 'export POST 到正确路径', `请求不对：${JSON.stringify(expReq)}`);
		check(expReq.token === 'test-token-123', 'export 带 X-Device-Token', '缺少 token 头');
		check(expReq.body?.note === 'before upgrade', 'export 发送 note', `body 不对：${JSON.stringify(expReq.body)}`);

		const impValue = await imp.execute({ path: '/sdcard/DSH/exports/a.tar.gz', overwrite: true });
		check(impValue.imported === 3 && impValue.skipped === 1 && impValue.total === 4, 'import 返回值透传', `import 返回不对：${JSON.stringify(impValue)}`);
		check(impValue.overwrite === true && impValue.workspaceRestored === true && impValue.restartRequired === true, 'import 标记 overwrite/workspace/restart', `标记不对：${JSON.stringify(impValue)}`);
		check(impValue.attachmentsTotal === 5 && impValue.attachmentsImported === 4
			&& impValue.attachmentsSkipped === 1 && impValue.attachmentBytes === 9876, 'import 附件字段透传', `import 附件字段不对：${JSON.stringify(impValue)}`);
		check(impValue.summary.includes('导入 3') && impValue.summary.includes('附件导入 4')
			&& impValue.summary.includes('重启 harness'), 'import summary 可读', `summary 不对：${impValue.summary}`);
		const impReq = state.requests.find((r) => r.url === '/device/sessions/import');
		check(impReq?.body?.path === '/sdcard/DSH/exports/a.tar.gz' && impReq?.body?.overwrite === true, 'import 发送 path/overwrite', `body 不对：${JSON.stringify(impReq?.body)}`);

		state.failImport = true;
		let impError = '';
		try { await imp.execute({ path: '/sdcard/DSH/exports/a.tar.gz' }); } catch (e) { impError = String(e.message || e); }
		check(impError.includes('400') && impError.includes('unsafe path'), 'import 400 错误可读', `错误不对：${impError}`);

		state.failExport = true;
		let expError = '';
		try { await exp.execute({}); } catch (e) { expError = String(e.message || e); }
		check(expError.includes('500') && expError.includes('disk full'), 'export 500 错误可读', `错误不对：${expError}`);
	} finally {
		server.close();
		rmSync(home, { recursive: true, force: true });
	}
}

console.log('== 缺失配置 ==');
{
	const home = mkdtempSync(join(tmpdir(), 'dsh-sb-empty-'));
	try {
		let msg = '';
		try { await exportSessions({ dshHome: home }); } catch (e) { msg = String(e.message || e); }
		check(msg.includes('device.port'), '缺 device.port 报可读错误', `错误不对：${msg}`);
		writeFileSync(join(home, 'device.port'), '65530');
		msg = '';
		try { await exportSessions({ dshHome: home }); } catch (e) { msg = String(e.message || e); }
		check(msg.includes('.device-token'), '缺 token 报可读错误', `错误不对：${msg}`);
	} finally {
		rmSync(home, { recursive: true, force: true });
	}
}

console.log(`\n${passed} passed, ${failed} failed`);
process.exit(failed === 0 ? 0 : 1);
