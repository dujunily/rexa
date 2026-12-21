#!/usr/bin/env node
// rexc chat host: one process per chat, driven over stdio with JSONL records.
//
// Runs inside a detached Rex terminal block; the phone talks to it through that
// block's terminal data stream. One JSON object per line, both directions.
//
// host -> client
//   {"t":"hello","v":1,"chat":"<id>","pid":N,"cwd":"..."}
//   {"t":"snapshot","v":1,"items":[...],"state":{...}}   // on connect and on history
//   {"t":"patch","upsert":[item],"remove":[id],"state":{...}}
//   {"t":"ask","id":"...","tool":"Bash","input":{...}}   // tool approval
//   {"t":"toast","level":"info|warning|error","text":"..."}
//   {"t":"bye","reason":"..."}
// client -> host
//   {"op":"say","text":"..."} | {"op":"allow","id":"..."} | {"op":"deny","id":"...","reason":"..."}
//   {"op":"interrupt"} | {"op":"history"} | {"op":"ping","n":N} | {"op":"stop"}
//
// A patch upserts items by id (replace whole, else append) unless the item has
// "d":1, which means merge: textAppend appends to text, thinkingAppend to thinking.
'use strict';

const { spawn } = require('node:child_process');
const crypto = require('node:crypto');

const V = 1;
const CHAT = crypto.randomUUID().slice(0, 8);
const CLAUDE = process.env.REXC_CLAUDE || 'claude';
const CWD = process.env.REXC_CHAT_CWD || process.cwd();
const MODEL = process.env.REXC_CHAT_MODEL || '';
const MAX_ITEMS = 500;

/** @type {Array<object>} */
let items = [];
let seq = 0;
/** Assistant message being streamed, if any. */
let live = null;
const pending = new Map();
let child = null;
// Whether a turn is in flight. The CLI stays alive between turns, so its
// liveness says nothing about the phase.
let busy = false;
// Whether the CLI has ever been started; before that the chat is idle, not exited.
let started = false;

const write = (obj) => process.stdout.write(JSON.stringify(obj) + '\n');
const toast = (level, text) => write({ t: 'toast', level, text });

function newItem(kind, fields) {
  seq += 1;
  const item = Object.assign({ id: 'i' + seq, kind, at: Date.now() }, fields);
  items.push(item);
  if (items.length > MAX_ITEMS) items.splice(0, items.length - MAX_ITEMS);
  return item;
}

function put(item) {
  write({ t: 'patch', upsert: [item] });
}

const state = () => ({
  phase: !started ? 'idle' : !child ? 'exited' : busy ? 'working' : 'idle',
  cwd: CWD,
  model: MODEL || null,
  pending: pending.size,
});

const snapshot = () => write({ t: 'snapshot', v: V, chat: CHAT, items: items.slice(-200), state: state() });

// ---------- input: one JSON object per line ----------

let inBuf = '';
if (process.stdin.isTTY) process.stdin.setRawMode(true);
process.stdin.setEncoding('utf8');
process.stdin.on('data', (chunk) => {
  inBuf += chunk;
  for (;;) {
    const i = inBuf.indexOf('\n');
    if (i < 0) break;
    const line = inBuf.slice(0, i).replace(/\r$/, '').trim();
    inBuf = inBuf.slice(i + 1);
    if (!line) continue;
    let msg;
    try {
      msg = JSON.parse(line);
    } catch {
      toast('warning', 'unreadable op: ' + line.slice(0, 80));
      continue;
    }
    handle(msg);
  }
});
process.stdin.on('end', () => {
  if (child) child.kill('SIGTERM');
});

// ---------- claude ----------

function env() {
  const e = { ...process.env };
  // The block's shell inherits the desktop agent's identity; the child must be
  // its own session. Credentials come from the login shell's profile.
  for (const k of [
    'CLAUDECODE', 'CLAUDE_CODE_ENTRYPOINT', 'CLAUDE_CODE_SESSION_ID',
    'CLAUDE_CODE_CHILD_SESSION', 'CLAUDE_PID', 'REX_SERVER', 'REX_BLOCK', 'REX_BIN_DIR',
  ]) delete e[k];
  return e;
}

const send = (obj) => {
  if (child && child.stdin.writable) child.stdin.write(JSON.stringify(obj) + '\n');
};

function start() {
  started = true;
  const args = [
    '-p', '--output-format', 'stream-json', '--input-format', 'stream-json', '--verbose',
    '--include-partial-messages', '--permission-prompt-tool', 'stdio', '--permission-mode', 'default',
  ];
  if (MODEL) args.push('--model', MODEL);
  child = spawn(CLAUDE, args, { cwd: CWD, env: env(), stdio: ['pipe', 'pipe', 'pipe'] });

  child.stdout.setEncoding('utf8');
  let buf = '';
  child.stdout.on('data', (chunk) => {
    buf += chunk;
    for (;;) {
      const i = buf.indexOf('\n');
      if (i < 0) break;
      const line = buf.slice(0, i).replace(/\r$/, '');
      buf = buf.slice(i + 1);
      if (!line.trim()) continue;
      let rec;
      try {
        rec = JSON.parse(line);
      } catch {
        continue;
      }
      if (process.env.REXC_CHAT_DEBUG) process.stderr.write('<< ' + line.slice(0, 400) + '\n');
      record(rec);
    }
  });
  child.stderr.setEncoding('utf8');
  child.stderr.on('data', (s) => {
    const text = String(s).trim();
    if (text) toast('error', text.slice(0, 300));
  });
  child.on('exit', (code, signal) => {
    child = null;
    busy = false;
    pending.clear();
    live = null;
    write({ t: 'patch', state: { phase: 'exited', exitCode: code, signal, pending: 0 } });
  });
  child.on('error', (e) => toast('error', 'claude: ' + String((e && e.message) || e)));

  // The CLI answers initialize with its commands, models and current mode.
  setTimeout(() => send({ type: 'control_request', request_id: 'init', request: { subtype: 'initialize' } }), 300);
}

