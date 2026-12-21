import test from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes, randomUUID } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { dispatch, open, poll, seal, storage, heartbeat } from '../desktop/relay.mjs';
import { attach, pipeName, serve } from '../desktop/bridge.mjs';
import { historyPage, publishPage, publishPreview } from '../desktop/history.mjs';
import { pathToFileURL } from 'node:url';
import { setTimeout as sleep } from 'node:timers/promises';

test('encrypted heartbeat tracks runtime changes and ping verifies App responsiveness without returning sessions', async () => {
  const f = fixture();
  let time = 1000;
  const report = heartbeat(f.blob, f.key, () => time);
  const read = () => open(f.key, 'health', f.files.get('health').data);
  await report(false);
  assert.deepEqual(read(), { time, connected: false });
  time += 1000;
  await report(true);
  assert.deepEqual(read(), { time, connected: true });
  time += 29000;
  await report(true);
  assert.equal(read().time, 2000);
  time += 1000;
  await report(true);
  assert.equal(read().time, time);
  assert.deepEqual(await dispatch(f.session, { op: 'ping' }), { pong: true });
  f.session.rpc.tools.execute = () => { throw Error('App unavailable'); };
  await assert.rejects(dispatch(f.session, { op: 'ping' }));
});

test('settings target only the active session and honor model policy', async () => {
  const { session, calls } = fixture();
  const current = { modelId: 'm', reasoningEffort: 'low' };
  let mode = 'interactive';
  session.rpc.mode = { get: () => mode, set: args => { mode = args.mode; } };
  session.rpc.model = {
    list: () => ({ list: [{ id: 'm' }, { id: 'n' }, { id: 'disabled' }] }),
    getSelectionPolicy: () => ({ models: [{ modelId: 'm', reasoningEfforts: ['low', 'high'] },
      { modelId: 'disabled', needsEnablement: true }] }),
    getCurrent: () => current,
    setReasoningEffort: args => { current.reasoningEffort = args.reasoningEffort; },
    switchTo: args => Object.assign(current, args)
  };
  const change = (field, value) => dispatch(session, { op: 'configure', target: 'host', field, value, expectedModel: 'm' });
  await assert.rejects(dispatch(session, { op: 'options', target: 'other' }));
  await assert.rejects(change('mode', 'other'));
  await assert.rejects(change('model', 'disabled'));
  await assert.rejects(change('effort', 'max'));
  assert.equal((await change('mode', 'autopilot')).mode, 'autopilot');
  assert.equal((await change('effort', 'high')).effort, 'high');
  assert.equal((await change('model', 'n')).model, 'n');
  await assert.rejects(change('effort', 'low'));
  await dispatch(session, { op: 'create', target: 'p', prompt: 'hello',
    preferences: { mode: 'plan', model: 'm', effort: 'high' } });
  assert.deepEqual(calls.at(-1)[1].kickoff, { prompt: 'hello', mode: 'plan', model: 'm', reasoning_effort: 'high' });
});

function fixture() {
  const key = randomBytes(32);
  const files = new Map();
  const calls = [];
  const session = { sessionId: 'host', async send(options) {
    calls.push(['direct', options]);
    return randomUUID();
  }, rpc: { tools: { execute: async ({ name, arguments: args }) => {
    calls.push([name, args]);
    const rows = name === 'list_repositories' ? [{ id: 'p', name: 'Example' }, { id: 'empty', name: 'Empty' }] :
      [{ id: 'host', path: 'private' }, { id: 'other', project_name: 'Example', project_id: 'p', creator_session_id: 'host' }];
    return { resultType: 'success', textResultForLlm: name.startsWith('list_') ?
      `Found ${rows.length} item(s):\n${JSON.stringify(rows)}` : 'accepted' };
  } } } };
  const blob = async (method, path, data, headers = {}) => {
    const current = files.get(path);
    if (method === 'GET' || method === 'HEAD') return current;
    if (headers['If-None-Match'] && current) return null;
    if (headers['If-Match'] && current?.etag !== headers['If-Match']) return null;
    if (method === 'DELETE') return files.delete(path);
    const item = { data, etag: randomUUID() };
    files.set(path, item);
    return item;
  };
  const run = () => poll(blob, key, cmd => dispatch(session, cmd));
  const put = cmd => blob('PUT', 'inbox', seal(key, 'inbox', cmd));
  const read = id => open(key, `replies/${id}`, files.get(`replies/${id}`).data);
  return { calls, run, put, read, files, session, blob, key };
}

