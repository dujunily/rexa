//! Chats: an agent session in a detached block, read as a timeline instead of a screen.
//!
//! `chat-host/host.js` runs in a detached login-shell block on the server and drives Claude
//! Code over its stream-json protocol. The phone reads the block's terminal stream as JSONL
//! ([`rexc_proto::chat`]) and writes ops back with the block's `write` method. This module
//! keeps the local timeline, mirrors the host's state, and survives reconnects: every fresh
//! stream asks for a `history` snapshot and reconciles the timeline with it, because the
//! terminal's scrollback is not the conversation.

use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Duration;

use parking_lot::Mutex;
use rexc_client::{ClientError, Control, DataEvent, DataStream};
use rexc_proto::chat::{self, Record};
use rexc_proto::{TERMINAL_DATA_REF, TERMINAL_SUBPROTOCOL};
use serde_json::{Value, json};
use tokio::sync::mpsc;

use crate::host::HostHandle;
use crate::notify::Notifier;
use crate::upload;
use crate::{EngineError, Event, Result, wait_for_control};

/// The chat host's script, embedded so the app carries no separately shipped asset. It is
/// written to the server when a chat block starts.
const HOST_SCRIPT: &str = include_str!(concat!(env!("CARGO_MANIFEST_DIR"), "/../../chat-host/host.js"));

/// As many items as the host keeps; older ones fall off the front of the timeline.
pub(crate) const MAX_ITEMS: usize = 500;
/// How long opening a chat waits for the host's control connection.
pub(crate) const OPEN_TIMEOUT: Duration = Duration::from_secs(20);
/// How often a chat that lost its stream looks for the host's control connection.
const RETRY: Duration = Duration::from_millis(500);

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ChatPhase {
    /// Nothing runs; the next message starts the agent.
    #[default]
    Idle,
    /// The agent works on a turn.
    Working,
    /// The host (and with it the agent) is gone; the block may still hold the timeline.
    Exited,
}

/// A picture carried by a timeline entry, as the transcript holds it: a base64 image block.
#[derive(Debug, Clone, PartialEq)]
pub struct ChatImage {
    pub media_type: String,
    pub data: String,
}

/// One timeline entry, as the UI shows it. `kind` is `user`, `assistant`, `thinking`, `tool`
/// or `result`.
#[derive(Debug, Clone, PartialEq)]
pub struct ChatItem {
    pub id: String,
    pub kind: String,
    pub text: String,
    /// A tool's name, for `tool` items.
    pub tool: Option<String>,
    /// A tool's arguments as JSON text, for `tool` items.
    pub input_json: Option<String>,
    /// The transcript's id for the tool call: a `tool` item's own call, or the call a `result`
    /// item answers. It is how a result is matched to its call without reading either's text.
    pub tool_use_id: Option<String>,
    pub is_error: bool,
    /// Pictures the person attached to this entry, as the transcript stored them.
    pub images: Vec<ChatImage>,
    /// A shell command's error stream, for `shellout` items; the text carries stdout.
    pub stderr: Option<String>,
    /// When the item was made (unix ms).
    pub at_ms: i64,
}

/// A tool call that waits for the person's approval.
#[derive(Debug, Clone, PartialEq)]
pub struct ChatAsk {
    pub id: String,
    pub tool: String,
    pub input_json: String,
    pub description: Option<String>,
}