function record(rec) {
  switch (rec.type) {
    case 'system':
      if (rec.subtype === 'init') {
        write({ t: 'patch', state: { phase: 'working', model: rec.model || null, claude: rec.claude_code_version || null } });
      }
      break;

    case 'stream_event': {
      // With --include-partial-messages the CLI streams the message as it forms.
      const ev = rec.event || {};
      if (ev.type === 'message_start') {
        live = newItem('assistant', { text: '' });
        put(live);
      } else if (ev.type === 'content_block_delta' && live) {
        const d = ev.delta || {};
        if (d.type === 'text_delta' && d.text) {
          live.text += d.text;
          put({ id: live.id, kind: live.kind, d: 1, textAppend: d.text });
        } else if (d.type === 'thinking_delta' && d.thinking) {
          live.thinking = (live.thinking || '') + d.thinking;
          put({ id: live.id, kind: live.kind, d: 1, thinkingAppend: d.thinking });
        }
      } else if (ev.type === 'message_stop') {
        if (live) live.streaming = false;
        live = null;
      }
      break;
    }

    case 'assistant': {
      for (const b of (rec.message || {}).content || []) {
        if (b.type === 'text' && live) {
          // The final record repeats the whole text; reconcile with what streamed.
          live.text = b.text;
          live.streaming = false;
          put(live);
        } else if (b.type === 'tool_use') {
          const it = newItem('tool', { name: b.name, input: b.input, toolUseId: b.id, status: 'running' });
          put(it);
        } else if (b.type === 'thinking' && !live) {
          const it = newItem('thinking', { text: b.thinking || '' });
          put(it);
        }
      }
      break;
    }

    case 'user': {
      // Tool results arrive as user records.
      for (const b of (rec.message || {}).content || []) {
        if (b && b.type === 'tool_result') {
          const it = newItem('result', {
            toolUseId: b.tool_use_id,
            text: typeof b.content === 'string' ? b.content : JSON.stringify(b.content),
            isError: !!b.is_error,
          });
          put(it);
        }
      }
      break;
    }

    case 'control_request': {
      const r = rec.request || {};
      if (r.subtype === 'can_use_tool') {
        pending.set(rec.request_id, r);
        write({
          t: 'ask',
          id: rec.request_id,
          tool: r.tool_name,
          input: r.input,
          description: r.description || null,
          suggestions: (r.permission_suggestions || []).length,
        });
      } else {
        // Hooks and other control requests are answered empty so the turn runs on.
        send({ type: 'control_response', response: { subtype: 'success', request_id: rec.request_id, response: {} } });
      }
      break;
    }

    case 'result': {
      const it = newItem('result', {
        subtype: rec.subtype,
        isError: !!rec.is_error,
        text: String(rec.result ?? ''),
        usage: rec.usage || null,
      });
      put(it);
      live = null;
      busy = false;
      write({ t: 'patch', state: { phase: 'idle', costUsd: rec.total_cost_usd ?? null, pending: pending.size } });
      break;
    }

    default:
      break;
  }
}

// ---------- ops ----------

function handle(msg) {
  switch (msg.op) {
    case 'ping':
      write({ t: 'pong', n: msg.n });
      break;

    case 'history':
      snapshot();
      // A reconnect must not lose an approval that is still waiting: the
      // snapshot only says how many are pending, so replay each one.
      for (const [id, req] of pending) {
        write({ t: 'ask', id, tool: req.tool_name, input: req.input, description: req.description || null });
      }
      break;

    case 'say': {
      const text = String(msg.text || '').trim();
      if (!text) return;
      if (!child) start();
      busy = true;
      put(newItem('user', { text }));
      send({ type: 'user', message: { role: 'user', content: text }, parent_tool_use_id: null });
      write({ t: 'patch', state: { phase: 'working' } });
      break;
    }

    case 'allow':
    case 'deny': {
      const req = pending.get(msg.id);
      if (!req) {
        toast('warning', 'that approval is no longer pending');
        return;
      }
      pending.delete(msg.id);
      const answer = msg.op === 'allow'
        ? { behavior: 'allow', updatedInput: req.input, toolUseID: req.tool_use_id }
        : { behavior: 'deny', message: String(msg.reason || 'denied from the phone') };
      send({ type: 'control_response', response: { subtype: 'success', request_id: msg.id, response: answer } });
      write({ t: 'patch', state: { phase: 'working', pending: pending.size } });
      break;
    }

    case 'interrupt':
      if (child) child.kill('SIGINT');
      live = null;
      break;

    case 'stop':
      if (child) child.kill('SIGTERM');
      write({ t: 'bye', reason: 'stopped' });
      setTimeout(() => process.exit(0), 200);
      break;

    default:
      toast('warning', 'unknown op: ' + String(msg.op));
  }
}

write({ t: 'hello', v: V, chat: CHAT, pid: process.pid, cwd: CWD, tty: !!process.stdin.isTTY });
snapshot();