test('one live session accepts mobile steering, preferring direct delivery without duplicate fallback', async t => {
  const key = randomBytes(32);
  const path = process.platform === 'win32' ? pipeName(key) : join(tmpdir(), randomUUID());
  const bridge = await serve(path, key);
  const sockets = [];
  bridge.server.on('connection', socket => sockets.push(socket));
  t.after(() => {
    for (const socket of sockets) socket.destroy();
    bridge.server.close();
  });
  async function waitFor(count) {
    for (let i = 0; i < 100 && bridge.size !== count; i++) await sleep(10);
    assert.equal(bridge.size, count);
  }
  const first = fixture(), second = fixture();
  second.session.sessionId = 'other';
  const connect = session => attach(path, key, session).catch(error => {
    assert.match(error.message, /disconnected|ECONNRESET/);
  });
  const a = connect(first.session);
  await waitFor(1);
  const list = async () => (await bridge.execute({ op: 'list' })).sessions.map(s => s.host);
  assert.deepEqual(await list(), [false, false]);
  const send = { op: 'send', target: 'host', prompt: 'hello' };
  assert.ok((await bridge.execute(send)).receipt);
  assert.deepEqual(first.calls.at(-1), ['direct', { prompt: 'hello', mode: 'immediate' }]);
  const b = connect(second.session);
  await waitFor(2);
  assert.deepEqual(await list(), [false, false]);
  await bridge.execute(send);
  assert.equal(first.calls.at(-1)[0], 'direct');
  first.session.send = async () => { throw Error('Lost acknowledgement'); };
  await assert.rejects(bridge.execute(send), /unavailable/);
  assert.deepEqual(second.calls, []);
  sockets[0].destroy();
  await waitFor(1);
  assert.deepEqual(await list(), [false, false]);
  await bridge.execute(send);
  assert.equal(second.calls.at(-1)[0], 'send_session_message');
  sockets[1].destroy();
  await Promise.all([a, b]);
});

test('list projects and sessions without uploading local paths', async () => {
  const f = fixture();
  const id = randomUUID();
  await f.put({ id, time: Date.now(), op: 'list' });
  await f.run();
  const result = f.read(id);
  assert.equal(result.sessions[0].host, false);
  assert.equal(result.sessions[1].group, 'Example');
  assert.equal(result.sessions[1].project, 'p');
  assert.equal(result.sessions[1].parent, 'host');
  assert.equal(result.projects[0].id, 'p');
  assert.ok(!JSON.stringify(result).includes('private'));
  assert.equal((await dispatch(f.session, { op: 'history', target: 'host' })).visible, true);
  assert.equal((await dispatch(f.session, { op: 'history', target: 'unknown' })).visible, false);
});

