// The pane reader for Windows hosts: the Unix reader (a /bin/sh script plus an embedded
// python3 compactor, see crates/rexc-core/src/pane_chat.rs) in one Node program, because a
// Windows host has neither /bin/sh nor, usually, python3 — but Claude Code runs under Node
// there, so node is always on PATH.
//
// The wire protocol is the Unix reader's, byte for byte: print the compact header and the
// session id, then read commands from stdin (`rexc-go`, `rexc-more N`), printing transcript
// records as compacted JSON lines for the engine's timeline, with the same markers
// (`rexc-peek`, `rexc-peek-done`, `rexc-pane-ready`, `rexc-old`, `rexc-old-done`,
// `rexc-old-empty`, `rexc-old-none`).
//
// Usage: node reader.js <label> <pid> <replayBytes> [agentId]
// `label` is `rexc-pane` for a pane's session, or `rexc-agent` for one sub-agent the session
// spawned: then <pid> is the Claude session id and [agentId] names its transcript file.
'use strict';

const fs = require('fs');
const os = require('os');
const path = require('path');

const home = os.homedir();
const label = process.argv[2] || 'rexc-pane';
const pid = process.argv[3] || '';
const replayBytes = parseInt(process.argv[4] || '256000000', 10);
const agentId = process.argv[5] || '';

const FIELDS = ['type', 'uuid', 'timestamp', 'subtype', 'isSidechain', 'isMeta', 'isCompactSummary', 'promptSource', 'origin', 'promptId'];
const QUEUE_FIELDS = ['type', 'operation', 'timestamp', 'content'];
const NOTICE_MAX = 4000;

const REPLAY_ITEMS = 300;
const REPLAY_KEPT_BYTES = 2000000;
const REPLAY_PICTURES_BYTES = 3000000;
const PEEK_SCAN_BYTES = 4000000;
const PEEK_SEND_BYTES = 256000;
const PEEK_LINES_MAX = 400;
const PEEK_SCREEN_ROWS = 50;
const PEEK_PICTURE_BYTES = 300000;

// ---- state ----
let held = [];
let heldText = 0;
let heldPictures = 0;
let trimmed = false;
let position = 0;
let windowStart = 0;
let ready = false;
let dry = false;
let peekRows = [];
let statePath = '';

// ---- small helpers ----

function pick(obj, fields) {
  const out = {};
  for (const k of fields) if (k in obj) out[k] = obj[k];
  return out;
}

function capText(value, limit) {
  limit = limit === undefined ? 4000 : limit;
  if (typeof value === 'string' && value.length > limit) return value.slice(0, limit) + '…';
  return value;
}

function capInput(value, limit) {
  limit = limit === undefined ? 20000 : limit;
  if (typeof value === 'string') return value.slice(0, limit) + (value.length > limit ? '…' : '');
  if (Array.isArray(value)) return value.map((item) => capInput(item, limit));
  if (value && typeof value === 'object') {
    const out = {};
    for (const key of Object.keys(value)) out[key] = capInput(value[key], limit);
    return out;
  }
  return value;
}

function capResult(value) {
  if (typeof value === 'string') return capText(value);
  if (Array.isArray(value)) {
    const out = [];
    for (const block of value) {
      if (!block || typeof block !== 'object') continue;
      if (block.type === 'text' && typeof block.text === 'string') {
        out.push({ type: 'text', text: capText(block.text) });
      } else if (block.type === 'image') {
        const source = block.source || {};
        if (source.type === 'base64' && typeof source.data === 'string') {
          out.push({ type: 'image', source: { type: 'base64', media_type: source.media_type || 'image/png', data: source.data } });
        }
      }
    }
    return out;
  }
  return null;
}

function tag(text, name) {
  if (typeof text !== 'string') return null;
  const m = text.match(new RegExp('<' + name + '>([\\s\\S]*?)</' + name + '>'));
  return m ? m[1].trim() : null;
}

