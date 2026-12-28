/**
 * dsh-island 的离线自测：假 ctx、假 HTTP 桥、临时 DSH_HOME，不碰真机 / 真实 ~/.dsh。
 *
 * 覆盖：
 *   1. 事件映射：agent/status + tool/call/tool/result + request-finish（0.4.0+）
 *      + assistant-stream + turn-stopping + turn/end + agent/error → thinking/tool/
 *      thinking/reconnecting/thinking/done/error；
 *   2. waterfall 事件（agent/pre-step、agent/request、agent/request-finish）必须调用 next()
 *      并把 next() 的结果原样返回，不能吞掉后续恢复策略；
 *   3. 流式 chunk 去重：几十个 chunk 只发一次 HTTP；
 *   4. 端口文件缺失 / 令牌文件缺失时静默跳过、不抛错；
 *   5. HTTP 推送带 X-Device-Token 且 body 是 {state,text,detail,ts}；
 *   6. 工具参数摘要；
 *   7. 错误隔离：一个会话的 error 不压住后续会话，活跃事件会清掉本会话旧 error。
 *
 * 跑法（设备上，App 的 node）：
 *   node check.mjs
 * 退出码 0 = 全过。
 */
import { createServer } from 'node:http';
import { mkdtempSync, rmSync, writeFileSync, mkdirSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { apply, __test, summarizeToolArguments, describeTool } from './index.js';

let passed = 0;
let failed = 0;
function check(cond, good, bad) {
	if (cond) {
		passed += 1;
		console.log('  ok:', good);
	} else {
		failed += 1;
		console.log('  FAIL:', bad);
	}
}
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function fakeCtx() {
	const handlers = new Map();
	return {
		handlers,
		on(event, fn) {
			if (!handlers.has(event)) handlers.set(event, []);
			handlers.get(event).push(fn);
			return () => {
				const list = handlers.get(event) || [];
				const i = list.indexOf(fn);
				if (i >= 0) list.splice(i, 1);
			};
		},
		emit(event, ...args) {
			for (const fn of handlers.get(event) || []) fn(...args);
		},
		async waterfall(event, payload) {
			const list = handlers.get(event) || [];
			let idx = 0;
			const next = () => {
				const fn = list[idx++];
				return Promise.resolve(fn ? fn(payload, next) : undefined);
			};
			return next();
		},
	};
}

async function main() {
	console.log('== 1. 工具摘要 ==');
	check(summarizeToolArguments(JSON.stringify({ command: 'ls -la /sdcard' })) === 'ls -la /sdcard', 'bash command 摘要', 'bash command');
	check(describeTool('bash', '{"command":"pnpm test"}').includes('执行命令 bash · pnpm test'), 'describeTool bash', 'describeTool bash');
	check(describeTool('grep', '{"pattern":"island"}').includes('grep · island'), 'describeTool grep', 'describeTool grep');
	check(summarizeToolArguments('{"path":"/sdcard/a\\n b"}') === '/sdcard/a b', '换行折叠', '换行折叠');

	console.log('== 2. 假桥 + 临时 DSH_HOME 的完整事件流 ==');
	const received = [];
	const server = createServer((req, res) => {
		const chunks = [];
		req.on('data', (c) => chunks.push(c));
		req.on('end', () => {
			let body = null;
			try { body = JSON.parse(Buffer.concat(chunks).toString('utf8')); } catch { /* ignore */ }
			received.push({ url: req.url, method: req.method, token: req.headers['x-device-token'], body });
			res.writeHead(200, { 'Content-Type': 'application/json' });
			res.end('{"ok":true}');
		});
	});
	await new Promise((r) => server.listen(0, '127.0.0.1', r));
	const port = server.address().port;
	const home = mkdtempSync(join(tmpdir(), 'dsh-island-'));
	mkdirSync(join(home, '.dsh'), { recursive: true });
	writeFileSync(join(home, '.dsh', 'device.port'), String(port));
	writeFileSync(join(home, '.dsh', '.device-token'), 'test-token-123\n');
	const prevHome = process.env.DSH_HOME;
	process.env.DSH_HOME = join(home, '.dsh');

	const ctx = fakeCtx();
	apply(ctx, {});
	const agent = { id: 'sess-1' };
	const session = { id: 'sess-1' };
	const settle = () => sleep(40);
	const last = () => received[received.length - 1]?.body;

	ctx.emit('agent/status', { agent, status: 'running' });
	await settle();
	check(last()?.state === 'thinking', 'agent/status running → thinking', `got ${JSON.stringify(last())}`);

	const TURN_START = 1700000000123;
	ctx.emit('session/event', session, { type: 'turn/start', time: TURN_START, data: { turn: 1 } });
	ctx.emit('session/event', session, { type: 'step/start', data: { turn: 1, step: 1 } });
	const pre = await ctx.waterfall('agent/pre-step', { agent, turn: 1, step: 1 });
	check(pre === undefined, 'agent/pre-step 调用 next() 并原样返回', 'pre-step next');
	const reqNext = { provider: 'mock', model: 'm' };
	ctx.handlers.set('agent/request', [(p, next) => Promise.resolve(reqNext)]);
	// 上面覆盖后重新 apply 的包装已经丢了；用独立 ctx 验证 waterfall 返回值。
	const ctx2 = fakeCtx();
	apply(ctx2, { port, token: 'test-token-123' });
	ctx2.handlers.set('agent/request', []);
	const wfCtx = fakeCtx();
	const coreForWf = __test.createIslandCore({ send: () => {}, now: () => 1000 });
	const expected = { provider: 'mock', model: 'm' };
	wfCtx.handlers.set('agent/request', [
		(payload, next) => coreForWf.onRequest(payload, next),
		() => Promise.resolve(expected),
	]);
	const reqResult = await wfCtx.waterfall('agent/request', { agent, turn: 1, step: 1 });
	check(reqResult === expected, 'agent/request waterfall 把后续返回值透传', 'request waterfall');
	const errActions = [];
	wfCtx.handlers.set('agent/request-finish', [
		(payload, next) => coreForWf.onRequestFinish(payload, next),
		(payload, next) => { errActions.push(payload.reason.kind); return Promise.resolve({ kind: 'retry' }); },
	]);
	const errResult = await wfCtx.waterfall('agent/request-finish', {
		agent, turn: 1, step: 1, config: { provider: 'mock', model: 'm' },
		reason: { kind: 'error', failure: { message: 'socket hang up', code: 'ECONNRESET' } },
	});
	check(errActions.length === 1 && errResult?.kind === 'retry', 'agent/request-finish(error) 调用 next() 交给重试策略', 'request-finish next');
	const okActions = [];
	wfCtx.handlers.set('agent/request-finish', [
		(payload, next) => coreForWf.onRequestFinish(payload, next),
		(payload, next) => { okActions.push(payload.reason.kind); return Promise.resolve(undefined); },
	]);
	const okResult = await wfCtx.waterfall('agent/request-finish', {
		agent, turn: 1, step: 1, config: { provider: 'mock', model: 'm' },
		reason: { kind: 'completed' },
	});
	check(okActions.length === 1 && okResult === undefined && last()?.state === 'thinking',
		'agent/request-finish(completed) 透传 next() 且不进入重连态', `got ${JSON.stringify(last())}`);

	// 正式 ctx：真的 HTTP 推送
	await settle();
	received.length = 0;
	ctx.emit('session/event', session, {
		type: 'tool/call',
		data: { turn: 1, step: 1, callId: 'c1', name: 'bash', arguments: '{"command":"ls -la /sdcard"}' },
	});
	await settle();
	check(last()?.state === 'tool' && last()?.detail.includes('ls -la /sdcard'), 'tool/call → tool + 命令摘要', `got ${JSON.stringify(last())}`);
	check(received[0]?.method === 'POST' && received[0]?.url === '/device/island', 'POST /device/island', 'url');
	check(received[0]?.token === 'test-token-123', 'X-Device-Token 头正确', 'token header');
	check(Object.keys(received[0]?.body || {}).sort().join(',') === 'detail,startedAt,state,text,ts', 'body 字段 {state,text,detail,ts,startedAt}', JSON.stringify(Object.keys(received[0]?.body || {})));
	check(last()?.startedAt === TURN_START, 'tool/call 的 startedAt 保持 turn/start 的 epoch', `got ${JSON.stringify(last()?.startedAt)}`);
	check(typeof received[0]?.body?.startedAt === 'number', 'startedAt 是数字字段', typeof received[0]?.body?.startedAt);

	const beforeDedupe = received.length;
	for (let i = 0; i < 30; i++) {
		ctx.emit('agent/assistant-stream', { agent, frame: { type: 'chunk', index: i } });
	}
	await settle();
	check(received.length === beforeDedupe, '30 个流式 chunk 不产生额外 POST（状态未变）', `posts ${received.length - beforeDedupe}`);

	ctx.emit('session/event', session, {
		type: 'tool/result',
		data: { turn: 1, step: 1, message: { role: 'tool', toolCallId: 'c1', content: [{ type: 'text', text: 'ok' }] } },
	});
	await settle();
	check(last()?.state === 'thinking', 'tool/result → 回到 thinking', `got ${JSON.stringify(last())}`);

	const reconnectPromise = ctx.waterfall('agent/request-finish', {
		agent, turn: 1, step: 1, config: { provider: 'mock', model: 'm' },
		reason: { kind: 'error', failure: { message: 'connection reset by peer', code: 'ECONNRESET' } },
	});
	await reconnectPromise;
	await settle();
	check(last()?.state === 'reconnecting' && last()?.detail.includes('重连'), 'request-finish(error) → reconnecting', `got ${JSON.stringify(last())}`);

	ctx.emit('agent/assistant-stream', { agent, frame: { type: 'start', attemptId: 'a2', revision: 1, turn: 1, step: 1 } });
	await settle();
	check(last()?.state === 'thinking', 'assistant-stream start → thinking（重连恢复）', `got ${JSON.stringify(last())}`);

	ctx.emit('agent/turn-stopping', { agent, turn: 1 });
	await settle();
	check(last()?.state === 'thinking' && last()?.detail.includes('收尾'), 'turn-stopping → 收尾', `got ${JSON.stringify(last())}`);
	ctx.emit('session/event', session, { type: 'turn/end', data: { turn: 1, reason: { kind: 'completed' } } });
	await settle();
	check(last()?.state === 'done' && last()?.text === '已完成', 'turn/end completed → done', `got ${JSON.stringify(last())}`);
	const afterDone = received.length;
	ctx.emit('agent/status', { agent, status: 'idle' });
	await settle();
	check(received.length === afterDone, 'done 之后 agent/status idle 不覆盖完成态', 'idle after done');

	ctx.emit('agent/status', { agent, status: 'running' });
	await settle();
	check(last()?.state === 'thinking', '新一轮 running 清掉 done → thinking', `got ${JSON.stringify(last())}`);
	ctx.emit('agent/error', { agent, turn: 2, step: 1, error: new Error('provider exploded') });
	await settle();
	check(last()?.state === 'error' && last()?.detail.includes('provider exploded'), 'agent/error → error', `got ${JSON.stringify(last())}`);

	console.log('== 2b. startedAt 来源与去重 ==');
	{
		const sent = [];
		let clock = 1000000;
		const core = __test.createIslandCore({ send: (p) => { sent.push(p); }, now: () => clock });
		const s = { id: 's-new' };
		core.onSessionEvent(s, { type: 'turn/start', time: 900000, data: { turn: 1 } });
		check(sent.length === 1 && sent[0].state === 'thinking' && sent[0].startedAt === 900000,
			'turn/start 用 event.time 作为 startedAt', `got ${JSON.stringify(sent[0])}`);
		clock += 1000;
		core.onSessionEvent(s, { type: 'tool/call', data: { callId: 'c1', name: 'bash', arguments: '{"command":"ls"}' } });
		check(sent.length === 2 && sent[1].state === 'tool' && sent[1].startedAt === 900000,
			'tool/call 不重置 startedAt', `got ${JSON.stringify(sent[1])}`);
		clock += 1000;
		const before = sent.length;
		core.onSessionEvent(s, { type: 'turn/start', time: 901000, data: { turn: 2 } });
		check(sent.length === before + 1 && sent[sent.length - 1].startedAt === 901000,
			'新一轮 turn/start 即使 state/text/detail 相同也因 startedAt 变化重发', `got ${JSON.stringify(sent[sent.length - 1])}`);
		check(sent[sent.length - 1].state === 'thinking', '新一轮状态回到 thinking', `got ${sent[sent.length - 1].state}`);
		core.onSessionEvent(s, { type: 'turn/end', data: { turn: 2, reason: { kind: 'completed' } } });
		check(sent[sent.length - 1].state === 'done' && sent[sent.length - 1].startedAt === 901000,
			'turn/end done 保留本轮 startedAt', `got ${JSON.stringify(sent[sent.length - 1])}`);
	}

	console.log('== 2c. 错误隔离：旧 error 不得压住别的会话 ==');
	{
		const sent = [];
		let clock = 2000000;
		const core = __test.createIslandCore({ send: (p) => { sent.push(p); }, now: () => clock });
		const lastSent = () => sent[sent.length - 1];
		const A = { id: 'err-a' };
		const B = { id: 'run-b' };
		const C = { id: 'run-c' };

		core.onStatus({ agent: A, status: 'running' });
		core.onSessionEvent(A, { type: 'turn/start', time: 1000, data: { turn: 1 } });
		core.onError({ agent: A, error: new Error('transport failed') });
		check(lastSent()?.state === 'error' && lastSent()?.detail.includes('transport failed'),
			'agent/error 仍然立即推送 error', `got ${JSON.stringify(lastSent())}`);

		// 故意不先发 A 的 idle：不能依赖 idle 到达才能恢复。
		const beforeB = sent.length;
		core.onSessionEvent(B, { type: 'turn/start', time: 2000, data: { turn: 1 } });
		check(sent.length > beforeB && lastSent()?.state === 'thinking',
			'A error 后 B turn/start 立即推送 thinking', `got ${JSON.stringify(lastSent())}`);
		core.onSessionEvent(B, {
			type: 'tool/call',
			data: { turn: 1, step: 1, callId: 'b1', name: 'bash', arguments: '{"command":"sleep 60"}' },
		});
		check(lastSent()?.state === 'tool', 'A error 后 B tool/call 推送 tool', `got ${JSON.stringify(lastSent())}`);
		core.onStatus({ agent: B, status: 'running' });
		check(lastSent()?.state === 'tool' && lastSent()?.detail.includes('sleep 60'),
			'B 迟到的 agent/status running 不清掉正在执行的工具', `got ${JSON.stringify(lastSent())}`);

		core.onSessionEvent(B, { type: 'turn/end', data: { turn: 1, reason: { kind: 'completed' } } });
		check(lastSent()?.state === 'done', 'B turn/end completed → done', `got ${JSON.stringify(lastSent())}`);
		const beforeC = sent.length;
		core.onSessionEvent(C, { type: 'turn/start', time: 3000, data: { turn: 1 } });
		check(lastSent()?.state === 'thinking' && sent.length > beforeC,
			'B 完成后 C turn/start 推送 thinking', `got ${JSON.stringify(lastSent())}`);
		check(!sent.slice(beforeC).some((p) => p.state === 'error'),
			'B 完成 → C 开始之间没有把 A 的旧 error 重新发出来', JSON.stringify(sent.slice(beforeC)));

		core.onStatus({ agent: A, status: 'idle' });
		check(lastSent()?.state === 'thinking',
			'A 迟到的 idle 不把 C 的 thinking 顶成旧 error', `got ${JSON.stringify(lastSent())}`);

		core.onSessionEvent(A, { type: 'turn/start', time: 4000, data: { turn: 2 } });
		check(lastSent()?.state === 'thinking', 'A 自己开新 turn 也清掉旧 error', `got ${JSON.stringify(lastSent())}`);
	}
	{
		// 有些失败只有 turn/end(error)，没有 agent/error；这条路径也必须即时报错且不粘住。
		const sent = [];
		const core = __test.createIslandCore({ send: (p) => { sent.push(p); }, now: () => 6000000 });
		const lastSent = () => sent[sent.length - 1];
		const A = { id: 'turn-error-a' };
		const B = { id: 'turn-error-b' };
		core.onSessionEvent(A, { type: 'turn/start', time: 6000000, data: { turn: 1 } });
		core.onSessionEvent(A, { type: 'turn/end', data: { turn: 1, reason: { kind: 'error', error: { message: 'turn failed' } } } });
		check(lastSent()?.state === 'error' && lastSent()?.detail.includes('turn failed'),
			'turn/end(error) 即时推送 error', `got ${JSON.stringify(lastSent())}`);
		core.onSessionEvent(B, { type: 'turn/start', time: 6001000, data: { turn: 1 } });
		check(lastSent()?.state === 'thinking', 'turn/end(error) 后其他会话正常接管', `got ${JSON.stringify(lastSent())}`);
	}

	console.log('== 2d. 活跃事件清掉本会话旧的 error ==');
	{
		const seed = () => {
			const sent = [];
			const core = __test.createIslandCore({ send: (p) => { sent.push(p); }, now: () => 5000000 });
			const A = { id: 'same-a' };
			core.onStatus({ agent: A, status: 'running' });
			core.onSessionEvent(A, { type: 'turn/start', time: 5000000, data: { turn: 1 } });
			core.onError({ agent: A, error: new Error('old failure') });
			return { sent, core, A };
		};
		const lastSent = (sent) => sent[sent.length - 1];
		{
			const { sent, core, A } = seed();
			core.onStatus({ agent: A, status: 'running' });
			check(lastSent(sent)?.state === 'thinking', 'agent/status running 清掉 error', `got ${JSON.stringify(lastSent(sent))}`);
		}
		{
			const { sent, core, A } = seed();
			core.onPreStep({ agent: A }, () => {});
			check(lastSent(sent)?.state === 'thinking', 'agent/pre-step 清掉 error', `got ${JSON.stringify(lastSent(sent))}`);
		}
		{
			const { sent, core, A } = seed();
			core.onRequest({ agent: A }, () => {});
			check(lastSent(sent)?.state === 'thinking', 'agent/request 清掉 error', `got ${JSON.stringify(lastSent(sent))}`);
		}
		{
			const { sent, core, A } = seed();
			core.onAssistantStream({ agent: A, frame: { type: 'start', attemptId: 'a2', revision: 1, turn: 1, step: 1 } });
			check(lastSent(sent)?.state === 'thinking', 'assistant-stream start 清掉 error', `got ${JSON.stringify(lastSent(sent))}`);
		}
		{
			const { sent, core, A } = seed();
			core.onSessionEvent(A, { type: 'tool/call', data: { callId: 'c1', name: 'bash', arguments: '{"command":"echo hi"}' } });
			check(lastSent(sent)?.state === 'tool', 'tool/call 清掉 error 并显示工具', `got ${JSON.stringify(lastSent(sent))}`);
		}
		{
			const { sent, core, A } = seed();
			core.onSessionEvent(A, { type: 'turn/start', time: 5001000, data: { turn: 2 } });
			check(lastSent(sent)?.state === 'thinking', 'turn/start 清掉 error', `got ${JSON.stringify(lastSent(sent))}`);
		}
	}

	console.log('== 3. 端口/令牌缺失静默跳过 ==');
	process.env.DSH_HOME = join(home, 'missing');
	const ctx3 = fakeCtx();
	let threw = false;
	try {
		apply(ctx3, {});
		ctx3.emit('agent/status', { agent: { id: 'x' }, status: 'running' });
		ctx3.emit('agent/error', { agent: { id: 'x' }, error: new Error('x') });
		await sleep(30);
	} catch { threw = true; }
	check(!threw, '缺 device.port / .device-token 不抛错', 'silent skip');

	if (prevHome === undefined) delete process.env.DSH_HOME; else process.env.DSH_HOME = prevHome;
	server.close();
	rmSync(home, { recursive: true, force: true });

	console.log(`\n${passed} passed, ${failed} failed`);
	process.exit(failed === 0 ? 0 : 1);
}

main().catch((error) => {
	console.error(error);
	process.exit(1);
});