test('preview only serves a visible assistant link within its session workspace and reuses encrypted files', async t => {
  const root = mkdtempSync(join(tmpdir(), 'relay-preview-'));
  t.after(() => rmSync(root, { recursive: true }));
  const target = randomUUID(), message = randomUUID(), user = randomUUID();
  const cwd = join(root, 'workspace'), files = join(root, target, 'files');
  mkdirSync(cwd);
  mkdirSync(files, { recursive: true });
  writeFileSync(join(cwd, 'note.txt'), '你好');
  writeFileSync(join(cwd, 'secret.txt'), 'not linked');
  writeFileSync(join(cwd, 'config.json'), '{}');
  writeFileSync(join(cwd, 'big.txt'), Buffer.alloc(3 * 1024 * 1024 + 1));
  writeFileSync(join(root, 'outside.txt'), 'outside');
  writeFileSync(join(files, 'image.png'), Buffer.from([0x89, 0x50, 0x4e, 0x47]));
  const html = join(files, 'my page.html');
  writeFileSync(html, '<h1>report</h1>');
  const url = pathToFileURL(html).href;
  const links = ['note.txt', 'image.png', url, '../outside.txt', 'config.json', 'big.txt'];
  writeFileSync(join(root, target, 'events.jsonl'), [
    { type: 'session.start', data: { context: { cwd } } },
    { id: user, type: 'user.message', data: { content: '[secret](secret.txt)' } },
    { id: message, type: 'assistant.message', data: { content: links.map(l => `[file](${l})`).join('\n') } }
  ].map(e => JSON.stringify(e)).join('\n'));
  const f = fixture();
  assert.equal((await dispatch(f.session, { op: 'preview', target: 'unknown' })).visible, false);
  const get = (link, extra) => publishPreview(f.blob, f.key, seal, { target, message, link, ...extra }, root);
  for (const [link, kind] of [['note.txt', 'text'], ['image.png', 'image'], [url, 'html']]) {
    const { ref } = await get(link);
    const path = `files/${ref}`;
    const preview = open(f.key, path, f.files.get(path).data);
    assert.equal(preview.kind, kind);
    if (kind === 'text') assert.equal(Buffer.from(preview.data, 'base64').toString(), '你好');
    await publishPreview(() => assert.fail('cache hit should not touch storage'), f.key, seal,
      { target, message, link, cached: ref }, root);
  }
  for (const link of ['secret.txt', '../outside.txt', 'config.json', 'big.txt'])
    assert.equal((await get(link)).unavailable, 'file');
  assert.equal((await get('secret.txt', { message: user })).unavailable, 'file');
  assert.equal(f.files.size, 3);
});

test('published images appear once, only after success, and use the declared file root', async t => {
  const root = mkdtempSync(join(tmpdir(), 'relay-images-'));
  t.after(() => rmSync(root, { recursive: true }));
  const target = randomUUID(), message = randomUUID(), toolCallId = randomUUID();
  const cwd = join(root, 'workspace'), files = join(root, target, 'files');
  for (const base of [cwd, files]) {
    mkdirSync(join(base, 'renders'), { recursive: true });
    writeFileSync(join(base, 'renders', 'top.png'), base === cwd ? 'workspace' : 'session');
  }
  const image = (location, path, extra) => ({ kind: 'image', file: { location, path, ...extra } });
  const data = { toolCallId, toolName: 'publish_chat_update', arguments: { message: 'PCB', attachments: [
    image('workspace', 'renders\\top.png'), image('session', 'renders/top.png'),
    image('workspace', '../other.png'), image('workspace', 'renders/top.png', { source_session_id: randomUUID() }),
    { kind: 'link', url: 'https://github.com/example/project' }
  ] } };
  const events = [
    { type: 'session.start', data: { context: { cwd: process.platform === 'win32' ? '\\\\?\\' + cwd : cwd } } },
    { id: message, type: 'tool.execution_start', data },
    { id: randomUUID(), type: 'external_tool.requested', data },
    { id: randomUUID(), type: 'tool.execution_complete', data: { toolCallId, success: false } }
  ];
  const save = () => writeFileSync(join(root, target, 'events.jsonl'), events.map(e => JSON.stringify(e)).join('\n'));
  save();
  const f = fixture();
  const get = index => publishPreview(f.blob, f.key, seal, { target, message, link: `attachment-${index}.png` }, root);
  assert.equal((await historyPage(target, null, root)).messages.length, 0);
  assert.equal((await get(0)).unavailable, 'file');
  events.at(-1).data.success = true;
  save();
  const { messages } = await historyPage(target, null, root);
  assert.equal(messages.length, 1);
  assert.equal(messages[0].text, 'PCB\n\n![图片](attachment-0.png)\n\n![图片](attachment-1.png)\n\n<https://github.com/example/project>');
  for (const [i, source] of ['workspace', 'session'].entries()) {
    const path = `files/${(await get(i)).ref}`;
    assert.equal(Buffer.from(open(f.key, path, f.files.get(path).data).data, 'base64').toString(), source);
  }
  for (const i of [2, 3, 4]) assert.equal((await get(i)).unavailable, 'file');
});