function contentText(value) {
  if (typeof value === 'string') return value;
  if (Array.isArray(value)) {
    const parts = [];
    for (const block of value) {
      if (block && typeof block === 'object' && block.type === 'text' && typeof block.text === 'string') parts.push(block.text);
    }
    return parts.join('\n');
  }
  return '';
}

function lineAt(file, needle) {
  if (typeof file !== 'string' || !file) return null;
  let data;
  try {
    data = fs.readFileSync(file, 'utf8');
  } catch (e) {
    return null;
  }
  const index = typeof needle === 'string' && needle ? data.indexOf(needle) : 0;
  if (index < 0) return null;
  let count = 1;
  for (let i = 0; i < index; i++) if (data.charCodeAt(i) === 10) count++;
  return count;
}

function stampLines(name, value) {
  const key = String(name).toLowerCase();
  if (!['edit', 'write', 'multiedit', 'notebookedit'].includes(key)) return;
  const file = value.file_path || value.notebook_path || value.path;
  if (key === 'write') {
    value.startLine = 1;
  } else if (key === 'multiedit') {
    if (Array.isArray(value.edits)) {
      for (const edit of value.edits) {
        if (edit && typeof edit === 'object') {
          const start = lineAt(file, edit.new_string);
          if (start) edit.startLine = start;
        }
      }
    }
  } else {
    const start = lineAt(file, value.new_string);
    if (start) value.startLine = start;
  }
}

function notice(obj, text) {
  const status = tag(text, 'status');
  if (status === null) return null;
  let result = tag(text, 'result');
  if (result !== null && result.length > NOTICE_MAX) result = result.slice(0, NOTICE_MAX) + '…';
  return Object.assign(pick(obj, ['uuid', 'timestamp']), {
    type: 'task_notice',
    toolUseId: tag(text, 'tool-use-id'),
    taskId: tag(text, 'task-id'),
    status: status,
    summary: tag(text, 'summary'),
    result: result,
  });
}
function imageBytes(value) {
  if (value && typeof value === 'object') {
    if (value.type === 'image' && value.source && typeof value.source === 'object') {
      return typeof value.source.data === 'string' ? value.source.data.length : 0;
    }
    let sum = 0;
    for (const key of Object.keys(value)) sum += imageBytes(value[key]);
    return sum;
  }
  if (Array.isArray(value)) return value.reduce((sum, item) => sum + imageBytes(item), 0);
  return 0;
}

function walkImages(value, fn) {
  if (value && typeof value === 'object') {
    if (value.type === 'image' && value.source && typeof value.source === 'object') {
      fn(value);
      return;
    }
    for (const key of Object.keys(value)) walkImages(value[key], fn);
  } else if (Array.isArray(value)) {
    for (const item of value) walkImages(item, fn);
  }
}

function stripPictures(entry) {
  let value;
  try {
    value = JSON.parse(entry[0].toString('utf8'));
  } catch (e) {
    return 0;
  }
  let removed = 0;
  walkImages(value, (item) => {
    if (typeof item.source.data === 'string') {
      removed += item.source.data.length;
      item.source.data = '';
    }
  });
  if (!removed) return 0;
  entry[0] = Buffer.from(JSON.stringify(value) + '\n', 'utf8');
  entry[1] = entry[0].length;
  entry[2] = 0;
  return removed;
}

function trimmedNote() {
  const out = {
    type: 'system',
    subtype: 'local_command',
    uuid: 'rexc-replay-trim',
    content: '<local-command-stdout>Earlier messages are not loaded here: this pane keeps only the latest stretch.</local-command-stdout>',
  };
  return Buffer.from(JSON.stringify(out) + '\n', 'utf8');
}

function isPrompt(obj) {
  const kind = obj.type;
  if (kind === 'queue-operation') return obj.operation === 'enqueue';
  if (kind !== 'user') return false;
  const content = (obj.message || {}).content;
  if (typeof content === 'string') return content.trim().length > 0;
  if (Array.isArray(content)) {
    return content.some((b) => b && typeof b === 'object' && b.type === 'text' && String(b.text || '').trim().length > 0);
  }
  return false;
}

