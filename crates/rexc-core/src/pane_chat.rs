//! Pane chats: an agent that already runs in a pane on the desktop, read as a conversation.
//!
//! Claude Code keeps every session twice on disk: `~/.claude/sessions/<pid>.json` names the
//! session a running process works on, and `~/.claude/projects/<project>/<sessionId>.jsonl`
//! is the transcript itself, one JSON record per line. This module reads that transcript
//! without touching the pane: a detached block runs a small shell script that finds the file
//! and `tail`s it, and the phone reads the block's terminal stream and of course never writes
//! to it. Messages typed on the phone go to the pane itself with `terminal.write`, exactly as
//! if they were typed on the desktop.
//!
//! The script prints a `rexc-pane:` line once it has found the transcript, and then waits for
//! a `rexc-go` line before it tails anything. The client connects its data stream first and
//! sends `rexc-go` after the stream is up, so no output is produced before anyone listens;
//! a reconnect sends `rexc-go` again, which restarts the tail from the end of the file. Ids
//! come from the transcript's own record uuids, so a replay updates items instead of
//! duplicating them.

use std::collections::HashSet;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use parking_lot::Mutex;
use rexc_client::{Control, DataEvent, DataStream};
use rexc_proto::chat::Lines;
use rexc_proto::SHELL_FLAVOR;
use serde::Deserialize;
use serde_json::{Value, json};
use tokio::sync::mpsc;

use crate::chat::{ChatImage, ChatItem, ChatPhase, ChatState};
use rexc_term::{Rgb, Theme};
use crate::host::HostHandle;
use crate::notify::Notifier;
use crate::{Alert, AlertKind, EngineError, Event, Result, reply_data, wait_for_control};

/// How long opening a pane chat waits for the host's control connection.
const OPEN_TIMEOUT: Duration = Duration::from_secs(20);
/// How long a conversation left while a turn was still running keeps its reader up, so the
/// turn's end can still reach the phone as a notification, even though the screen is gone.
const WATCH_TIMEOUT: Duration = Duration::from_secs(30 * 60);
/// What the reader prints while a compacting reader's first replay is on its way: a note with
/// the number of messages held for the one-batch apply, so a slow link is not a blank screen.
const LOADING_ID: &str = "rexc-replay-loading:0";
/// The reader's marks around the newest stretch it writes before its first pass: the last
/// screen arrives first, and everything after it fills in above instead of waiting for the page.
const PEEK: &str = "rexc-peek";
const PEEK_DONE: &str = "rexc-peek-done";
/// How long the server may take to start the reader script and print its header.
const HEADER_TIMEOUT: Duration = Duration::from_secs(10);
/// How often a chat that lost its stream looks for the host's control connection.
const RETRY: Duration = Duration::from_millis(500);
const POLL_EVERY: Duration = Duration::from_millis(100);
/// The newest bytes of the transcript the reader reads before filtering. A long conversation is
/// cut at the front rather than read whole; the filter then drops everything the chat does not
/// show (tool results, thinking, tool inputs), so the streamed text stays near the conversation's
/// own size even when the transcript is tens of megabytes of process.
const REPLAY_BYTES: u64 = 256_000_000;

/// How many items a pane chat's timeline keeps. The reader replays 2000 at first and pages can
/// add more, so this is only a runaway guard: it must stay far above what anyone reads.
const PANE_MAX_ITEMS: usize = 20_000;
/// The most of one item's text (or tool arguments) the timeline carries.
const MAX_TEXT: usize = 4000;

const OK: &str = "rexc-pane:";
const FAIL: &str = "rexc-pane-fail:";
/// The header line a reader prints when its transcript will be compacted on the host, which is
/// also the reader that announces the end of its first replay with [`READY`].
const COMPACT: &str = "rexc-pane-compact";
/// The line the compacting reader prints once it has read the existing transcript through: what
/// came before is the whole conversation as of now, and the lines after it are live tail.
const READY: &str = "rexc-pane-ready";

/// The line the reader prints when a stream starts, carrying the theme it read off the host's
/// desktop app: the colors the desktop is wearing right now.
const THEME: &str = "rexc-pane-theme:";

/// The line the reader prints when the session's sub-agents change, carrying them as a JSON
/// array ({id, description, agentType, finished}). The timeline lists the running ones at its
/// end; a tap opens the sub-agent's transcript through its own reader (`rexc-agent` mode).
const AGENTS: &str = "rexc-agents:";

/// The reader's marks around a page of earlier messages, and its word when there are none.
const OLD: &str = "rexc-old";
const OLD_DONE: &str = "rexc-old-done";
const OLD_EMPTY: &str = "rexc-old-empty";
/// The reader had the whole transcript in its first window: nothing earlier exists.
const OLD_NONE: &str = "rexc-old-none";
/// An item the timeline hides that only says the beginning of the transcript was reached.
const HISTORY_END_ID: &str = "rexc-history-end:0";

/// One "earlier messages" page walks this many transcript lines: a screen or two once tool
/// calls fold into their summary rows, as herdr-chat pages. The timeline shows the stretch
/// it has not loaded until the beginning is reached.
const OLDER_PAGE_LINES: usize = 200;
/// How many pages that found nothing new are walked in a row. A thread resumed from the
/// phone's cache anchors at the first window's start, so the first pages back are the cached
/// window itself; stopping at the first of those leaves the reader at the top with nothing.
const OLDER_EMPTY_PAGES: usize = 6;
const TRIM_NOTE_ID: &str = "rexc-replay-trim:0";
const HISTORY_START: &str = "Beginning of the conversation.";
const GO: &str = "rexc-go\n";

/// The reader script. `$1` is the pane's foreground pid and `$2` how many bytes of the
/// transcript to read before filtering. It stays quiet until the client says `rexc-go`; a second
/// `rexc-go` (after a reconnect) restarts the read from the end of the file, which the client
/// folds into the items it already has by id.
///
/// The transcript is compacted on the host before it reaches the terminal: only the records the
/// chat shows are kept, and inside them only text (and a user's images). A transcript that is
/// mostly tool output and thinking is tens of megabytes; sent whole, a phone's 4 MB tail held
/// only the last two or three messages. `python3` does the JSON work when the host has it; a
/// grep fallback keeps the conversation records but cannot trim inside them.
///
/// The alternate screen (`?1049h`) matters: the reader writes the transcript to the pane, and
/// without it every reconnect would carry the terminal's whole scrollback as a snapshot.
/// It also keeps the server from holding megabytes of output nobody reads.
const READER: &str = r#"h=$HOME
# Two modes share this script. `rexc-pane <pid> <bytes>` follows a pane's session, found through
# the pid's sessions record; `rexc-agent <session-id> <bytes> <agent-id>` follows one sub-agent
# the session spawned, found in the session's subagents directory. Both speak the same marks.
if [ "$0" = rexc-agent ]; then
  sid=$1
else
  j=$h/.claude/sessions/$1.json
  if [ ! -r "$j" ]; then printf 'rexc-pane-fail:no-session\r\n'; exec sleep 300; fi
  sid=$(sed -n 's/.*"sessionId":"\([^"]*\)".*/\1/p' "$j")
  if [ -z "$sid" ]; then printf 'rexc-pane-fail:no-session-id\r\n'; exec sleep 300; fi
fi
t=
for f in "$h"/.claude/projects/*/"$sid".jsonl; do
  [ -f "$f" ] || continue
  if [ -z "$t" ] || [ "$f" -nt "$t" ]; then t=$f; fi
done
if [ -z "$t" ]; then printf 'rexc-pane-fail:no-transcript\r\n'; exec sleep 300; fi
if [ "$0" != rexc-agent ]; then
# A session can continue in a new one (a parked job, or a long conversation moved on): its
# transcript ends with a "continued-in" record and the new session's transcript carries the
# whole history over. Following the chain keeps the conversation whole past that point; the
# sessions record still names the original id, so this is the only place that sees it.
n=0
while [ "$n" -lt 8 ]; do
  nx=$(tail -c 20000 "$t" | LC_ALL=C grep -ao '"continuedInSessionId":"[^"]*"' | tail -1 | LC_ALL=C sed 's/.*continuedInSessionId":"//; s/"$//')
  [ -z "$nx" ] && break
  nt=
  for f in "$h"/.claude/projects/*/"$nx".jsonl; do
    [ -f "$f" ] || continue
    if [ -z "$nt" ] || [ "$f" -nt "$nt" ]; then nt=$f; fi
  done
  [ -z "$nt" ] && break
  sid=$nx; t=$nt; n=$((n+1))
done
else
  # A sub-agent's transcript sits in its session's subagents directory; a spawn too fresh to
  # have one is not readable yet.
  t=$(dirname "$t")/"$sid"/subagents/"agent-$3".jsonl
  if [ ! -r "$t" ]; then printf 'rexc-pane-fail:no-transcript\r\n'; exec sleep 300; fi