test('history pages are lazy, stable across appends and exclude non-chat fields', async t => {
  const root = mkdtempSync(join(tmpdir(), 'relay-history-'));
  t.after(() => rmSync(root, { recursive: true }));
  const target = randomUUID();
  mkdirSync(join(root, target));
  const file = join(root, target, 'events.jsonl');
  const event = (type, data) => ({ id: randomUUID(), type, data });
  const rows = Array.from({ length: 13 }, (_, i) => event('user.message', {
    content: i === 12 ? '对话'.repeat(15000) : String(i), transformedContent: 'private',
    delivery: i === 12 ? 'steering' : 'queued'
  }));
  rows.push(event('tool.execution_complete', { content: 'private' }),
    event('user.message', { delivery: 'memory', content: 'private' }),
    event('assistant.message', { reasoningText: 'private', toolRequests: [
      { name: 'task_complete', arguments: { summary: '**done**' } }
    ] }));
  const write = () => writeFileSync(file, rows.map(row => JSON.stringify(row)).join('\r\n') + '\r\n{"type":');
  write();
  const page = await historyPage(target, null, root);
  assert.equal(page.more, true);
  assert.equal(page.messages.length, 12);
  assert.equal(page.messages.at(-2).text, rows[12].data.content);
  assert.equal(page.messages.at(-1).text, '**done**');
  assert.ok(!JSON.stringify(page).includes('private'));
  rows.push(event('assistant.message', { content: 'next' }));
  write();
  const older = await historyPage(target, page.messages[0].id, root);
  assert.deepEqual(older.messages.map(m => m.text), ['0', '1']);
  assert.equal(older.more, false);
  assert.equal((await historyPage(target, randomUUID(), root)).unavailable, 'cursor');
  await assert.rejects(historyPage('..', null, root));
  const f = fixture();
  const first = await publishPage(f.blob, f.key, seal, target, page);
  assert.equal(f.files.size, 12);
  const path = `messages/${first.refs.at(-1)}`;
  assert.equal(open(f.key, path, f.files.get(path).data).text, '**done**');
  const calls = [];
  const track = (...args) => { calls.push(args[0]); return f.blob(...args); };
  await publishPage(track, f.key, seal, target, page, first.refs);
  assert.deepEqual(calls, []);
  const next = await publishPage(track, f.key, seal, target, await historyPage(target, null, root));
  assert.deepEqual(next.refs.slice(0, -1), first.refs.slice(1));
  assert.equal(calls.filter(method => method === 'PUT').length, 1);
});

test('concurrent consumers and replay only submit once, including multiline prompts', async () => {
  const f = fixture();
  const cmd = { id: randomUUID(), time: Date.now(), op: 'send', target: 'other', prompt: '你好\n"exit"' };
  await f.put(cmd);
  await Promise.all([f.run(), f.run()]);
  await f.put(cmd);
  await f.run();
  assert.deepEqual(f.calls.filter(([name]) => name === 'send_session_message'),
    [['send_session_message', { session_id: 'other', message: cmd.prompt }]]);
  assert.equal(f.read(cmd.id).receipt, 'accepted');
  assert.ok(!f.files.has('inbox'));
});

