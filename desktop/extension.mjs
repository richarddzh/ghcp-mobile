import { joinSession } from '@microsoft/copilot-sdk/extension';
import { readFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { attach, pipeName } from './bridge.mjs';

const session = await joinSession();
const key = await readFile(new URL('./bridge.key', import.meta.url));
const path = pipeName(key);

async function run() {
  for (;;) {
    try {
      await attach(path, key, session);
    } catch (error) {
      if (!['ENOENT', 'ECONNREFUSED'].includes(error.code)) console.error('Relay disconnected:', error.name);
    }
    await sleep(3000);
  }
}
void run();