fi
compact() {
python3 - "$1" "$2" "$3" "$4" "$5" <<'PY'
import json, os, re, sys, time
from collections import deque

# A sub-agent reader (label `rexc-agent`) keeps the sidechain records it follows; everywhere
# else they are the nested transcripts the main timeline must not repeat.
AGENT = len(sys.argv) > 5 and sys.argv[5] == 'rexc-agent'

FIELDS = ('type', 'uuid', 'timestamp', 'subtype', 'isSidechain', 'isMeta', 'isCompactSummary',
          'promptSource', 'origin', 'promptId')
QUEUE_FIELDS = ('type', 'operation', 'timestamp', 'content')
NOTICE_MAX = 4000
TAG = r'<%s>([\s\S]*?)</%s>'

def tag(text, name):
    if not isinstance(text, str):
        return None
    m = re.search(TAG % (name, name), text)
    return m.group(1).strip() if m else None

def content_text(value):
    """A record's content as text: a string, or the text blocks of a structured message."""
    if isinstance(value, str):
        return value
    if isinstance(value, list):
        parts = []
        for block in value:
            if isinstance(block, dict) and block.get('type') == 'text' and isinstance(block.get('text'), str):
                parts.append(block['text'])
        return '\n'.join(parts)
    return ''

def cap_text(value, limit=4000):
    if isinstance(value, str) and len(value) > limit:
        return value[:limit] + '…'
    return value

def cap_input(value, limit=20000):
    """A tool call's input, with oversized strings cut. The cap is generous because an edit's
    old and new text is what the phone draws as a diff; a whole-file Write past it loses only
    its tail, and the cut is marked."""
    if isinstance(value, str):
        return value[:limit] + ('…' if len(value) > limit else '')
    if isinstance(value, list):
        return [cap_input(item, limit) for item in value]
    if isinstance(value, dict):
        return {key: cap_input(item, limit) for key, item in value.items()}
    return value

def cap_result(value):
    """A tool result as text (or text and image blocks), cut to what the timeline carries.
    A picture a tool returned (Claude Code's Read of an image) rides whole: the phone draws
    it under the call."""
    if isinstance(value, str):
        return cap_text(value)
    if isinstance(value, list):
        out = []
        for block in value:
            if not isinstance(block, dict):
                continue
            if block.get('type') == 'text' and isinstance(block.get('text'), str):
                out.append({'type': 'text', 'text': cap_text(block['text'])})
            elif block.get('type') == 'image':
                source = block.get('source') or {}
                if source.get('type') == 'base64' and isinstance(source.get('data'), str):
                    out.append({'type': 'image', 'source': {
                        'type': 'base64',
                        'media_type': source.get('media_type') or 'image/png',
                        'data': source['data'],
                    }})
        return out
    return None

def line_at(path, needle):
    """The line number a piece of text starts at in the file as it is now. The phone cannot
    read the host's files, so the edit's own diff gets its line numbers here: the new text is
    in the file the edit wrote (or a later one), and its position is where the edit put it."""
    if not isinstance(path, str) or not path:
        return None
    try:
        with open(path, 'r', encoding='utf-8', errors='replace') as fh:
            data = fh.read()
    except OSError:
        return None
    index = data.find(needle) if isinstance(needle, str) and needle else 0
    if index < 0:
        return None
    return data.count('\n', 0, index) + 1

def stamp_lines(name, value):
    """An edit tool's input, taught where its lines start, so the phone can number a diff the
    way the desktop transcript does: 'Update(path)' over numbered -/+ lines."""
    key = name.lower()
    if key not in ('edit', 'write', 'multiedit', 'notebookedit'):
        return
    path = value.get('file_path') or value.get('notebook_path') or value.get('path')
    if key == 'write':
        value['startLine'] = 1
    elif key == 'multiedit':
        edits = value.get('edits')
        if isinstance(edits, list):
            for edit in edits:
                if isinstance(edit, dict):
                    start = line_at(path, edit.get('new_string'))
                    if start:
                        edit['startLine'] = start
    else:
        start = line_at(path, value.get('new_string'))
        if start:
            value['startLine'] = start

def notice(obj, text):
    """A background task's completion, trimmed to what a card shows."""
    status = tag(text, 'status')
    if status is None:
        return None
    result = tag(text, 'result')
    if result is not None and len(result) > NOTICE_MAX:
        result = result[:NOTICE_MAX] + '…'
    out = {k: obj[k] for k in ('uuid', 'timestamp') if k in obj}
    out.update({
        'type': 'task_notice',
        'toolUseId': tag(text, 'tool-use-id'),
        'taskId': tag(text, 'task-id'),
        'status': status,
        'summary': tag(text, 'summary'),
        'result': result,
    })
    return out

def image_bytes(value):
    """The bytes of the pictures a record carries: the replay budgets them apart from its
    words, because one screenshot is as heavy as a page of conversation."""
    if isinstance(value, dict):
        if value.get('type') == 'image' and isinstance(value.get('source'), dict):
            data = value['source'].get('data')
            return len(data) if isinstance(data, str) else 0
        return sum(image_bytes(item) for item in value.values())
    if isinstance(value, list):
        return sum(image_bytes(item) for item in value)
    return 0

def strip_pictures(entry):
    """A held record minus its pictures' bytes; the block stays, so the phone still shows that
    a picture was there. Returns the bytes taken out."""
    try:
        value = json.loads(entry[0])
    except Exception:
        return 0
    removed = [0]

    def walk(item):
        if isinstance(item, dict):
            if item.get('type') == 'image' and isinstance(item.get('source'), dict):
                data = item['source'].get('data')
                if isinstance(data, str):
                    removed[0] += len(data)
                    item['source']['data'] = ''
                return
            for child in item.values():
                walk(child)
        elif isinstance(item, list):
            for child in item:
                walk(child)

    walk(value)
    if not removed[0]:
        return 0
    entry[0] = (json.dumps(value, ensure_ascii=False, separators=(',', ':')) + '\n').encode('utf-8')
    entry[1] = len(entry[0])
    entry[2] = 0
    return removed[0]

def trimmed_note():
    """The one line saying why the conversation starts where it does."""
    text = 'Earlier messages are not loaded here: this pane keeps only the latest stretch.'
    out = {'type': 'system', 'subtype': 'local_command', 'uuid': 'rexc-replay-trim',
           'content': '<local-command-stdout>%s</local-command-stdout>' % text}
    return (json.dumps(out, ensure_ascii=False, separators=(',', ':')) + '\n').encode('utf-8')

# Set while the newest screen is being scanned: emit() maps records into this list instead
# of writing or holding them, so the peek can pick where to start before it sends anything.
DRY = [False]
peek_rows = []

def is_prompt(obj):
    """Whether a record is a person's prompt: it opens a turn. A tool result rides in a
    `user` record too and does not."""
    kind = obj.get('type')
    if kind == 'queue-operation':
        return obj.get('operation') == 'enqueue'
    if kind != 'user':
        return False
    content = (obj.get('message') or {}).get('content')
    if isinstance(content, str):
        return bool(content.strip())
    if isinstance(content, list):
        return any(isinstance(block, dict) and block.get('type') == 'text' and (block.get('text') or '').strip() for block in content)
    return False

def height_of(data):
    """Roughly how many rows a record takes on the phone: text wraps at about 30 characters
    a row, and a tool call or result folds into a row or two instead of its payload."""
    try:
        obj = json.loads(data)
    except Exception:
        return 1
    content = (obj.get('message') or {}).get('content')
    chars = 0
    tools = 0
    if isinstance(content, str):
        chars = len(content)
    elif isinstance(content, list):
        for block in content:
            if not isinstance(block, dict):
                continue
            if block.get('type') == 'text':
                chars += len(block.get('text') or '')
            elif block.get('type') == 'thinking':
                chars += (len(block.get('thinking') or '') + 1) // 2
            elif block.get('type') in ('tool_use', 'tool_result', 'image'):
                tools += 1
    if obj.get('type') in ('queue-operation', 'attachment', 'task_notice') or (obj.get('type') == 'system' and obj.get('subtype') == 'local_command'):
        return 2
    return max(1, (chars + 29) // 30) + (1 if tools else 0)

def strip_picture_bytes(data, budget):
    """Pictures past the peek's byte budget lose their data; the block stays, so the phone
    still shows where a picture was."""
    try:
        value = json.loads(data)
    except Exception:
        return data

    def walk(item):
        if isinstance(item, dict):
            if item.get('type') == 'image' and isinstance(item.get('source'), dict):
                body = item['source'].get('data')
                if isinstance(body, str) and body:
                    if budget[0] >= len(body):
                        budget[0] -= len(body)
                    else:
                        item['source']['data'] = ''
                        budget[0] = 0
                return
            for child in item.values():
                walk(child)
        elif isinstance(item, list):
            for child in item:
                walk(child)

    walk(value)
    return (json.dumps(value, ensure_ascii=False, separators=(',', ':')) + '\n').encode('utf-8')

def emit(raw):
    raw = raw.strip()
    if not raw:
        return
    try:
        obj = json.loads(raw.decode('utf-8', 'replace'))
    except Exception:
        return
    kind = obj.get('type')
    out = None
    if kind in ('user', 'assistant'):
        if obj.get('isSidechain') and not AGENT:
            return
        out = {k: obj[k] for k in FIELDS if k in obj}
        content = (obj.get('message') or {}).get('content')
        kept = None
        if isinstance(content, str):
            if content.strip():
                kept = content
        elif isinstance(content, list):
            blocks = []
            for block in content:
                if not isinstance(block, dict):
                    continue
                if block.get('type') == 'text' and isinstance(block.get('text'), str):
                    blocks.append({'type': 'text', 'text': block['text']})
                elif kind == 'assistant' and block.get('type') == 'thinking' and isinstance(block.get('thinking'), str):
                    blocks.append({'type': 'thinking', 'thinking': cap_text(block['thinking'])})
                elif kind == 'assistant' and block.get('type') == 'tool_use':
                    name = block.get('name')
                    capped = cap_input(block.get('input'))
                    # The dry scan only decides where the newest screen starts; the line
                    # numbers an edit's diff needs come with the full replay, not here.
                    if not DRY[0] and isinstance(name, str) and isinstance(capped, dict):
                        stamp_lines(name, capped)
                    blocks.append({'type': 'tool_use', 'id': block.get('id'), 'name': name, 'input': capped})
                elif kind == 'user' and block.get('type') == 'tool_result':
                    blocks.append({'type': 'tool_result', 'tool_use_id': block.get('tool_use_id'),
                                   'is_error': block.get('is_error'), 'content': cap_result(block.get('content'))})
                elif kind == 'user' and block.get('type') == 'image':
                    source = block.get('source') or {}
                    if source.get('type') == 'base64' and isinstance(source.get('data'), str):
                        blocks.append({'type': 'image', 'source': {
                            'type': 'base64',
                            'media_type': source.get('media_type') or 'image/png',
                            'data': source['data'],
                        }})
            if blocks:
                kept = blocks
        if kept is None:
            return
        out['message'] = {'content': kept}
        model = (obj.get('message') or {}).get('model')
        if kind == 'assistant' and isinstance(model, str) and model:
            out['message']['model'] = model
        if isinstance(obj.get('effort'), str) and obj['effort']:
            out['effort'] = obj['effort']
    elif kind == 'system':
        # The end of a turn (`turn_duration`) is the one mark that tells the phone the agent
        # stopped working, whatever the pane's program status says.
        if obj.get('subtype') == 'turn_duration':
            out = {k: obj[k] for k in ('type', 'uuid', 'timestamp', 'subtype') if k in obj}
        elif obj.get('subtype') == 'local_command':
            # A slash command's own output (`/model`, `/cd`, …): a note, not a message.
            content = content_text(obj.get('content'))
            if not content.strip():
                return
            out = {k: obj[k] for k in ('type', 'uuid', 'timestamp', 'subtype') if k in obj}
            out['content'] = content
        else:
            return
    elif kind == 'queue-operation':
        if obj.get('operation') != 'enqueue':
            return
        queued = content_text(obj.get('content')).lstrip()
        if queued.startswith('<task-notification'):
            out = notice(obj, queued)
            if out is None:
                return
        elif queued.startswith('<agent-message'):
            return
        else:
            out = {k: obj[k] for k in QUEUE_FIELDS if k in obj}
    elif kind == 'attachment':
        attachment = obj.get('attachment') or {}
        if attachment.get('type') != 'queued_command':
            return
        prompt = content_text(attachment.get('prompt'))
        if attachment.get('commandMode') == 'task-notification' or prompt.lstrip().startswith('<task-notification'):
            out = notice(obj, prompt)
            if out is None:
                return
        else:
            out = {k: obj[k] for k in ('type', 'uuid', 'timestamp') if k in obj}
            out['attachment'] = {k: attachment[k] for k in ('type', 'prompt', 'commandMode', 'origin') if k in attachment}
    else:
        return
    data = (json.dumps(out, ensure_ascii=False, separators=(',', ':')) + '\n').encode('utf-8')
    if DRY[0]:
        peek_rows.append((is_prompt(obj), data, height_of(data)))
        return
    if ready:
        sys.stdout.buffer.write(data)
        sys.stdout.buffer.flush()
        return
    # Replay is held until the ready marker; only the newest items are worth sending (the
    # engine's timeline keeps the same count). Words and pictures are budgeted apart: a
    # screenshot is as heavy as a page of conversation, and a few of them would otherwise
    # crowd out every message around them. Past the picture budget the oldest pictures lose
    # their bytes (the phone still shows where one was) before any message is dropped.
    picture = image_bytes(out)
    entry = [data, len(data) - picture, picture, position[0]]
    held.append(entry)
    held_text[0] += entry[1]
    held_pictures[0] += entry[2]
    while len(held) > REPLAY_ITEMS or (held_text[0] > REPLAY_KEPT_BYTES and len(held) > 1):
        gone = held.popleft()
        held_text[0] -= gone[1]
        held_pictures[0] -= gone[2]
        # The window now begins at the first kept record, so earlier pages walk back from there.
        window_start[0] = gone[3]
        trimmed[0] = True
    index = 0
    while held_pictures[0] > REPLAY_PICTURES_BYTES and len(held) > 1 and index < len(held):
        if held[index][2]:
            held_pictures[0] -= strip_pictures(held[index])
        index += 1

# The first window is counted in transcript lines, as herdr-chat opens a thread: 300 lines is
# a screen or two of conversation once tool calls fold, and reads the same on a fast or a slow
# link. Pictures are budgeted apart so a screenshot cannot crowd out the words around it.
REPLAY_ITEMS = 300
REPLAY_KEPT_BYTES = 2_000_000
REPLAY_PICTURES_BYTES = 3_000_000
held = deque()
held_text = [0]
held_pictures = [0]
trimmed = [False]
# Where the record being emitted starts in the file, and where the kept window begins.
position = [0]
window_start = [0]
ready = False

MODE = sys.argv[3] if len(sys.argv) > 3 else 'tail'
STATE = sys.argv[4] if len(sys.argv) > 4 else ''

def read_offset():
    try:
        return int(open(STATE).read().strip() or '0')
    except Exception:
        return 0

def write_offset(value):
    if not STATE:
        return
    try:
        with open(STATE, 'w') as fh:
            fh.write(str(value))
    except Exception:
        pass

def older(path, lines):
    """The stretch of transcript just before the one the page opened with: a screen or two
    of conversation once tool calls fold, counted in whole records the way the window is.
    Each call moves the window back and leaves the new start in the state file, so pages
    come one after another."""
    global ready
    ready = True
    start = read_offset()
    if start <= 0:
        sys.stdout.write('rexc-old-empty\n')
        sys.stdout.flush()
        return
    lines = max(1, int(lines))
    f = open(path, 'rb')
    pos = start
    buf = b''
    # Walk back until the buffer holds more whole lines than the page needs.
    while pos > 0 and buf.count(b'\n') <= lines:
        step = min(65536, pos)
        pos -= step
        f.seek(pos)
        buf = f.read(step) + buf
    parts = buf.split(b'\n')
    if parts and parts[-1] == b'':
        parts.pop()
    # A partial line at the front (the walk stopped mid-line) is not a record.
    if pos > 0 and parts:
        parts.pop(0)
    take = parts[-lines:]
    begin = start - sum(len(part) + 1 for part in take)
    wrote = 0
    f.seek(begin)
    while f.tell() < start:
        line = f.readline()
        if not line:
            break
        wrote += len(line)
        try:
            emit(line)
        except Exception:
            pass
    f.close()
    write_offset(begin)
    if begin <= 0 or wrote == 0:
        sys.stdout.write('rexc-old-empty\n')
    sys.stdout.flush()

PEEK_SCAN_BYTES = 4_000_000
PEEK_SEND_BYTES = 256_000
PEEK_LINES_MAX = 400
# About a screen and a half of rendered rows on a phone; text wraps at ~30 characters and
# a tool call folds to a row, so this is conversation, not transcript, height.
PEEK_SCREEN_ROWS = 50
PEEK_PICTURE_BYTES = 300_000

def peek(path):
    """The conversation's newest stretch, written out at once: the whole last turn and at
    least a screen and a half after it, so the phone opens on a full screen instead of a
    blank page that fills only when the whole first page has crossed a slow link. Counted
    in rows the way the phone renders them, not bytes: a transcript line can be a picture."""
    f = open(path, 'rb')
    f.seek(0, 2)
    start = max(0, f.tell() - PEEK_SCAN_BYTES)
    f.seek(start)
    if start > 0:
        f.readline()
    raw = f.read()
    f.close()
    DRY[0] = True
    try:
        for line in raw.split(b'\n'):
            try:
                emit(line)
            except Exception:
                pass
    finally:
        DRY[0] = False
    rows = peek_rows[:]
    peek_rows.clear()
    if not rows:
        return
    # The last turn starts at the newest prompt; everything after it is that turn and comes
    # whole, however tall it is.
    begin = 0
    for index in range(len(rows) - 1, -1, -1):
        if rows[index][0]:
            begin = index
            break
    height = sum(row[2] for row in rows[begin:])
    while begin > 0 and height < PEEK_SCREEN_ROWS:
        begin -= 1
        height += rows[begin][2]
    rows = rows[begin:]
    if len(rows) > PEEK_LINES_MAX:
        rows = rows[-PEEK_LINES_MAX:]
    total = 0
    keep = 0
    for row in reversed(rows):
        total += len(row[1])
        if total > PEEK_SEND_BYTES and keep > 0:
            break
        keep += 1
    rows = rows[-keep:]
    budget = [PEEK_PICTURE_BYTES]
    payload = [None] * len(rows)
    for index in range(len(rows) - 1, -1, -1):
        payload[index] = strip_picture_bytes(rows[index][1], budget)
    for data in payload:
        sys.stdout.buffer.write(data)
    sys.stdout.buffer.flush()

def agents_dir_of(path):
    """Where the session keeps its sub-agent transcripts, or None for a sub-agent reader."""
    base = os.path.basename(path)
    if base.startswith('agent-') and os.path.basename(os.path.dirname(path)) == 'subagents':
        return None
    return os.path.join(os.path.dirname(path), base[:-6], 'subagents')

def scan_agents(directory):
    """The session's sub-agents, oldest first, from their meta files."""
    out = []
    if not directory:
        return out
    try:
        names = sorted(os.listdir(directory))
    except OSError:
        return out
    for name in names:
        if not (name.startswith('agent-') and name.endswith('.meta.json')):
            continue
        try:
            with open(os.path.join(directory, name), 'rb') as meta_file:
                meta = json.load(meta_file)
        except Exception:
            continue
        out.append({
            'id': name[6:-10],
            'description': str(meta.get('description') or ''),
            'agentType': str(meta.get('agentType') or ''),
            'finished': bool(meta.get('finished')),
        })
    return out

def tail(path, limit):
    global ready
    adir = agents_dir_of(path)
    agents = None
    beat = 0.0
    path = sys.argv[1]
    limit = int(sys.argv[2])
    f = open(path, 'rb')
    f.seek(0, os.SEEK_END)
    start = max(0, f.tell() - limit)
    f.seek(start)
    if start > 0:
        f.readline()
    window_start[0] = f.tell()
    # A reconnect replays the newest window, but the paging cursor must stay where the last
    # page stopped: rewriting it here reset it to this window's start, and every "older" page
    # then overlapped what the client already showed — six overlapping pages and the history
    # stopped loading. A cursor pointing past the file (a continued transcript, or a rewritten
    # one) is stale and gives way to the fresh window.
    prev = read_offset()
    buf = b''
    while True:
        chunk = f.read(65536)
        if chunk:
            buf += chunk
            while b'\n' in buf:
                line, buf = buf.split(b'\n', 1)
                position[0] = f.tell() - len(buf) - len(line) - 1
                try:
                    emit(line)
                except Exception:
                    # One malformed record must not end the whole replay before the ready line.
                    pass
        else:
            # The first pass through the existing transcript is done: everything before this line
            # is the conversation as of opening, everything after it is live tail. The engine holds
            # the lines until this marker so the phone gets the history in one batch instead of
            # jumping from oldest to newest.
            if not ready:
                if trimmed[0]:
                    # The note takes one of the timeline's slots: leave it room, or the engine's
                    # own trim would drop it as the oldest line the moment it arrives.
                    while len(held) >= REPLAY_ITEMS:
                        gone = held.popleft()
                        window_start[0] = gone[3]
                    sys.stdout.buffer.write(trimmed_note())
                sys.stdout.buffer.write(b''.join(entry[0] for entry in held))
                # Keep the older of the two: a valid previous cursor is where the client's
                # oldest message sits, and the pages must continue from there, not from the
                # newer window this replay trimmed to.
                try:
                    size_now = os.path.getsize(path)
                except OSError:
                    size_now = 0
                offset = window_start[0]
                if 0 < prev <= size_now and prev < offset:
                    offset = prev
                write_offset(offset)
                held.clear()
                sys.stdout.buffer.write(b'rexc-pane-ready\n')
                if window_start[0] <= 0:
                    # The whole file fitted in the first window: there is no earlier page.
                    sys.stdout.buffer.write(b'rexc-old-none\n')
                sys.stdout.buffer.flush()
                ready = True
            # The session's sub-agents, once a second: a started or finished one is what the
            # timeline's agent section follows. A sub-agent reader (path inside `subagents/`)
            # does not report them itself.
            now = time.time()
            if adir and now - beat > 1.0:
                beat = now
                found = scan_agents(adir)
                if found != agents:
                    agents = found
                    sys.stdout.buffer.write(b'rexc-agents:' + json.dumps(found, ensure_ascii=False, separators=(',', ':')).encode() + b'\n')
                    sys.stdout.buffer.flush()
            time.sleep(0.2)
            try:
                if os.path.getsize(path) < f.tell():
                    f.close()
                    f = open(path, 'rb')
                    buf = b''
            except OSError:
                pass

if MODE == 'older':
    older(sys.argv[1], int(sys.argv[2]))
elif MODE == 'peek':
    peek(sys.argv[1])
else:
    tail(sys.argv[1], int(sys.argv[2]))
PY
}
(sleep 3600; kill $$) </dev/null >/dev/null 2>&1 &
stty -echo 2>/dev/null
printf '\033[?1049h'
if command -v python3 >/dev/null 2>&1; then printf 'rexc-pane-compact\r\n'; fi
printf 'rexc-pane:%s\r\n' "$sid"
theme=
if command -v python3 >/dev/null 2>&1; then
  theme=$(python3 - <<'PYT' 2>/dev/null
import json, os, plistlib, subprocess, sys

def sh(*args):
    try:
        done = subprocess.run(args, capture_output=True, timeout=5)
        return done.returncode, done.stdout
    except Exception:
        return 1, b''

def rgb(color):
    def part(key):
        try:
            return max(0, min(255, int(round(float(color.get(key, 0)) * 255))))
        except Exception:
            return 0
    return '#%02x%02x%02x' % (part('red'), part('green'), part('blue'))

def themes_file():
    apps = ['/Applications/Rex.app', os.path.expanduser('~/Applications/Rex.app')]
    rc, found = sh('mdfind', "kMDItemCFBundleIdentifier == 'com.superlogical.rex'")
    if rc == 0:
        apps += [line for line in found.decode(errors='replace').splitlines() if line.endswith('.app')]
    for app in apps:
        path = os.path.join(app, 'Contents/Resources/SuperUI_SuperDesignTokens.bundle/Contents/Resources/themes.json')
        if os.path.isfile(path):
            return path
    return None

def builtin(theme_id):
    path = themes_file()
    if not path:
        return None
    try:
        themes = json.load(open(path))
    except Exception:
        return None
    for theme in themes:
        if not isinstance(theme, dict) or theme.get('id') != theme_id:
            continue
        palette = theme.get('semantic') or {}
        ansi = [palette.get('terminalAnsi%d' % i) for i in range(16)]
        if not isinstance(palette.get('terminalBackground'), dict) or not all(isinstance(c, dict) for c in ansi):
            return None
        return {
            'name': theme.get('name') or 'Desktop',
            'background': rgb(palette['terminalBackground']),
            'foreground': rgb(palette.get('terminalForeground') or palette['terminalBackground']),
            'palette': [rgb(c) for c in ansi],
        }
    return None

def custom(prefs, theme_id):
    raw = prefs.get('Workspace.customThemes')
    if not raw:
        return None
    try:
        themes = json.loads(raw if isinstance(raw, (bytes, bytearray)) else str(raw).encode())
    except Exception:
        return None
    for theme in themes:
        if not isinstance(theme, dict) or theme.get('id') != theme_id:
            continue
        palette = theme.get('palette') or {}
        ansi = palette.get('ansi') or []
        if not isinstance(palette.get('background'), dict) or len(ansi) < 16:
            return None
        return {
            'name': theme.get('name') or 'Desktop',
            'background': rgb(palette['background']),
            'foreground': rgb(palette.get('foreground') or palette['background']),
            'palette': [rgb(c) for c in ansi[:16]],
        }
    return None

def main():
    if sys.platform != 'darwin':
        return None
    rc, out = sh('defaults', 'export', 'com.superlogical.rex', '-')
    if rc != 0 or not out:
        return None
    try:
        prefs = plistlib.loads(out)
    except Exception:
        return None
    rc, style = sh('defaults', 'read', '-g', 'AppleInterfaceStyle')
    dark = rc == 0 and b'Dark' in style
    theme_id = prefs.get('Workspace.darkThemeID' if dark else 'Workspace.lightThemeID')
    if not isinstance(theme_id, str) or not theme_id:
        return None
    # The workspace theme is what the desktop window wears, so it is what the phone should wear:
    # it is read first even when Rex leaves its terminals on their own colors, because the window
    # around them still shows this theme. The fixed palette below is only the last resort for a
    # theme the prefs name but neither table describes.
    theme = custom(prefs, theme_id) or builtin(theme_id)
    if not theme and not prefs.get('Workspace.terminalUseThemePalette'):
        return {
            'v': 1,
            'name': 'Desktop default',
            'background': '#1e1e28',
            'foreground': '#dcdfe4',
            'palette': [
                '#3b4048', '#e06c75', '#98c379', '#e5c07b',
                '#61afef', '#c678dd', '#56b6c2', '#dcdfe4',
                '#5c6370', '#e06c75', '#98c379', '#e5c07b',
                '#61afef', '#c678dd', '#56b6c2', '#ffffff',
            ],
        }
    if not theme:
        return None
    theme['v'] = 1
    return theme

found = main()
if found:
    sys.stdout.write(json.dumps(found, ensure_ascii=False, separators=(',', ':')))
PYT
)
fi
tp=
state=$h/.claude/sessions/$1.rexc-page
if [ "$0" = rexc-agent ]; then state=$state-$3; fi
while IFS= read -r cmd; do
  case "$cmd" in
    rexc-go*)
      if [ -n "$theme" ]; then
        printf 'rexc-pane-theme:%s\r\n' "$theme"
        printf '\033[1A\033[2K\r'
      fi
      if [ -n "$tp" ]; then kill "$tp" 2>/dev/null; fi
      if command -v python3 >/dev/null 2>&1; then
        # The newest screen first: it crosses the link in one piece and the timeline has
        # something to show while the page behind it is still being read on the host.
        printf 'rexc-peek\r\n'
        compact "$t" "$2" "peek" "$state" "$0"
        printf 'rexc-peek-done\r\n'
        compact "$t" "$2" "tail" "$state" "$0" & tp=$!
      else
        tail -c "$2" -F "$t" | grep --line-buffered -E '"type":"(user|assistant|system|queue-operation|attachment)"' | grep --line-buffered -v '"type":"tool_result"' & tp=$!
      fi
      ;;
    rexc-more*)
      # Earlier messages: the stretch before the window the page opened with, in the line
      # count the client names (`rexc-more 200`).
      printf 'rexc-old\r\n'
      if command -v python3 >/dev/null 2>&1; then
        compact "$t" "${cmd#rexc-more }" "older" "$state" "$0"
      else
        printf 'rexc-old-empty\r\n'
      fi
      printf 'rexc-old-done\r\n'
      ;;
    rexc-stop*) break ;;
  esac
