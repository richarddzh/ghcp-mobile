import test from 'node:test';
import assert from 'node:assert/strict';
import { randomBytes, randomUUID } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { dispatch, open, poll, seal, storage } from '../desktop/relay.mjs';
import { attach, pipeName, serve } from '../desktop/bridge.mjs';
import { setTimeout as sleep } from 'node:timers/promises';

function fixture() {
  const key = randomBytes(32);
  const files = new Map();
  const calls = [];
  const session = { sessionId: 'host', rpc: { tools: { execute: async ({ name, arguments: args }) => {
    calls.push([name, args]);
    const rows = name === 'list_repositories' ? [{ id: 'p', name: 'Example' }] :
      [{ id: 'host', path: 'private' }, { id: 'other', project_name: 'Example' }];
    return { resultType: 'success', textResultForLlm: name.startsWith('list_') ?
      `Found ${rows.length} item(s):\n${JSON.stringify(rows)}` : 'accepted' };
  } } } };
  const blob = async (method, path, data, headers = {}) => {
    const current = files.get(path);
    if (method === 'GET') return current;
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
  return { calls, run, put, read, files, session };
}

test('one bridge routes around the target and updates read-only status on disconnect', async t => {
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
  assert.deepEqual(await list(), [true, false]);
  const send = { op: 'send', target: 'host', prompt: 'hello' };
  await assert.rejects(bridge.execute(send), /No eligible/);
  const b = connect(second.session);
  await waitFor(2);
  assert.deepEqual(await list(), [false, false]);
  await bridge.execute(send);
  assert.equal(second.calls.at(-1)[0], 'send_session_message');
  sockets[0].destroy();
  await waitFor(1);
  assert.deepEqual(await list(), [false, true]);
  sockets[1].destroy();
  await Promise.all([a, b]);
});

test('list projects and sessions without uploading local paths', async () => {
  const f = fixture();
  const id = randomUUID();
  await f.put({ id, time: Date.now(), op: 'list' });
  await f.run();
  const result = f.read(id);
  assert.equal(result.sessions[0].host, true);
  assert.equal(result.sessions[1].group, 'Example');
  assert.equal(result.projects[0].id, 'p');
  assert.ok(!JSON.stringify(result).includes('private'));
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

test('create only in a configured project with interactive kickoff', async () => {
  const f = fixture();
  const cmd = { op: 'create', target: 'p', prompt: 'review', mode: 'autopilot' };
  await dispatch(f.session, cmd);
  assert.deepEqual(f.calls.at(-1), ['create_session', {
    project_id: 'p', kickoff: { prompt: 'review', mode: 'interactive' }, coordinate_with_creator: false
  }]);
  await assert.rejects(dispatch(f.session, { ...cmd, target: 'unknown' }));
  await assert.rejects(dispatch(f.session, { ...cmd, op: 'send', target: 'host' }));
  await assert.rejects(dispatch(f.session, { ...cmd, op: 'execute' }));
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
