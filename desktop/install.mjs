import { randomBytes } from 'node:crypto';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { copyFile, mkdir, writeFile, access } from 'node:fs/promises';
import { storage } from './relay.mjs';

const host = process.argv[2];
if (!/^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(host)) throw Error('Expected host session UUID');
const root = join(homedir(), '.copilot', 'session-state', host);
await access(root);
const dir = join(root, 'extensions', 'mobile-relay');
const desktop = process.env.RELAY_DESKTOP;
const mobile = process.env.RELAY_PHONE;
storage(desktop);
storage(mobile);
const pc = new URL(desktop);
const phone = new URL(mobile);
if (pc.origin + pc.pathname !== phone.origin + phone.pathname ||
    phone.searchParams.get('sp') !== 'rc' || pc.searchParams.get('sp') !== 'rcwd' ||
    [pc, phone].some(u => u.searchParams.get('sr') !== 'c')) throw Error('Expected matching container SAS: rcwd / rc');
const key = randomBytes(32).toString('base64');
await mkdir(join(root, 'extensions'), { recursive: true });
await mkdir(dir);
await writeFile(join(dir, 'config.json'), JSON.stringify({ host, key, url: desktop }), { mode: 0o600 });
await writeFile(join(root, 'pairing.json'), JSON.stringify({ key, url: mobile }), { flag: 'wx', mode: 0o600 });
for (const file of ['relay.mjs', 'extension.mjs']) await copyFile(new URL(file, import.meta.url), join(dir, file));
console.log('Import on phone, then delete:', join(root, 'pairing.json'));