done
if [ -n "$tp" ]; then kill "$tp" 2>/dev/null; fi
"#;

#[derive(Debug, Default)]
struct Inner {
    items: Vec<ChatItem>,
    state: ChatState,
    /// The first replay has been applied (or the reader never buffers): until then an older
    /// page has no place to go, and asking for one would read from a window the reader has
    /// not settled yet.
    loaded: bool,
    /// Pages walked in a row that brought nothing new (the reader's window overlapped what
    /// is shown); bounded by [OLDER_EMPTY_PAGES], reset by a page that brings something.
    empty_pages: usize,
}

pub struct PaneChat {
    pub id: String,
    pub host: Arc<HostHandle>,
    /// The Rex session holding the pane.
    pub session_id: String,
    /// The pane being read, and the detached block that reads it.
    pub block_id: String,
    /// The sub-agent this chat follows, when it is one: the id its transcript is filed under.
    pub agent: Option<String>,
    pub reader_block_id: String,
    /// Whether the reader compacts on the host and marks the end of its first replay; only then
    /// does the engine hold the replay back to apply it in one batch.
    compact: bool,
    inner: Mutex<Inner>,
    /// Closing the chat asks the stream task to stop.
    stop: mpsc::UnboundedSender<()>,
    notifier: Notifier,
    /// Whether a screen has this conversation open. A turn that ends while nobody watches it
    /// is what the phone's "finished" notification is for.
    viewing: AtomicBool,
    /// Whether the keep-watching timeout for a turn left running is already scheduled.
    watching: AtomicBool,
}

impl PaneChat {
    #[allow(clippy::too_many_arguments)]
    pub(crate) fn spawn(id: String, host: Arc<HostHandle>, session_id: &str, block_id: &str, agent: Option<&str>, reader_block_id: &str, cwd: &str, compact: bool, ticket: String, ws: rexc_client::endpoint::Ws, notifier: Notifier, handle: &tokio::runtime::Handle) -> Arc<Self> {
        let (stop, stopped) = mpsc::unbounded_channel();
        let chat = Arc::new(Self {
            id,
            host,
            session_id: session_id.to_string(),
            block_id: block_id.to_string(),
            agent: agent.map(str::to_string),
            reader_block_id: reader_block_id.to_string(),
            compact,
            inner: Mutex::new(Inner { state: ChatState { cwd: cwd.to_string(), ..Default::default() }, ..Default::default() }),
            stop,
            notifier,
            viewing: AtomicBool::new(true),
            watching: AtomicBool::new(false),
        });
        handle.spawn(run(chat.clone(), ticket, Some(ws), stopped));
        chat
    }

    pub fn items(&self) -> Vec<ChatItem> {
        self.inner.lock().items.clone()
    }

    /// The chat's state as last reported. The event stream carries state only when it changes,
    /// so a reader that attached after the change (or never saw one) reads it once here.
    pub fn state(&self) -> ChatState {
        self.inner.lock().state.clone()
    }

    /// Whether the reader is gone, so nothing more will come from this chat.
    pub fn ended(&self) -> bool {
        self.inner.lock().state.phase == ChatPhase::Exited
    }

    /// Stop reading the stream. The reader block itself is the caller's to close. The chat is
    /// over either way: a screen that comes back must open a fresh reader instead of reusing
    /// this one. The keep-watching timeout closes a reader exactly this way, and a chat still
    /// marked open would be reused with nothing feeding it — a timeline frozen where it was.
    pub fn close(&self) {
        let _ = self.stop.send(());
        finish(self);
    }

    /// A screen opened (or closed on) this conversation. A turn ending while nobody watches
    /// it is announced; one ending under someone's eyes is not.
    pub fn set_viewing(&self, viewing: bool) {
        self.viewing.store(viewing, Ordering::Relaxed);
        if viewing {
            self.watching.store(false, Ordering::Relaxed);
        }
    }

    /// Whether a turn is in flight: conversation after the last turn end. Only such a
    /// conversation is worth keeping a reader up for once its screen is gone. With no
    /// conversation in yet (a replay still on its way), the pane's own program status is the
    /// word: the desktop's answer to "is it working".
    pub fn turn_open(&self) -> bool {
        {
            let inner = self.inner.lock();
            for item in inner.items.iter().rev() {
                match item.kind.as_str() {
                    "turn_end" => return false,
                    "user" | "assistant" | "thinking" | "tool" | "result" | "shellout" => return true,
                    _ => {}
                }
            }
        }
        let st = self.host.state.lock();
        st.block(&self.session_id, &self.block_id).and_then(|b| b.program_state()) == Some(crate::ProgramState::Working)
    }

    /// Keep reading after the screen is gone, until the running turn ends (and tells the
    /// phone) or the watch runs out. One watch at a time; a reopen clears it.
    pub fn start_watch(self: &Arc<Self>, handle: &tokio::runtime::Handle) {
        if self.watching.swap(true, Ordering::Relaxed) {
            return;
        }
        let chat = self.clone();
        handle.spawn(async move {
            tokio::time::sleep(WATCH_TIMEOUT).await;
            if chat.viewing.load(Ordering::Relaxed) {
                // Looked at again: the screen owns the reader; a later leave may arm a new watch.
                chat.watching.store(false, Ordering::Relaxed);
                return;
            }
            chat.close();
            if let Some(control) = chat.host.control() {
                let _ = control.call("block.close", json!({"session_id": chat.session_id, "block_id": chat.reader_block_id})).await;
            }
        });
    }

    /// Ask the reader for the stretch of transcript just before what the page has. The reader
    /// answers with a marked older page on the stream; the engine prepends it. False when the
    /// first page has not landed yet: the reader is still making its first pass, and a page
    /// would come out of a window it has not written.
    pub(crate) async fn more(&self) -> Result<bool> {
        if !self.inner.lock().loaded {
            return Ok(false);
        }
        let control = self.host.control().ok_or(EngineError::Offline)?;
        let data = format!("rexc-more {OLDER_PAGE_LINES}\n");
        control.call_block(&self.session_id, &self.reader_block_id, "write", json!({ "data": data })).await?;
        Ok(true)
    }

    fn emit(&self, upsert: Vec<ChatItem>, remove: Vec<String>, state: Option<ChatState>) {
        if upsert.is_empty() && remove.is_empty() && state.is_none() {
            return;
        }
        self.notifier.emit(Event::PaneChat { pane_chat_id: self.id.clone(), upsert, remove, state });
    }

    fn emit_state(&self) {
        let state = self.inner.lock().state.clone();
        self.emit(Vec::new(), Vec::new(), Some(state));
    }

    /// The session's sub-agents as the reader last listed them. A change re-sends the state,
    /// which is how the timeline's agent section learns one started or came back finished.
    fn set_agents(&self, json: &str) {
        let Ok(list) = serde_json::from_str::<Vec<serde_json::Value>>(json) else { return };
        let agents: Vec<crate::AgentInfo> = list
            .iter()
            .map(|v| crate::AgentInfo {
                id: v["id"].as_str().unwrap_or_default().to_string(),
                description: v["description"].as_str().unwrap_or_default().to_string(),
                agent_type: v["agentType"].as_str().unwrap_or_default().to_string(),
                finished: v["finished"].as_bool().unwrap_or(false),
            })
            .collect();
        let changed = {
            let mut inner = self.inner.lock();
            if inner.state.agents == agents {
                false
            } else {
                inner.state.agents = agents;
                true
            }
        };
        if changed {
            self.emit_state();
        }
    }

    /// Takes the model and effort an assistant turn reported, and tells the UI when either
    /// changed: the header shows what the agent is running at, not what it started at.
    fn note_meta(&self, model: Option<String>, effort: Option<String>) {
        let changed = {
            let mut inner = self.inner.lock();
            let mut changed = false;
            if let Some(model) = model.filter(|m| !m.is_empty())
                && inner.state.model.as_deref() != Some(model.as_str())
            {
                inner.state.model = Some(model);
                changed = true;
            }
            if let Some(effort) = effort.filter(|e| !e.is_empty())
                && inner.state.effort.as_deref() != Some(effort.as_str())
            {
                inner.state.effort = Some(effort);
                changed = true;
            }
            changed
        };
        if changed {
            self.emit_state();
        }
    }

    /// Prepends a page of earlier messages, before everything the timeline has. Items already
    /// known (the pages overlap by a record or two) stay where they are, and the "earlier
    /// messages are not loaded" note goes away: the list no longer begins in the middle.
    /// False when the page held nothing new.
    fn apply_older(&self, items: Vec<ChatItem>) -> bool {
        let (upsert, remove) = {
            let mut inner = self.inner.lock();
            let mut fresh = Vec::with_capacity(items.len());
            for item in items {
                if !inner.items.iter().any(|old| old.id == item.id) {
                    fresh.push(item);
                }
            }
            if fresh.is_empty() {
                return false;
            }
            inner.empty_pages = 0;
            inner.items.retain(|old| old.id != TRIM_NOTE_ID);
            let upsert = fresh.clone();
            inner.items.splice(0..0, fresh);
            (upsert, vec![TRIM_NOTE_ID.to_string()])
        };
        self.emit(upsert, remove, None);
        true
    }

    /// The page brought nothing new: the reader's window still overlapped what is shown, and
    /// the next one may reach the rest (the first pages after a cached open are that overlap).
    /// True while another page is worth asking for.
    fn next_after_empty(&self) -> bool {
        let mut inner = self.inner.lock();
        if inner.empty_pages >= OLDER_EMPTY_PAGES {
            return false;
        }
        inner.empty_pages += 1;
        true
    }

    /// The reader has walked to the beginning of the transcript. A history that had been cut
    /// shows the one line saying so in place of the "earlier messages are not loaded" note; a
    /// short history that was never cut gets a hidden marker instead, so the list ends quietly.
    fn note_history_start(&self, visible: bool) {
        let (id, kind, text) = if visible { ("rexc-history-start", "note", HISTORY_START) } else { (HISTORY_END_ID, "history", "") };
        let item = item(id, 0, kind, text, None, None, false, 0);
        {
            let mut inner = self.inner.lock();
            if let Some(pos) = inner.items.iter().position(|old| old.id == item.id) {
                inner.items[pos] = item.clone();
            } else if let Some(pos) = inner.items.iter().position(|old| old.id == TRIM_NOTE_ID) {
                inner.items[pos] = item.clone();
            } else {
                inner.items.insert(0, item.clone());
            }
        }
        self.emit(vec![item], vec![TRIM_NOTE_ID.to_string()], None);
    }

    /// Applies a chunk of parsed items: an item already in the timeline is replaced in place,
    /// a new one is appended. Replaying the transcript after a reconnect therefore changes
    /// nothing that was already read. These lines are live: a turn that ends here while
    /// nobody has the screen open is announced, the transcript's word being surer than the
    /// pane's status (which sometimes never leaves working).
    fn apply(&self, items: Vec<ChatItem>) {
        // A reader that never announced a first page (no compactor) has nothing to wait for:
        // its first line is the page.
        self.apply_removing(items, Vec::new(), !self.compact, true);
    }

    /// Applies the compacting reader's first replay in one batch, dropping the loading note
    /// that stood in for it. From here an older page has somewhere to go. Its turn ends are
    /// history, whatever they say: they are not announced.
    fn apply_ready(&self, items: Vec<ChatItem>) {
        self.apply_removing(items, vec![LOADING_ID.to_string()], true, false);
    }

    fn apply_removing(&self, items: Vec<ChatItem>, extra_remove: Vec<String>, loaded: bool, live: bool) {
        let mut upsert = Vec::with_capacity(items.len());
        let mut remove = extra_remove;
        let mut finished_turn = false;
        {
            let mut inner = self.inner.lock();
            inner.loaded = inner.loaded || loaded;
            if !remove.is_empty() {
                inner.items.retain(|old| !remove.contains(&old.id));
            }
            for item in items {
                match inner.items.iter().position(|old| old.id == item.id) {
                    Some(pos) => inner.items[pos] = item.clone(),
                    None => {
                        if live && item.kind == "turn_end" {
                            finished_turn = true;
                        }
                        inner.items.push(item.clone());
                    }
                }
                upsert.push(item);
            }
            trim_items(&mut inner.items, &mut remove);
        }
        // An upserted item can be old enough to be trimmed in the same chunk; it is gone, not
        // both gone and updated.
        if !remove.is_empty() {
            upsert.retain(|item| !remove.contains(&item.id));
        }
        self.emit(upsert, remove, None);
        if finished_turn && !self.viewing.load(Ordering::Relaxed) {
            self.alert_turn_finished();
        }
    }

