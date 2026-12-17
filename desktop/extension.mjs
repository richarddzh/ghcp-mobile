import { joinSession } from '@microsoft/copilot-sdk/extension';
import { readFile } from 'node:fs/promises';
import { setTimeout as sleep } from 'node:timers/promises';
import { storage, poll } from './relay.mjs';

const session = await joinSession();
const config = JSON.parse(await readFile(new URL('./config.json', import.meta.url), 'utf8'));
if (session.sessionId !== config.host) throw Error('Relay host mismatch');
const key = Buffer.from(config.key, 'base64');
if (key.length !== 32) throw Error('Invalid pairing key');
const blob = storage(config.url);

async function run() {
  let delay = 3000;
  for (;;) {
    try {
      await poll(blob, key, session);
      delay = 3000;
    } catch (error) {
      console.error(/^Storage |^Discarded /.test(error.message) ? error.message : `Relay failed: ${error.name}`);
      delay = Math.min(60000, delay * 2);
    }
    await sleep(delay);
  }
}
void run();
