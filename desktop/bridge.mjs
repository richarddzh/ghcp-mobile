import { createServer, connect } from 'node:net';
import { createInterface } from 'node:readline';
import { randomUUID, createHash } from 'node:crypto';
import { once } from 'node:events';
import { dispatch, open, seal } from './relay.mjs';

// Use a per-installation local pipe, independent of the phone's pairing key.
export function pipeName(key) {
  return '\\\\.\\pipe\\copilot-mobile-' + createHash('sha256').update(key).digest('hex').slice(0, 32);
}

function channel(socket, key) {
  const lines = createInterface({ input: socket, crlfDelay: Infinity });
  lines.on('error', () => socket.destroy());
  const iterator = lines[Symbol.asyncIterator]();
  return {
    send(path, value) {
      socket.write(seal(key, path, value).toString('base64') + '\n');
    },
    async read(path) {
      const line = await iterator.next();
      if (line.done) throw Error('Local bridge disconnected');
      return open(key, path, Buffer.from(line.value, 'base64'));
    }
  };
}

export async function attach(path, key, session) {
  const socket = connect(path);
  try {
    await once(socket, 'connect');
    const link = channel(socket, key);
    const nonce = randomUUID();
    link.send('hello', { nonce, id: session.sessionId, direct: typeof session.send === 'function' });
    let sequence = 0;
    while (!socket.destroyed) {
      const id = `${nonce}:${sequence++}`;
      const cmd = await link.read(`request:${id}`);
      try {
        link.send(`response:${id}`, await dispatch(session, cmd));
      } catch (error) {
        console.error('App operation unavailable:', error.name);
        link.send(`response:${id}`, { failed: true });
      }
    }
  } finally {
    socket.destroy();
  }
}

export async function serve(path, key) {
  const clients = new Map();
  const server = createServer(socket => {
    socket.on('error', () => socket.destroy());
    socket.setTimeout(10000, () => socket.destroy());
    const link = channel(socket, key);
    link.read('hello').then(({ nonce, id, direct }) => {
      if (!id || !nonce || socket.destroyed) return socket.destroy();
      socket.setTimeout(0);
      let sequence = 0;
      const client = async cmd => {
        const token = `${nonce}:${sequence++}`;
        socket.setTimeout(40000);
        link.send(`request:${token}`, cmd);
        const result = await link.read(`response:${token}`);
        socket.setTimeout(0);
        if (result.failed) throw Error('Desktop tool unavailable');
        return result;
      };
      clients.set(socket, { id, client, socket, direct: direct === true });
      socket.once('close', () => clients.delete(socket));
    }).catch(() => socket.destroy());
  });
  server.listen(path);
  await once(server, 'listening');
  return {
    server,
    get size() { return clients.size; },
    async execute(cmd) {
      const available = [...clients.values()];
      if (['options', 'configure', 'send'].includes(cmd.op)) {
        // Never retry through a different session after an ambiguous direct send.
        const target = available.find(c => c.id === cmd.target && c.direct);
        if (target) return target.client(cmd);
        if (cmd.op !== 'send') return { unavailable: 'offline' };
      }
      for (const { id, client, socket } of available) {
        if (cmd.op === 'send' && id === cmd.target) continue;
        try {
          const result = await client(cmd);
          if (cmd.op === 'list') {
            const connected = [...clients.values()];
            for (const row of result.sessions)
              row.host = !connected.some(c => c.id !== row.id || c.direct);
          }
          return result;
        } catch (error) {
          // A disconnected writer may already have submitted the prompt.
          if (cmd.op !== 'list') throw error;
          clients.delete(socket);
          socket.destroy();
        }
      }
      throw Error('No eligible Copilot App runtime');
    }
  };
}