    /// The agent finished a turn while nobody was looking: the notification the pane's
    /// status would have sent if it had reported done. The body is the turn's last words.
    fn alert_turn_finished(&self) {
        let (host_name, session_label, window_label, block_label, block_title, app) = {
            let st = self.host.state.lock();
            let s = st.session(&self.session_id);
            let w = s.and_then(|s| s.window_of(&self.block_id));
            let b = s.and_then(|s| s.block(&self.block_id));
            (
                st.name.clone(),
                s.map(|s| s.label.clone()).unwrap_or_default(),
                w.map(|w| w.display_name()).unwrap_or_default(),
                b.and_then(|b| b.display_title()).or_else(|| b.map(|b| b.label.clone())).unwrap_or_default(),
                b.and_then(|b| b.lead_program()).and_then(|p| p.title.clone()).filter(|t| !t.trim().is_empty()),
                b.and_then(|b| b.app_name()).or_else(|| Some("agent".into())),
            )
        };
        let body = {
            let inner = self.inner.lock();
            inner
                .items
                .iter()
                .rev()
                .find(|item| item.kind == "assistant" && !item.text.trim().is_empty())
                .map(|item| item.text.trim().chars().take(160).collect::<String>())
                .unwrap_or_default()
        };
        let alert = Alert {
            host_id: self.host.id.clone(),
            host_name,
            session_id: self.session_id.clone(),
            session_label,
            block_id: self.block_id.clone(),
            window_label,
            block_label,
            block_title,
            app: app.clone(),
            kind: AlertKind::Done,
            title: format!("{} finished", app.unwrap_or_else(|| "agent".into())),
            body: crate::host::safe_text(&body, crate::host::BODY_MAX),
        };
        self.notifier.emit(Event::Alert(alert.clone()));
        tracing::info!("pane chat {}: turn finished while away, alerted: {}", self.id, alert.title);
    }

    /// While a compacting reader's first replay is still on its way, the timeline shows one
    /// note with how many messages have arrived; the batch replaces it. Only a first load
    /// shows it: a replay after a reconnect already has a timeline to look at.
    fn note_loading(&self, count: usize) {
        let text = if count == 0 { "Loading the conversation…".to_string() } else { format!("Loading {count} messages…") };
        let note = item("rexc-replay-loading", 0, "note", &text, None, None, false, crate::cache::now_ms());
        {
            let mut inner = self.inner.lock();
            match inner.items.iter().position(|old| old.id == note.id) {
                Some(pos) => {
                    if inner.items[pos].text == note.text {
                        return;
                    }
                    inner.items[pos] = note.clone();
                }
                None if inner.items.is_empty() => inner.items.push(note.clone()),
                None => return,
            }
        }
        self.emit(vec![note], Vec::new(), None);
    }
}

/// Drops the oldest items past [`PANE_MAX_ITEMS`], naming them in `dropped` so the UI drops
/// them too.
fn trim_items(items: &mut Vec<ChatItem>, dropped: &mut Vec<String>) {
    if items.len() > PANE_MAX_ITEMS {
        let cut = items.len() - PANE_MAX_ITEMS;
        dropped.extend(items.drain(..cut).map(|item| item.id));
    }
}

/// Finds the pane's transcript and opens a reader block for it, returning the block, its first
/// data ticket, the pane's directory, whether the reader compacts on the host, and the reader's
/// data WebSocket already up — its hello carries the ticket, so the handshake does not wait for
/// it, and opening a pane on a relayed link saves one of its round trips.
pub(crate) async fn open(host: &HostHandle, session_id: &str, block_id: &str) -> Result<(String, String, String, bool, rexc_client::endpoint::Ws)> {
    open_mode(host, session_id, block_id, None).await
}

/// Open a reader over one sub-agent the pane's session spawned. The pane's block is still the
/// anchor (it names the host side's home and platform); the reader follows
/// `subagents/agent-<id>.jsonl` instead of the session's transcript. The returned block id is
/// the sub-agent reader's.
pub(crate) async fn open_agent(host: &HostHandle, session_id: &str, block_id: &str, agent_id: &str) -> Result<(String, String, String, bool, rexc_client::endpoint::Ws)> {
    open_mode(host, session_id, block_id, Some(agent_id)).await
}

async fn open_mode(host: &HostHandle, session_id: &str, block_id: &str, agent: Option<&str>) -> Result<(String, String, String, bool, rexc_client::endpoint::Ws)> {
    let control = wait_for_control(host, OPEN_TIMEOUT).await?;
    // The data connection needs an explicit attach; the host attaches every session when it
    // connects, but one made since then may be missing. The attach and the process read do
    // not wait on each other, so they share one round trip: on a slow phone link every
    // serial call costs a full RTT, and opening a pane currently spends nine of them.
    let (_, v) = tokio::try_join!(
        control.call("session.attach", json!({"session_id": session_id})),
        control.call_block(session_id, block_id, "process", json!({})),
    )?;
    // A shell at a prompt has no foreground process of its own: nothing agent-like to read.
    let pid = v["foreground"]["pid"].as_i64().unwrap_or(0);
    if pid <= 0 {
        return Err(EngineError::NotAnAgent);
    }
    let cwd = v["foreground"]["cwd"].as_str().unwrap_or_default().to_string();
    // The Unix reader is a POSIX shell script; a Windows host has no /bin/sh, so there it is
    // the Node reader instead (Claude Code runs under Node on Windows, so node is on PATH).
    let home = v["home"].as_str().unwrap_or_default();
    let command = if is_windows_path(home) || is_windows_path(&cwd) {
        let reader = install_windows_reader(&control, session_id, home).await?;
        tracing::info!("pane chat open {session_id}/{block_id}: Windows reader at {reader}");
        match agent {
            Some(agent_id) => json!(["node", reader, "rexc-agent", session_id, REPLAY_BYTES.to_string(), agent_id]),
            None => json!(["node", reader, "rexc-pane", pid.to_string(), REPLAY_BYTES.to_string()]),
        }
    } else {
        match agent {
            Some(agent_id) => json!(["/bin/sh", "-c", READER, "rexc-agent", session_id, REPLAY_BYTES.to_string(), agent_id]),
            None => json!(["/bin/sh", "-c", READER, "rexc-pane", pid.to_string(), REPLAY_BYTES.to_string()]),
        }
    };
    tracing::info!("pane chat open {session_id}/{block_id}{}", agent.map(|a| format!(" agent {a}")).unwrap_or_default());
    let payload = json!({
        "session_id": session_id,
        "flavor": SHELL_FLAVOR,
        "label": "rexc pane chat",
        "options": {"shell": "none", "command": command, "login": false},
    });
    let v = control.call("session.new_block", payload).await?;
    let reader_block_id = v["block_id"].as_str().filter(|b| !b.is_empty()).ok_or_else(|| EngineError::Chat("the server opened no block for the pane reader".into()))?.to_owned();
    // The header says whether the reader compacts its replay, the ticket opens its data
    // stream, and the stream's handshake needs neither — all three go out together, one round
    // trip each way instead of three in a row on the way to the first message.
    let endpoint = host.endpoint()?;
    let header = wait_for_header(&control, session_id, &reader_block_id);
    let ticket = async { crate::chat::ticket_of(&control, session_id, &reader_block_id).await.map_err(EngineError::from) };
    let ws = async { rexc_client::data::open_ws(&endpoint).await.map_err(EngineError::from) };
    // A reader nobody connects to would idle until its watchdog ends it: on failure it is
    // closed before the error goes back.
    match tokio::try_join!(header, ticket, ws) {
        Ok((compact, ticket, ws)) => Ok((reader_block_id, ticket, cwd, compact, ws)),
        Err(e) => {
            close_reader(&control, session_id, &reader_block_id).await;
            Err(e)
        }
    }
}

/// Polls the reader block's screen until its first line says whether a transcript was found;
/// returns whether the reader compacts its replay.
async fn wait_for_header(control: &Control, session_id: &str, block_id: &str) -> Result<bool> {
    let start = tokio::time::Instant::now();
    loop {
        let v = control.call_block(session_id, block_id, "format", json!({"format": "text", "trim": true})).await?;
        match header(v["content"].as_str().unwrap_or_default()) {
            Some(Ok(compact)) => return Ok(compact),
            Some(Err(code)) => {
                return Err(match code.as_str() {
                    "no-session" | "no-session-id" => EngineError::NotAnAgent,
                    "no-transcript" => EngineError::NoTranscript,
                    other => EngineError::Chat(format!("the pane reader could not read the conversation ({other})")),
                });
            }
            None => {}
        }
        if start.elapsed() >= HEADER_TIMEOUT {
            return Err(EngineError::Chat("the server didn't start the pane reader; it needs a Unix shell".into()));
        }
        tokio::time::sleep(POLL_EVERY).await;
    }
}

/// Whether a path from the host looks like a Windows one (`C:\…`, `C:/…`, or anything with a
/// backslash).
fn is_windows_path(path: &str) -> bool {
    let bytes = path.as_bytes();
    path.contains('\\') || (bytes.len() >= 2 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':')
}

/// What the reader's first lines say: `Ok(compact)` once the transcript is found — compact being
/// whether the reader compacts on the host and ends its first replay with a ready line —
/// `Err(code)` when the script says why it is not, `None` while it has said nothing yet.
fn header(screen: &str) -> Option<std::result::Result<bool, String>> {
    let mut compact = false;
    for line in screen.lines() {
        let line = line.trim();
        if let Some(code) = line.strip_prefix(FAIL) {
            return Some(Err(code.trim().to_string()));
        }
        if line == COMPACT {
            compact = true;
        }
        if line.starts_with(OK) {
            return Some(Ok(compact));
        }
    }
    None
}

async fn close_reader(control: &Control, session_id: &str, block_id: &str) {
    if let Err(e) = control.call("block.close", json!({"session_id": session_id, "block_id": block_id})).await {
        tracing::debug!("closing pane reader {block_id}: {e}");
    }
}

/// The Windows reader, in Node: the whole compactor of [`READER`] as one script (see the
/// file's own header). Windows has no /bin/sh and usually no python3, but Claude Code runs
/// under Node there, so node is on PATH wherever a pane has an agent in it.
const WIN_READER: &str = include_str!("../../../native/windows/reader.js");
/// Where the reader lives on a Windows host, below its home directory.
const WIN_READER_DIR: &str = r".local\share\rexc";
const WIN_READER_JS: &str = "reader.js";
const WIN_READER_B64: &str = "reader.b64";
/// The install block's last line; its presence means the file arrived whole and decoded.
const WIN_READER_DONE: &str = "rexc-win-done";
/// Bumped when the reader changes: the first line of the installed file carries it, so a
/// probe can tell this build from an older one.
const WIN_READER_TOKEN: &str = "rexc-reader-build: 1";
/// The probe's two answers.
const WIN_HAVE: &str = "rexc-have";
const WIN_MISSING: &str = "rexc-missing";
/// How long the probe block may take to answer.
const WIN_PROBE_TIMEOUT: Duration = Duration::from_secs(20);
/// How long the install may take, the base64 arriving through the terminal included.
const WIN_INSTALL_TIMEOUT: Duration = Duration::from_secs(90);
/// How long the install block's screen is left between reads.
const WIN_POLL_EVERY: Duration = Duration::from_millis(200);

/// Homes already installed during this run: each host pays the upload once.
static WIN_INSTALLED: Mutex<Option<HashSet<String>>> = Mutex::new(None);

/// Whether the reader (this build) is already on the host: one typed line into a bare cmd.exe
/// answers with a word, and the whole upload is skipped when it does.
async fn windows_reader_present(control: &Control, session_id: &str, js: &str) -> Result<bool> {
    let line = format!(
        r#"if exist "{js}" (findstr /c:"{WIN_READER_TOKEN}" "{js}" >nul && echo {WIN_HAVE} || echo {WIN_MISSING}) else (echo {WIN_MISSING})"#
    );
    let payload = json!({
        "session_id": session_id,
        "flavor": SHELL_FLAVOR,
        "label": "rexc pane reader probe",
        "options": {"shell": "none", "command": ["cmd.exe"], "login": false},
    });
    let v = control.call("session.new_block", payload).await?;
    let block_id = v["block_id"]
        .as_str()
        .filter(|b| !b.is_empty())
        .ok_or_else(|| EngineError::Chat("the server opened no block for the Windows reader probe".into()))?
        .to_owned();
    let probe = async {
        control.call_block(session_id, &block_id, "write", json!({"data": format!("{line}\r")})).await?;
        let start = tokio::time::Instant::now();
        loop {
            let v = control.call_block(session_id, &block_id, "format", json!({"format": "text", "trim": true})).await?;
            // The terminal echoes the typed line, and that echo carries both words: only a
            // line of its own is the answer.
            let screen = v["content"].as_str().unwrap_or_default();
            let answer = screen.lines().map(str::trim).find(|l| *l == WIN_HAVE || *l == WIN_MISSING);
            match answer {
                Some(WIN_HAVE) => return Ok(true),
                Some(_) => return Ok(false),
                None => {}
            }
            if start.elapsed() >= WIN_PROBE_TIMEOUT {
                return Err(EngineError::Chat("the Windows reader check did not answer".into()));
            }
            tokio::time::sleep(WIN_POLL_EVERY).await;
        }
    }
    .await;
    close_reader(control, session_id, &block_id).await;
    probe
}