test('standalone Chat uses real session IDs for operations and no repo for creation', async () => {
  const chat = randomUUID(), calls = [];
  const session = { sessionId: 'host', rpc: {
    model: { list: () => ({ list: [] }), getSelectionPolicy: () => ({ models: [] }) },
    tools: { execute: ({ name, arguments: args }) => {
      if (name === 'list_repositories') return 'Found 0 repositories';
      if (name === 'list_sessions_and_chats') return JSON.stringify([
        { id: chat, name: 'Standalone', type: 'chat', project_id: null },
        { id: 'child', creator_session_id: chat, type: 'session' }
      ]);
      calls.push([name, args]);
      return 'accepted';
    } }
  } };
  const result = await dispatch(session, { op: 'list' });
  assert.deepEqual(result.projects, [{ id: 'adhoc:chat', name: 'Chat' }]);
  assert.deepEqual(result.sessions.map(s => s.project), ['adhoc:chat', 'adhoc:chat']);
  assert.equal(result.sessions[1].parent, chat);
  const target = result.projects[0].id;
  assert.equal((await dispatch(session, { op: 'history', target: chat })).visible, true);
  assert.equal((await dispatch(session, { op: 'history', target })).visible, false);
  assert.equal((await dispatch(session, { op: 'catalog', target })).workspace.kind, 'chat');
  await dispatch(session, { op: 'send', target: chat, prompt: 'continue' });
  await dispatch(session, { op: 'create', target, prompt: 'start', preferences: { mode: 'plan' } });
  await assert.rejects(dispatch(session, { op: 'create', target, prompt: 'start', preferences: { worktree: true } }), /checkout/);
  assert.deepEqual(calls, [
    ['send_session_message', { session_id: chat, message: 'continue' }],
    ['create_session', { session_kind: 'chat', detached: true, coordinate_with_creator: false,
      kickoff: { mode: 'plan', prompt: 'start' } }]
  ]);
});

test('create a top-level session in the selected empty project with interactive kickoff', async () => {
  const f = fixture();
  const cmd = { op: 'create', target: 'empty', prompt: 'review', mode: 'autopilot' };
  await dispatch(f.session, cmd);
  assert.deepEqual(f.calls.at(-1), ['create_session', {
    project_id: 'empty', workspace_type: 'branch', kickoff: { prompt: 'review', mode: 'interactive' },
    detached: true, coordinate_with_creator: false
  }]);
  await assert.rejects(dispatch(f.session, { ...cmd, target: 'unknown' }));
  await assert.rejects(dispatch(f.session, { ...cmd, op: 'send', target: 'host', prompt: ' ' }));
  await assert.rejects(dispatch(f.session, { ...cmd, op: 'execute' }));
});

test('catalog and create use the selected checkout and validate branch choices again before submission', async t => {
  const root = mkdtempSync(join(tmpdir(), 'relay-branches-'));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const git = (...args) => execFileSync('git', ['-C', root, ...args]);
  git('init', '-q', '-b', 'main');
  git('-c', 'user.name=Test', '-c', 'user.email=test@example.org', '-c', 'commit.gpgsign=false',
    'commit', '--allow-empty', '-qm', 'initial');
  git('branch', 'feature/ui');
  git('update-ref', 'refs/remotes/origin/other', 'HEAD');
  git('symbolic-ref', 'refs/remotes/origin/HEAD', 'refs/remotes/origin/other');
  const requests = [];
  const session = { rpc: {
    model: { list: () => ({ list: [] }), getSelectionPolicy: () => ({ models: [] }) },
    tools: { execute: ({ name, arguments: args }) => {
      if (name === 'list_repositories') return JSON.stringify([{ id: 'p', main_repo_path: root }]);
      requests.push(args);
      return 'ok';
    } }
  } };
  const data = await dispatch(session, { op: 'catalog', target: 'p' });
  assert.deepEqual(data.workspace, { kind: 'repository', current: 'main', branches: ['feature/ui', 'main', 'other'] });
  const create = (branch, worktree) => dispatch(session, { op: 'create', target: 'p', prompt: 'go',
    preferences: { mode: 'plan', branch, worktree } });
  await create('feature/ui', false);
  await create('other', true);
  assert.deepEqual(requests.map(r => [r.workspace_type, r.base_branch]), [['branch', 'feature/ui'], ['worktree', 'other']]);
  git('branch', '-d', 'feature/ui');
  await assert.rejects(create('feature/ui', true));
  await assert.rejects(create('--help', false));
  assert.equal(requests.length, 2);
});

