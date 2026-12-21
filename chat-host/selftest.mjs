#!/usr/bin/env node
// Drives chat-host/host.js over plain pipes: hello, say, ask, allow, result.
// Usage: node chat-host/selftest.mjs [--prompt "..."]

import { spawn } from 'node:child_process';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';

const here = dirname(fileURLToPath(import.meta.url));
const hostPath = join(here, 'host.js');

const args = process.argv.slice(2);
const pIdx = args.indexOf('--prompt');
const prompt = pIdx >= 0
  ? args[pIdx + 1]
  : 'Use the Write tool to create the file /tmp/rex-p0/host-selftest.txt with the exact content HOST_OK. Then reply with the single word done.';

const child = spawn(process.execPath, [hostPath], {
  env: { ...process.env, REXC_CHAT_MODEL: process.env.REXC_CHAT_MODEL || 'haiku' },
  stdio: ['pipe', 'pipe', 'inherit'],
});

let buf = '';
const seen = [];
const send = (obj) => child.stdin.write(JSON.stringify(obj) + '\n');

function fail(msg) {
  console.error('FAIL:', msg, '\nseen:', JSON.stringify(seen, null, 1).slice(0, 1500));
  child.kill('SIGKILL');
  process.exit(1);
}

function done(msg) {
  console.log('PASS:', msg);
  send({ op: 'stop' });
  setTimeout(() => process.exit(0), 300);
}

const timer = setTimeout(() => fail('timed out'), 120000);

child.stdout.setEncoding('utf8');
child.stdout.on('data', (chunk) => {
  buf += chunk;
  for (;;) {
    const i = buf.indexOf('\n');
    if (i < 0) break;
    const line = buf.slice(0, i).trim();
    buf = buf.slice(i + 1);
    if (!line) continue;
    let rec;
    try { rec = JSON.parse(line); } catch { fail('non-JSON line: ' + line.slice(0, 120)); }
    seen.push(rec);
    onRecord(rec);
  }
});

let said = false;
let asked = false;
let allowed = false;
let finished = false;
let firstAskId = null;
let replayed = false;
let phase = null;

function onRecord(rec) {
  if (finished) return;
  if (rec.t === 'hello') {
    if (said) return;
    said = true;
    send({ op: 'ping', n: 1 });
    send({ op: 'say', text: prompt });
    return;
  }
  if (rec.t === 'pong' && rec.n === 1) return;
  if (rec.t === 'ask') {
    // A reconnect replays pending approvals: ask for history and expect the
    // same id back before answering it.
    if (!asked) {
      asked = true;
      firstAskId = rec.id;
      if (!rec.id || !rec.tool) fail('ask without id/tool');
      send({ op: 'history' });
      return;
    }
    if (rec.id !== firstAskId) return fail('replayed ask has another id: ' + rec.id);
    if (replayed) return;
    replayed = true;
    send({ op: 'allow', id: rec.id });
    allowed = true;
    return;
  }
  if (rec.t === 'snapshot' && rec.state) phase = rec.state.phase;
  if (rec.t === 'patch' && rec.state && rec.state.phase) phase = rec.state.phase;
  // Both arrive in the same flush but as separate records: the result item
  // first, then the state patch. Judge once both are in.
  const upserts = seen.filter((r) => r.t === 'patch' && Array.isArray(r.upsert)).flatMap((r) => r.upsert);
  const kinds = new Set(upserts.map((i) => i.kind));
  const result = upserts.find((i) => i.kind === 'result' && i.subtype);
  if (result && phase === 'idle') {
    finished = true;
    clearTimeout(timer);
    if (result.isError) fail('result is an error: ' + result.text);
    if (!kinds.has('user')) fail('no user item echoed');
    if (!kinds.has('tool')) fail('no tool item');
    if (!allowed) fail('approval was never sent');
    done(
      `hello → say → ask(${seen.find((r) => r.t === 'ask').tool}) → allow → result=${JSON.stringify(result.text).slice(0, 40)}; item kinds: ${[...kinds].join(',')}; phase=idle`,
    );
  }
}
