import { createHmac } from 'node:crypto';
import { lstat, open, realpath } from 'node:fs/promises';
import { homedir } from 'node:os';
import { basename, extname, isAbsolute, join, parse, relative, resolve, sep } from 'node:path';
import { fileURLToPath } from 'node:url';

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

function visible({ id, type, timestamp, data, agentId }, completed, target) {
  if (!data || agentId || !uuid.test(id)) return;
  // Records arrive newest first. Only expose updates that the app actually published.
  if (type === 'tool.execution_complete' && data.success === true && data.toolCallId)
    completed.add(data.toolCallId);
  let role, text;
  if (type === 'tool.execution_start' && completed.delete(data.toolCallId) && data.toolName === 'publish_chat_update') {
    role = 'assistant';
    const args = data.arguments;
    text = typeof args?.message === 'string' ? args.message : '';
    if (Array.isArray(args?.attachments)) {
      for (const [index, attachment] of args.attachments.entries()) {
        const file = attachment?.file;
        if (attachment?.kind === 'image' && imagePath(file, target)) {
          const title = String(file.title || '图片').replace(/[\[\]\\\r\n]/g, ' ');
          text += `\n\n![${title}](attachment-${index}.png)`;
        } else if (attachment?.kind === 'link' && /^https?:\/\/[^\s<>]+$/i.test(attachment.url)) {
          text += `\n\n<${attachment.url}>`;
        }
      }
    }
  } else if (type === 'user.message' && (!data.delivery || ['idle', 'steering', 'queued', 'immediate', 'enqueue'].includes(data.delivery)) && !data.source) {
    role = 'user';
    text = data.content;
  } else if (type === 'assistant.message' && (!data.phase || ['final', 'commentary', 'final_answer'].includes(data.phase))) {
    role = 'assistant';
    text = data.content || data.toolRequests?.find(t => t.name === 'task_complete')?.arguments?.summary;
  }
  if (typeof text === 'string' && text.trim()) return { id, role, text, timestamp };
}

async function openHistory(root, target) {
  if (typeof target !== 'string' || !uuid.test(target)) throw Error('Invalid session');
  const dir = join(root, target);
  const path = join(dir, 'events.jsonl');
  if (!(await lstat(dir)).isDirectory() || !(await lstat(path)).isFile()) throw Error('Invalid history file');
  return open(path);
}