function heightOf(data) {
  let obj;
  try {
    obj = JSON.parse(data.toString('utf8'));
  } catch (e) {
    return 1;
  }
  const content = (obj.message || {}).content;
  let chars = 0;
  let tools = 0;
  if (typeof content === 'string') chars = content.length;
  else if (Array.isArray(content)) {
    for (const block of content) {
      if (!block || typeof block !== 'object') continue;
      if (block.type === 'text') chars += String(block.text || '').length;
      else if (block.type === 'thinking') chars += Math.ceil(String(block.thinking || '').length / 2);
      else if (['tool_use', 'tool_result', 'image'].includes(block.type)) tools += 1;
    }
  }
  if (['queue-operation', 'attachment', 'task_notice'].includes(obj.type) || (obj.type === 'system' && obj.subtype === 'local_command')) return 2;
  return Math.max(1, Math.ceil((chars + 29) / 30)) + (tools ? 1 : 0);
}

// Peek pictures past the budget lose their data; the block stays, so the phone still shows
// where a picture was.
function stripPictureBytes(data, budget) {
  let value;
  try {
    value = JSON.parse(data.toString('utf8'));
  } catch (e) {
    return data;
  }
  walkImages(value, (item) => {
    const body = item.source.data;
    if (typeof body === 'string' && body) {
      if (budget.left >= body.length) {
        budget.left -= body.length;
      } else {
        item.source.data = '';
        budget.left = 0;
      }
    }
  });
  return Buffer.from(JSON.stringify(value) + '\n', 'utf8');
}

function readOffset() {
  try {
    return parseInt(fs.readFileSync(statePath, 'utf8').trim() || '0', 10) || 0;
  } catch (e) {
    return 0;
  }
}

function writeOffset(value) {
  if (!statePath) return;
  try {
    fs.writeFileSync(statePath, String(value));
  } catch (e) {
    // Not fatal: the next page falls back to the start of the file.
  }
}

function out(buf) {
  process.stdout.write(buf);
}

// ---- emit: one transcript record → one compacted JSON line ----