test('direct send requires visibility, ignores remote mode overrides and deduplicates replays', async () => {
  const f = fixture();
  const cmd = { op: 'send', id: randomUUID(), time: Date.now(), target: 'host', prompt: '继续\n测试', agentMode: 'shell' };
  await f.put(cmd);
  await f.run();
  assert.equal(f.read(cmd.id).status, 'ok');
  await f.put(cmd);
  await f.run();
  f.session.sessionId = 'hidden';
  await assert.rejects(dispatch(f.session, { ...cmd, target: 'hidden' }), /Unsupported/);
  assert.deepEqual(f.calls.filter(([name]) => name === 'direct'),
    [['direct', { prompt: cmd.prompt, mode: 'immediate' }]]);
});

test('tampered or expired requests are discarded, failed calls never report success', async () => {
  const f = fixture();
  const cmd = { op: 'list', id: randomUUID(), time: Date.now() };
  await f.put(cmd);
  f.files.get('inbox').data[15] ^= 1;
  await assert.rejects(f.run());
  await f.put({ ...cmd, time: cmd.time - 300001 });
  await assert.rejects(f.run());
  assert.equal(f.calls.length, 0);
  f.session.rpc.tools.execute = async () => ({ resultType: 'failure' });
  await f.put(cmd);
  await f.run();
  assert.equal(f.read(cmd.id).status, 'error');
});

test('Storage rejects signed URLs, caches Azure login and renews after 401', async () => {
  const url = 'https://example.blob.core.windows.net/mobile';
  assert.throws(() => storage(url + '?sig=test'), /plain Azure/);
  const codes = [404, 412, 401, 403];
  let calls = 0;
  const credential = { async getToken(scope) {
    assert.equal(scope, 'https://storage.azure.com/.default');
    return { token: `test-${++calls}`, expiresOnTimestamp: Date.now() + 3600000 };
  } };
  const blob = storage(url, credential, async (target, options) => {
    assert.equal(target.href, url + '/inbox');
    assert.equal(options.headers.Authorization, codes.length === 1 ? 'Bearer test-2' : 'Bearer test-1');
    assert.equal(options.redirect, 'error');
    if (options.method === 'PUT') assert.equal(options.headers['If-None-Match'], '*');
    return new Response(null, { status: codes.shift(), headers: { 'x-ms-error-code': 'BlobNotFound' } });
  });
  assert.equal(await blob('GET', 'inbox'), null);
  assert.equal(await blob('PUT', 'inbox', Buffer.alloc(0), { 'If-None-Match': '*' }), null);
  await assert.rejects(blob('GET', 'inbox'), /401/);
  await assert.rejects(blob('GET', 'inbox'), /403/);
});

test('Android and Node interoperate in both directions and authenticate blob paths', () => {
  const dir = mkdtempSync(join(tmpdir(), 'relay-test-'));
  try {
    execFileSync('javac', ['-encoding', 'UTF-8', '-d', dir, 'android/src/Envelope.java', 'tests/EnvelopeCheck.java']);
    const key = Buffer.alloc(32);
    const reply = seal(key, 'replies/test', { status: 'ok' });
    const encoded = execFileSync('java', ['-cp', dir, 'dev.mobile.relay.EnvelopeCheck', reply.toString('base64')]);
    const request = Buffer.from(encoded.toString(), 'base64');
    assert.deepEqual(open(key, 'inbox', request), { prompt: '你好' });
    assert.throws(() => open(key, 'replies/test', request));
  } finally {
    rmSync(dir, { recursive: true });
  }
});
