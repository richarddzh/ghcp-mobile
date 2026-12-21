import { createHmac } from 'node:crypto';
import { lstat, open } from 'node:fs/promises';
import { homedir } from 'node:os';
import { join } from 'node:path';

const uuid = /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i;

// Read complete records backwards, keeping UTF-8 intact across block boundaries.
async function* records(file) {
  let position = (await file.stat()).size;
  let tail = Buffer.alloc(0);
  while (position) {
    const block = Buffer.alloc(Math.min(position, 65536));
    position -= block.length;
    if ((await file.read(block, 0, block.length, position)).bytesRead !== block.length)
      throw Error('History changed during read');
    const bytes = Buffer.concat([block, tail]);
    let end = bytes.length;
    for (let i = block.length - 1; i >= 0; i--) {
      if (bytes[i] !== 10) continue;
      if (end > i + 1) yield bytes.toString('utf8', i + 1, end);
      end = i;
    }
    tail = bytes.subarray(0, end);
    if (tail.length > 32 * 1024 * 1024) throw Error('History record too large');
  }
  if (tail.length) yield tail.toString('utf8');
}

function visible({ id, type, timestamp, data, agentId }) {
  if (!data || agentId || !uuid.test(id)) return;
  let role, text;
  if (type === 'user.message' && (!data.delivery || ['idle', 'steering', 'queued', 'immediate', 'enqueue'].includes(data.delivery)) && !data.source) {
    role = 'user';
    text = data.content;
  } else if (type === 'assistant.message' && (!data.phase || ['final', 'commentary', 'final_answer'].includes(data.phase))) {
    role = 'assistant';
    text = data.content || data.toolRequests?.find(t => t.name === 'task_complete')?.arguments?.summary;
  }
  if (typeof text === 'string' && text.trim()) return { id, role, text, timestamp };
}

export async function historyPage(target, before, root = join(homedir(), '.copilot', 'session-state')) {
  if (typeof target !== 'string' || !uuid.test(target) || (before != null && (typeof before !== 'string' || !uuid.test(before))))
    throw Error('Invalid history target or cursor');
  const dir = join(root, target);
  const path = join(dir, 'events.jsonl');
  if (!(await lstat(dir)).isDirectory() || !(await lstat(path)).isFile()) throw Error('Invalid history file');
  const file = await open(path);
  const messages = [];
  let seeking = !!before, more = false, size = 0;
  try {
    let last = true;
    for await (const line of records(file)) {
      if (!line.trim()) continue;
      let event;
      try { event = JSON.parse(line); }
      catch (error) {
        if (!last) throw error;
        last = false;
        continue; // The desktop may still be appending the final record.
      }
      last = false;
      const message = visible(event);
      if (!message) continue;
      if (seeking) {
        if (message.id === before) seeking = false;
        continue;
      }
      const length = Buffer.byteLength(JSON.stringify(message));
      if (messages.length === 12 || (messages.length && size + length > 512 * 1024)) {
        more = true;
        break;
      }
      if (length > 4194304 - 28) throw Error('Message too large');
      size += length;
      messages.push(message);
    }
  } finally { await file.close(); }
  if (seeking) return { unavailable: 'cursor' };
  return { messages: messages.reverse(), more };
}

export async function publishPage(blob, key, seal, target, page, cached = []) {
  if (page.unavailable) return page;
  const refs = await Promise.all(page.messages.map(async message => {
    const hash = createHmac('sha256', key).update(JSON.stringify([target, message])).digest('hex');
    const path = `messages/${hash}`;
    if (!(Array.isArray(cached) && cached.includes(hash)) && !await blob('HEAD', path)) {
      await blob('PUT', path, seal(key, path, message), { 'If-None-Match': '*' });
    }
    return hash;
  }));
  return { refs, more: page.more };
}