function emit(raw) {
  const text = raw.toString('utf8').trim();
  if (!text) return;
  let obj;
  try {
    obj = JSON.parse(text);
  } catch (e) {
    return;
  }
  const kind = obj.type;
  let result = null;
  if (kind === 'user' || kind === 'assistant') {
    // Sub-agent transcripts are sidechain records end to end: only the sub-agent view keeps them.
    if (obj.isSidechain && label !== 'rexc-agent') return;
    result = pick(obj, FIELDS);
    const content = (obj.message || {}).content;
    let kept = null;
    if (typeof content === 'string') {
      if (content.trim()) kept = content;
    } else if (Array.isArray(content)) {
      const blocks = [];
      for (const block of content) {
        if (!block || typeof block !== 'object') continue;
        if (block.type === 'text' && typeof block.text === 'string') {
          blocks.push({ type: 'text', text: block.text });
        } else if (kind === 'assistant' && block.type === 'thinking' && typeof block.thinking === 'string') {
          blocks.push({ type: 'thinking', thinking: capText(block.thinking) });
        } else if (kind === 'assistant' && block.type === 'tool_use') {
          const name = block.name;
          const capped = capInput(block.input);
          if (!dry && typeof name === 'string' && capped && typeof capped === 'object') stampLines(name, capped);
          blocks.push({ type: 'tool_use', id: block.id, name: name, input: capped });
        } else if (kind === 'user' && block.type === 'tool_result') {
          blocks.push({
            type: 'tool_result',
            tool_use_id: block.tool_use_id,
            is_error: block.is_error === undefined ? null : block.is_error,
            content: capResult(block.content),
          });
        } else if (kind === 'user' && block.type === 'image') {
          const source = block.source || {};
          if (source.type === 'base64' && typeof source.data === 'string') {
            blocks.push({ type: 'image', source: { type: 'base64', media_type: source.media_type || 'image/png', data: source.data } });
          }
        }
      }
      if (blocks.length) kept = blocks;
    }
    if (kept === null) return;
    result.message = { content: kept };
    const model = (obj.message || {}).model;
    if (kind === 'assistant' && typeof model === 'string' && model) result.message.model = model;
    if (typeof obj.effort === 'string' && obj.effort) result.effort = obj.effort;
  } else if (kind === 'system') {
    if (obj.subtype === 'turn_duration') {
      result = pick(obj, ['type', 'uuid', 'timestamp', 'subtype']);
    } else if (obj.subtype === 'local_command') {
      const content = contentText(obj.content);
      if (!content.trim()) return;
      result = pick(obj, ['type', 'uuid', 'timestamp', 'subtype']);
      result.content = content;
    } else {
      return;
    }
  } else if (kind === 'queue-operation') {
    if (obj.operation !== 'enqueue') return;
    const queued = contentText(obj.content).replace(/^\s+/, '');
    if (queued.startsWith('<task-notification')) {
      result = notice(obj, queued);
      if (result === null) return;
    } else if (queued.startsWith('<agent-message')) {
      return;
    } else {
      result = pick(obj, QUEUE_FIELDS);
    }
  } else if (kind === 'attachment') {
    const attachment = obj.attachment || {};
    if (attachment.type !== 'queued_command') return;
    const prompt = contentText(attachment.prompt);
    if (attachment.commandMode === 'task-notification' || prompt.replace(/^\s+/, '').startsWith('<task-notification')) {
      result = notice(obj, prompt);
      if (result === null) return;
    } else {
      result = pick(obj, ['type', 'uuid', 'timestamp']);
      result.attachment = pick(attachment, ['type', 'prompt', 'commandMode', 'origin']);
    }
  } else {
    return;
  }
  const data = Buffer.from(JSON.stringify(result) + '\n', 'utf8');
  if (dry) {
    peekRows.push([isPrompt(obj), data, heightOf(data)]);
    return;
  }
  if (ready) {
    out(data);
    return;
  }
  const picture = imageBytes(result);
  const entry = [data, data.length - picture, picture, position];
  held.push(entry);
  heldText += entry[1];
  heldPictures += entry[2];
  while (held.length > REPLAY_ITEMS || (heldText > REPLAY_KEPT_BYTES && held.length > 1)) {
    const gone = held.shift();
    heldText -= gone[1];
    heldPictures -= gone[2];
    windowStart = gone[3];
    trimmed = true;
  }
  for (let index = 0; index < held.length && heldPictures > REPLAY_PICTURES_BYTES && held.length > 1; index++) {
    if (held[index][2]) heldPictures -= stripPictures(held[index]);
  }
}

// ---- the transcript: the pane's pid → its Claude session → its transcript ----

function sessionTranscript() {
  const projects = path.join(home, '.claude', 'projects');
  const find = (id) => {
    let dirs;
    try {
      dirs = fs.readdirSync(projects);
    } catch (e) {
      return null;
    }
    let newest = null;
    for (const dir of dirs) {
      const file = path.join(projects, dir, id + '.jsonl');
      try {
        const st = fs.statSync(file);
        if (!newest || st.mtimeMs > newest.mtime) newest = { file: file, mtime: st.mtimeMs };
      } catch (e) {
        // Not this project directory.
      }
    }
    return newest ? newest.file : null;
  };
  if (label === 'rexc-agent') {
    // A sub-agent's transcript sits in its session's subagents directory; a spawn too fresh to
    // have one is not readable yet.
    const sid = pid;
    const origin = find(sid);
    if (!origin) return fail('no-transcript');
    statePath = path.join(home, '.claude', 'sessions', sid + '.rexc-page-' + agentId);
    const t = path.join(path.dirname(origin), sid, 'subagents', 'agent-' + agentId + '.jsonl');
    try {
      fs.statSync(t);
    } catch (e) {
      return fail('no-transcript');
    }
    return { sid: sid, transcript: t };
  }
  const j = path.join(home, '.claude', 'sessions', pid + '.json');
  let info;
  try {
    info = JSON.parse(fs.readFileSync(j, 'utf8'));
  } catch (e) {
    fail('no-session');
  }
  let sid = info.sessionId;
  if (!sid) fail('no-session-id');
  statePath = path.join(home, '.claude', 'sessions', pid + '.rexc-page');
  let t = find(sid);
  if (!t) fail('no-transcript');
  // A session can continue in a new one (a parked job, or a long conversation moved on): its
  // transcript ends with a continued-in record, and the new session's transcript carries the
  // whole history over. Follow the chain; the sessions record keeps naming the original id.
  for (let hop = 0; hop < 8; hop++) {
    let tailText;
    try {
      const st = fs.statSync(t);
      const start = Math.max(0, st.size - 20000);
      const fd = fs.openSync(t, 'r');
      const buf = Buffer.alloc(st.size - start);
      fs.readSync(fd, buf, 0, buf.length, start);
      fs.closeSync(fd);
      tailText = buf.toString('utf8');
    } catch (e) {
      break;
    }
    const matches = [...tailText.matchAll(/"continuedInSessionId":"([^"]*)"/g)];
    if (!matches.length) break;
    const next = matches[matches.length - 1][1];
    const nt = find(next);
    if (!nt) break;
    sid = next;
    t = nt;
  }
  return { sid: sid, transcript: t };
}

