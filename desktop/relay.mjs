import { createCipheriv, createDecipheriv, randomBytes } from 'node:crypto';

const uuid = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/;
const inbox = 'inbox';

export function seal(key, path, value) {
  const iv = randomBytes(12);
  const cipher = createCipheriv('aes-256-gcm', key, iv);
  cipher.setAAD(Buffer.from(`relay-v1:${path}`));
  return Buffer.concat([iv, cipher.update(JSON.stringify(value)), cipher.final(), cipher.getAuthTag()]);
}

export function open(key, path, bytes) {
  const cipher = createDecipheriv('aes-256-gcm', key, bytes.subarray(0, 12));
  cipher.setAAD(Buffer.from(`relay-v1:${path}`));
  cipher.setAuthTag(bytes.subarray(-16));
  return JSON.parse(Buffer.concat([cipher.update(bytes.subarray(12, -16)), cipher.final()]).toString());
}

export function storage(url, credential, request = fetch) {
  if (!/^https:\/\/[a-z0-9]{3,24}\.blob\.core\.windows\.net\/[a-z0-9-]{3,63}$/.test(url))
    throw Error('Expected a plain Azure Blob container URL without query parameters');
  const endpoint = new URL(url);
  let access;
  return async (method, path, body, conditions = {}) => {
    if (!access || access.expiresOnTimestamp <= Date.now() + 120000) {
      try {
        access = await credential.getToken('https://storage.azure.com/.default');
      } catch (cause) {
        throw Error('Storage login failed. Run az login in the configured tenant.', { cause });
      }
    }
    const target = new URL(endpoint);
    target.pathname += '/' + path;
    const headers = { 'x-ms-version': '2023-11-03', 'x-ms-date': new Date().toUTCString(),
      ...conditions, Authorization: `Bearer ${access.token}` };
    if (method === 'PUT') headers['x-ms-blob-type'] = 'BlockBlob';
    if (method === 'GET') headers.Range = 'bytes=0-65536';
    const res = await request(target, { method, headers, body, redirect: 'error', signal: AbortSignal.timeout(15000) });
    if (method === 'HEAD' && res.status === 404) return null;
    if (method === 'GET' && res.status === 404 && res.headers.get('x-ms-error-code') === 'BlobNotFound') return null;
    if (res.status === 412 || (res.status === 409 && res.headers.get('x-ms-error-code') === 'BlobAlreadyExists')) {
      await res.body?.cancel();
      return null;
    }
    if (res.status === 401) access = undefined;
    if (!res.ok) throw Error(`Storage ${method}: HTTP ${res.status}`);
    return { etag: res.headers.get('etag'), data: Buffer.from(await res.arrayBuffer()) };
  };
}

async function call(session, name, args = {}) {
  const result = await session.rpc.tools.execute({ name, arguments: args });
  if (typeof result === 'string') return result;
  if (result.resultType !== 'success') throw Error(`App rejected ${name}`);
  return result.textResultForLlm;
}

async function list(session, name) {
  const text = await call(session, name);
  if (/^Found 0 /.test(text)) return [];
  const rows = JSON.parse(text.slice(text.indexOf('[')));
  if (!Array.isArray(rows) || rows.some(row => !row.id)) throw Error('Unexpected App response');
  return rows;
}

export async function dispatch(session, { op, target, prompt }) {
  if (op === 'list') {
    const sessions = await list(session, 'list_sessions_and_chats');
    const projects = await list(session, 'list_repositories');
    return {
      sessions: sessions.map(({ id, name, project_name, project_id, creator_session_id, type }) =>
        ({ id, name: name || id, group: project_name || type, project: project_id,
          parent: creator_session_id, host: id === session.sessionId && typeof session.send !== 'function' })),
      projects: projects.map(({ id, name }) => ({ id, name: name || id }))
    };
  }
  if (op === 'history') {
    return { visible: typeof target === 'string' &&
      (await list(session, 'list_sessions_and_chats')).some(row => row.id === target) };
  }
  if (typeof prompt !== 'string' || !prompt.trim() || prompt.length > 8000 || typeof target !== 'string')
    throw Error('Invalid prompt or target');
  if (op === 'send' && (await list(session, 'list_sessions_and_chats')).some(row => row.id === target)) {
    if (target === session.sessionId) {
      const messageId = await session.send({ prompt, mode: 'immediate' });
      if (!messageId) throw Error('Direct send unconfirmed');
      return { receipt: '指令已提交到当前对话。点击刷新查看后续回答。' };
    }
    return { receipt: await call(session, 'send_session_message', { session_id: target, message: prompt }) };
  }
  if (op === 'create' && (await list(session, 'list_repositories')).some(row => row.id === target)) {
    return { receipt: await call(session, 'create_session', {
      project_id: target, kickoff: { prompt, mode: 'interactive' }, coordinate_with_creator: false
    }) };
  }
  throw Error('Unsupported operation or target');
}

export async function poll(blob, key, execute, now = Date.now) {
  const item = await blob('GET', inbox);
  if (!item) return;
  if (!item.etag) throw Error('Missing inbox ETag');
  const remove = () => blob('DELETE', inbox, undefined, { 'If-Match': item.etag });
  let cmd;
  try {
    cmd = open(key, inbox, item.data);
    if (typeof cmd.id !== 'string' || !uuid.test(cmd.id) || !Number.isSafeInteger(cmd.time)
        || Math.abs(now() - cmd.time) > 300000) throw Error('Invalid or expired');
  } catch {
    await remove();
    throw Error('Discarded invalid or expired envelope; verify pairing and clocks');
  }
  const path = `replies/${cmd.id}`;
  const encode = value => seal(key, path, value);
  // Claim before calling the App. Never replay an ambiguous mutation after a crash.
  const claim = await blob('PUT', path, encode({ status: 'pending' }), { 'If-None-Match': '*' });
  if (!claim) return remove();
  if (!claim.etag) throw Error('Missing claim ETag');
  let reply;
  try {
    reply = encode({ status: 'ok', ...await execute(cmd) });
    if (reply.length > 4194304) throw Error('Result too large');
  } catch (error) {
    console.error('App dispatch failed:', error.name);
    reply = encode({ status: 'error', message: 'App operation failed or unconfirmed. Check desktop before retrying.' });
  }
  if (!await blob('PUT', path, reply, { 'If-Match': claim.etag })) throw Error('Reply conflict');
  await remove();
}