/// A sub-agent the session spawned (a Task/Agent tool call), as the host's subagent records
/// describe it. The pane reader lists them oldest first; the timeline shows the running ones
/// at its end and opens one on a tap.
#[derive(Debug, Clone, PartialEq, Default)]
pub struct AgentInfo {
    /// The id the host files the sub-agent's transcript under (its `agent-<id>.jsonl`).
    pub id: String,
    /// What the call was told to do, in the words the transcript shows for the tool call.
    pub description: String,
    /// The sub-agent kind (`general-purpose`, `Explore`, …), for the card's second line.
    pub agent_type: String,
    pub finished: bool,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct ChatState {
    pub phase: ChatPhase,
    pub cwd: String,
    pub model: Option<String>,
    /// The reasoning effort the agent reports (`max`, `high`, …), when it reports one.
    pub effort: Option<String>,
    /// The approval to show; the host lists the count, this is the one asked for most recently.
    pub pending: Option<ChatAsk>,
    /// The session's sub-agents, oldest first; empty until the reader reports any.
    pub agents: Vec<AgentInfo>,
}

/// What one record changes, as the UI applies it: replace or append `upsert` by id, drop
/// `remove`, and replace the state when `state` is here.
#[derive(Debug, Clone, Default)]
struct Delta {
    upsert: Vec<ChatItem>,
    remove: Vec<String>,
    state: Option<ChatState>,
}

impl Delta {
    fn is_empty(&self) -> bool {
        self.upsert.is_empty() && self.remove.is_empty() && self.state.is_none()
    }
}

#[derive(Debug, Default)]
struct Inner {
    items: Vec<ChatItem>,
    state: ChatState,
}

pub struct ChatSession {
    pub id: String,
    pub host: Arc<HostHandle>,
    pub session_id: String,
    pub block_id: String,
    inner: Mutex<Inner>,
    /// Whether a live data stream is attached. Ops still reach the host over the control
    /// connection without one, but nothing the host says comes back — a message sent now
    /// would run unseen — so sends wait for the stream.
    live: AtomicBool,
    /// Whether a stream ever attached. A chat that never came up is replaced on reopen; one
    /// that is merely reconnecting is not, its stream being on its way back.
    ever_live: AtomicBool,
    /// Closing the chat asks the stream task to stop.
    stop: mpsc::UnboundedSender<()>,
    notifier: Notifier,
}

impl ChatSession {
    #[allow(clippy::too_many_arguments)]
    pub fn spawn(id: String, host: Arc<HostHandle>, session_id: &str, block_id: &str, cwd: &str, ticket: String, notifier: Notifier, handle: &tokio::runtime::Handle) -> Arc<Self> {
        let (stop, stopped) = mpsc::unbounded_channel();
        let chat = Arc::new(Self {
            id,
            host,
            session_id: session_id.to_string(),
            block_id: block_id.to_string(),
            inner: Mutex::new(Inner { state: ChatState { cwd: cwd.to_string(), ..Default::default() }, ..Default::default() }),
            live: AtomicBool::new(false),
            ever_live: AtomicBool::new(false),
            stop,
            notifier,
        });
        handle.spawn(run(chat.clone(), ticket, stopped));
        chat
    }

    pub fn items(&self) -> Vec<ChatItem> {
        self.inner.lock().items.clone()
    }

    /// Whether the host is gone, so nothing more will come from this chat.
    pub fn ended(&self) -> bool {
        self.inner.lock().state.phase == ChatPhase::Exited
    }

    /// Whether a data stream is attached, so the host's answers reach this timeline.
    pub fn live(&self) -> bool {
        self.live.load(Ordering::Relaxed)
    }

    /// Whether a stream ever attached. A chat that never got one is the one to replace: its
    /// page would be blank and anything typed into it would go unseen.
    pub fn attached(&self) -> bool {
        self.ever_live.load(Ordering::Relaxed)
    }

    /// Refuse an op the person would not see the result of. Writing it anyway would have the
    /// agent act on a message whose answer goes nowhere, which reads as a lost message.
    fn require_live(&self) -> Result<()> {
        if self.live() {
            Ok(())
        } else {
            Err(EngineError::Chat("the chat is reconnecting; your message was not sent".into()))
        }
    }

    /// Stop reading the stream. The block itself is the caller's to close.
    pub fn close(&self) {
        let _ = self.stop.send(());
    }

    /// The approval was answered: drop it now, so the card clears without waiting for the
    /// host's next state patch (a lost answer only brings a warning toast).
    pub fn resolve_ask(&self, id: &str) {
        let state = {
            let mut inner = self.inner.lock();
            if inner.state.pending.as_ref().is_some_and(|a| a.id == id) {
                inner.state.pending = None;
                Some(inner.state.clone())
            } else {
                None
            }
        };
        if let Some(state) = state {
            self.emit(Delta { state: Some(state), ..Default::default() });
        }
    }