function fail(code) {
  process.stdout.write('rexc-pane-fail:' + code + '\n');
  // The Unix reader waits for the engine to close the block instead of exiting.
  setInterval(() => {}, 1 << 30);
  return null;
}

// ---- the session's sub-agents ----

// Where the session keeps its sub-agent transcripts, or null for a sub-agent reader.
function agentsDirOf(file) {
  const base = path.basename(file);
  if (base.startsWith('agent-') && path.basename(path.dirname(file)) === 'subagents') return null;
  return path.join(path.dirname(file), base.slice(0, -6), 'subagents');
}

// The session's sub-agents, oldest first, from their meta files.
function scanAgents(dir) {
  const out = [];
  if (!dir) return out;
  let names;
  try {
    names = fs.readdirSync(dir).sort();
  } catch (e) {
    return out;
  }
  for (const name of names) {
    if (!name.startsWith('agent-') || !name.endsWith('.meta.json')) continue;
    try {
      const meta = JSON.parse(fs.readFileSync(path.join(dir, name), 'utf8'));
      out.push({
        id: name.slice(6, -10),
        description: String(meta.description || ''),
        agentType: String(meta.agentType || ''),
        finished: !!meta.finished,
      });
    } catch (e) {
      // A meta file mid-write reads on the next beat.
    }
  }
  return out;
}

// ---- modes ----

function readFrom(file, start) {
  const fd = fs.openSync(file, 'r');
  const chunk = 65536;
  let offset = start;
  return {
    next() {
      const buf = Buffer.alloc(chunk);
      const n = fs.readSync(fd, buf, 0, chunk, offset);
      if (n <= 0) return null;
      offset += n;
      return { buf: buf.subarray(0, n), at: offset - n };
    },
    pos() {
      return offset;
    },
    close() {
      fs.closeSync(fd);
    },
  };
}