/// Puts the Node reader on a Windows host (once per run) and returns its path. It rides the
/// terminal: a detached block runs `more` into a .b64 file, the base64 is typed in, Ctrl+Z
/// ends the input, and certutil decodes it to the script — the one file-transfer route the
/// server offers without a shell.
///
/// The upload costs several round trips, and the file it leaves on disk outlives the app: a
/// probe tells whether the same build is already there, and only a missing or older one is
/// uploaded again.
async fn install_windows_reader(control: &Control, session_id: &str, home: &str) -> Result<String> {
    let js = format!(r"{home}\{WIN_READER_DIR}\{WIN_READER_JS}");
    if WIN_INSTALLED.lock().get_or_insert_with(HashSet::new).contains(home) {
        return Ok(js);
    }
    if windows_reader_present(control, session_id, &js).await? {
        tracing::info!("pane chat: Windows reader already at {js}");
        WIN_INSTALLED.lock().get_or_insert_with(HashSet::new).insert(home.to_string());
        return Ok(js);
    }
    let dir = format!(r"{home}\{WIN_READER_DIR}");
    let b64 = format!(r"{home}\{WIN_READER_DIR}\{WIN_READER_B64}");
    // A bare cmd.exe reads its commands from the console, which avoids quoting a script full
    // of paths and `&` through a command line: the line below is typed like a person would.
    let script = format!(r#"(if not exist "{dir}" mkdir "{dir}") & more > "{b64}" & certutil -f -decode "{b64}" "{js}" & echo {WIN_READER_DONE}"#);
    let payload = json!({
        "session_id": session_id,
        "flavor": SHELL_FLAVOR,
        "label": "rexc pane reader setup",
        "options": {"shell": "none", "command": ["cmd.exe"], "login": false},
    });
    let v = control.call("session.new_block", payload).await?;
    let block_id = v["block_id"]
        .as_str()
        .filter(|b| !b.is_empty())
        .ok_or_else(|| EngineError::Chat("the server opened no block for the Windows reader setup".into()))?
        .to_owned();
    let install = async {
        // The command line first: cmd runs it, and `more` then takes over stdin.
        control.call_block(session_id, &block_id, "write", json!({"data": format!("{script}\r")})).await?;
        // The token line marks the build, so the next app run's probe can skip this upload.
        let encoded = STANDARD.encode(format!("// {WIN_READER_TOKEN}\n{WIN_READER}").as_bytes());
        // The console hands over one line at a time and refuses much more than 8K of each.
        for chunk in encoded.as_bytes().chunks(4000) {
            let mut line = String::from_utf8_lossy(chunk).into_owned();
            line.push_str("\r\n");
            control.call_block(session_id, &block_id, "write", json!({"data": line})).await?;
        }
        // Ctrl+Z ends more's input; the Enter after it hands the key to the console.
        control.call_block(session_id, &block_id, "write", json!({"data": "\u{1a}\r"})).await?;
        let start = tokio::time::Instant::now();
        loop {
            let v = control.call_block(session_id, &block_id, "format", json!({"format": "text", "trim": true})).await?;
            // The echo of the typed command carries the marker too; only the marker as a line
            // of its own is the decode finishing.
            let screen = v["content"].as_str().unwrap_or_default();
            if screen.lines().any(|l| l.trim() == WIN_READER_DONE) {
                return Ok(());
            }
            if start.elapsed() >= WIN_INSTALL_TIMEOUT {
                return Err(EngineError::Chat("the Windows reader did not install on the host".into()));
            }
            tokio::time::sleep(WIN_POLL_EVERY).await;
        }
    }
    .await;
    close_reader(control, session_id, &block_id).await;
    install?;
    WIN_INSTALLED.lock().get_or_insert_with(HashSet::new).insert(home.to_string());
    tracing::info!("pane chat: Windows reader installed at {js}");
    Ok(js)
}

/// How long after the text and its Enter the queue settles before the send-now key follows.
const SEND_NOW_AFTER: Duration = Duration::from_millis(250);

/// The kitty keyboard sequence for Ctrl+Enter: Claude Code's "send now" for a message that was
/// queued because the agent was busy.
const SEND_NOW: &str = "\x1b[13;5u";

/// Send a message to the pane, as if it were typed there: the text, then Enter. A message typed
/// while the pane works is queued and shown in the pane's own input box until the agent gets to
/// it; a Ctrl+Enter right after sends it now, so it does not sit in the desktop's input box.
/// When the pane was idle the extra key lands on the empty prompt and does nothing.
pub(crate) async fn say(pane: &PaneChat, text: &str) -> Result<()> {
    let control = pane.host.control().ok_or(EngineError::Offline)?;
    control.call_block(&pane.session_id, &pane.block_id, "write", json!({"data": reply_data(text, true)})).await?;
    tokio::time::sleep(SEND_NOW_AFTER).await;
    control.call_block(&pane.session_id, &pane.block_id, "write", json!({"data": SEND_NOW})).await?;
    Ok(())
}

/// How long one named key settles before the next, so a panel sees them in order.
const KEY_SETTLE: Duration = Duration::from_millis(120);

/// Stops the pane's turn. Escape ends the turn and leaves the agent alive; Ctrl-C can end the
/// agent process itself, so the UI asks before it comes here.
pub(crate) async fn interrupt(host: &HostHandle, session_id: &str, block_id: &str, hard: bool) -> Result<()> {
    write_pane(host, session_id, block_id, if hard { "\u{3}" } else { "\u{1b}" }).await
}

/// Types named keys into the pane for a dialog nothing could be parsed from: the fallback row's
/// Confirm / 1 / 2 / Esc. An unknown key is refused rather than typed as text.
pub(crate) async fn send_keys(host: &HostHandle, session_id: &str, block_id: &str, keys: &[String]) -> Result<()> {
    for key in keys {
        let data = key_data(key)?;
        write_pane(host, session_id, block_id, &data).await?;
        tokio::time::sleep(KEY_SETTLE).await;
    }
    Ok(())
}

async fn write_pane(host: &HostHandle, session_id: &str, block_id: &str, data: &str) -> Result<()> {
    let control = host.control().ok_or(EngineError::Offline)?;
    control.call_block(session_id, block_id, "write", json!({"data": data})).await?;
    Ok(())
}

/// A named key as the bytes a terminal sends.
fn key_data(key: &str) -> Result<String> {
    Ok(match key {
        "Enter" | "Return" => "\r".into(),
        "Escape" | "Esc" => "\u{1b}".into(),
        "Tab" => "\t".into(),
        "Space" => " ".into(),
        "Up" => "\u{1b}[A".into(),
        "Down" => "\u{1b}[B".into(),
        "Right" => "\u{1b}[C".into(),
        "Left" => "\u{1b}[D".into(),
        other if other.chars().count() == 1 => other.to_string(),
        other => return Err(EngineError::Chat(format!("unknown key {other}"))),
    })
}

/// Ask the reader to (re)start its tail. Sent on every fresh stream, so a reconnect replays
/// the end of the transcript instead of losing whatever was written meanwhile.
async fn go(pane: &PaneChat) -> Result<()> {
    let control = pane.host.control().ok_or(EngineError::Offline)?;
    control.call_block(&pane.session_id, &pane.reader_block_id, "write", json!({"data": GO})).await?;
    Ok(())
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Flow {
    Continue,
    /// The stream needs a fresh ticket from `data.connect`.
    NeedTicket,
    /// Nothing more comes; the chat is over until reopened.
    End,
}

async fn run(pane: Arc<PaneChat>, first_ticket: String, mut first_ws: Option<rexc_client::endpoint::Ws>, mut stopped: mpsc::UnboundedReceiver<()>) {
    let endpoint = match pane.host.endpoint() {
        Ok(e) => e,
        Err(e) => {
            tracing::info!("pane chat {}: {e}", pane.id);
            finish(&pane);
            return;
        }
    };
    let mut stream: Option<(DataStream, mpsc::UnboundedReceiver<DataEvent>)> = None;
    let mut ticket = Some(first_ticket);
    let mut lines = Lines::new();
    let mut replay = Replay::new(pane.compact);
    let mut marks = Marks::default();
    loop {
        if let Some(fresh) = ticket.take() {
            lines.reset();
            match &stream {
                Some((s, _)) => s.restart(fresh),
                None => {
                    stream = Some(match first_ws.take() {
                        Some(ws) => DataStream::open_with_ws(endpoint.clone(), fresh, ws),
                        None => DataStream::open(endpoint.clone(), fresh),
                    });
                }
            }
        }
        let Some((_, events)) = stream.as_mut() else { return };
        let flow = tokio::select! {
            ev = events.recv() => match ev {
                Some(ev) => handle_event(&pane, ev, &mut lines, &mut replay, &mut marks).await,
                None => return,
            },
            _ = stopped.recv() => return,
        };
        match flow {
            Flow::Continue => {}
            Flow::NeedTicket => match next_ticket(&pane, &mut stopped).await {
                Some(fresh) => ticket = Some(fresh),
                None => return,
            },
            Flow::End => return,
        }
    }
}

/// A ticket for a fresh data connection, waiting for the host's control connection when it
/// went away. `None` means the chat was closed while waiting, or its block is gone for good.
async fn next_ticket(pane: &PaneChat, stopped: &mut mpsc::UnboundedReceiver<()>) -> Option<String> {
    loop {
        if let Some(control) = pane.host.control() {
            match crate::chat::ticket_of(&control, &pane.session_id, &pane.reader_block_id).await {
                Ok(ticket) => return Some(ticket),
                Err(e) if e.code() == Some("not_found") => {
                    tracing::info!("pane chat {}: its reader block is gone", pane.id);
                    finish(pane);
                    return None;
                }
                Err(e) => tracing::debug!("pane chat {}: data.connect: {e}", pane.id),
            }
        }
        tokio::select! {
            _ = tokio::time::sleep(RETRY) => {}
            _ = stopped.recv() => return None,
        }
    }
}

/// Holds a compacting reader's initial replay until the reader says its first pass is done, so
/// the timeline receives the whole conversation in one batch instead of jumping through it from
/// oldest to newest. The reader's newest screen (the peek) is applied on its own; the page
/// behind it lands whole at the ready marker — one replace, the way herdr-chat's window does,
/// not a fill-in that keeps the list moving while the person is opening it. A reader with no
/// compactor feeds lines straight through.
struct Replay {
    buffered: bool,
    ready: bool,
    pending: Vec<ChatItem>,
}

/// What one line fed: items to apply now, or the held batch once the reader says its first
/// pass is done.
enum Fed {
    Items(Vec<ChatItem>),
    Ready(Vec<ChatItem>),
}

impl Replay {
    fn new(buffered: bool) -> Self {
        Self { buffered, ready: !buffered, pending: Vec::new() }
    }

    /// A fresh stream replays the transcript again from the start.
    fn start(&mut self) {
        self.ready = !self.buffered;
        self.pending.clear();
    }

    /// The first replay is still on its way: items are held for the one-batch apply.
    fn buffering(&self) -> bool {
        self.buffered && !self.ready
    }

    /// One line of the reader's output, and the items to apply now. Session facts (the model
    /// and effort) ride with the line even while its items wait for the ready marker.
    fn feed(&mut self, line: &str, parsed: &mut Parsed) -> Fed {
        if line.trim() == READY {
            self.ready = true;
            return Fed::Ready(std::mem::take(&mut self.pending));
        }
        if self.ready {
            return Fed::Items(std::mem::take(&mut parsed.items));
        }
        self.pending.append(&mut parsed.items);
        Fed::Items(Vec::new())
    }
}

/// The reader's in-band marks as a stream state: a marker and the lines it governs can land in
/// different output chunks, so both follow the stream until the next mark. A page of earlier
/// messages is held here until its closing mark, so it lands in the timeline in one piece
/// rather than in as many pieces as the stream happened to cut it into.
#[derive(Debug, Default)]
struct Marks {
    older: bool,
    peek: bool,
    older_pending: Vec<ChatItem>,
}

async fn handle_event(pane: &PaneChat, event: DataEvent, lines: &mut Lines, replay: &mut Replay, marks: &mut Marks) -> Flow {
    match event {
        DataEvent::Started => {
            lines.reset();
            replay.start();
            *marks = Marks::default();
            // The reader waits for this before it tails anything, so the transcript cannot
            // start flowing before this stream is listening.
            if let Err(e) = go(pane).await {
                tracing::info!("pane chat {}: starting the tail: {e}", pane.id);
            }
            pane.emit_state();
            Flow::Continue
        }
        DataEvent::Output(bytes) => {
            let mut items = Vec::new();
            let mut model = None;
            let mut effort = None;
            let mut ready = false;
            let mut peek_done = false;
            for line in lines.feed(&bytes) {
                let text = line.trim();
                if let Some(json) = text.strip_prefix(THEME) {
                    note_reader_theme(pane, json);
                    continue;
                }
                if let Some(json) = text.strip_prefix(AGENTS) {
                    pane.set_agents(json);
                    continue;
                }
                match text {
                    OLD => {
                        marks.older = true;
                        continue;
                    }
                    OLD_DONE => {
                        // The page is whole: it lands in the timeline in one piece, the way the
                        // list looks when it is read (herdr-chat's page is one read too).
                        marks.older = false;
                        if !marks.older_pending.is_empty() {
                            let page = std::mem::take(&mut marks.older_pending);
                            if !pane.apply_older(page) && pane.next_after_empty() {
                                // The page was all overlap with what the timeline already shows:
                                // ask for the one before it, a bounded number of times, so a
                                // reader at the top is not left with a row that never fills.
                                if let Err(e) = pane.more().await {
                                    tracing::debug!("pane chat {}: next page: {e}", pane.id);
                                }
                            }
                        }
                        continue;
                    }
                    OLD_EMPTY => {
                        pane.note_history_start(true);
                        continue;
                    }
                    OLD_NONE => {
                        pane.note_history_start(false);
                        continue;
                    }
                    PEEK => {
                        marks.peek = true;
                        continue;
                    }
                    PEEK_DONE => {
                        // The newest screen is in; the page behind it is still the first replay
                        // and lands whole when the reader says it is ready — one replace, the
                        // way herdr-chat's window does, not a fill-in that keeps the list moving.
                        marks.peek = false;
                        peek_done = true;
                        continue;
                    }
                    _ => {}
                }
                let mut parsed = parse_record(&line);
                if parsed.model.is_some() {
                    model = parsed.model.take();
                }
                if parsed.effort.is_some() {
                    effort = parsed.effort.take();
                }
                let fed = if marks.peek {
                    std::mem::take(&mut parsed.items)
                } else {
                    match replay.feed(&line, &mut parsed) {
                        Fed::Items(fed) => fed,
                        Fed::Ready(fed) => {
                            ready = true;
                            fed
                        }
                    }
                };
                if marks.older {
                    marks.older_pending.extend(fed);
                } else {
                    items.extend(fed);
                }
            }
            if model.is_some() || effort.is_some() {
                pane.note_meta(model, effort);
            }
            // The peek's first messages replace the loading note: there is a timeline now.
            let drop_loading = peek_done || marks.peek;
            if ready {
                // The first replay has arrived: apply it in one batch, dropping the loading note.
                pane.apply_ready(items);
            } else if !items.is_empty() {
                if drop_loading {
                    pane.apply_removing(items, vec![LOADING_ID.to_string()], false, false);
                } else {
                    pane.apply(items);
                }
            } else if drop_loading {
                pane.apply_removing(Vec::new(), vec![LOADING_ID.to_string()], false, false);
            }
            if replay.buffering() {
                pane.note_loading(replay.pending.len());
            }
            Flow::Continue
        }
        // The snapshot is the reader block's screen, which only ever holds the last lines of
        // the transcript it echoed; the timeline itself comes from the lines above. A theme the
        // stream carries is worth keeping even though the chat draws none: it is the desktop
        // client's colors, and the app can wear them.
        DataEvent::Theme { foreground, background, cursor, palette, .. } => {
            pane.host.terminals.note_theme_message(&pane.host.id, foreground.as_deref(), background.as_deref(), cursor.as_deref(), &palette);
            // Tell the app a host changed so it reads the theme back: the pane's stream is the
            // only one open when the user follows a job from the conversation instead of a terminal.
            pane.notifier.host(&pane.host.id);
            Flow::Continue
        }
        DataEvent::Snapshot(_) | DataEvent::Resize { .. } | DataEvent::ChildExited { .. } => Flow::Continue,
        DataEvent::Reconnecting | DataEvent::Resumed => Flow::Continue,
        DataEvent::NeedsTicket => Flow::NeedTicket,
        DataEvent::Ended { reason } => {
            tracing::info!("pane chat {}: stream ended: {reason}", pane.id);
            finish(pane);
            Flow::End
        }
    }
}

/// A theme the reader read off the host's desktop app when the stream started, kept the way
/// the stream's own theme message is: the app reads it back through the host's registry.
fn note_reader_theme(pane: &PaneChat, json: &str) {
    let Some(theme) = reader_theme(json) else { return };
    pane.host.terminals.note_theme(&pane.host.id, theme);
    pane.notifier.host(&pane.host.id);
}

/// The reader's theme line as a theme: its colors, and its palette as numbered entries. A line
/// without colors, or without a palette, is not a theme and is ignored.
fn reader_theme(json: &str) -> Option<Theme> {
    let value: Value = serde_json::from_str(json).ok()?;
    let color = |key: &str| value.get(key).and_then(Value::as_str).and_then(Rgb::parse_hex);
    let palette: Vec<(u8, Rgb)> = value
        .get("palette")?
        .as_array()?
        .iter()
        .enumerate()
        .filter_map(|(i, color)| {
            let (i, rgb) = (u8::try_from(i).ok()?, Rgb::parse_hex(color.as_str()?)?);
            Some((i, rgb))
        })
        .collect();
    if palette.is_empty() {
        return None;
    }
    let (foreground, background) = (color("foreground"), color("background"));
    if foreground.is_none() && background.is_none() {
        return None;
    }
    Some(Theme { foreground, background, palette, ..Theme::default() })
}

/// The chat's stream is over for good: say so, so the UI can stop waiting for it.
fn finish(pane: &PaneChat) {
    {
        let mut inner = pane.inner.lock();
        inner.state.phase = ChatPhase::Exited;
    }
    pane.emit_state();
}

// ---- the transcript ----

// ---- what a Claude user turn shows ----

/// The text of a Claude user turn, or `None` when the turn was only harness plumbing.
///
/// Works the tags Claude puts around typed text: `<pasted_content id="N">…</pasted_content id="N">`
/// is unwrapped, a slash command keeps what was typed (`/model` plus its args), shell mode
/// becomes `! command`, and a turn made only of harness elements (command output, reminders,
/// task notifications) shows nothing. A `<task-notification>` on a turn a person typed was
/// pasted, so it stays; the harness only writes those on its own turns.
fn claude_user_text(text: &str, typed: bool) -> Option<String> {
    let unwrapped = unwrap_pasted(text);
    if let Some(command) = element(&unwrapped, "command-name") {
        let args = element(&unwrapped, "command-args").unwrap_or_default();
        let (command, args) = (command.trim(), args.trim());
        return Some(if args.is_empty() { command.to_string() } else { format!("{command} {args}") });
    }
    if let Some(shell) = element(&unwrapped, "bash-input") {
        return Some(format!("! {}", shell.trim()));
    }
    let rest = peel_harness(&unwrapped, typed);
    (!rest.is_empty()).then(|| rest.to_string())
}

/// `<pasted_content id="N">…</pasted_content id="N">` → its contents, keeping text around it.
fn unwrap_pasted(text: &str) -> String {
    const OPEN: &str = "<pasted_content id=\"";
    let mut out = String::with_capacity(text.len());
    let mut rest = text;
    while let Some(at) = rest.find(OPEN) {
        let after = &rest[at + OPEN.len()..];
        let Some(quote) = after.find('"') else { break };
        let id = &after[..quote];
        let Some(tail) = after[quote + 1..].strip_prefix('>') else { break };
        let close = format!("</pasted_content id=\"{id}\">");
        let Some(end) = tail.find(&close) else { break };
        let inner = tail[..end].strip_prefix('\n').unwrap_or(&tail[..end]);
        let inner = inner.strip_suffix('\n').unwrap_or(inner);
        out.push_str(&rest[..at]);
        out.push_str(inner);
        rest = &tail[end + close.len()..];
    }
    out.push_str(rest);
    out
}

/// The contents of the first `<tag …>…</tag>` in `text`.
fn element(text: &str, tag: &str) -> Option<String> {
    let open = format!("<{tag}");
    let mut from = 0;
    loop {
        let at = text[from..].find(&open)? + from;
        let name_end = at + open.len();
        let boundary = text[name_end..].chars().next()?;
        if boundary != '>' && boundary != '/' && !boundary.is_whitespace() {
            from = name_end;
            continue;
        }
        let open_end = text[name_end..].find('>')? + name_end;
        let close = format!("</{tag}>");
        let close_at = text[open_end + 1..].find(&close)? + open_end + 1;
        return Some(text[open_end + 1..close_at].to_string());
    }
}

/// `text` with harness elements peeled off its front, trimmed.
fn peel_harness(text: &str, typed: bool) -> &str {
    let mut rest = text.trim();
    loop {
        let Some(after) = rest.strip_prefix('<') else { return rest };
        let name_len = after.bytes().take_while(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || *b == b'-' || *b == b'_').count();
        if name_len == 0 {
            return rest;
        }
        let tag = &after[..name_len];
        let boundary = after[name_len..].chars().next();
        let ends = match boundary {
            Some('>') | Some('/') => true,
            Some(c) if c.is_whitespace() => true,
            _ => false,
        };
        if !ends {
            return rest;
        }
        let Some(gt) = rest.find('>') else { return rest };
        let close = format!("</{tag}>");
        let Some(close_at) = rest[gt + 1..].find(&close) else { return rest };
        // Multi-word tags (with `_` or `-`) are the harness's convention; a person typing
        // `<div>…</div>` is not hidden. Single-word harness tags are the few listed here.
        let harness = tag.contains('_') || tag.contains('-') || tag == "heartbeat" || tag == "image";
        let own_turn = tag == "task-notification" || tag == "agent-message";
        if !harness || (typed && own_turn) {
            return rest;
        }
        rest = rest[gt + 1 + close_at + close.len()..].trim();
    }
}

/// One line of a transcript, as much of it as this module reads.
#[derive(Debug, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
struct Record {
    #[serde(default)]
    r#type: String,
    #[serde(default)]
    uuid: Option<String>,
    #[serde(default)]
    timestamp: Option<String>,
    /// A `system` record's kind (`local_command`, `turn_duration`, …).
    #[serde(default)]
    subtype: Option<String>,
    /// A subagent's conversation; it is not the one the pane shows.
    #[serde(default)]
    is_sidechain: bool,
    /// Claude's own bookkeeping: skill bodies, scheduled fires, injected turns.
    #[serde(default)]
    is_meta: bool,
    /// The summary a compaction feeds the model.
    #[serde(default)]
    is_compact_summary: bool,
    /// `system` for turns the harness injected (task notifications).
    #[serde(default)]
    prompt_source: Option<String>,
    /// Who wrote a turn: `human`, `task-notification`, `peer`, ….
    #[serde(default)]
    origin: Option<Origin>,
    /// Set on a person's typed turn by newer Claude versions.
    #[serde(default)]
    prompt_id: Option<String>,
    #[serde(default)]
    message: Option<Message>,
    /// A `queue-operation` record's verb (`enqueue`, `remove`).
    #[serde(default)]
    operation: Option<String>,
    /// A `queue-operation` record's text: what the person typed while the agent was busy.
    #[serde(default)]
    content: Option<String>,
    /// An `attachment` record: how a queued message reaches a running turn.
    #[serde(default)]
    attachment: Option<Attachment>,
    /// The effort the agent ran a turn at, when it writes one on the record.
    #[serde(default)]
    effort: Option<String>,
    /// A `task_notice` record (the reader's own): the tool call the task belongs to.
    #[serde(default)]
    tool_use_id: Option<String>,
    /// A `task_notice` record's task id (an agent's id).
    #[serde(default)]
    task_id: Option<String>,
    /// A `task_notice` record's end state (`completed`, `failed`, `killed`).
    #[serde(default)]
    status: Option<String>,
    #[serde(default)]
    summary: Option<String>,
    #[serde(default)]
    result: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct Origin {
    #[serde(default)]
    kind: Option<String>,
}

#[derive(Debug, Default, Deserialize)]
struct Attachment {
    #[serde(default)]
    r#type: String,
    /// The text of a `queued_command` attachment.
    #[serde(default)]
    prompt: Option<String>,
    /// `prompt` for a person's queued message, `task-notification` for the harness's own.
    #[serde(default)]
    command_mode: Option<String>,
    #[serde(default)]
    origin: Option<Origin>,
}

#[derive(Debug, Default, Deserialize)]
struct Message {
    #[serde(default)]
    content: Option<Content>,
    /// The model that wrote an assistant turn.
    #[serde(default)]
    model: Option<String>,
}

#[derive(Debug, Deserialize)]
#[serde(untagged)]
enum Content {
    /// A person's prompt, as older records (and some new ones) write it.
    Text(String),
    Blocks(Vec<Block>),
}

#[derive(Debug, Default, Deserialize)]
struct Block {
    #[serde(default)]
    r#type: String,
    #[serde(default)]
    text: Option<String>,
    #[serde(default)]
    thinking: Option<String>,
    #[serde(default)]
    name: Option<String>,
    #[serde(default)]
    input: Option<Value>,
    /// An image block's bytes: base64 with its media type.
    #[serde(default)]
    source: Option<ImageSource>,
    /// A tool call's own id (`tool_use`) or the call a result answers (`tool_result`).
    #[serde(default)]
    id: Option<String>,
    #[serde(default)]
    tool_use_id: Option<String>,
    /// A tool result's payload: a string, or an array of text and image blocks.
    #[serde(default)]
    content: Option<Value>,
    #[serde(default)]
    is_error: Option<bool>,
}

#[derive(Debug, Default, Deserialize)]
struct ImageSource {
    #[serde(rename = "type", default)]
    kind: String,
    #[serde(default)]
    media_type: Option<String>,
    #[serde(default)]
    data: Option<String>,
}

/// What one transcript line yields: the timeline items it shows, and the session facts it
/// reports (the model and effort the agent runs at).
#[derive(Debug, Default)]
pub(crate) struct Parsed {
    pub items: Vec<ChatItem>,
    pub model: Option<String>,
    pub effort: Option<String>,
}

/// Parses one transcript line into timeline items. A line that is not part of the
/// conversation (a meta record such as `last-prompt` or `api-request`, a subagent's turn, a
/// malformed line) yields nothing.
#[cfg(test)]
pub(crate) fn parse_line(line: &str) -> Vec<ChatItem> {
    parse_record(line).items
}

pub(crate) fn parse_record(line: &str) -> Parsed {
    let Ok(record) = serde_json::from_str::<Record>(line) else { return Parsed::default() };
    if record.is_sidechain {
        return Parsed::default();
    }
    let at = record.timestamp.as_deref().and_then(parse_time).unwrap_or(0);
    // A background task's end: not a message, but the card of the call it names needs it.
    if record.r#type == "task_notice" {
        return Parsed { items: task_notice(&record, at).into_iter().collect(), ..Default::default() };
    }
    // The end of a turn: not a message, but the mark that says the agent stopped working.
    if record.r#type == "system" && record.subtype.as_deref() == Some("turn_duration") {
        let Some(uuid) = record.uuid.as_deref().filter(|id| !id.is_empty()) else { return Parsed::default() };
        return Parsed { items: vec![item(uuid, 0, "turn_end", "", None, None, false, at)], ..Default::default() };
    }
    // A slash command's own output is the terminal's answer to a command, not a message.
    if record.r#type == "system" {
        if record.subtype.as_deref() != Some("local_command") {
            return Parsed::default();
        }
        let note = record.content.as_deref().and_then(command_note);
        let Some(uuid) = record.uuid.as_deref().filter(|id| !id.is_empty()) else { return Parsed::default() };
        let items = note.map(|text| item(uuid, 0, "note", &text, None, None, false, at)).into_iter().collect();
        return Parsed { items, ..Default::default() };
    }
    // Shell mode (`! cmd`): Claude writes the command and its output as two user turns back to
    // back; each is a block of its own, and the output keeps stderr apart from stdout.
    if record.r#type == "user"
        && let Some(items) = raw_text(&record).and_then(|text| shell_items(record.uuid.as_deref(), &text, at))
    {
        return Parsed { items, ..Default::default() };
    }
    // Harness bookkeeping turns carry names like `<synthetic>`; a header reading "Synthetic"
    // says nothing about the agent, so those never become the model.
    let model = record.message.as_ref().and_then(|m| m.model.clone()).filter(|m| !m.is_empty() && !m.starts_with('<'));
    let effort = record.effort.clone().filter(|e| !e.is_empty());
    let mut parsed = Parsed { items: Vec::new(), model: (record.r#type == "assistant").then_some(model).flatten(), effort };
    // A message typed while the agent was busy is not a `user` record: it is enqueued first and
    // reaches the turn as an attachment. Both say what the person wrote, and both carry the same
    // synthetic id, so the timeline shows the message once — at the moment it was typed.
    if let Some(item) = queued(record.r#type.as_str(), &record, at) {
        parsed.items.push(item);
        return parsed;
    }
    let Some(uuid) = record.uuid.as_deref().filter(|id| !id.is_empty()) else { return parsed };
    // A message typed while the agent was busy is shown once, at the `queue-operation` record
    // that announced it. Claude then writes the same text again as the user turn that carried
    // it (`promptSource: "queued"`); reading both put one message in the chat twice.
    if record.r#type == "user" && record.prompt_source.as_deref() == Some("queued") {
        return parsed;
    }
    // Claude records its own plumbing as user turns (task notifications, skill bodies,
    // compaction summaries). None of it was typed by the person, so none belongs in the chat.
    if record.r#type == "user" && harness_line(&record) {
        return parsed;
    }
    let typed = typed_line(&record);
    let Some(message) = record.message else { return parsed };
    parsed.items = match (record.r#type.as_str(), message.content) {
        ("user", Some(Content::Text(text))) => visible_user(uuid, 0, &text, typed, at).into_iter().collect(),
        ("assistant", Some(Content::Text(text))) => vec![item(uuid, 0, "assistant", &text, None, None, false, at)],
        ("user", Some(Content::Blocks(blocks))) => user_items(uuid, &blocks, typed, at),
        ("assistant", Some(Content::Blocks(blocks))) => blocks.iter().enumerate().filter_map(|(i, b)| assistant_block(uuid, i, b, at)).collect(),
        _ => Vec::new(),
    };
    parsed
}

