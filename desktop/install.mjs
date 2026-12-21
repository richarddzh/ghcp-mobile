import { randomBytes } from 'node:crypto';
import { homedir, hostname } from 'node:os';
import { join } from 'node:path';
import { copyFile, mkdir, readFile, writeFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { storage, poll, seal, heartbeat } from './relay.mjs';
import { historyPage, publishPage, publishPreview } from './history.mjs';
import { pipeName, serve } from './bridge.mjs';
import { AzureCliCredential } from '@azure/identity';

const root = join(homedir(), '.copilot');
const dir = join(root, 'extensions', 'mobile-relay');
const configPath = join(root, 'mobile-relay', 'config.json');
const localKey = join(dir, 'bridge.key');
const action = process.argv[2];

function connect({ version, url, tenantId, clientId }) {
  const guid = /^[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}$/i;
  if (version !== 2 || !guid.test(tenantId) || !guid.test(clientId))
    throw Error('Run setup (rotate for existing installations) with container URL, tenant ID and Android client ID');
  return storage(url, new AzureCliCredential({ tenantId }));
}

async function install() {
  const [url, tenantId, clientId] = process.argv.slice(3);
  const config = { version: 2, machine: hostname(), key: randomBytes(32).toString('base64'), url, tenantId, clientId };
  await connect(config)('GET', 'inbox');
  await mkdir(join(root, 'mobile-relay'), { recursive: true, mode: 0o700 });
  await mkdir(dir, { recursive: true, mode: 0o700 });
  try {
    await writeFile(localKey, randomBytes(32), { flag: 'wx', mode: 0o600 });
  } catch (error) {
    if (error.code !== 'EEXIST') throw error;
  }
  await updateExtension();
  await writeFile(configPath, JSON.stringify(config), { flag: action === 'rotate' ? 'w' : 'wx', mode: 0o600 });
  console.log('Installed. Restart Copilot App to load the extension.');
}

async function updateExtension() {
  for (const file of ['relay.mjs', 'bridge.mjs', 'extension.mjs']) {
    await copyFile(new URL(file, import.meta.url), join(dir, file));
  }
}

function renderQr(QRCode, payload) {
  const { modules } = QRCode.create(payload, { errorCorrectionLevel: 'M' });
  const size = modules.size;
  const black = (x, y) => x >= 0 && y >= 0 && x < size && y < size && modules.get(y, x);
  // Full four-module quiet zone, two square modules per terminal cell.
  const lines = [];
  for (let y = -4; y < size + 4; y += 2) {
    let line = '';
    for (let x = -4; x < size + 4; x++) {
      line += black(x, y) ? (black(x, y + 1) ? '█' : '▀') : (black(x, y + 1) ? '▄' : ' ');
    }
    lines.push(`\x1b[30;47m${line}\x1b[0m`);
  }
  if (process.stdout.columns <= size + 8)
    throw Error(`Widen terminal to ${size + 9} columns or more, then run node desktop\\install.mjs start --pair`);
  return lines.join('\n');
}

async function main() {
  if (action === 'setup' || action === 'rotate') return install();
  if (!['start', 'qr', 'update'].includes(action)) throw Error('Usage: node desktop\\install.mjs setup|start|qr|rotate|update');
  const { version, machine, key, url, tenantId, clientId } = JSON.parse(await readFile(configPath, 'utf8'));
  const pairing = { version, machine, key, url, tenantId, clientId };
  const blob = connect(pairing);
  if (action === 'update') {
    await updateExtension();
    console.log('Extension updated. Restart Copilot App. Pairing unchanged.');
    return;
  }
  const bytes = Buffer.from(key, 'base64');
  if (bytes.length !== 32) throw Error('Invalid pairing key');
  if (action === 'qr' || process.argv[3] === '--pair') {
    const { default: QRCode } = await import('qrcode');
    const payload = JSON.stringify(pairing);
    console.log('Private pairing QR - do not share or record. Machine:', machine);
    console.log(renderQr(QRCode, payload));
    if (action === 'qr') return;
  }
  const ipc = await readFile(localKey);
  if (ipc.length !== 32) throw Error('Invalid local bridge key');
  const bridge = await serve(pipeName(ipc), ipc);
  const execute = async cmd => {
    const result = await bridge.execute(cmd);
    if (cmd.op !== 'history' && cmd.op !== 'preview') return result;
    if (!result.visible) return { unavailable: 'target' };
    if (cmd.op === 'preview') return publishPreview(blob, bytes, seal, cmd);
    let page;
    try { page = await historyPage(cmd.target, cmd.before); }
    catch (error) {
      console.error('Local history unavailable:', error.code || error.name);
      return { unavailable: 'local' };
    }
    return publishPage(blob, bytes, seal, cmd.target, page, cmd.cached);
  };
  console.log('Relay started:', machine, '- Ctrl+C to stop');
  const report = heartbeat(blob, bytes);
  let delay = 3000;
  let count = -1;
  for (;;) {
    if (bridge.size !== count) {
      count = bridge.size;
      console.log(count ? `Connected runtimes: ${count}` : 'Waiting for Copilot App. Open a local session.');
    }
    try {
      if (count) await poll(blob, bytes, execute);
      await report(bridge.size > 0);
      delay = 3000;
    } catch (error) {
      console.error(/^Storage |^Discarded /.test(error.message) ? error.message : `Relay failed: ${error.name}`);
      delay = Math.min(60000, delay * 2);
    }
    await sleep(delay);
  }
}
main().catch(error => {
  console.error(error.code === 'EADDRINUSE' ? 'Relay already running' :
    error.code === 'EEXIST' ? 'Already configured. Use start, or rotate to replace pairing.' :
    error.code === 'ENOENT' ? 'Configuration missing. Run setup first.' : error.message);
  process.exitCode = 1;
});