function tail(file, limit) {
  let size;
  try {
    size = fs.statSync(file).size;
  } catch (e) {
    return;
  }
  let start = Math.max(0, size - limit);
  let reader = readFrom(file, start);
  let buf = Buffer.alloc(0);
  let base = start;
  if (start > 0) {
    // Drop the partial line the window starts in.
    const piece = reader.next();
    if (piece) {
      buf = piece.buf;
      base = piece.at;
      const nl = buf.indexOf(10);
      if (nl >= 0) {
        buf = buf.subarray(nl + 1);
        base += nl + 1;
      } else {
        buf = Buffer.alloc(0);
        base = piece.at;
      }
    }
  }
  windowStart = base + 0;
  // A reconnect replays the newest window, but the paging cursor must stay where the last page
  // stopped: rewriting it here reset it to this window's start, and every "older" page then
  // overlapped what the client already showed, so the history stopped loading. A cursor past
  // the file (a continued transcript) is stale and gives way to the fresh window.
  const prevCursor = readOffset();
  let lastPos = base;
  const agentDir = agentsDirOf(file);
  let seenAgents = null;
  let agentBeat = 0;
  const pump = () => {
    for (;;) {
      // Process every complete line in the buffer.
      let nl = buf.indexOf(10);
      while (nl >= 0) {
        const line = buf.subarray(0, nl);
        position = base;
        try {
          emit(line);
        } catch (e) {
          // One malformed record must not end the replay.
        }
        buf = buf.subarray(nl + 1);
        base += nl + 1;
        lastPos = base;
        nl = buf.indexOf(10);
      }
      const piece = reader.next();
      if (!piece) break;
      buf = Buffer.concat([buf, piece.buf]);
    }
    if (!ready) {
      if (trimmed) {
        while (held.length >= REPLAY_ITEMS) {
          const gone = held.shift();
          windowStart = gone[3];
        }
        out(trimmedNote());
      }
      for (const entry of held) out(entry[0]);
      held = [];
      // Keep the older of the two: a valid previous cursor is where the client's oldest
      // message sits, and the pages must continue from there, not from the newer window this
      // replay trimmed to.
      let sizeNow = 0;
      try {
        sizeNow = fs.statSync(file).size;
      } catch (e) {
        sizeNow = 0;
      }
      let offset = windowStart;
      if (prevCursor > 0 && prevCursor <= sizeNow && prevCursor < offset) offset = prevCursor;
      writeOffset(offset);
      out(Buffer.from('rexc-pane-ready\n', 'utf8'));
      if (windowStart <= 0) out(Buffer.from('rexc-old-none\n', 'utf8'));
      ready = true;
    }
    // Live tail: the file may still be growing.
    setTimeout(() => {
      // The session's sub-agents, once a second: a started or finished one is what the
      // timeline's agent section follows.
      const nowMs = Date.now();
      if (agentDir && nowMs - agentBeat > 1000) {
        agentBeat = nowMs;
        const found = scanAgents(agentDir);
        const encoded = JSON.stringify(found);
        if (encoded !== seenAgents) {
          seenAgents = encoded;
          out(Buffer.from('rexc-agents:' + encoded + '\n', 'utf8'));
        }
      }
      let now;
      try {
        now = fs.statSync(file).size;
      } catch (e) {
        now = lastPos;
      }
      if (now < reader.pos()) {
        // The transcript was replaced (compaction): start over from its beginning.
        reader.close();
        reader = readFrom(file, 0);
        buf = Buffer.alloc(0);
        base = 0;
      }
      pump();
    }, 200);
  };
  pump();
}

function older(file, lines) {
  ready = true;
  const start = readOffset();
  if (start <= 0) {
    out(Buffer.from('rexc-old-empty\n', 'utf8'));
    return;
  }
  lines = Math.max(1, parseInt(lines, 10) || 1);
  const fd = fs.openSync(file, 'r');
  let pos = start;
  let buf = Buffer.alloc(0);
  const countNewlines = (b) => {
    let n = 0;
    for (let i = 0; i < b.length; i++) if (b[i] === 10) n++;
    return n;
  };
  while (pos > 0 && countNewlines(buf) <= lines) {
    const step = Math.min(65536, pos);
    pos -= step;
    const part = Buffer.alloc(step);
    fs.readSync(fd, part, 0, step, pos);
    buf = Buffer.concat([part, buf]);
  }
  let parts = buf.toString('utf8').split('\n');
  if (parts.length && parts[parts.length - 1] === '') parts.pop();
  if (pos > 0 && parts.length) parts.shift();
  const take = parts.slice(-lines);
  let begin = start - take.reduce((sum, part) => sum + Buffer.byteLength(part, 'utf8') + 1, 0);
  if (begin < 0) begin = 0;
  let wrote = 0;
  let at = begin;
  while (at < start) {
    const remaining = start - at;
    const chunk = Buffer.alloc(Math.min(65536, remaining));
    const n = fs.readSync(fd, chunk, 0, chunk.length, at);
    if (n <= 0) break;
    at += n;
    let data = chunk.subarray(0, n);
    let nl = data.indexOf(10);
    while (nl >= 0) {
      position = at - n;
      try {
        emit(data.subarray(0, nl));
      } catch (e) {
        // Skip the record.
      }
      wrote += nl + 1;
      data = data.subarray(nl + 1);
      nl = data.indexOf(10);
    }
    if (data.length) {
      // Partial line: carry it to the next read by seeking back.
      at -= data.length;
    }
  }
  fs.closeSync(fd);
  writeOffset(begin);
  if (begin <= 0 || wrote === 0) out(Buffer.from('rexc-old-empty\n', 'utf8'));
}