/// A turn's text as the shell-mode tags need it: a plain string, or a turn that is exactly one
/// text block.
fn raw_text(record: &Record) -> Option<String> {
    match record.message.as_ref()?.content.as_ref()? {
        Content::Text(text) => Some(text.clone()),
        Content::Blocks(blocks) => {
            (blocks.len() == 1 && blocks[0].r#type == "text").then(|| blocks[0].text.clone()).flatten()
        }
    }
}

/// A shell-mode turn (`<bash-input>`, or the `<bash-stdout>`/`<bash-stderr>` that follows it)
/// as its own items. Null for any other turn; the thread pairs the two turns by order.
fn shell_items(uuid: Option<&str>, text: &str, at: i64) -> Option<Vec<ChatItem>> {
    let uuid = uuid.filter(|id| !id.is_empty())?;
    let (command, output) = shell_parts(text)?;
    let mut items = Vec::new();
    if let Some(command) = command {
        items.push(item(uuid, 0, "shell", &command, None, None, false, at));
    }
    if let Some((stdout, stderr)) = output {
        let mut it = item(uuid, items.len(), "shellout", &stdout, None, None, false, at);
        it.stderr = (!stderr.is_empty()).then_some(stderr);
        items.push(it);
    }
    Some(items)
}

/// A shell stream's stdout and stderr.
type ShellStreams = (String, String);

/// A shell-mode exchange, as Claude records it: the command, the output, or both.
fn shell_parts(text: &str) -> Option<(Option<String>, Option<ShellStreams>)> {
    let mut rest = text.trim();
    let mut command = None;
    if let Some(after) = rest.strip_prefix("<bash-input>") {
        let (inner, tail) = after.split_once("</bash-input>")?;
        command = Some(inner.trim().to_string());
        rest = tail.trim();
    }
    if rest.is_empty() {
        return command.map(|command| (Some(command), None));
    }
    let stdout = element(rest, "bash-stdout");
    let stderr = element(rest, "bash-stderr");
    if stdout.is_none() && stderr.is_none() {
        return None;
    }
    let output = (shell_text(stdout), shell_text(stderr));
    Some((command, Some(output)))
}

/// A shell output stream as the block shows it: no colour codes, no wrapper tags, and nothing
/// for Claude's "no output" note.
fn shell_text(raw: Option<String>) -> String {
    let Some(raw) = raw else { return String::new() };
    let body = raw.strip_prefix("<persisted-output>").map(|r| r.split_once("</persisted-output>").map(|p| p.0).unwrap_or(r)).unwrap_or(&raw);
    let text = strip_ansi(&unescape_shell(body)).trim().to_string();
    if text == "(Bash completed with no output)" { String::new() } else { text }
}

/// Undo the escaping Claude puts on a shell output (`&amp;` last, so `&amp;lt;` stays `&lt;`).
fn unescape_shell(text: &str) -> String {
    text.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
}

/// A slash command's output record: the text inside its stdout/stderr tags.
fn command_note(text: &str) -> Option<String> {
    let trimmed = text.trim();
    for tag in ["local-command-stdout", "local-command-stderr"] {
        let Some(inner) = element(trimmed, tag) else { continue };
        let plain = strip_ansi(&inner).replace('`', "");
        let plain = plain.trim();
        if !plain.is_empty() {
            return Some(plain.to_string());
        }
    }
    None
}

/// A line with its ANSI escape sequences removed; the transcript holds what the terminal printed.
fn strip_ansi(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    let mut chars = text.chars();
    while let Some(c) = chars.next() {
        if c != '\u{1b}' {
            out.push(c);
            continue;
        }
        if chars.next() == Some('[') {
            for c in chars.by_ref() {
                if ('@'..='~').contains(&c) {
                    break;
                }
            }
        }
    }
    out
}

/// A background task's end, kept as a hidden item the card of its call reads.
fn task_notice(record: &Record, at: i64) -> Option<ChatItem> {
    let status = record.status.as_deref()?.trim().to_string();
    let tool_use_id = record.tool_use_id.as_deref().map(str::trim).filter(|id| !id.is_empty());
    let task_id = record.task_id.as_deref().map(str::trim).unwrap_or_default();
    // The same task may notify more than once (an agent resumed); the id lets the last win.
    let id = format!("notice:{}:{task_id}:{status}", tool_use_id.unwrap_or_default());
    let text = record.result.clone().or_else(|| record.summary.clone()).unwrap_or_default();
    let mut it = item(&id, 0, "notice", &text, None, None, is_failed_status(&status), at);
    it.tool_use_id = tool_use_id.map(str::to_owned);
    Some(it)
}

fn is_failed_status(status: &str) -> bool {
    matches!(status, "failed" | "error" | "killed" | "cancelled" | "canceled")
}

/// A user turn Claude wrote as plumbing, not the person: `isMeta`, a compaction summary, a
/// system-injected prompt, or a non-human origin (task notification, peer message).
fn harness_line(record: &Record) -> bool {
    record.is_meta
        || record.is_compact_summary
        || record.prompt_source.as_deref() == Some("system")
        || record.origin.as_ref().and_then(|o| o.kind.as_deref()).is_some_and(|k| k != "human")
}

/// Whether the turn's structured fields mark it as typed by a person.
fn typed_line(record: &Record) -> bool {
    if harness_line(record) {
        return false;
    }
    if record.prompt_id.as_deref().is_some_and(|id| !id.is_empty()) {
        return true;
    }
    record.origin.as_ref().and_then(|o| o.kind.as_deref()) == Some("human")
}

fn typed_attachment(attachment: &Attachment) -> bool {
    attachment.origin.as_ref().and_then(|o| o.kind.as_deref()) == Some("human")
}

/// One user text item after Claude's wrapper tags are read, or none when the turn was only
/// harness content.
fn visible_user(uuid: &str, i: usize, text: &str, typed: bool, at: i64) -> Option<ChatItem> {
    let text = claude_user_text(text, typed)?;
    Some(item(uuid, i, "user", &text, None, None, false, at))
}

/// A message the person queued mid-turn, from the record that announced it and the attachment
/// that delivered it. The id comes from the text itself: the two records describe one message.
fn queued(record_type: &str, record: &Record, at: i64) -> Option<ChatItem> {
    let (raw, typed) = match record_type {
        // Only the send matters; a `remove` is the queue handing the message over, not an edit.
        "queue-operation" if record.operation.as_deref() == Some("enqueue") => {
            let text = record.content.as_deref()?;
            // A task notification is queued through the same channel; it is the harness's own
            // turn and must not become "you: <task-notification>…" in the chat.
            let head = text.trim_start();
            if head.starts_with("<task-notification") || head.starts_with("<agent-message") {
                return None;
            }
            (text, true)
        }
        "attachment" if record.attachment.as_ref().is_some_and(|a| a.r#type == "queued_command") => {
            let attachment = record.attachment.as_ref()?;
            // Task notifications reach the turn through this same attachment; they are the
            // harness's own and stay hidden. Older records carry no commandMode at all.
            if attachment.command_mode.as_deref().is_some_and(|mode| mode != "prompt") {
                return None;
            }
            (attachment.prompt.as_deref()?, typed_attachment(attachment))
        }
        _ => return None,
    };
    let text = claude_user_text(raw, typed)?;
    Some(item(&format!("queued:{text}"), 0, "user", &text, None, None, false, at))
}

/// A user turn's blocks: its words and pictures are one entry — a message with three pasted
/// images is one bubble, not four — while each tool result stays its own hidden item.
fn user_items(uuid: &str, blocks: &[Block], typed: bool, at: i64) -> Vec<ChatItem> {
    let mut items = Vec::new();
    let message_at = blocks.iter().position(|b| b.r#type == "text" || b.r#type == "image");
    if let Some(first) = message_at {
        let text = blocks
            .iter()
            .filter(|b| b.r#type == "text")
            .filter_map(|b| b.text.as_deref())
            .collect::<Vec<_>>()
            .join("\n");
        let images: Vec<ChatImage> = blocks.iter().filter_map(image_block).collect();
        let visible = claude_user_text(&text, typed);
        if visible.is_some() || !images.is_empty() {
            let mut it = item(uuid, first, "user", visible.as_deref().unwrap_or_default(), None, None, false, at);
            it.images = images;
            items.push(it);
        }
    }
    for (i, b) in blocks.iter().enumerate() {
        if b.r#type == "tool_result" {
            let mut it = item(uuid, i, "result", &flatten(b.content.as_ref()), None, None, b.is_error.unwrap_or(false), at);
            it.tool_use_id = tool_use_id(b.tool_use_id.as_deref());
            // A picture a tool handed back (Claude Code's Read of an image file): the phone draws
            // it under the call, the way the desktop terminal shows it inline.
            it.images = result_images(b.content.as_ref());
            items.push(it);
        }
    }
    items
}

/// Pictures inside a tool result's content array, when the transcript embedded their bytes.
fn result_images(content: Option<&Value>) -> Vec<ChatImage> {
    let Some(blocks) = content.and_then(Value::as_array) else { return Vec::new() };
    blocks
        .iter()
        .filter(|b| b["type"].as_str() == Some("image"))
        .filter_map(|b| {
            let src = &b["source"];
            if src["type"].as_str() != Some("base64") {
                return None;
            }
            let data = src["data"].as_str().filter(|d| !d.is_empty())?;
            let media_type = src["media_type"].as_str().unwrap_or("image/png").to_string();
            Some(ChatImage { media_type, data: data.to_string() })
        })
        .collect()
}

/// An image block's bytes, when the transcript embedded them rather than naming a file.
fn image_block(b: &Block) -> Option<ChatImage> {
    if b.r#type != "image" {
        return None;
    }
    let src = b.source.as_ref()?;
    if src.kind != "base64" {
        return None;
    }
    let data = src.data.as_deref().filter(|d| !d.is_empty())?;
    Some(ChatImage { media_type: src.media_type.clone().unwrap_or_else(|| "image/png".to_string()), data: data.to_string() })
}

fn assistant_block(uuid: &str, i: usize, b: &Block, at: i64) -> Option<ChatItem> {
    match b.r#type.as_str() {
        "text" => Some(item(uuid, i, "assistant", b.text.as_deref().unwrap_or_default(), None, None, false, at)),
        "thinking" => Some(item(uuid, i, "thinking", b.thinking.as_deref().unwrap_or_default(), None, None, false, at)),
        "tool_use" => {
            let mut it = item(uuid, i, "tool", "", b.name.clone(), b.input.as_ref().map(Value::to_string), false, at);
            it.tool_use_id = tool_use_id(b.id.as_deref());
            Some(it)
        }
        _ => None,
    }
}