export async function historyPage(target, before, root = join(homedir(), '.copilot', 'session-state')) {
  if (typeof target !== 'string' || !uuid.test(target) || (before != null && (typeof before !== 'string' || !uuid.test(before))))
    throw Error('Invalid history target or cursor');
  const file = await openHistory(root, target);
  const messages = [];
  const completed = new Set();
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
      const message = visible(event, completed, target);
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

const formats = new Map([
  ...['.txt', '.md', '.csv', '.log', '.json', '.xml', '.yaml', '.yml', '.js', '.ts', '.css', '.py',
    '.java', '.kt', '.cs', '.go', '.rs', '.cpp', '.h', '.sql', '.ps1'].map(ext => [ext, 'text']),
  ...['.png', '.jpg', '.jpeg', '.gif', '.webp'].map(ext => [ext, 'image']),
  ['.html', 'html'], ['.htm', 'html']
]);

function imagePath(file, target) {
  if (!['workspace', 'session'].includes(file?.location) || (file.source_session_id && file.source_session_id !== target) ||
      typeof file.path !== 'string' || /[:\x00-\x1f]/.test(file.path) || file.path.split(/[\\/]/).some(p => !p || p.startsWith('.')) ||
      formats.get(extname(file.path).toLowerCase()) !== 'image') return;
  const path = file.path.replaceAll('\\', '/');
  return file.location === 'session' ? path.replace(/^files\//, '') : path;
}

function localPath(link) {
  const raw = link.split(/[?#]/, 1)[0];
  if (/^file:/i.test(raw)) {
    if (!/^file:\/\/\//i.test(raw)) return;
    return fileURLToPath(raw);
  }
  const decoded = decodeURIComponent(raw);
  if (/^[a-z][\w+.-]*:/i.test(decoded) && !/^[a-z]:[\\/]/i.test(decoded)) return;
  return process.platform === 'win32' && /^\/[a-z]:\//i.test(decoded) ? decoded.slice(1) : decoded;
}

async function linkedFile(root, { target, message, link }) {
  if (typeof message !== 'string' || !uuid.test(message) || typeof link !== 'string' || !link || link.length > 4096)
    throw Error('Invalid link');
  const history = await openHistory(root, target);
  let matched = false, cwd, attachment;
  const completed = new Set();
  try {
    let last = true;
    for await (const line of records(history)) {
      if (!line.trim()) continue;
      let event;
      try { event = JSON.parse(line); }
      catch (error) { if (!last) throw error; last = false; continue; }
      last = false;
      if (event.type === 'tool.execution_complete' || event.id === message) {
        const item = visible(event, completed, target);
        if (event.id !== message) continue;
        if (item?.role !== 'assistant') throw Error('Invalid author');
        if (event.type === 'tool.execution_start') {
          const index = /^attachment-(\d+)\.png$/.exec(link)?.[1];
          attachment = event.data.arguments.attachments?.[index];
          matched = attachment?.kind === 'image' && !!imagePath(attachment.file, target);
        } else {
          matched = item.text.includes(`](${link})`) || item.text.includes(`](<${link}>)`) ||
            item.text.includes(`<${link}>`);
        }
      }
      if (event.type === 'session.start') cwd = event.data?.context?.cwd;
    }
  } finally { await history.close(); }
  if (!matched) throw Error('Missing link');
  const path = attachment ? imagePath(attachment.file, target) : localPath(link);
  if (!path || /^[\\/]{2}/.test(path) || /[:\x00-\x1f]/.test(path.slice(parse(path).root.length)))
    throw Error('Invalid path');
  const kind = formats.get(extname(path).toLowerCase());
  if (!kind) throw Error('Invalid format');
  const roots = attachment?.file.location === 'workspace' ? [] : [join(root, target, 'files')];
  if (process.platform === 'win32' && /^\\\\\?\\[a-z]:\\/i.test(cwd)) cwd = cwd.slice(4);
  if (attachment?.file.location !== 'session' && typeof cwd === 'string' && isAbsolute(cwd) && !/^[\\/]{2}/.test(cwd) &&
      resolve(cwd) !== parse(cwd).root && relative(homedir(), cwd) !== '') roots.push(cwd);
  for (const base of roots) {
    const candidate = resolve(base, path);
    const parts = relative(base, candidate).split(sep);
    if (isAbsolute(relative(base, candidate)) || parts.some(p => !p || p.startsWith('.') || /[. ]$/.test(p)) ||
        /^(?:credentials?|secrets?|tokens?|config)(?:\.|$)/i.test(basename(candidate))) continue;
    try {
      let current = base;
      if (!(await lstat(base)).isDirectory()) continue;
      for (const part of parts) {
        current = join(current, part);
        if ((await lstat(current)).isSymbolicLink()) throw Error('Linked file');
      }
      if (relative(await realpath(base), await realpath(candidate)) !== parts.join(sep)) continue;
      const stat = await lstat(candidate);
      if (!stat.isFile() || stat.nlink !== 1) continue;
      const file = await open(candidate, 'r');
      try {
        const info = await file.stat();
        if (info.ino !== stat.ino || info.dev !== stat.dev || info.size > 3 * 1024 * 1024)
          throw Error('Invalid preview');
        const data = Buffer.alloc(info.size);
        if ((await file.read(data, 0, data.length, 0)).bytesRead !== data.length) throw Error('File changed');
        if (kind !== 'image') new TextDecoder('utf-8', { fatal: true }).decode(data);
        return { name: basename(candidate), kind, data: data.toString('base64') };
      } finally { await file.close(); }
    } catch (error) {
      if (error.code !== 'ENOENT') throw error;
    }
  }
  throw Error('Out of scope');
}

export async function publishPreview(blob, key, seal, cmd, root = join(homedir(), '.copilot', 'session-state')) {
  let preview;
  try { preview = await linkedFile(root, cmd); }
  catch (error) {
    console.error('File preview unavailable:', error.code || error.name);
    return { unavailable: 'file' };
  }
  const ref = createHmac('sha256', key).update(JSON.stringify([cmd.target, preview])).digest('hex');
  if (cmd.cached !== ref && !await blob('HEAD', `files/${ref}`))
    await blob('PUT', `files/${ref}`, seal(key, `files/${ref}`, preview), { 'If-None-Match': '*' });
  return { ref };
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