function peek(file) {
  let size;
  try {
    size = fs.statSync(file).size;
  } catch (e) {
    return;
  }
  const start = Math.max(0, size - PEEK_SCAN_BYTES);
  const fd = fs.openSync(file, 'r');
  const buf = Buffer.alloc(size - start);
  fs.readSync(fd, buf, 0, buf.length, start);
  fs.closeSync(fd);
  let raw = buf;
  if (start > 0) {
    const nl = raw.indexOf(10);
    raw = nl >= 0 ? raw.subarray(nl + 1) : Buffer.alloc(0);
  }
  dry = true;
  try {
    for (const line of raw.toString('utf8').split('\n')) {
      try {
        emit(Buffer.from(line, 'utf8'));
      } catch (e) {
        // Skip.
      }
    }
  } finally {
    dry = false;
  }
  let rows = peekRows;
  peekRows = [];
  if (!rows.length) return;
  let begin = 0;
  for (let index = rows.length - 1; index >= 0; index--) {
    if (rows[index][0]) {
      begin = index;
      break;
    }
  }
  let height = rows.slice(begin).reduce((sum, row) => sum + row[2], 0);
  while (begin > 0 && height < PEEK_SCREEN_ROWS) {
    begin--;
    height += rows[begin][2];
  }
  rows = rows.slice(begin);
  if (rows.length > PEEK_LINES_MAX) rows = rows.slice(-PEEK_LINES_MAX);
  let total = 0;
  let keep = 0;
  for (let index = rows.length - 1; index >= 0; index--) {
    total += rows[index][1].length;
    if (total > PEEK_SEND_BYTES && keep > 0) break;
    keep++;
  }
  rows = rows.slice(-keep);
  const budget = { left: PEEK_PICTURE_BYTES };
  const payload = new Array(rows.length);
  for (let index = rows.length - 1; index >= 0; index--) {
    payload[index] = stripPictureBytes(rows[index][1], budget);
  }
  for (const data of payload) out(data);
}

// ---- main ----

function main() {
  const found = sessionTranscript();
  if (!found) return;
  process.stdout.write('\x1b[?1049h');
  process.stdout.write('rexc-pane-compact\n');
  process.stdout.write('rexc-pane:' + found.sid + '\n');
  let pending = '';
  process.stdin.on('data', (chunk) => {
    pending += chunk.toString('utf8');
    let nl = pending.indexOf('\n');
    while (nl >= 0) {
      const cmd = pending.slice(0, nl).replace(/\r$/, '');
      pending = pending.slice(nl + 1);
      if (cmd.startsWith('rexc-go')) {
        process.stdout.write('rexc-peek\n');
        try {
          peek(found.transcript);
        } catch (e) {
          // A peek that fails still leaves the tail to fill the page.
        }
        process.stdout.write('rexc-peek-done\n');
        try {
          tail(found.transcript, replayBytes);
        } catch (e) {
          process.stdout.write('rexc-pane-fail:tail\n');
        }
      } else if (cmd.startsWith('rexc-more')) {
        const n = cmd.slice('rexc-more'.length).trim();
        process.stdout.write('rexc-old\n');
        try {
          older(found.transcript, n);
        } catch (e) {
          out(Buffer.from('rexc-old-empty\n', 'utf8'));
        }
        process.stdout.write('rexc-old-done\n');
      }
      nl = pending.indexOf('\n');
    }
  });
  process.stdin.on('end', () => {
    // The engine closed the reader; the tail loop may still be polling, so end plainly.
    process.exit(0);
  });
}

main();