/// A transcript id as one is carried: an empty or missing one links nothing.
fn tool_use_id(id: Option<&str>) -> Option<String> {
    id.map(str::trim).filter(|id| !id.is_empty()).map(str::to_owned)
}

#[allow(clippy::too_many_arguments)]
fn item(uuid: &str, i: usize, kind: &str, text: &str, tool: Option<String>, input_json: Option<String>, is_error: bool, at_ms: i64) -> ChatItem {
    ChatItem {
        // The transcript's own uuid, so a replay of the same record updates this item.
        id: format!("{uuid}:{i}"),
        kind: kind.to_string(),
        text: cut(text),
        tool,
        input_json: input_json.map(|json| cut(&json)),
        tool_use_id: None,
        is_error,
        images: Vec::new(),
        stderr: None,
        at_ms,
    }
}

/// A tool result's content as text: a plain string as is, an array's text blocks joined, and
/// an image where one was pasted.
fn flatten(content: Option<&Value>) -> String {
    match content {
        None | Some(Value::Null) => String::new(),
        Some(Value::String(s)) => s.clone(),
        Some(Value::Array(blocks)) => blocks
            .iter()
            .map(|b| match b["type"].as_str() {
                Some("text") => b["text"].as_str().unwrap_or_default().to_string(),
                // A picture is carried whole as an image, not as a word in the text.
                Some("image") => String::new(),
                _ => String::new(),
            })
            .filter(|s| !s.is_empty())
            .collect::<Vec<_>>()
            .join("\n"),
        Some(other) => other.to_string(),
    }
}

/// `text` cut to [`MAX_TEXT`] characters, the last an ellipsis when it was cut.
fn cut(text: &str) -> String {
    if text.len() <= MAX_TEXT {
        return text.to_string();
    }
    let mut out: String = text.chars().take(MAX_TEXT - 1).collect();
    out.push('…');
    out
}

/// A transcript timestamp (`2026-12-16T03:20:51.597Z`) in unix ms. Records Claude writes are
/// always UTC; anything else yields `None` and the item keeps time 0.
fn parse_time(s: &str) -> Option<i64> {
    let b = s.as_bytes();
    if b.len() < 20 || b[4] != b'-' || b[7] != b'-' || b[10] != b'T' || b[13] != b':' || b[16] != b':' {
        return None;
    }
    let num = |from: usize, to: usize| -> Option<i64> { s.get(from..to)?.parse().ok() };
    let (y, mo, d) = (num(0, 4)?, num(5, 7)?, num(8, 10)?);
    let (h, mi, sec) = (num(11, 13)?, num(14, 16)?, num(17, 19)?);
    if !(1..=12).contains(&mo) || !(1..=31).contains(&d) || h > 23 || mi > 59 || sec > 60 {
        return None;
    }
    let mut at = 19;
    let mut ms = 0;
    if b.get(at) == Some(&b'.') {
        at += 1;
        let start = at;
        while at < b.len() && b[at].is_ascii_digit() {
            at += 1;
        }
        let frac = &s[start..at];
        if frac.is_empty() {
            return None;
        }
        // Only milliseconds are kept, with the rest of the fraction cut off.
        let mut value = 0;
        for (i, c) in frac.chars().take(3).enumerate() {
            value += (c as i64 - i64::from(b'0')) * 10i64.pow(2 - i as u32);
        }
        ms = value;
    }
    if b.get(at) != Some(&b'Z') {
        return None;
    }
    let days = days_from_civil(y, mo, d);
    Some((days * 86_400 + h * 3600 + mi * 60 + sec) * 1000 + ms)
}