    fn emit(&self, delta: Delta) {
        if delta.is_empty() {
            return;
        }
        self.notifier.emit(Event::Chat { chat_id: self.id.clone(), upsert: delta.upsert, remove: delta.remove, state: delta.state });
    }
}

/// Ensures the chat host is on the server and opens a chat block, returning the block and
/// its first data ticket. `reuse` is a block from an earlier run: it is kept when the server
/// still has it, which restores the conversation instead of starting a new one.
pub(crate) async fn open(host: &HostHandle, session_id: &str, cwd: &str, reuse: Option<&str>) -> Result<(String, String)> {
    let control = wait_for_control(host, OPEN_TIMEOUT).await?;
    // The data connection needs an explicit attach; the host attaches every session when it
    // connects, but one made since then may be missing.
    control.call("session.attach", json!({"session_id": session_id})).await?;
    if let Some(block_id) = reuse {
        // Only a block whose host still runs holds a conversation worth keeping: after a
        // restart of the server the block is gone, and after a crash of the host only its
        // dead terminal remains.
        match control.call_block(session_id, block_id, "process", json!({})).await {
            Ok(v) if v["last_exit"].is_null() => match ticket_of(&control, session_id, block_id).await {
                Ok(ticket) => return Ok((block_id.to_string(), ticket)),
                Err(e) if e.code() == Some("not_found") => {}
                Err(e) => return Err(e.into()),
            },
            Ok(_) => {
                // The host exited; end its stale block so it stops counting against the server.
                if let Err(e) = control.call("block.close", json!({"session_id": session_id, "block_id": block_id})).await {
                    tracing::info!("closing the chat block {block_id} whose host exited: {e}");
                }
            }
            // Unreadable (gone, or the server can't say): a new block is the safe way, and a
            // possibly live host is better left alone than closed on a guess.
            Err(e) => tracing::info!("chat block {block_id}: {e}"),
        }
    }
    let path = upload::install_chat_host(&control, session_id, HOST_SCRIPT.as_bytes()).await?;
    // The chat runs in a window of its own, visible on the desktop: the person watches and
    // steers the same conversation from either side. It takes focus by default, but a chat
    // opened from the phone must not steal the keyboard from whoever is typing there.
    let payload = json!({
        "session_id": session_id,
        "window_label": "chat",
        "focus": false,
        "layout": {"block": {
            "flavor": rexc_proto::SHELL_FLAVOR,
            "label": "chat",
            // No `shell: "none"` on purpose: the program must start from the user's login shell,
            // whose profile holds ANTHROPIC_BASE_URL and the token. The Rex server's own
            // environment has neither. `login` keeps its default (a login shell) for the same
            // reason, and `cwd` is the session's directory the caller passed.
            "options": {"command": ["node", path], "cwd": cwd},
        }},
    });
    let v = control.call("session.new_window", payload).await?;
    let block_id = v["block_ids"].as_array().and_then(|ids| ids.first()).and_then(|b| b.as_str()).filter(|b| !b.is_empty())
        .ok_or_else(|| EngineError::Chat("the server opened no block for the chat".into()))?
        .to_owned();
    let ticket = ticket_of(&control, session_id, &block_id).await?;
    Ok((block_id, ticket))
}

pub(crate) async fn ticket_of(control: &Control, session_id: &str, block_id: &str) -> std::result::Result<String, ClientError> {
    let payload = json!({"session_id": session_id, "block_id": block_id, "data_ref_id": TERMINAL_DATA_REF, "subprotocol": TERMINAL_SUBPROTOCOL});
    let v = control.call("data.connect", payload).await?;
    v["ticket"].as_str().map(str::to_owned).ok_or_else(|| ClientError::Protocol("data.connect returned no ticket".into()))
}

/// A chat op as its wire line: one JSON object, then the newline the host splits on.
fn op_line(op: &Value) -> String {
    let mut line = op.to_string();
    line.push('\n');
    line
}

async fn write_op(chat: &ChatSession, op: Value) -> Result<()> {
    let control = chat.host.control().ok_or(EngineError::Offline)?;
    control.call_block(&chat.session_id, &chat.block_id, "write", json!({"data": op_line(&op)})).await?;
    Ok(())
}

/// Send a message. The host trims it and starts the agent when nothing runs.
pub(crate) async fn say(chat: &ChatSession, text: &str) -> Result<()> {
    chat.require_live()?;
    write_op(chat, json!({"op": "say", "text": text})).await
}

/// Answer a tool approval. An id the host no longer waits on brings a warning toast there,
/// and the caller clears the card regardless.
pub(crate) async fn answer(chat: &ChatSession, id: &str, allow: bool, reason: Option<&str>) -> Result<()> {
    let op = if allow { json!({"op": "allow", "id": id}) } else { json!({"op": "deny", "id": id, "reason": reason.unwrap_or_default()}) };
    write_op(chat, op).await
}

/// Stop the current turn; the host passes the signal to the CLI.
pub(crate) async fn interrupt(chat: &ChatSession) -> Result<()> {
    write_op(chat, json!({"op": "interrupt"})).await
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Flow {
    Continue,
    /// The stream needs a fresh ticket from `data.connect`.
    NeedTicket,
    /// Nothing more comes; the chat is over until reopened.
    End,
}

async fn run(chat: Arc<ChatSession>, first_ticket: String, mut stopped: mpsc::UnboundedReceiver<()>) {
    let endpoint = match chat.host.endpoint() {
        Ok(e) => e,
        Err(e) => {
            tracing::info!("chat {}: {e}", chat.id);
            finish(&chat);
            return;
        }
    };
    let mut stream: Option<(DataStream, mpsc::UnboundedReceiver<DataEvent>)> = None;
    let mut ticket = Some(first_ticket);
    let mut lines = chat::Lines::new();
    loop {
        if let Some(fresh) = ticket.take() {
            lines.reset();
            match &stream {
                Some((s, _)) => s.restart(fresh),
                None => stream = Some(DataStream::open(endpoint.clone(), fresh)),
            }
        }
        let Some((_, events)) = stream.as_mut() else { return };
        let flow = tokio::select! {
            ev = events.recv() => match ev {
                Some(ev) => handle_event(&chat, ev, &mut lines).await,
                None => return,
            },
            _ = stopped.recv() => return,
        };
        match flow {
            Flow::Continue => {}
            Flow::NeedTicket => match next_ticket(&chat, &mut stopped).await {
                Some(fresh) => ticket = Some(fresh),
                None => return,
            },
            Flow::End => return,
        }
    }
}

/// A ticket for a fresh data connection, waiting for the host's control connection when it
/// went away. `None` means the chat was closed while waiting, or its block is gone for good.
async fn next_ticket(chat: &ChatSession, stopped: &mut mpsc::UnboundedReceiver<()>) -> Option<String> {
    loop {
        if let Some(control) = chat.host.control() {
            match ticket_of(&control, &chat.session_id, &chat.block_id).await {
                Ok(ticket) => return Some(ticket),
                Err(e) if e.code() == Some("not_found") => {
                    // The block (or its whole session) is gone; nothing will bring it back.
                    tracing::info!("chat {}: its block is gone", chat.id);
                    finish(chat);
                    return None;
                }
                Err(e) => tracing::debug!("chat {}: data.connect: {e}", chat.id),
            }
        }
        tokio::select! {
            _ = tokio::time::sleep(RETRY) => {}
            _ = stopped.recv() => return None,
        }
    }
}

async fn handle_event(chat: &ChatSession, event: DataEvent, lines: &mut chat::Lines) -> Flow {
    match event {
        DataEvent::Started => {
            chat.live.store(true, Ordering::Relaxed);
            chat.ever_live.store(true, Ordering::Relaxed);
            lines.reset();
            // A fresh stream starts at the terminal's current screen, which this client does
            // not read: ask the host for the timeline instead.
            if let Err(e) = write_op(chat, json!({"op": "history"})).await {
                tracing::info!("chat {}: asking for history: {e}", chat.id);
            }
            Flow::Continue
        }
        DataEvent::Output(bytes) => {
            tracing::trace!("chat {}: {} bytes {:?}", chat.id, bytes.len(), String::from_utf8_lossy(&bytes[..bytes.len().min(160)]));
            for line in lines.feed(&bytes) {
                match chat::parse(&line) {
                    Ok(record) => match apply(chat, record) {
                        Flow::Continue => {}
                        other => return other,
                    },
                    // Shell banners, echoed ops and a newer host's records land here.
                    Err(e) => tracing::debug!("chat {}: unreadable line: {e}", chat.id),
                }
            }
            Flow::Continue
        }
        // The terminal snapshot is screen state, and size, colors and child exits do not
        // shape a timeline.
        DataEvent::Snapshot(_) | DataEvent::Resize { .. } | DataEvent::Theme { .. } | DataEvent::ChildExited { .. } => Flow::Continue,
        DataEvent::Reconnecting => {
            chat.live.store(false, Ordering::Relaxed);
            Flow::Continue
        }
        DataEvent::Resumed => {
            chat.live.store(true, Ordering::Relaxed);
            Flow::Continue
        }
        DataEvent::NeedsTicket => {
            chat.live.store(false, Ordering::Relaxed);
            Flow::NeedTicket
        }
        DataEvent::Ended { reason } => {
            tracing::info!("chat {}: stream ended: {reason}", chat.id);
            chat.live.store(false, Ordering::Relaxed);
            finish(chat);
            Flow::End
        }
    }
}

/// The chat's stream is over for good: say so, so the UI can stop waiting for it.
fn finish(chat: &ChatSession) {
    let state = {
        let mut inner = chat.inner.lock();
        inner.state.phase = ChatPhase::Exited;
        inner.state.clone()
    };
    chat.emit(Delta { state: Some(state), ..Default::default() });
}

/// Applies one record to the timeline and its state, emits what changed, and says whether
/// the stream goes on.
fn apply(chat: &ChatSession, record: Record) -> Flow {
    let (delta, flow) = {
        let mut inner = chat.inner.lock();
        apply_locked(&mut inner, record, &chat.id)
    };
    chat.emit(delta);
    flow
}

fn apply_locked(inner: &mut Inner, record: Record, chat_id: &str) -> (Delta, Flow) {
    let Inner { items, state } = inner;
    match record {
        Record::Hello(h) => {
            tracing::debug!("chat {chat_id}: host up (pid {:?}, cwd {:?})", h.pid, h.cwd);
            (Delta::default(), Flow::Continue)
        }
        Record::Snapshot(s) => (apply_snapshot(items, state, s), Flow::Continue),
        Record::Patch(p) => (apply_patch(items, state, p), Flow::Continue),
        Record::Ask(a) => {
            state.pending = Some(ChatAsk { id: a.id, tool: a.tool, input_json: a.input.map(|v| v.to_string()).unwrap_or_else(|| "{}".into()), description: a.description });
            (Delta { state: Some(state.clone()), ..Default::default() }, Flow::Continue)
        }
        // A toast explains a dropped op or a CLI complaint; the timeline has no entry
        // for it in this phase of the protocol.
        Record::Toast(t) => {
            tracing::info!("chat {chat_id}: {} {}", t.level.as_deref().unwrap_or("toast"), t.text);
            (Delta::default(), Flow::Continue)
        }
        Record::Bye(b) => {
            tracing::info!("chat {chat_id}: host said bye: {}", b.reason.unwrap_or_default());
            state.phase = ChatPhase::Exited;
            (Delta { state: Some(state.clone()), ..Default::default() }, Flow::End)
        }
        Record::Other => (Delta::default(), Flow::Continue),
    }
}

/// A snapshot replaces the timeline: whatever it lacks is gone.
fn apply_snapshot(items: &mut Vec<ChatItem>, state: &mut ChatState, snap: chat::Snapshot) -> Delta {
    let mut next = Vec::new();
    for patch in snap.items {
        upsert(&mut next, patch);
    }
    let mut delta = Delta { remove: items.iter().filter(|old| !next.iter().any(|new| new.id == old.id)).map(|old| old.id.clone()).collect(), ..Default::default() };
    trim(&mut next, &mut delta.remove);
    delta.upsert = next.clone();
    *items = next;
    if let Some(s) = snap.state {
        merge_state(state, s);
    }
    delta.state = Some(state.clone());
    delta
}

fn apply_patch(items: &mut Vec<ChatItem>, state: &mut ChatState, patch: chat::Patch) -> Delta {
    let mut delta = Delta::default();
    for id in &patch.remove {
        if let Some(pos) = items.iter().position(|item| item.id == *id) {
            items.remove(pos);
            delta.remove.push(id.clone());
        }
    }
    for item in patch.upsert {
        delta.upsert.push(upsert(items, item));
    }
    trim(items, &mut delta.remove);
    // An upserted item can be old enough to be trimmed in the same patch; it is gone, not
    // both gone and updated.
    if !delta.remove.is_empty() {
        delta.upsert.retain(|item| !delta.remove.contains(&item.id));
    }
    if let Some(s) = patch.state
        && merge_state(state, s)
    {
        delta.state = Some(state.clone());
    }
    delta
}

/// Applies one patch item: with `d:1` it merges into the item already there, otherwise it
/// replaces by id or appends. Returns the item as the timeline now holds it.
fn upsert(items: &mut Vec<ChatItem>, patch: chat::Item) -> ChatItem {
    // A `d:1` item carries an append instead of a whole item. Thinking that streams on the
    // answer's item becomes a thinking item of its own (`<id>:thinking`): the UI shows the
    // two apart, and the host gives them no separate ids.
    let (id, append) = match (&patch.text_append, &patch.thinking_append) {
        (Some(text), _) => (patch.id.clone(), Some(text)),
        (None, Some(text)) => {
            if patch.kind == "thinking" {
                (patch.id.clone(), Some(text))
            } else {
                (format!("{}:thinking", patch.id), Some(text))
            }
        }
        (None, None) => (patch.id.clone(), None),
    };
    let existing = items.iter().position(|item| item.id == id);
    if patch.d == Some(1)
        && let Some(pos) = existing
    {
        let item = &mut items[pos];
        if let Some(append) = append {
            item.text.push_str(append);
        }
        if let Some(at) = patch.at {
            item.at_ms = at;
        }
        return item.clone();
    }
    let item = ChatItem {
        id: id.clone(),
        kind: if id == patch.id { patch.kind } else { "thinking".into() },
        text: patch.text.or_else(|| append.cloned()).unwrap_or_default(),
        tool: patch.name,
        input_json: patch.input.map(|v| v.to_string()),
        tool_use_id: patch.tool_use_id,
        is_error: patch.is_error.unwrap_or(false),
        images: Vec::new(),
        stderr: None,
        at_ms: patch.at.unwrap_or_else(crate::cache::now_ms),
    };
    match existing {
        Some(pos) => items[pos] = item.clone(),
        None => items.push(item.clone()),
    }
    item
}

/// Drops the oldest items past [`MAX_ITEMS`], naming them in `dropped` so the UI drops them too.
pub(crate) fn trim(items: &mut Vec<ChatItem>, dropped: &mut Vec<String>) {
    if items.len() > MAX_ITEMS {
        let cut = items.len() - MAX_ITEMS;
        dropped.extend(items.drain(..cut).map(|item| item.id));
    }
}

/// Folds a partial state in. False when nothing changed.
fn merge_state(state: &mut ChatState, patch: chat::State) -> bool {
    let mut changed = false;
    if let Some(phase) = patch.phase {
        let phase = match phase.as_str() {
            "working" => ChatPhase::Working,
            "exited" => ChatPhase::Exited,
            _ => ChatPhase::Idle,
        };
        changed |= state.phase != phase;
        state.phase = phase;
    }
    if let Some(cwd) = patch.cwd {
        changed |= state.cwd != cwd;
        state.cwd = cwd;
    }
    // `model` is `Some(None)` when the host sent null, which clears it; absent leaves it.
    if let Some(model) = patch.model {
        changed |= state.model != model;
        state.model = model;
    }
    // The host counts the approvals waiting; none waiting clears the card. It cannot say
    // what the waiting ones are, so a count above zero after a reconnect leaves no card.
    if let Some(pending) = patch.pending
        && pending == 0
    {
        changed |= state.pending.take().is_some();
    }
    changed
}

#[cfg(test)]
mod tests {
    use super::*;

    fn item(id: &str, kind: &str, text: &str) -> ChatItem {
        ChatItem { id: id.into(), kind: kind.into(), text: text.into(), tool: None, input_json: None, tool_use_id: None, is_error: false, images: Vec::new(), stderr: None, at_ms: 1 }
    }

    fn ids(items: &[ChatItem]) -> Vec<&str> {
        items.iter().map(|i| i.id.as_str()).collect()
    }

    fn text_of(items: &[ChatItem], id: &str) -> String {
        items.iter().find(|i| i.id == id).unwrap_or_else(|| panic!("no item {id}")).text.clone()
    }

    #[test]
    fn a_snapshot_replaces_the_timeline_and_names_what_fell_out() {
        let mut items = vec![item("i1", "user", "hi"), item("i2", "assistant", "gone")];
        let mut state = ChatState::default();
        let snap = chat::Snapshot {
            items: vec![
                chat::Item { id: "i1".into(), kind: "user".into(), text: Some("hi".into()), at: Some(5), ..Default::default() },
                chat::Item { id: "i3".into(), kind: "result".into(), text: Some("done".into()), is_error: Some(false), at: Some(6), ..Default::default() },
            ],
            state: Some(chat::State { cwd: Some("/work".into()), phase: Some("idle".into()), ..Default::default() }),
            ..Default::default()
        };
        let delta = apply_snapshot(&mut items, &mut state, snap);
        assert_eq!(ids(&items), ["i1", "i3"]);
        assert_eq!(ids(&delta.upsert), ["i1", "i3"]);
        assert_eq!(delta.remove, ["i2"]);
        assert_eq!(delta.state.as_ref().unwrap().cwd, "/work");
        assert_eq!(state.cwd, "/work");
        assert_eq!(items[0].at_ms, 5);
    }

    #[test]
    fn a_patch_upserts_by_id_and_appends_unknown_ones() {
        let mut items = vec![item("i1", "user", "hi"), item("i2", "assistant", "par")];
        let mut state = ChatState::default();
        let patch = chat::Patch {
            upsert: vec![
                chat::Item { id: "i2".into(), kind: "assistant".into(), text: Some("partial answer".into()), at: Some(9), ..Default::default() },
                chat::Item { id: "i3".into(), kind: "tool".into(), name: Some("Bash".into()), input: Some(json!({"command": "ls"})), at: Some(10), ..Default::default() },
            ],
            ..Default::default()
        };
        let delta = apply_patch(&mut items, &mut state, patch);
        assert_eq!(ids(&items), ["i1", "i2", "i3"], "an existing id keeps its place, a new one appends");
        assert_eq!(items[1].text, "partial answer");
        assert_eq!(items[2].tool.as_deref(), Some("Bash"));
        assert_eq!(items[2].input_json.as_deref(), Some(r#"{"command":"ls"}"#));
        assert_eq!(ids(&delta.upsert), ["i2", "i3"]);
        assert!(delta.state.is_none());
    }

    #[test]
    fn a_d1_item_appends_text_and_thinking() {
        let mut items = vec![item("i2", "assistant", "Hello")];
        let mut state = ChatState::default();
        let patch = chat::Patch {
            upsert: vec![
                chat::Item { id: "i2".into(), kind: "assistant".into(), d: Some(1), text_append: Some(", world".into()), ..Default::default() },
                chat::Item { id: "i2".into(), kind: "assistant".into(), d: Some(1), thinking_append: Some("let me think".into()), ..Default::default() },
                chat::Item { id: "t1".into(), kind: "thinking".into(), d: Some(1), thinking_append: Some("more".into()), ..Default::default() },
            ],
            ..Default::default()
        };
        let delta = apply_patch(&mut items, &mut state, patch);
        assert_eq!(text_of(&items, "i2"), "Hello, world");
        // Streamed thinking rides on the answer's item but shows as its own item.
        assert_eq!(text_of(&items, "i2:thinking"), "let me think");
        assert_eq!(items.iter().find(|i| i.id == "i2:thinking").unwrap().kind, "thinking");
        // A merge for an id nothing holds yet starts the item.
        assert_eq!(text_of(&items, "t1"), "more");
        assert_eq!(items.iter().find(|i| i.id == "t1").unwrap().kind, "thinking");
        assert_eq!(ids(&delta.upsert), ["i2", "i2:thinking", "t1"]);
    }

    #[test]
    fn a_tool_call_id_reaches_the_items_so_a_result_can_be_paired_with_its_call() {
        let mut items: Vec<ChatItem> = Vec::new();
        let mut state = ChatState::default();
        let patch = chat::Patch {
            upsert: vec![
                chat::Item { id: "i1".into(), kind: "tool".into(), name: Some("AskUserQuestion".into()), tool_use_id: Some("tu_1".into()), ..Default::default() },
                chat::Item { id: "i2".into(), kind: "result".into(), text: Some("Which color? → Red".into()), tool_use_id: Some("tu_1".into()), ..Default::default() },
                chat::Item { id: "i3".into(), kind: "assistant".into(), text: Some("Red it is.".into()), ..Default::default() },
            ],
            ..Default::default()
        };
        apply_patch(&mut items, &mut state, patch);
        assert_eq!(items[0].tool_use_id.as_deref(), Some("tu_1"));
        assert_eq!(items[0].tool_use_id, items[1].tool_use_id, "a result names the call it answers");
        assert_eq!(items[2].tool_use_id, None, "other items link nothing");
    }

    #[test]
    fn a_patch_removes_by_id_and_ignores_unknown_ids() {
        let mut items = vec![item("i1", "user", "hi"), item("i2", "assistant", "x")];
        let mut state = ChatState::default();
        let patch = chat::Patch { remove: vec!["i1".into(), "gone".into()], ..Default::default() };
        let delta = apply_patch(&mut items, &mut state, patch);
        assert_eq!(ids(&items), ["i2"]);
        assert_eq!(delta.remove, ["i1"]);
        assert!(delta.upsert.is_empty());
    }

    #[test]
    fn state_patches_fold_in_partially() {
        let mut state = ChatState { cwd: "/w".into(), model: Some("m".into()), ..Default::default() };
        // Phase only: the model and cwd stay.
        let patch = chat::State { phase: Some("working".into()), ..Default::default() };
        assert!(merge_state(&mut state, patch.clone()));
        assert_eq!(state.phase, ChatPhase::Working);
        assert_eq!(state.model.as_deref(), Some("m"));
        // The same phase again is not news.
        assert!(!merge_state(&mut state, patch));
        // An explicit null clears the model; other fields stay.
        assert!(merge_state(&mut state, chat::State { model: Some(None), ..Default::default() }));
        assert_eq!(state.model, None);
        assert_eq!(state.cwd, "/w");
        // An unknown phase reads as idle.
        assert!(merge_state(&mut state, chat::State { phase: Some("spinning".into()), ..Default::default() }));
        assert_eq!(state.phase, ChatPhase::Idle);
    }

    #[test]
    fn a_zero_pending_count_clears_the_approval_and_a_live_one_does_not() {
        let ask = ChatAsk { id: "req_1".into(), tool: "Bash".into(), input_json: "{}".into(), description: None };
        let mut state = ChatState { pending: Some(ask.clone()), ..Default::default() };
        assert!(!merge_state(&mut state, chat::State { pending: Some(1), ..Default::default() }));
        assert_eq!(state.pending.as_ref().map(|a| a.id.as_str()), Some("req_1"));
        assert!(merge_state(&mut state, chat::State { pending: Some(0), ..Default::default() }));
        assert!(state.pending.is_none());
    }

    #[test]
    fn the_timeline_keeps_at_most_max_items_and_names_the_ones_it_drops() {
        let mut items: Vec<ChatItem> = (0..MAX_ITEMS).map(|i| item(&format!("i{i}"), "user", "x")).collect();
        let mut state = ChatState::default();
        let patch = chat::Patch { upsert: vec![chat::Item { id: "new".into(), kind: "user".into(), text: Some("y".into()), ..Default::default() }], ..Default::default() };
        let delta = apply_patch(&mut items, &mut state, patch);
        assert_eq!(items.len(), MAX_ITEMS);
        assert_eq!(items.last().unwrap().id, "new");
        assert_eq!(delta.remove, ["i0"]);
    }

    #[test]
    fn an_upsert_of_the_oldest_item_in_a_full_timeline_is_dropped_not_updated() {
        let mut items: Vec<ChatItem> = (0..MAX_ITEMS).map(|i| item(&format!("i{i}"), "user", "x")).collect();
        let mut state = ChatState::default();
        // Updating the oldest item and adding one pushes the timeline past its limit, so the
        // item that was just updated falls off the front.
        let patch = chat::Patch {
            upsert: vec![
                chat::Item { id: "i0".into(), kind: "user".into(), text: Some("y".into()), ..Default::default() },
                chat::Item { id: "new".into(), kind: "user".into(), text: Some("z".into()), ..Default::default() },
            ],
            ..Default::default()
        };
        let delta = apply_patch(&mut items, &mut state, patch);
        assert_eq!(delta.remove, ["i0"]);
        assert_eq!(ids(&delta.upsert), ["new"], "a trimmed item is not also reported as updated");
    }

    #[test]
    fn ops_are_one_json_line_each() {
        // serde_json orders object keys, so compare against its order, not the literal's.
        assert_eq!(op_line(&json!({"op": "say", "text": "hi\nthere"})), "{\"op\":\"say\",\"text\":\"hi\\nthere\"}\n");
        assert_eq!(op_line(&json!({"op": "interrupt"})), "{\"op\":\"interrupt\"}\n");
        // A deny without a reason still carries the field the host reads.
        let deny = json!({"op": "deny", "id": "r1", "reason": ""});
        assert_eq!(op_line(&deny), "{\"id\":\"r1\",\"op\":\"deny\",\"reason\":\"\"}\n");
    }

    #[test]
    fn an_unknown_record_changes_nothing_and_the_stream_goes_on() {
        let mut inner = Inner::default();
        let (delta, flow) = apply_locked(&mut inner, Record::Other, "c");
        assert_eq!(flow, Flow::Continue);
        assert!(delta.is_empty());
        assert!(inner.items.is_empty());
        assert_eq!(inner.state, ChatState::default());
    }

    #[test]
    fn an_ask_becomes_the_pending_approval_and_a_bye_ends_the_chat() {
        let mut inner = Inner::default();
        let ask = chat::Ask { id: "req_1".into(), tool: "Write".into(), input: Some(json!({"file_path": "/tmp/x"})), description: Some("write a file".into()), suggestions: Some(1) };
        let (delta, flow) = apply_locked(&mut inner, Record::Ask(ask), "c");
        assert_eq!(flow, Flow::Continue);
        let pending = delta.state.as_ref().and_then(|s| s.pending.clone()).unwrap();
        assert_eq!(pending.id, "req_1");
        assert_eq!(pending.tool, "Write");
        assert_eq!(pending.input_json, r#"{"file_path":"/tmp/x"}"#);
        assert_eq!(pending.description.as_deref(), Some("write a file"));

        let (delta, flow) = apply_locked(&mut inner, Record::Bye(chat::Bye { reason: Some("stopped".into()) }), "c");
        assert_eq!(flow, Flow::End);
        assert_eq!(delta.state.unwrap().phase, ChatPhase::Exited);
        assert_eq!(inner.state.phase, ChatPhase::Exited);
    }

    #[test]
    fn a_toast_is_not_a_timeline_entry() {
        let mut inner = Inner::default();
        let (delta, flow) = apply_locked(&mut inner, Record::Toast(chat::Toast { level: Some("warning".into()), text: "gone".into() }), "c");
        assert_eq!(flow, Flow::Continue);
        assert!(delta.is_empty());
        assert!(inner.items.is_empty());
    }

    #[test]
    fn the_embedded_host_script_is_the_chat_host() {
        assert!(HOST_SCRIPT.contains("rexc chat host"));
        assert!(HOST_SCRIPT.contains("\"op\":\"history\"") || HOST_SCRIPT.contains("case 'history'"));
    }
}