/// Days since 1970-01-01 for a proleptic Gregorian date (Howard Hinnant's `days_from_civil`).
pub(crate) fn days_from_civil(y: i64, m: i64, d: i64) -> i64 {
    let y = if m <= 2 { y - 1 } else { y };
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

#[cfg(test)]
mod tests {
    use super::*;

    fn kinds(items: &[ChatItem]) -> Vec<&str> {
        items.iter().map(|i| i.kind.as_str()).collect()
    }

    #[test]
    fn windows_paths_are_told_apart() {
        // The reader is a POSIX shell script; a Windows pane must not be handed one.
        assert!(is_windows_path(r"C:\Users\dujun"));
        assert!(is_windows_path(r"C:\Users\dujun\AppData\Roaming\npm"));
        assert!(is_windows_path("C:/Users/dujun"));
        assert!(!is_windows_path("/Users/jundu"));
        assert!(!is_windows_path("/home/dujun"));
        assert!(!is_windows_path(""));
        // A bare drive letter with no colon is a POSIX name, not a drive.
        assert!(!is_windows_path("c/Users/dujun"));
    }

    #[test]
    fn a_typed_prompt_becomes_a_user_item() {
        let line = r#"{"type":"user","uuid":"u1","timestamp":"2026-12-16T03:20:51.597Z","message":{"role":"user","content":"hello there"}}"#;
        let items = parse_line(line);
        assert_eq!(kinds(&items), ["user"]);
        assert_eq!(items[0].text, "hello there");
        assert_eq!(items[0].id, "u1:0");
        assert_eq!(items[0].at_ms, 1_797_391_251_597);
        assert!(!items[0].is_error);
    }

    #[test]
    fn a_message_queued_mid_turn_shows_once_at_the_moment_it_was_typed() {
        // The enqueue record is the send; the attachment is the same text reaching the turn.
        let enqueue = r#"{"type":"queue-operation","operation":"enqueue","timestamp":"2026-12-16T13:00:55.959Z","sessionId":"s","content":"这个bash可以不用显示"}"#;
        let attachment = r#"{"parentUuid":"p","isSidechain":false,"attachment":{"type":"queued_command","prompt":"这个bash可以不用显示","source_uuid":"x"},"type":"attachment","uuid":"e3432ac5","timestamp":"2026-12-16T13:00:58.000Z"}"#;
        let first = parse_line(enqueue);
        assert_eq!(kinds(&first), ["user"]);
        assert_eq!(first[0].text, "这个bash可以不用显示");
        assert_eq!(first[0].id, "queued:这个bash可以不用显示:0");
        let delivered = parse_line(attachment);
        assert_eq!(delivered[0].id, first[0].id, "the two records describe one message");
        // The queue handing the message over is not an edit of it.
        let remove = r#"{"type":"queue-operation","operation":"remove","timestamp":"2026-12-16T13:01:30.894Z","sessionId":"s","content":"这个bash可以不用显示","reason":"absorbed_mid_turn"}"#;
        assert!(parse_line(remove).is_empty());
        // An attachment of another kind is not a message.
        let other = r#"{"type":"attachment","uuid":"u9","attachment":{"type":"file","path":"/x"}}"#;
        assert!(parse_line(other).is_empty());
        // The user turn that delivered the queued message repeats it; the enqueue already showed it.
        let delivered = r#"{"type":"user","uuid":"u8","promptSource":"queued","origin":{"kind":"human"},"message":{"role":"user","content":"这个bash可以不用显示"}}"#;
        assert!(parse_line(delivered).is_empty(), "the queue record is the one that shows it");
    }

    #[test]
    fn harness_turns_stay_out_of_the_chat() {
        // Task notifications and other injected turns are the harness's, not the person's.
        for line in [
            r#"{"type":"user","uuid":"h1","origin":{"kind":"task-notification"},"message":{"role":"user","content":"<task-notification>\\n<status>completed</status>\\n</task-notification>"}}"#,
            r#"{"type":"user","uuid":"h2","promptSource":"system","message":{"role":"user","content":"<task-notification>done</task-notification>"}}"#,
            r#"{"type":"user","uuid":"h3","isMeta":true,"message":{"role":"user","content":"skill body"}}"#,
            r#"{"type":"user","uuid":"h4","isCompactSummary":true,"message":{"role":"user","content":"summary of earlier"}}"#,
            r#"{"type":"attachment","uuid":"h5","attachment":{"type":"queued_command","prompt":"<task-notification>done</task-notification>","commandMode":"task-notification"}}"#,
            r#"{"type":"user","uuid":"h6","message":{"role":"user","content":"<local-command-stdout>Set effort level</local-command-stdout>"}}"#,
            r#"{"type":"queue-operation","operation":"enqueue","timestamp":"2026-12-16T15:26:43.924Z","content":"<task-notification>\n<status>completed</status>\n</task-notification>"}"#,
        ] {
            assert!(parse_line(line).is_empty(), "{line}");
        }
        // A typed turn keeps its text, unwraps pasted content, and reads commands and shell mode.
        let pasted = r#"{"type":"user","uuid":"p1","origin":{"kind":"human"},"message":{"role":"user","content":"<pasted_content id=\"1\">hello there</pasted_content id=\"1\"> and more"}}"#;
        let items = parse_line(pasted);
        assert_eq!(items[0].text, "hello there and more");
        let command = r#"{"type":"user","uuid":"p2","message":{"role":"user","content":"<command-name>/model</command-name><command-args>opus</command-args>"}}"#;
        assert_eq!(parse_line(command)[0].text, "/model opus");
        let shell = r#"{"type":"user","uuid":"p3","message":{"role":"user","content":"<bash-input>ls -la</bash-input>"}}"#;
        let items = parse_line(shell);
        assert_eq!(kinds(&items), ["shell"]);
        assert_eq!(items[0].text, "ls -la");
        // A person who pastes a task notification typed it, so it stays.
        let typed = r#"{"type":"user","uuid":"p4","origin":{"kind":"human"},"message":{"role":"user","content":"<task-notification>pasted</task-notification>"}}"#;
        assert_eq!(parse_line(typed)[0].text, "<task-notification>pasted</task-notification>");
        // A queued command attachment without commandMode (older Claude) is still a message.
        let queued = r#"{"type":"attachment","uuid":"p5","attachment":{"type":"queued_command","prompt":"排队的一句话","origin":{"kind":"human"}}}"#;
        assert_eq!(parse_line(queued)[0].text, "排队的一句话");
    }


    #[test]
    fn command_outputs_shell_outputs_and_task_notices_are_read() {
        // A slash command's output, in the system record newer Claude versions write.
        let note = r#"{"type":"system","subtype":"local_command","uuid":"s1","timestamp":"2026-12-16T13:38:33.109Z","content":"<local-command-stdout>Set effort level to \u001b[1mmedium\u001b[22m</local-command-stdout>"}"#;
        let items = parse_line(note);
        assert_eq!(kinds(&items), ["note"]);
        assert_eq!(items[0].text, "Set effort level to medium");
        // A shell command's output: stdout in the text, stderr apart, Claude's escaping undone.
        let output = r#"{"type":"user","uuid":"b1","message":{"role":"user","content":"<bash-stdout>main -&gt; main</bash-stdout><bash-stderr>warning</bash-stderr>"}}"#;
        let items = parse_line(output);
        assert_eq!(kinds(&items), ["shellout"]);
        assert_eq!(items[0].text, "main -> main");
        assert_eq!(items[0].stderr.as_deref(), Some("warning"));
        // A command that printed nothing is an empty block, not a line saying so.
        let empty = r#"{"type":"user","uuid":"b2","message":{"role":"user","content":"<bash-stdout>(Bash completed with no output)</bash-stdout><bash-stderr></bash-stderr>"}}"#;
        let items = parse_line(empty);
        assert_eq!(kinds(&items), ["shellout"]);
        assert_eq!(items[0].text, "");
        assert_eq!(items[0].stderr, None);
        // A background task's end carries the call it belongs to and its report.
        let notice = r#"{"type":"task_notice","uuid":"n1","timestamp":"2026-12-16T03:30:43.433Z","toolUseId":"call_1","taskId":"ac6","status":"completed","summary":"Agent finished","result":"报告正文"}"#;
        let items = parse_line(notice);
        assert_eq!(kinds(&items), ["notice"]);
        assert_eq!(items[0].tool_use_id.as_deref(), Some("call_1"));
        assert_eq!(items[0].text, "报告正文");
        assert!(!items[0].is_error);
        let failed = r#"{"type":"task_notice","uuid":"n2","toolUseId":"call_2","taskId":"ac7","status":"failed","result":"boom"}"#;
        assert!(parse_line(failed)[0].is_error);
        // The model and effort an assistant turn reports ride with the parse, not the items.
        let assistant = r#"{"type":"assistant","uuid":"a9","effort":"high","message":{"model":"claude-opus-5","content":[{"type":"text","text":"hi"}]}}"#;
        let parsed = parse_record(assistant);
        assert_eq!(parsed.model.as_deref(), Some("claude-opus-5"));
        assert_eq!(parsed.effort.as_deref(), Some("high"));
        assert_eq!(parsed.items.len(), 1);
        // A harness pseudo-model (`<synthetic>`) is bookkeeping, not what the agent runs at.
        let synthetic = r#"{"type":"assistant","uuid":"a10","message":{"model":"<synthetic>","content":[{"type":"text","text":"ok"}]}}"#;
        assert_eq!(parse_record(synthetic).model, None);
    }

    #[test]
    fn an_assistant_turn_splits_into_thinking_text_and_tool_items() {
        let line = r#"{"type":"assistant","uuid":"a1","timestamp":"2026-12-16T03:20:51.597Z","message":{"role":"assistant","content":[{"type":"thinking","thinking":"let me look"},{"type":"text","text":"On it."},{"type":"tool_use","id":"toolu_1","name":"Bash","input":{"command":"ls -la"}}]}}"#;
        let items = parse_line(line);
        assert_eq!(kinds(&items), ["thinking", "assistant", "tool"]);
        assert_eq!(items[0].text, "let me look");
        assert_eq!(items[1].text, "On it.");
        assert_eq!(items[2].tool.as_deref(), Some("Bash"));
        assert_eq!(items[2].input_json.as_deref(), Some(r#"{"command":"ls -la"}"#));
        assert_eq!(items.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(), ["a1:0", "a1:1", "a1:2"]);
        // The call's own id is carried; the other items link nothing.
        assert_eq!(items[2].tool_use_id.as_deref(), Some("toolu_1"));
        assert_eq!([items[0].tool_use_id.as_deref(), items[1].tool_use_id.as_deref()], [None, None]);
    }

    #[test]
    fn a_tool_result_keeps_its_text_and_error_flag() {
        let string = r#"{"type":"user","uuid":"u2","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_1","content":"total 0"}]}}"#;
        let items = parse_line(string);
        assert_eq!(kinds(&items), ["result"]);
        assert_eq!(items[0].text, "total 0");
        assert!(!items[0].is_error);
        assert_eq!(items[0].tool_use_id.as_deref(), Some("toolu_1"));

        let blocks = r#"{"type":"user","uuid":"u3","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_2","is_error":true,"content":[{"type":"text","text":"boom"},{"type":"image","source":{}}]}]}}"#;
        let items = parse_line(blocks);
        assert_eq!(items[0].text, "boom");
        assert!(items[0].is_error);
        assert_eq!(items[0].tool_use_id.as_deref(), Some("toolu_2"));

        // A Read of an image hands its bytes back as a picture: kept on the result, not in the text.
        let picture = r#"{"type":"user","uuid":"u4","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_3","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"aGk="}}]}]}}"#;
        let items = parse_line(picture);
        assert_eq!(items[0].text, "");
        assert_eq!(items[0].images.len(), 1);
        assert_eq!((items[0].images[0].media_type.as_str(), items[0].images[0].data.as_str()), ("image/png", "aGk="));
    }

    #[test]
    fn a_turn_end_marks_the_agents_last_word() {
        let end = r#"{"type":"system","subtype":"turn_duration","uuid":"td1","timestamp":"2026-12-17T06:52:55.430Z","durationMs":1000}"#;
        let items = parse_line(end);
        assert_eq!(kinds(&items), ["turn_end"]);
        assert_eq!(items[0].id, "td1:0");
        // Other system records stay out of the timeline.
        let other = r#"{"type":"system","subtype":"stop_hook_summary","uuid":"sh1"}"#;
        assert!(parse_line(other).is_empty());
    }

    #[test]
    fn a_call_and_its_result_pair_by_id() {
        let call = r#"{"type":"assistant","uuid":"a1","message":{"content":[{"type":"tool_use","id":"toolu_9","name":"AskUserQuestion","input":{"questions":[]}}]}}"#;
        let answer = r#"{"type":"user","uuid":"u1","message":{"content":[{"type":"tool_result","tool_use_id":"toolu_9","content":"Your questions have been answered: \"Which color?\"=\"Red\"."}]}}"#;
        let items = [parse_line(call), parse_line(answer)].concat();
        assert_eq!(items[0].tool_use_id, items[1].tool_use_id, "a natural-language result still pairs with its call");
        // A record that names no call links nothing, and ids are never invented.
        let bare = r#"{"type":"assistant","uuid":"a2","message":{"content":[{"type":"tool_use","name":"Bash","input":{}}]}}"#;
        let answered = r#"{"type":"user","uuid":"u2","message":{"content":[{"type":"tool_result","content":"ok"}]}}"#;
        assert_eq!(parse_line(bare)[0].tool_use_id, None);
        assert_eq!(parse_line(answered)[0].tool_use_id, None);
        // An empty id on the wire is the same as none.
        let empty = r#"{"type":"user","uuid":"u3","message":{"content":[{"type":"tool_result","tool_use_id":"","content":"ok"}]}}"#;
        assert_eq!(parse_line(empty)[0].tool_use_id, None);
    }

    #[test]
    fn a_pasted_image_rides_its_user_message_as_bytes() {
        let line = r#"{"type":"user","uuid":"u10","origin":{"kind":"human"},"message":{"role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"aGk="}},{"type":"text","text":"看看这张图"},{"type":"tool_result","tool_use_id":"t1","content":"ok"}]}}"#;
        let items = parse_line(line);
        assert_eq!(kinds(&items), ["user", "result"]);
        assert_eq!(items[0].id, "u10:0", "pictures and words are one message");
        assert_eq!(items[0].text, "看看这张图");
        assert_eq!(items[0].images.len(), 1);
        assert_eq!((items[0].images[0].media_type.as_str(), items[0].images[0].data.as_str()), ("image/png", "aGk="));
        // A message that is only a picture still exists, even with no words.
        let picture = r#"{"type":"user","uuid":"u11","origin":{"kind":"human"},"message":{"role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"aGk="}}]}}"#;
        let items = parse_line(picture);
        assert_eq!(kinds(&items), ["user"]);
        assert!(items[0].text.is_empty());
        assert_eq!(items[0].images.len(), 1);
        // A path reference is not bytes and is not invented into a picture.
        let path = r#"{"type":"user","uuid":"u12","message":{"content":[{"type":"image","source":{"type":"file","path":"/tmp/x.png"}}]}}"#;
        assert!(parse_line(path).is_empty());
    }

    #[test]
    fn meta_records_subagent_turns_and_junk_are_skipped() {
        for line in [
            r#"{"type":"last-prompt","leafUuid":"x","sessionId":"s"}"#,
            r#"{"type":"custom-title","customTitle":"title","sessionId":"s"}"#,
            r#"{"type":"api-request","uuid":"r1","message":{"content":[{"type":"text","text":"hidden"}]}}"#,
            r#"{"type":"attachment","uuid":"at1","attachment":{"type":"hook_success"}}"#,
            r#"{"type":"assistant","isSidechain":true,"uuid":"side","message":{"content":[{"type":"text","text":"sub"}]}}"#,
            r#"{"type":"system","uuid":"sys1","message":{"content":"hi"}}"#,
            r#"{"type":"assistant","uuid":"","message":{"content":[{"type":"text","text":"no id"}]}}"#,
            r#"{"type":"assistant","uuid":"a9"}"#,
            "not json",
            r#"rexc-pane:a1d6659a-0ac6-49c2-a06f-9bf4b4c4937d"#,
        ] {
            assert!(parse_line(line).is_empty(), "{line}");
        }
    }

    #[test]
    fn a_replay_of_the_same_line_yields_the_same_ids() {
        let line = r#"{"type":"assistant","uuid":"a1","message":{"content":[{"type":"text","text":"x"}]}}"#;
        assert_eq!(parse_line(line), parse_line(line));
    }

    #[test]
    fn long_text_and_arguments_are_cut() {
        let long = "x".repeat(MAX_TEXT + 500);
        let block = Block { r#type: "tool_use".into(), name: Some("Write".into()), input: Some(json!({"content": long.clone()})), ..Default::default() };
        let item = assistant_block("a1", 0, &block, 0).unwrap();
        assert_eq!(item.input_json.as_ref().unwrap().chars().count(), MAX_TEXT);
        assert!(item.input_json.unwrap().ends_with('…'));
        let block = Block { r#type: "text".into(), text: Some("é".repeat(MAX_TEXT + 1)), ..Default::default() };
        let item = assistant_block("a1", 0, &block, 0).unwrap();
        assert_eq!(item.text.chars().count(), MAX_TEXT, "cut by characters, never mid-character");
        assert!(item.text.ends_with('…'));
        // A text of exactly the limit is left alone.
        let exact = "y".repeat(MAX_TEXT);
        let block = Block { r#type: "text".into(), text: Some(exact.clone()), ..Default::default() };
        assert_eq!(assistant_block("a1", 0, &block, 0).unwrap().text, exact);
    }

    #[test]
    fn timestamps_parse_as_utc_milliseconds() {
        assert_eq!(parse_time("1970-01-01T00:00:00.000Z"), Some(0));
        assert_eq!(parse_time("2026-12-16T03:20:51.597Z"), Some(1_797_391_251_597));
        assert_eq!(parse_time("2024-02-29T23:59:59.999Z"), Some(1_709_251_199_999));
        // A fraction may be shorter or longer than milliseconds.
        assert_eq!(parse_time("1970-01-01T00:00:00.5Z"), Some(500));
        assert_eq!(parse_time("1970-01-01T00:00:01.234567Z"), Some(1234));
        // Anything that is not a UTC stamp yields nothing rather than a wrong time.
        assert_eq!(parse_time("2026-12-16T03:20:51.597+08:00"), None);
        assert_eq!(parse_time("2026-12-16 03:20:51"), None);
        assert_eq!(parse_time("yesterday"), None);
        assert_eq!(parse_time("2026-13-16T03:20:51.597Z"), None);
    }

    #[test]
    fn the_header_says_whether_and_why_the_reader_found_a_transcript() {
        assert_eq!(header("rexc-pane:a1d6659a"), Some(Ok(false)));
        assert_eq!(header("rexc-pane-compact\r\nrexc-pane:a1d6659a"), Some(Ok(true)));
        assert_eq!(header("Last login: today\r\nrexc-pane:a1d6659a"), Some(Ok(false)));
        assert_eq!(header("rexc-pane-fail:no-session"), Some(Err("no-session".into())));
        assert_eq!(header("  rexc-pane-fail:no-transcript  "), Some(Err("no-transcript".into())));
        assert_eq!(header("Last login: today"), None);
        // A failure line wins over the header, whichever came first.
        assert_eq!(header("rexc-pane-fail:no-session\nrexc-pane:x"), Some(Err("no-session".into())));
    }

    #[test]
    fn a_compacted_replay_arrives_in_one_batch_when_the_reader_is_ready() {
        let line = |u: &str| format!(r#"{{"type":"assistant","uuid":"{u}","message":{{"content":[{{"type":"text","text":"{u}"}}]}}}}"#);
        fn feed(replay: &mut Replay, line: &str) -> (bool, Vec<ChatItem>) {
            let mut parsed = parse_record(line);
            match replay.feed(line, &mut parsed) {
                Fed::Items(items) => (false, items),
                Fed::Ready(items) => (true, items),
            }
        }
        let mut replay = Replay::new(true);
        assert!(replay.buffering());
        let (_, held) = feed(&mut replay, &line("a1"));
        assert!(held.is_empty(), "the replay is held until the reader is done");
        let (_, held) = feed(&mut replay, &line("a2"));
        assert!(held.is_empty());
        assert_eq!(replay.pending.len(), 2, "the loading note counts what has arrived");
        let (ready, batch) = feed(&mut replay, "rexc-pane-ready\r");
        assert!(ready, "the ready marker ends the first replay");
        assert_eq!(batch.iter().map(|i| i.id.as_str()).collect::<Vec<_>>(), ["a1:0", "a2:0"]);
        assert!(!replay.buffering());
        // Lines after the ready marker are live tail and go straight through.
        let (_, live) = feed(&mut replay, &line("a3"));
        assert_eq!(live.len(), 1);
        // A fresh stream replays again: hold until its own marker.
        replay.start();
        assert!(replay.buffering());
        let (_, held) = feed(&mut replay, &line("a4"));
        assert!(held.is_empty());
        let (ready, batch) = feed(&mut replay, "rexc-pane-ready");
        assert!(ready);
        assert_eq!(batch.len(), 1);
        // A reader without the compactor feeds the timeline line by line as before.
        let mut fallback = Replay::new(false);
        let (ready, live) = feed(&mut fallback, &line("b1"));
        assert!(!ready);
        assert_eq!(live.len(), 1);
        assert!(!fallback.buffering());
    }

    #[test]
    fn the_reader_script_waits_for_go_and_bounds_its_replay() {
        assert!(READER.contains(r#"tail -c "$2" -F"#), "the fallback replay is bounded by the bytes the client passes");
        assert!(READER.contains("rexc-go*"));
        // The host compacts the transcript before it reaches the terminal; a raw 78 MB
        // transcript held only a few visible messages in a 4 MB tail.
        assert!(READER.contains("command -v python3"));
        assert!(READER.contains(r#"compact "$t" "$2""#));
        assert!(READER.contains(r#"json.dumps(out"#));
        // The compacting reader says it compacts and marks the end of its first replay, so the
        // engine can hand the whole history to the timeline at once.
        assert!(READER.contains("rexc-pane-compact"));
        assert!(READER.contains("rexc-pane-ready"));
        // The alternate screen keeps a reconnect's snapshot small.
        assert!(READER.contains("\\033[?1049h"));
        // The pid names the session file; the transcript is found by the session id in it.
        assert!(READER.contains(".claude/sessions/$1.json"));
        assert!(READER.contains(".claude/projects/*/\"$sid\".jsonl"));
        // Earlier messages are paged backwards from where the first window began.
        assert!(READER.contains("rexc-more*"));
        assert!(READER.contains("rexc-old"));
        assert!(READER.contains("rexc-old-empty"));
        assert!(READER.contains("rexc-page"), "the window start is kept for the next page");
        assert!(READER.contains(r#"python3 - "$1" "$2" "$3" "$4" "$5""#), "the mode, the window state and the reader label reach the compactor");
        // The session's sub-agents are listed as they start and finish, and one can be followed
        // through its own reader mode.
        assert!(READER.contains("rexc-agents:"));
        assert!(READER.contains("rexc-agent"));
        assert!(READER.contains("subagents/\"agent-$3\".jsonl"));
        // A reconnect replays the newest window but keeps the paging cursor where it stopped.
        assert!(READER.contains("prev = read_offset()"));
        // The first window is a fixed number of transcript lines, as herdr-chat opens a
        // thread; the rest pages in as the person scrolls up.
        assert!(READER.contains(r#"compact "$t" "$2" "tail" "$state""#));
        assert!(READER.contains("REPLAY_ITEMS = 300"));
        // The newest screen is written before the page, so a slow link shows something at once.
        assert!(READER.contains(r#"compact "$t" "$2" "peek" "$state" "$0""#));
        assert!(READER.contains("rexc-peek"));
        assert!(READER.contains("rexc-peek-done"));
        // The peek is counted in rendered rows: the whole last turn, then at least a screen
        // and a half, with pictures budgeted apart.
        assert!(READER.contains("def peek(path):"));
        assert!(READER.contains("PEEK_SCREEN_ROWS = 50"));
        assert!(READER.contains("strip_picture_bytes"));
        // Paging walks whole records, in the line count the client names.
        assert!(READER.contains(r#""${cmd#rexc-more }" "older""#));
        assert!(READER.contains("def older(path, lines):"));
        // Pictures are budgeted apart from words: screenshots are as heavy as pages of
        // conversation, and counting them together hid every message around them.
        assert!(READER.contains("REPLAY_PICTURES_BYTES"));
        assert!(READER.contains("strip_pictures"));
        // The desktop's own theme is read on the host when a stream starts, so the app wears
        // it without waiting for someone to change it while the phone is listening.
        assert!(READER.contains("rexc-pane-theme:"));
        assert!(READER.contains("Workspace.darkThemeID"));
    }

    #[test]
    fn a_reader_theme_line_becomes_the_theme_message() {
        let json = r##"{"v":1,"name":"Termius Dark","background":"#141729",
            "foreground":"#21b568","palette":["#343851","#f24e50","#008463","#eca855"]}"##;
        let theme = reader_theme(json).expect("a theme");
        assert_eq!(theme.foreground, Rgb::parse_hex("#21b568"));
        assert_eq!(theme.background, Rgb::parse_hex("#141729"));
        assert_eq!(theme.palette, [(0, Rgb::parse_hex("#343851").unwrap()), (1, Rgb::parse_hex("#f24e50").unwrap()), (2, Rgb::parse_hex("#008463").unwrap()), (3, Rgb::parse_hex("#eca855").unwrap())]);
        // A line with no colors, or no palette, is not a theme.
        assert!(reader_theme(r##"{"v":1}"##).is_none());
        assert!(reader_theme(r##"{"background":"#141729","palette":[]}"##).is_none());
        assert!(reader_theme("not json").is_none());
    }

    #[test]
    fn the_timeline_keeps_at_most_max_items() {
        let items: Vec<ChatItem> = (0..PANE_MAX_ITEMS + 10)
            .map(|i| item("u", i, "user", "x", None, None, false, 0))
            .collect();
        let mut timeline = Vec::new();
        let mut remove = Vec::new();
        timeline.extend(items);
        trim_items(&mut timeline, &mut remove);
        assert_eq!(timeline.len(), PANE_MAX_ITEMS);
        assert_eq!(remove, ["u:0", "u:1", "u:2", "u:3", "u:4", "u:5", "u:6", "u:7", "u:8", "u:9"]);
    }

    #[test]
    fn flatten_reads_strings_arrays_and_nothing() {
        assert_eq!(flatten(None), "");
        assert_eq!(flatten(Some(&Value::Null)), "");
        assert_eq!(flatten(Some(&json!("plain"))), "plain");
        assert_eq!(flatten(Some(&json!([{"type":"text","text":"a"},{"type":"text","text":"b"}]))), "a\nb");
        assert_eq!(flatten(Some(&json!([{"type":"image"}]))), "");
        assert_eq!(flatten(Some(&json!({"odd": 1}))), r#"{"odd":1}"#);
    }
}
