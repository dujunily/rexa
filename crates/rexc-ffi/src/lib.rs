//! Kotlin bindings for the rexc engine.
//!
//! Records here mirror `rexc_core` in FFI-friendly shapes: colors are
//! `0xAARRGGBB`, text styles are bit flags, and a frame carries a `dirty`
//! flag per row so the renderer only re-lays-out rows that changed.

use std::path::PathBuf;
use std::sync::Arc;

use rexc_core as core;

uniffi::setup_scaffolding!();

// ---- errors ----

#[derive(Debug, uniffi::Error)]
#[uniffi(flat_error)]
pub enum RexcError {
    NoHost,
    NoTerminal,
    NoChat,
    NoPaneChat,
    /// The pane has no foreground program with a Claude Code session behind it.
    NotAnAgent,
    /// The pane's agent is up but has written nothing yet: there is no transcript to follow
    /// until the first message is sent.
    NoTranscript,
    Offline,
    /// A reply's prompt is gone (answered, changed, or the program moved on); nothing was typed.
    NotWaiting,
    Client(String),
    Io(String),
}

impl std::fmt::Display for RexcError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NoHost => f.write_str("no such host"),
            Self::NoTerminal => f.write_str("no such terminal"),
            Self::NoChat => f.write_str("no such chat"),
            Self::NoPaneChat => f.write_str("no such pane chat"),
            Self::NotAnAgent => f.write_str(&core::EngineError::NotAnAgent.to_string()),
            Self::NoTranscript => f.write_str(&core::EngineError::NoTranscript.to_string()),
            Self::Offline => f.write_str("host is not connected"),
            Self::NotWaiting => f.write_str(&core::EngineError::NotWaiting.to_string()),
            Self::Client(d) | Self::Io(d) => f.write_str(d),
        }
    }
}

impl std::error::Error for RexcError {}

impl From<core::EngineError> for RexcError {
    fn from(e: core::EngineError) -> Self {
        match e {
            core::EngineError::NoHost => Self::NoHost,
            core::EngineError::NoTerminal => Self::NoTerminal,
            core::EngineError::NoChat => Self::NoChat,
            core::EngineError::NoPaneChat => Self::NoPaneChat,
            core::EngineError::NotAnAgent => Self::NotAnAgent,
            core::EngineError::NoTranscript => Self::NoTranscript,
            core::EngineError::Offline => Self::Offline,
            core::EngineError::NotWaiting => Self::NotWaiting,
            core::EngineError::Client(c) => Self::Client(c.to_string()),
            core::EngineError::Io(i) => Self::Io(i.to_string()),
            core::EngineError::Connect(m) | core::EngineError::Upload(m) | core::EngineError::Chat(m) => Self::Client(m),
        }
    }
}

type Result<T> = std::result::Result<T, RexcError>;

// ---- hosts and sessions ----

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum HostStatus {
    Offline,
    Connecting,
    Connected,
    Reconnecting,
}

impl From<core::HostStatus> for HostStatus {
    fn from(s: core::HostStatus) -> Self {
        match s {
            core::HostStatus::Offline => Self::Offline,
            core::HostStatus::Connecting => Self::Connecting,
            core::HostStatus::Connected => Self::Connected,
            core::HostStatus::Reconnecting => Self::Reconnecting,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ProgramState {
    Idle,
    Working,
    Done,
    Blocked,
    Error,
}

impl From<core::ProgramState> for ProgramState {
    fn from(s: core::ProgramState) -> Self {
        match s {
            core::ProgramState::Idle => Self::Idle,
            core::ProgramState::Working => Self::Working,
            core::ProgramState::Done => Self::Done,
            core::ProgramState::Blocked => Self::Blocked,
            core::ProgramState::Error => Self::Error,
        }
    }
}

/// A server action for the command palette.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ServerAction {
    pub name: String,
    pub title: String,
    pub description: String,
    pub category: String,
    pub keywords: String,
}

impl From<core::Action> for ServerAction {
    fn from(a: core::Action) -> Self {
        Self { name: a.name, title: a.title, description: a.description, category: a.category, keywords: a.keywords }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Program {
    pub id: String,
    pub state: ProgramState,
    /// permission, question, or auth when blocked.
    pub kind: Option<String>,
    pub app: String,
    pub title: Option<String>,
    pub message: Option<String>,
    pub progress: Option<u8>,
    pub updated_at: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Block {
    pub block_id: String,
    pub flavor: String,
    pub owner: Option<String>,
    /// Who holds the pane, for people: "this phone", a client label, or null.
    pub owner_label: Option<String>,
    pub owned_by_me: bool,
    pub x: f64,
    pub y: f64,
    pub w: f64,
    pub h: f64,
    pub title: Option<String>,
    /// A title worth showing (not the shell's `user@host:dir`).
    pub display_title: Option<String>,
    pub pwd: Option<String>,
    pub pwd_short: Option<String>,
    pub process: Option<String>,
    pub app: Option<String>,
    pub state: Option<ProgramState>,
    pub program: Option<Program>,
    pub exit_code: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Window {
    pub window_id: String,
    pub label: String,
    pub display_name: String,
    pub focused_block_id: Option<String>,
    pub zoomed_block_id: Option<String>,
    pub busy: bool,
    pub blocks: Vec<Block>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Session {
    pub session_id: String,
    pub label: String,
    pub active_window_id: Option<String>,
    pub loaded: bool,
    pub busy: bool,
    pub windows: Vec<Window>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Host {
    pub host_id: String,
    pub name: String,
    pub address: String,
    pub status: HostStatus,
    pub client_id: Option<String>,
    pub error: Option<String>,
    pub sessions: Vec<Session>,
    /// Other clients on the server: id to display name.
    pub clients: Vec<ClientLabel>,
    /// `sessions` are not live: cached from an earlier run, or kept from before the connection
    /// went away. False again once a connect's full snapshot is in.
    pub stale: bool,
    /// When stale `sessions` were last known live (unix ms).
    pub as_of_ms: Option<i64>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ClientLabel {
    pub client_id: String,
    pub display: String,
}

fn program(r: &core::ProgramStatus) -> Program {
    Program {
        id: r.id.clone(),
        state: r.state.into(),
        kind: r.kind.clone(),
        app: r.effective_app.clone().or(r.app.clone()).unwrap_or_default(),
        title: r.title.clone(),
        message: r.msg.clone(),
        progress: r.progress,
        updated_at: r.updated_at.clone(),
    }
}

fn block(h: &core::HostState, b: &core::BlockState) -> Block {
    let me = h.client_id.as_deref();
    Block {
        block_id: b.block_id.clone(),
        flavor: b.flavor.clone(),
        owner: b.owner.clone(),
        owner_label: h.owner_label(b.owner.as_deref()),
        owned_by_me: b.owner.is_some() && b.owner.as_deref() == me,
        x: b.rect[0],
        y: b.rect[1],
        w: b.rect[2],
        h: b.rect[3],
        title: b.title.clone(),
        display_title: b.display_title(),
        pwd: b.pwd.clone(),
        pwd_short: b.pwd_short(),
        process: b.process.clone(),
        app: b.app_name(),
        state: b.program_state().map(Into::into),
        program: b.program().map(program),
        exit_code: b.exit_code,
    }
}

fn host(h: &core::HostState) -> Host {
    Host {
        host_id: h.host_id.clone(),
        name: h.name.clone(),
        address: h.address.clone(),
        status: h.status.into(),
        client_id: h.client_id.clone(),
        error: h.error.clone(),
        sessions: h
            .sessions
            .iter()
            .map(|s| Session {
                session_id: s.session_id.clone(),
                label: s.label.clone(),
                active_window_id: s.active_window_id.clone(),
                loaded: s.loaded,
                busy: s.busy(),
                windows: s
                    .windows
                    .iter()
                    .map(|w| Window {
                        window_id: w.window_id.clone(),
                        label: w.label.clone(),
                        display_name: w.display_name(),
                        focused_block_id: w.focused_block_id.clone(),
                        zoomed_block_id: w.zoomed_block_id.clone(),
                        busy: w.busy(),
                        blocks: w.blocks.iter().map(|b| block(h, b)).collect(),
                    })
                    .collect(),
            })
            .collect(),
        clients: h.clients.iter().map(|(k, v)| ClientLabel { client_id: k.clone(), display: v.clone() }).collect(),
        stale: h.stale,
        as_of_ms: h.as_of_ms,
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct HostRecord {
    pub host_id: String,
    pub name: String,
    pub address: String,
    pub background_alerts: bool,
    /// The host's built-in terminal theme; `None` follows the app's.
    pub theme: Option<String>,
}

/// A built-in terminal theme, with the colors a picker swatch needs (ARGB).
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TerminalTheme {
    pub name: String,
    pub background: u32,
    pub foreground: u32,
    /// The 16 ANSI colors, 0 to 15.
    pub palette: Vec<u32>,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct LastPosition {
    pub session_id: Option<String>,
    pub window_id: Option<String>,
    pub block_id: Option<String>,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct InboxItem {
    pub host_id: String,
    pub host_name: String,
    pub session_id: String,
    pub session_label: String,
    pub window_id: String,
    pub window_label: String,
    pub block_id: String,
    pub app: String,
    pub state: ProgramState,
    pub kind: Option<String>,
    pub title: Option<String>,
    pub message: Option<String>,
    pub updated_at: Option<String>,
    /// Built from a stale host state; see [`Host::stale`].
    pub stale: bool,
}

impl From<core::InboxItem> for InboxItem {
    fn from(i: core::InboxItem) -> Self {
        Self {
            host_id: i.host_id,
            host_name: i.host_name,
            session_id: i.session_id,
            session_label: i.session_label,
            window_id: i.window_id,
            window_label: i.window_label,
            block_id: i.block_id,
            app: i.app,
            state: i.state.into(),
            kind: i.kind,
            title: i.title,
            message: i.message,
            updated_at: i.updated_at,
            stale: i.stale,
        }
    }
}

// ---- chats ----

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ChatPhase {
    /// Nothing runs; the next message starts the agent.
    Idle,
    /// The agent works on a turn.
    Working,
    /// The host is gone; the block may still hold the timeline.
    Exited,
}

impl From<core::ChatPhase> for ChatPhase {
    fn from(p: core::ChatPhase) -> Self {
        match p {
            core::ChatPhase::Idle => Self::Idle,
            core::ChatPhase::Working => Self::Working,
            core::ChatPhase::Exited => Self::Exited,
        }
    }
}

/// One entry of a chat's timeline. `kind` is `user`, `assistant`, `thinking`, `tool` or
/// `result`; `tool` and `input_json` are set for `tool` items.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChatImage {
    /// The image's media type as the transcript recorded it (`image/png`).
    pub media_type: String,
    /// The image's bytes, base64-encoded.
    pub data: String,
}

impl From<core::ChatImage> for ChatImage {
    fn from(i: core::ChatImage) -> Self {
        Self { media_type: i.media_type, data: i.data }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ChatItem {
    pub id: String,
    pub kind: String,
    pub text: String,
    pub tool: Option<String>,
    pub input_json: Option<String>,
    /// The transcript's id for the tool call: a `tool` item's own, or the call a `result`
    /// item answers. Match results to calls by it, not by their text.
    pub tool_use_id: Option<String>,
    pub is_error: bool,
    /// Pictures the person attached, as the transcript stored them.
    pub images: Vec<ChatImage>,
    /// A shell command's error stream, for `shellout` items; `text` carries stdout.
    pub stderr: Option<String>,
    pub at_ms: i64,
}

impl From<core::ChatItem> for ChatItem {
    fn from(i: core::ChatItem) -> Self {
        Self {
            id: i.id,
            kind: i.kind,
            text: i.text,
            tool: i.tool,
            input_json: i.input_json,
            tool_use_id: i.tool_use_id,
            is_error: i.is_error,
            images: i.images.into_iter().map(Into::into).collect(),
            stderr: i.stderr,
            at_ms: i.at_ms,
        }
    }
}

/// A tool call that waits for the person's approval.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ChatAsk {
    pub id: String,
    pub tool: String,
    pub input_json: String,
    pub description: Option<String>,
}

impl From<core::ChatAsk> for ChatAsk {
    fn from(a: core::ChatAsk) -> Self {
        Self { id: a.id, tool: a.tool, input_json: a.input_json, description: a.description }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct AgentInfo {
    /// The id the host files the sub-agent's transcript under.
    pub id: String,
    /// What the sub-agent was told to do.
    pub description: String,
    /// The sub-agent kind (`general-purpose`, `Explore`, …).
    pub agent_type: String,
    pub finished: bool,
}

impl From<core::AgentInfo> for AgentInfo {
    fn from(a: core::AgentInfo) -> Self {
        Self { id: a.id, description: a.description, agent_type: a.agent_type, finished: a.finished }
    }
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct ChatState {
    pub phase: ChatPhase,
    pub cwd: String,
    pub model: Option<String>,
    /// The reasoning effort the agent reports, when it reports one.
    pub effort: Option<String>,
    /// The approval to show, when one waits.
    pub pending: Option<ChatAsk>,
    /// The session's sub-agents, oldest first; the pane timeline lists them at its end.
    pub agents: Vec<AgentInfo>,
}

impl From<core::ChatState> for ChatState {
    fn from(s: core::ChatState) -> Self {
        Self { phase: s.phase.into(), cwd: s.cwd, model: s.model, effort: s.effort, pending: s.pending.map(Into::into), agents: s.agents.into_iter().map(Into::into).collect() }
    }
}

/// A chat that is open in the engine; pass `chat_id` back to the chat methods.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct ChatHandle {
    pub chat_id: String,
}

// ---- panes ----

/// One open pane, for the list that groups panes session → window → pane.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PaneInfo {
    pub host_id: String,
    pub session_id: String,
    pub session_label: String,
    pub window_id: String,
    pub window_label: String,
    pub block_id: String,
    pub block_label: String,
    /// The program's name (an agent's, such as `claude-code`), else the foreground process.
    pub app: Option<String>,
    /// The most urgent program state: idle, working, blocked, done or error.
    pub state: Option<String>,
    /// The pane's directory, when its pwd is known.
    pub cwd: Option<String>,
    /// The conversation's own name, for the list's first line.
    pub title: Option<String>,
    /// What the pane's program says it is doing, one line.
    pub detail: Option<String>,
    /// When the pane's program last reported, in unix milliseconds.
    pub updated_at_ms: Option<i64>,
}

impl From<core::PaneInfo> for PaneInfo {
    fn from(p: core::PaneInfo) -> Self {
        Self {
            host_id: p.host_id,
            session_id: p.session_id,
            session_label: p.session_label,
            window_id: p.window_id,
            window_label: p.window_label,
            block_id: p.block_id,
            block_label: p.block_label,
            app: p.app,
            state: p.state,
            cwd: p.cwd,
            title: p.title,
            detail: p.detail,
            updated_at_ms: p.updated_at_ms,
        }
    }
}

/// A pane's conversation that is open in the engine; pass `pane_chat_id` back to its methods.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PaneChatHandle {
    pub pane_chat_id: String,
}

// ---- the choice a pane is waiting on ----

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum PanePromptKind {
    /// The program asks to do something (`Do you want to …?`).
    Permission,
    /// The program asks a question with answers to pick from.
    Question,
}

impl From<core::PanePromptKind> for PanePromptKind {
    fn from(k: core::PanePromptKind) -> Self {
        match k {
            core::PanePromptKind::Permission => Self::Permission,
            core::PanePromptKind::Question => Self::Question,
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PanePromptOption {
    /// What an answer sends back: the option's number, or `"y"`/`"n"`.
    pub id: String,
    /// What the person reads.
    pub label: String,
    /// The option's own explanation, when the dialog draws one under its label.
    pub description: Option<String>,
    /// A refusal (No, Deny, Cancel): show it in the danger color.
    pub is_danger: bool,
    /// The option opens a box for typed text: send its id to `pane_prompt_answer_text`,
    /// never to `pane_prompt_answer`.
    pub is_custom: bool,
    /// A multi-select row's tick, when the dialog draws checkboxes (`[✔]`).
    pub checked: bool,
}

impl From<core::PanePromptOption> for PanePromptOption {
    fn from(o: core::PanePromptOption) -> Self {
        Self { id: o.id, label: o.label, description: o.description, is_danger: o.is_danger, is_custom: o.is_custom, checked: o.checked }
    }
}

/// What a permission prompt asks to do, read from the lines above its question: the tool line,
/// its description, the command or diff, and any warnings.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PanePromptDetails {
    pub title: Option<String>,
    pub summary: Option<String>,
    /// The command or preview, one logical line each (terminal wraps joined).
    pub body: Vec<String>,
    /// The lines between the body and the question, warnings and auto-deny notes among them.
    pub notes: Vec<String>,
    /// Claude's auto-deny time as it printed it ("1:32").
    pub deadline: Option<String>,
}

impl From<core::PanePromptDetails> for PanePromptDetails {
    fn from(d: core::PanePromptDetails) -> Self {
        Self { title: d.title, summary: d.summary, body: d.body, notes: d.notes, deadline: d.deadline }
    }
}

/// A dialog a pane's program is showing, as choices to put in a sheet on the phone.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct PanePrompt {
    pub kind: PanePromptKind,
    /// The dialog's question, or the answers its review step shows.
    pub title: String,
    pub options: Vec<PanePromptOption>,
    /// The dialog's own key hints, when it shows any.
    pub hint: Option<String>,
    /// The tab of the question on screen, for a dialog with several parts (`Editor`).
    pub header: Option<String>,
    /// Which part is on screen, counting from 1.
    pub index: Option<u32>,
    /// How many parts the dialog has.
    pub total: Option<u32>,
    /// Every part's name, in the tab row's order; the review step is not one of them.
    pub headers: Vec<String>,
    /// Whether each part is answered (marked `✔` in the tab row), as long as `headers`.
    pub answered: Vec<bool>,
    /// Some option takes typed text (`Type something else`).
    pub allows_custom: bool,
    /// The screen is the review step that submits or cancels the answers, not a question.
    /// Take its options like any other, or call `pane_prompt_submit`.
    pub is_submit: bool,
    /// The dialog's rows are checkboxes: ticking sends the digit and keeps the dialog open;
    /// `pane_prompt_submit` moves on to the next question or the Submit row.
    pub multi_select: bool,
    /// What is being approved, for a permission prompt; null for an AskUserQuestion.
    pub details: Option<PanePromptDetails>,
    /// The prompt's own start scrolled off the screen read, so its details could not be read.
    pub details_off_screen: bool,
}

impl From<core::PanePrompt> for PanePrompt {
    fn from(p: core::PanePrompt) -> Self {
        Self {
            kind: p.kind.into(),
            title: p.title,
            options: p.options.into_iter().map(Into::into).collect(),
            hint: p.hint,
            header: p.header,
            index: p.index,
            total: p.total,
            headers: p.headers,
            answered: p.answered,
            allows_custom: p.allows_custom,
            is_submit: p.is_submit,
            multi_select: p.multi_select,
            details: p.details.map(Into::into),
            details_off_screen: p.details_off_screen,
        }
    }
}

// ---- events ----

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum AlertKind {
    /// `message` is the status's own, unsanitised: hand it back in the reply's [`Prompt`].
    Blocked { kind: Option<String>, message: Option<String> },
    Done,
    Error,
    Notification,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Alert {
    pub host_id: String,
    pub host_name: String,
    pub session_id: String,
    pub session_label: String,
    pub block_id: String,
    pub window_label: String,
    /// The pane's name, the same one the pane list shows.
    pub block_label: String,
    /// The conversation title the pane's program reported, when it reported one.
    pub block_title: Option<String>,
    /// The program that raised the alert (`claude-code`), when it is known.
    pub app: Option<String>,
    pub kind: AlertKind,
    pub title: String,
    pub body: String,
}

#[derive(Debug, Clone, PartialEq, uniffi::Enum)]
pub enum Event {
    Hosts,
    Host { host_id: String },
    Terminal { terminal_id: u64 },
    TerminalState { terminal_id: u64 },
    Alert { alert: Alert },
    Clipboard { host_id: String, text: String },
    OpenUrl { url: String },
    /// The bell rang in this terminal's block (throttled per terminal).
    Bell { terminal_id: u64 },
    /// A chat's timeline changed: apply `upsert` and `remove`, and take `state` when it is here.
    Chat { chat_id: String, upsert: Vec<ChatItem>, remove: Vec<String>, state: Option<ChatState> },
    /// A pane chat's timeline changed, applied as for [`Event::Chat`]. `state` comes when the
    /// reader's own state changes: once when its stream starts, and again when it ends.
    PaneChat { pane_chat_id: String, upsert: Vec<ChatItem>, remove: Vec<String>, state: Option<ChatState> },
}

/// What a reply answers: the Blocked alert's or inbox item's kind and message, as it had them.
#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct Prompt {
    pub kind: Option<String>,
    pub message: Option<String>,
}

impl From<core::Event> for Event {
    fn from(e: core::Event) -> Self {
        match e {
            core::Event::Hosts => Self::Hosts,
            core::Event::Host { host_id } => Self::Host { host_id },
            core::Event::Terminal { terminal_id } => Self::Terminal { terminal_id },
            core::Event::TerminalState { terminal_id } => Self::TerminalState { terminal_id },
            core::Event::Alert(a) => Self::Alert {
                alert: Alert {
                    host_id: a.host_id,
                    host_name: a.host_name,
                    session_id: a.session_id,
                    session_label: a.session_label,
                    block_id: a.block_id,
                    window_label: a.window_label,
                    block_label: a.block_label,
                    block_title: a.block_title,
                    app: a.app,
                    kind: match a.kind {
                        core::AlertKind::Blocked { kind, msg } => AlertKind::Blocked { kind, message: msg },
                        core::AlertKind::Done => AlertKind::Done,
                        core::AlertKind::Error => AlertKind::Error,
                        core::AlertKind::Notification => AlertKind::Notification,
                    },
                    title: a.title,
                    body: a.body,
                },
            },
            core::Event::Clipboard { host_id, text } => Self::Clipboard { host_id, text },
            core::Event::OpenUrl { url } => Self::OpenUrl { url },
            core::Event::Bell { terminal_id } => Self::Bell { terminal_id },
            core::Event::Chat { chat_id, upsert, remove, state } => Self::Chat { chat_id, upsert: upsert.into_iter().map(Into::into).collect(), remove, state: state.map(Into::into) },
            core::Event::PaneChat { pane_chat_id, upsert, remove, state } => Self::PaneChat { pane_chat_id, upsert: upsert.into_iter().map(Into::into).collect(), remove, state: state.map(Into::into) },
        }
    }
}

#[uniffi::export(with_foreign)]
pub trait RexcListener: Send + Sync {
    /// Called from engine threads; hop to the main thread before touching UI.
    fn on_event(&self, event: Event);
}

struct Bridge(Arc<dyn RexcListener>);

impl core::Listener for Bridge {
    fn on_event(&self, event: core::Event) {
        self.0.on_event(event.into());
    }
}

// ---- terminals ----

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Enum)]
pub enum StreamState {
    Connecting,
    Live,
    Reconnecting,
    Ended { reason: String },
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SizeMode {
    Fit,
    Mirror,
}

#[derive(Debug, Clone, PartialEq, Eq, uniffi::Record)]
pub struct TerminalInfo {
    pub terminal_id: u64,
    pub host_id: String,
    pub session_id: String,
    pub block_id: String,
    pub stream: StreamState,
    pub owner: Option<String>,
    pub owned_by_me: bool,
    pub mode: SizeMode,
    pub cols: u16,
    pub rows: u16,
    pub exit_code: Option<i32>,
    pub has_snapshot: bool,
}

impl From<core::TerminalInfo> for TerminalInfo {
    fn from(i: core::TerminalInfo) -> Self {
        Self {
            terminal_id: i.terminal_id,
            host_id: i.host_id,
            session_id: i.session_id,
            block_id: i.block_id,
            stream: match i.stream {
                core::StreamState::Connecting => StreamState::Connecting,
                core::StreamState::Live => StreamState::Live,
                core::StreamState::Reconnecting => StreamState::Reconnecting,
                core::StreamState::Ended { reason } => StreamState::Ended { reason },
            },
            owner: i.owner,
            owned_by_me: i.owned_by_me,
            mode: match i.mode {
                core::SizeMode::Fit => SizeMode::Fit,
                core::SizeMode::Mirror => SizeMode::Mirror,
            },
            cols: i.cols,
            rows: i.rows,
            exit_code: i.exit_code,
            has_snapshot: i.has_snapshot,
        }
    }
}

pub const STYLE_BOLD: u16 = 1;
pub const STYLE_ITALIC: u16 = 1 << 1;
pub const STYLE_FAINT: u16 = 1 << 2;
pub const STYLE_STRIKE: u16 = 1 << 3;
pub const STYLE_OVERLINE: u16 = 1 << 4;
pub const STYLE_SELECTED: u16 = 1 << 5;
pub const STYLE_HYPERLINK: u16 = 1 << 6;
/// Bits 8..11 hold the underline kind: 0 none, 1 single, 2 double, 3 curly, 4 dotted, 5 dashed.
pub const STYLE_UNDERLINE_SHIFT: u16 = 8;

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Run {
    pub col: u16,
    pub cells: u16,
    pub text: String,
    /// Cell width of each grapheme in `text` (1 or 2). Empty when every grapheme is one cell
    /// and one UTF-16 unit, which is nearly always: then `text.length == cells`.
    pub widths: Vec<u8>,
    /// 0xAARRGGBB
    pub fg: u32,
    pub bg: Option<u32>,
    pub underline_color: Option<u32>,
    pub style: u16,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Line {
    pub runs: Vec<Run>,
    /// False when this row is unchanged since the `since` revision of `terminal_frame_since`:
    /// `runs` is then empty and the caller keeps the runs it has. Always true in a full frame.
    pub dirty: bool,
}

/// Typed text the server hasn't echoed yet (local echo), drawn dimmed from a viewport cell.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Prediction {
    pub col: u16,
    pub row: u16,
    pub text: String,
}

/// A search match on a visible row, in viewport cells.
#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Highlight {
    pub col: u16,
    pub row: u16,
    pub len: u16,
    pub current: bool,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum CursorShape {
    Block,
    Bar,
    Underline,
    HollowBlock,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Cursor {
    pub col: u16,
    pub row: u16,
    pub shape: CursorShape,
    pub blinking: bool,
    pub password: bool,
    pub wide: bool,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct Frame {
    pub cols: u16,
    pub rows: u16,
    pub background: u32,
    pub foreground: u32,
    pub cursor_color: Option<u32>,
    pub cursor: Option<Cursor>,
    pub lines: Vec<Line>,
    pub scroll_total: u64,
    pub scroll_offset: u64,
    pub scroll_len: u64,
    pub alternate_screen: bool,
    pub mouse_tracking: bool,
    pub dark: bool,
    /// False when nothing changed since the last frame (skip the draw).
    pub changed: bool,
    /// Revision of this frame: pass it to `terminal_frame_since` for only the rows changed after it.
    pub rev: u64,
    pub prediction: Option<Prediction>,
    pub highlights: Vec<Highlight>,
}

impl From<core::Frame> for Frame {
    fn from(f: core::Frame) -> Self {
        let dark = f.background.luminance() < 0.5;
        Self {
            cols: f.cols,
            rows: f.rows,
            background: f.background.argb(),
            foreground: f.foreground.argb(),
            cursor_color: f.cursor_color.map(|c| c.argb()),
            cursor: f.cursor.map(|c| Cursor {
                col: c.col,
                row: c.row,
                shape: match c.style {
                    core::CursorStyle::Block => CursorShape::Block,
                    core::CursorStyle::Bar => CursorShape::Bar,
                    core::CursorStyle::Underline => CursorShape::Underline,
                    core::CursorStyle::HollowBlock => CursorShape::HollowBlock,
                },
                blinking: c.blinking,
                password: c.password,
                wide: c.wide,
            }),
            lines: f
                .lines
                .into_iter()
                .map(|row| Line {
                    dirty: row.dirty,
                    runs: row
                        .runs
                        .into_iter()
                        .filter(|r| !is_invisible(r))
                        .map(|r| {
                            let mut style = 0u16;
                            if r.bold {
                                style |= STYLE_BOLD;
                            }
                            if r.italic {
                                style |= STYLE_ITALIC;
                            }
                            if r.faint {
                                style |= STYLE_FAINT;
                            }
                            if r.strikethrough {
                                style |= STYLE_STRIKE;
                            }
                            if r.overline {
                                style |= STYLE_OVERLINE;
                            }
                            if r.selected {
                                style |= STYLE_SELECTED;
                            }
                            if r.hyperlink {
                                style |= STYLE_HYPERLINK;
                            }
                            let ul = match r.underline {
                                core::Underline::None => 0,
                                core::Underline::Single => 1,
                                core::Underline::Double => 2,
                                core::Underline::Curly => 3,
                                core::Underline::Dotted => 4,
                                core::Underline::Dashed => 5,
                            };
                            style |= ul << STYLE_UNDERLINE_SHIFT;
                            Run { col: r.col, cells: r.cells, widths: elide_widths(&r.text, r.widths), text: r.text, fg: r.fg.argb(), bg: r.bg.map(|c| c.argb()), underline_color: r.underline_color.map(|c| c.argb()), style }
                        })
                        .collect(),
                })
                .collect(),
            scroll_total: f.scrollbar.total,
            scroll_offset: f.scrollbar.offset,
            scroll_len: f.scrollbar.len,
            alternate_screen: f.alternate_screen,
            mouse_tracking: f.mouse_tracking,
            dark,
            changed: f.changed,
            rev: f.rev,
            prediction: f.prediction.map(|p| Prediction { col: p.col, row: p.row, text: p.text }),
            highlights: f.highlights.into_iter().map(|h| Highlight { col: h.col, row: h.row, len: h.len, current: h.current }).collect(),
        }
    }
}

/// Blank cells in the default style paint nothing, so they needn't cross the FFI.
fn is_invisible(r: &core::Run) -> bool {
    r.bg.is_none()
        && !r.selected
        && r.underline == core::Underline::None
        && !r.strikethrough
        && !r.overline
        && r.text.bytes().all(|b| b == b' ')
}

/// `widths` only when it says something: a wide grapheme, a combining sequence, or a
/// character outside the BMP.
fn elide_widths(text: &str, widths: Vec<u8>) -> Vec<u8> {
    let plain = widths.len() == text.chars().count() && widths.iter().all(|&w| w == 1) && text.chars().all(|c| c.len_utf16() == 1);
    if plain { Vec::new() } else { widths }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, uniffi::Record)]
pub struct KeyMods {
    pub shift: bool,
    pub ctrl: bool,
    pub alt: bool,
    pub meta: bool,
}

impl From<KeyMods> for core::KeyMods {
    fn from(m: KeyMods) -> Self {
        Self { shift: m.shift, ctrl: m.ctrl, alt: m.alt, meta: m.meta }
    }
}

// ---- the engine ----

#[derive(uniffi::Object)]
pub struct Rexc {
    engine: Arc<core::Engine>,
}

#[uniffi::export]
impl Rexc {
    /// `data_dir`: where hosts.json lives. `device_label`: shown to other clients.
    #[uniffi::constructor]
    pub fn new(data_dir: String, app_version: String, device_label: Option<String>, listener: Arc<dyn RexcListener>) -> Arc<Self> {
        init_logging();
        let cfg = core::EngineConfig { data_dir: PathBuf::from(data_dir), app_name: "rexc".into(), app_version, device_label };
        Arc::new(Self { engine: core::Engine::new(cfg, Arc::new(Bridge(listener))) })
    }

    // hosts
    pub fn hosts(&self) -> Vec<HostRecord> {
        self.engine.hosts().into_iter().map(|h| HostRecord { host_id: h.id, name: h.name, address: h.address, background_alerts: h.background_alerts, theme: h.theme }).collect()
    }
    pub fn add_host(&self, name: String, address: String) -> Result<String> {
        Ok(self.engine.add_host(&name, &address)?)
    }
    pub fn update_host(&self, host_id: String, name: String, address: String, background_alerts: bool) -> Result<()> {
        Ok(self.engine.update_host(&host_id, &name, &address, background_alerts)?)
    }
    pub fn remove_host(&self, host_id: String) -> Result<()> {
        Ok(self.engine.remove_host(&host_id)?)
    }
    /// A host's own terminal theme (a name from `terminal_themes`); `None` follows the app's.
    pub fn set_host_theme(&self, host_id: String, theme: Option<String>) -> Result<()> {
        Ok(self.engine.set_host_theme(&host_id, theme.as_deref())?)
    }
    /// The app's terminal theme (a name from `terminal_themes`); `None` draws the server's colors.
    pub fn set_terminal_theme(&self, theme: Option<String>) {
        self.engine.set_terminal_theme(theme.as_deref());
    }
    /// The built-in terminal themes, in picker order.
    pub fn terminal_themes(&self) -> Vec<TerminalTheme> {
        core::themes::names()
            .into_iter()
            .filter_map(|name| {
                let t = core::themes::builtin(name)?;
                let argb = |c: Option<core::Rgb>| c.unwrap_or_default().argb();
                Some(TerminalTheme { name: name.to_string(), background: argb(t.background), foreground: argb(t.foreground), palette: (0..16).map(|i| argb(t.palette_color(i))).collect() })
            })
            .collect()
    }
    /// The theme the desktop client last set on this host's terminals, for the app to wear when
    /// the person asks for the terminal's own colors. `None` until a terminal of the host has
    /// been open here: the theme arrives on the terminal's data stream.
    pub fn desktop_theme(&self, host_id: String) -> Option<TerminalTheme> {
        let theme = self.engine.server_theme(&host_id)?;
        // A server theme may leave some of the 16 ANSI colors out; the dark built-in fills them
        // so an accent is never drawn black.
        let base = core::themes::builtin("Atom One Dark").unwrap_or_default();
        let argb = |c: Option<core::Rgb>| c.unwrap_or_default().argb();
        Some(TerminalTheme {
            name: "Desktop".into(),
            background: argb(theme.background),
            foreground: argb(theme.foreground),
            palette: (0..16).map(|i| argb(theme.palette_color(i).or_else(|| base.palette_color(i)))).collect(),
        })
    }
    pub fn move_host(&self, host_id: String, before_host_id: Option<String>) -> Result<()> {
        Ok(self.engine.move_host(&host_id, before_host_id.as_deref())?)
    }
    pub fn connect(&self, host_id: String) -> Result<()> {
        Ok(self.engine.connect(&host_id)?)
    }
    pub fn disconnect(&self, host_id: String) -> Result<()> {
        Ok(self.engine.disconnect(&host_id)?)
    }
    pub fn connect_all(&self) {
        self.engine.connect_all();
    }
    pub fn set_background(&self, background: bool) {
        self.engine.set_background(background);
    }
    pub fn host_state(&self, host_id: String) -> Result<Host> {
        Ok(host(&self.engine.host_state(&host_id)?))
    }
    pub fn all_hosts(&self) -> Vec<Host> {
        self.engine.all_host_states().iter().map(host).collect()
    }
    pub fn inbox(&self) -> Vec<InboxItem> {
        self.engine.inbox().into_iter().map(Into::into).collect()
    }
    pub fn last_position(&self, host_id: String) -> LastPosition {
        let p = self.engine.last_position(&host_id);
        LastPosition { session_id: p.session_id, window_id: p.window_id, block_id: p.block_id }
    }
    pub fn set_last_position(&self, host_id: String, session_id: Option<String>, window_id: Option<String>, block_id: Option<String>) {
        self.engine.set_last_position(&host_id, session_id, window_id, block_id);
    }

    // sessions and layout (each blocks until the server answers; call off the main thread)
    /// Type `text` (and Enter, unless `enter` is false) into a pane without opening it; connects first if needed.
    /// `answers`: the Blocked alert or inbox item this replies to. Then nothing is typed, and
    /// `NotWaiting` comes back, unless the pane still waits on that prompt. Null for anything else.
    #[uniffi::method(default(enter = true))]
    pub fn quick_reply(&self, host_id: String, session_id: String, block_id: String, text: String, answers: Option<Prompt>, enter: bool) -> Result<()> {
        let answers = answers.map(|p| core::Prompt { kind: p.kind, msg: p.message });
        Ok(self.engine.quick_reply(&host_id, &session_id, &block_id, &text, enter, answers.as_ref())?)
    }

    /// The device's network changed: reconnect now or verify the live connections.
    pub fn network_changed(&self) {
        self.engine.network_changed();
    }

    // ---- the app's own tailnet node (Android only) ----

    /// Whether this build carries the embedded Tailscale node (libtailscale in userspace).
    pub fn tailnet_available(&self) -> bool {
        rexc_client::tailnet::available()
    }

    /// Starts (or restarts) the node with its state in `dir`, under `hostname`. An empty
    /// `control_url` is Tailscale's own control server; anything else joins a self-hosted
    /// one (Headscale). Returns once the node is starting: its status says when it is up.
    pub fn tailnet_start(&self, dir: String, hostname: String, control_url: String) -> Result<()> {
        rexc_client::tailnet::start(&dir, &hostname, &control_url).map_err(RexcError::Client)
    }

    /// Stops the node. The login stays in its state directory.
    pub fn tailnet_stop(&self) {
        rexc_client::tailnet::stop();
    }

    /// Logs the node out of the tailnet; the next start needs a new login.
    pub fn tailnet_logout(&self) -> Result<()> {
        rexc_client::tailnet::logout().map_err(RexcError::Client)
    }

    /// The node's status as libtailscale reports it (its own JSON: BackendState, AuthURL,
    /// Self.DNSName and TailscaleIPs among it), empty when no node runs.
    pub fn tailnet_status(&self) -> String {
        rexc_client::tailnet::status_json()
    }

    /// The last `lines` non-blank lines of a pane's screen, as plain text.
    pub fn block_preview(&self, host_id: String, session_id: String, block_id: String, lines: u32) -> Result<String> {
        Ok(self.engine.block_preview(&host_id, &session_id, &block_id, lines as usize)?)
    }

    /// The server's actions for the command palette.
    pub fn actions(&self, host_id: String) -> Result<Vec<ServerAction>> {
        Ok(self.engine.actions(&host_id)?.into_iter().map(Into::into).collect())
    }

    /// Run a server action on `block_id`, or the session's focused pane when `None`.
    pub fn run_action(&self, host_id: String, session_id: String, block_id: Option<String>, action: String) -> Result<()> {
        Ok(self.engine.run_action(&host_id, &session_id, block_id.as_deref(), &action)?)
    }

    pub fn new_session(&self, host_id: String, label: Option<String>) -> Result<String> {
        Ok(self.engine.new_session(&host_id, label.as_deref())?)
    }
    pub fn destroy_session(&self, host_id: String, session_id: String) -> Result<()> {
        Ok(self.engine.destroy_session(&host_id, &session_id)?)
    }
    pub fn rename_session(&self, host_id: String, session_id: String, label: String) -> Result<()> {
        Ok(self.engine.rename_session(&host_id, &session_id, &label)?)
    }
    /// Returns the new window's first block id.
    pub fn new_window(&self, host_id: String, session_id: String, cwd: Option<String>) -> Result<String> {
        Ok(self.engine.new_window(&host_id, &session_id, cwd.as_deref())?.1)
    }
    pub fn close_window(&self, host_id: String, session_id: String, window_id: String) -> Result<()> {
        Ok(self.engine.close_window(&host_id, &session_id, &window_id)?)
    }
    pub fn rename_window(&self, host_id: String, session_id: String, window_id: String, label: String) -> Result<()> {
        Ok(self.engine.rename_window(&host_id, &session_id, &window_id, &label)?)
    }

    /// Place a tab just before `before_window_id`, or last when that is `None`.
    pub fn move_window(&self, host_id: String, session_id: String, window_id: String, before_window_id: Option<String>) -> Result<()> {
        Ok(self.engine.move_window(&host_id, &session_id, &window_id, before_window_id.as_deref())?)
    }
    pub fn split(&self, host_id: String, session_id: String, block_id: String, vertical: bool, cwd: Option<String>) -> Result<String> {
        Ok(self.engine.split(&host_id, &session_id, &block_id, vertical, cwd.as_deref())?)
    }
    pub fn close_block(&self, host_id: String, session_id: String, block_id: String) -> Result<()> {
        Ok(self.engine.close_block(&host_id, &session_id, &block_id)?)
    }
    pub fn focus_block(&self, host_id: String, session_id: String, block_id: String) -> Result<()> {
        Ok(self.engine.focus_block(&host_id, &session_id, &block_id)?)
    }
    pub fn clear_terminal(&self, host_id: String, session_id: String, block_id: String) -> Result<()> {
        Ok(self.engine.clear_terminal(&host_id, &session_id, &block_id)?)
    }

    // chats (open_chat blocks until the block runs; call off the main thread)
    /// Open a session's chat in `cwd`, or reattach to the one an earlier run left running.
    pub fn open_chat(&self, host_id: String, session_id: String, cwd: String) -> Result<ChatHandle> {
        Ok(ChatHandle { chat_id: self.engine.open_chat(&host_id, &session_id, &cwd)? })
    }
    /// The whole timeline as last synced; empty until the host's first snapshot.
    pub fn chat_history(&self, chat_id: String) -> Result<Vec<ChatItem>> {
        Ok(self.engine.chat_history(&chat_id)?.into_iter().map(Into::into).collect())
    }
    pub fn chat_say(&self, chat_id: String, text: String) -> Result<()> {
        Ok(self.engine.chat_say(&chat_id, &text)?)
    }
    /// Answer the approval `id`. The card clears at once.
    pub fn chat_answer(&self, chat_id: String, id: String, allow: bool, reason: Option<String>) -> Result<()> {
        Ok(self.engine.chat_answer(&chat_id, &id, allow, reason.as_deref())?)
    }
    pub fn chat_interrupt(&self, chat_id: String) -> Result<()> {
        Ok(self.engine.chat_interrupt(&chat_id)?)
    }
    pub fn close_chat(&self, chat_id: String) -> Result<()> {
        Ok(self.engine.close_chat(&chat_id)?)
    }

    // pane chats (open_pane_chat blocks until the server has the reader; call off the main thread)
    /// Every pane the host has in a window, grouped session → window → pane.
    pub fn list_panes(&self, host_id: String) -> Result<Vec<PaneInfo>> {
        Ok(self.engine.list_panes(&host_id)?.into_iter().map(Into::into).collect())
    }
    /// Read an agent pane's Claude Code conversation as a timeline, leaving the pane alone.
    /// `NotAnAgent` when the pane runs no Claude Code session.
    pub fn open_pane_chat(&self, host_id: String, session_id: String, block_id: String) -> Result<PaneChatHandle> {
        Ok(PaneChatHandle { pane_chat_id: self.engine.open_pane_chat(&host_id, &session_id, &block_id)? })
    }

    /// Open one sub-agent the pane's session spawned, as its own read-only conversation.
    /// `agent_id` is what the timeline's agent section carries; the chat's block is the
    /// sub-agent reader's own.
    pub fn open_agent_chat(&self, host_id: String, session_id: String, block_id: String, agent_id: String) -> Result<PaneChatHandle> {
        Ok(PaneChatHandle { pane_chat_id: self.engine.open_agent_chat(&host_id, &session_id, &block_id, &agent_id)? })
    }
    /// Load one page of earlier messages into a pane chat; they arrive as a PaneChat event.
    pub fn pane_chat_more(&self, pane_chat_id: String) -> Result<bool> {
        Ok(self.engine.pane_chat_more(&pane_chat_id)?)
    }

    /// The whole timeline as last read; empty until the reader's first lines arrive.
    pub fn pane_chat_items(&self, pane_chat_id: String) -> Result<Vec<ChatItem>> {
        Ok(self.engine.pane_chat_items(&pane_chat_id)?.into_iter().map(Into::into).collect())
    }
    /// The chat's state as last reported. The event stream only carries changes, so a reader
    /// that attached after one (opening and the replay race) reads the current value here.
    pub fn pane_chat_state(&self, pane_chat_id: String) -> Result<ChatState> {
        Ok(self.engine.pane_chat_state(&pane_chat_id)?.into())
    }
    /// Type a message into the pane and press Enter, as a person at the desktop would.
    pub fn pane_chat_send(&self, pane_chat_id: String, text: String) -> Result<()> {
        Ok(self.engine.pane_chat_send(&pane_chat_id, &text)?)
    }
    /// Stop the pane's turn: `hard` sends Ctrl-C (which can end the agent); otherwise Escape,
    /// which ends the turn and leaves the agent alive.
    pub fn pane_chat_interrupt(&self, host_id: String, session_id: String, block_id: String, hard: bool) -> Result<()> {
        Ok(self.engine.pane_chat_interrupt(&host_id, &session_id, &block_id, hard)?)
    }
    /// Type named keys (`Enter`, `Escape`, `1`, `Up`, …) into the pane, in order.
    pub fn pane_chat_keys(&self, host_id: String, session_id: String, block_id: String, keys: Vec<String>) -> Result<()> {
        Ok(self.engine.pane_chat_keys(&host_id, &session_id, &block_id, keys)?)
    }
    /// The answer the agent is writing right now, scraped from the pane's visible screen.
    pub fn pane_chat_preview(&self, host_id: String, session_id: String, block_id: String) -> Result<Option<String>> {
        Ok(self.engine.pane_chat_preview(&host_id, &session_id, &block_id)?)
    }
    pub fn close_pane_chat(&self, pane_chat_id: String) -> Result<()> {
        Ok(self.engine.close_pane_chat(&pane_chat_id)?)
    }
    /// The choice the pane's program is waiting on, or None when it waits on nothing this
    /// app can show as options. Reads the pane's screen; does not touch it.
    pub fn pane_prompt(&self, host_id: String, session_id: String, block_id: String) -> Result<Option<PanePrompt>> {
        Ok(self.engine.pane_prompt(&host_id, &session_id, &block_id)?.map(Into::into))
    }
    /// Answer it with one of the options `pane_prompt` returned. Nothing is typed when the
    /// dialog is gone by then (`NotWaiting`).
    pub fn pane_prompt_answer(&self, host_id: String, session_id: String, block_id: String, option_id: String) -> Result<()> {
        Ok(self.engine.pane_prompt_answer(&host_id, &session_id, &block_id, &option_id)?)
    }
    /// Answer with typed text through the option that takes it (`is_custom`). The text is
    /// written as given, so a path with spaces reaches the program unchanged.
    pub fn pane_prompt_answer_text(&self, host_id: String, session_id: String, block_id: String, option_id: String, text: String) -> Result<()> {
        Ok(self.engine.pane_prompt_answer_text(&host_id, &session_id, &block_id, &option_id, &text)?)
    }
    /// Submit a multi-part question's answers from its review step (`is_submit`).
    pub fn pane_prompt_submit(&self, host_id: String, session_id: String, block_id: String) -> Result<()> {
        Ok(self.engine.pane_prompt_submit(&host_id, &session_id, &block_id)?)
    }
    /// Move a multi-part question to another part (counting from 0) with its own arrow keys.
    /// Asking for the part already on screen does nothing.
    pub fn pane_prompt_switch(&self, host_id: String, session_id: String, block_id: String, target_index: u32) -> Result<()> {
        Ok(self.engine.pane_prompt_switch(&host_id, &session_id, &block_id, target_index)?)
    }

    // files
    /// Upload bytes to the session's machine and return the path there, for a message that
    /// points the agent at the file. Same path the phone's paste takes; the engine's own size
    /// limit (16 MB) applies and is not repeated here.
    pub fn upload_file_to_session(&self, host_id: String, session_id: String, name: String, bytes: Vec<u8>) -> Result<String> {
        Ok(self.engine.upload_file(&host_id, &session_id, &name, &bytes)?)
    }

    // terminals
    pub fn open_terminal(&self, host_id: String, session_id: String, block_id: String, take: bool) -> Result<u64> {
        Ok(self.engine.open_terminal(&host_id, &session_id, &block_id, take)?)
    }
    pub fn close_terminal(&self, terminal_id: u64) {
        self.engine.close_terminal(terminal_id);
    }
    /// The terminal is on screen now (`visible`), or no longer is. While the app is in the
    /// foreground, the block of the visible terminal raises no alerts.
    pub fn set_terminal_visible(&self, terminal_id: u64, visible: bool) {
        self.engine.set_terminal_visible(terminal_id, visible);
    }
    pub fn terminal_info(&self, terminal_id: u64) -> Result<TerminalInfo> {
        Ok(self.engine.terminal_info(terminal_id)?.into())
    }
    /// Call once per display refresh after a `Terminal` event.
    pub fn terminal_frame(&self, terminal_id: u64) -> Result<Frame> {
        Ok(self.engine.terminal_frame(terminal_id)?.into())
    }
    pub fn terminal_frame_since(&self, terminal_id: u64, since: u64) -> Result<Frame> {
        Ok(self.engine.terminal_frame_since(terminal_id, since)?.into())
    }
    pub fn terminal_set_local_echo(&self, terminal_id: u64, on: bool) -> Result<()> {
        Ok(self.engine.terminal_set_local_echo(terminal_id, on)?)
    }
    /// Returns the number of matches; the match nearest the bottom becomes current and is scrolled into view.
    pub fn terminal_search(&self, terminal_id: u64, query: String) -> Result<u32> {
        Ok(self.engine.terminal_search(terminal_id, &query)?)
    }
    /// Move the current match by `delta` (positive goes down, wraps). Returns its index.
    pub fn terminal_search_next(&self, terminal_id: u64, delta: i32) -> Result<Option<u32>> {
        Ok(self.engine.terminal_search_next(terminal_id, delta)?)
    }
    pub fn terminal_search_clear(&self, terminal_id: u64) -> Result<()> {
        Ok(self.engine.terminal_search_clear(terminal_id)?)
    }
    pub fn terminal_set_viewport(&self, terminal_id: u64, cols: u16, rows: u16, cell_w: u32, cell_h: u32) -> Result<()> {
        Ok(self.engine.terminal_set_viewport(terminal_id, cols, rows, cell_w, cell_h)?)
    }
    pub fn terminal_take_over(&self, terminal_id: u64) -> Result<()> {
        Ok(self.engine.terminal_take_over(terminal_id)?)
    }
    pub fn terminal_release(&self, terminal_id: u64) -> Result<()> {
        Ok(self.engine.terminal_release(terminal_id)?)
    }
    pub fn terminal_send_text(&self, terminal_id: u64, text: String) -> Result<()> {
        Ok(self.engine.terminal_send_text(terminal_id, &text)?)
    }
    /// `key` is a W3C code in snake_case: `enter`, `arrow_up`, `key_c`, `digit_1`, `f5`...
    pub fn terminal_send_key(&self, terminal_id: u64, key: String, mods: KeyMods) -> Result<bool> {
        Ok(self.engine.terminal_send_key(terminal_id, &key, mods.into())?)
    }
    pub fn terminal_paste(&self, terminal_id: u64, text: String) -> Result<()> {
        Ok(self.engine.terminal_paste(terminal_id, &text)?)
    }
    /// Type text in and never press Enter: a bracketed paste when the program asked for
    /// one, else the line breaks become spaces and other control characters but tab go.
    pub fn terminal_insert(&self, terminal_id: u64, text: String) -> Result<()> {
        Ok(self.engine.terminal_insert(terminal_id, &text)?)
    }
    /// Send a file, such as a pasted image, to the pane's server (a new private directory
    /// under /tmp) and type its path in without Enter. Blocks until the server has it.
    pub fn terminal_attach_file(&self, terminal_id: u64, name: String, bytes: Vec<u8>) -> Result<String> {
        Ok(self.engine.terminal_attach_file(terminal_id, &name, &bytes)?)
    }
    pub fn terminal_scroll(&self, terminal_id: u64, delta_rows: i32, col: u16, row: u16) -> Result<()> {
        Ok(self.engine.terminal_scroll(terminal_id, delta_rows, col, row)?)
    }
    /// Click for a mouse-tracking program; false when the terminal isn't tracking the mouse.
    pub fn terminal_click(&self, terminal_id: u64, col: u16, row: u16, right: bool) -> Result<bool> {
        Ok(self.engine.terminal_click(terminal_id, col, row, right)?)
    }
    pub fn terminal_scroll_to_bottom(&self, terminal_id: u64) -> Result<()> {
        Ok(self.engine.terminal_scroll_to_bottom(terminal_id)?)
    }
    pub fn terminal_scroll_to_row(&self, terminal_id: u64, row: u64) -> Result<()> {
        Ok(self.engine.terminal_scroll_to_row(terminal_id, row)?)
    }
    pub fn terminal_select(&self, terminal_id: u64, from_col: u16, from_row: u16, to_col: u16, to_row: u16) -> Result<bool> {
        Ok(self.engine.terminal_select(terminal_id, from_col, from_row, to_col, to_row)?)
    }
    pub fn terminal_select_word(&self, terminal_id: u64, col: u16, row: u16) -> Result<bool> {
        Ok(self.engine.terminal_select_word(terminal_id, col, row)?)
    }
    pub fn terminal_select_line(&self, terminal_id: u64, row: u16) -> Result<bool> {
        Ok(self.engine.terminal_select_line(terminal_id, row)?)
    }
    pub fn terminal_clear_selection(&self, terminal_id: u64) -> Result<()> {
        Ok(self.engine.terminal_clear_selection(terminal_id)?)
    }
    pub fn terminal_selection_text(&self, terminal_id: u64) -> Result<Option<String>> {
        Ok(self.engine.terminal_selection_text(terminal_id)?)
    }
    pub fn terminal_all_text(&self, terminal_id: u64) -> Result<String> {
        Ok(self.engine.terminal_all_text(terminal_id)?)
    }
    pub fn terminal_link_at(&self, terminal_id: u64, col: u16, row: u16) -> Result<Option<String>> {
        Ok(self.engine.terminal_link_at(terminal_id, col, row)?)
    }
}

fn init_logging() {
    use std::sync::Once;
    static ONCE: Once = Once::new();
    ONCE.call_once(|| {
        #[cfg(target_os = "android")]
        {
            use tracing_subscriber::prelude::*;
            let filter = tracing_subscriber::EnvFilter::new("info,rexc_core=debug,rexc_client=debug");
            if let Ok(layer) = tracing_android::layer("rexc") {
                let _ = tracing_subscriber::registry().with(filter).with(layer).try_init();
            }
        }
        #[cfg(not(target_os = "android"))]
        {
            let _ = tracing_subscriber::fmt().with_env_filter(tracing_subscriber::EnvFilter::from_default_env()).try_init();
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame_of(bytes: &[u8]) -> Frame {
        let mut t = core::Terminal::new(20, 3);
        t.write(bytes);
        t.frame().into()
    }

    #[test]
    fn plain_text_crosses_without_widths_and_blank_tails() {
        let f = frame_of(b"plain \x1b[31mred\x1b[0m");
        let runs = &f.lines[0].runs;
        assert_eq!(runs.iter().map(|r| r.text.as_str()).collect::<Vec<_>>(), ["plain ", "red"], "the blank tail is dropped");
        assert!(runs.iter().all(|r| r.widths.is_empty()));
        assert!(f.lines[1].runs.is_empty(), "an empty row has nothing to paint");
    }

    #[test]
    fn widths_stay_for_wide_combining_and_astral_text() {
        let f = frame_of("你好 e\u{301} 𝐀".as_bytes());
        let run = &f.lines[0].runs[0];
        assert_eq!(run.widths[..2], [2, 2]);
        assert_eq!(run.widths.len(), run.text.chars().count() - 1, "one entry per grapheme");
    }

    #[test]
    fn blank_cells_with_a_background_or_underline_are_kept() {
        let f = frame_of(b"\x1b[44m   \x1b[0m\x1b[4m  ");
        assert_eq!(f.lines[0].runs.len(), 2);
    }

    struct Quiet;

    impl RexcListener for Quiet {
        fn on_event(&self, _: Event) {}
    }

    #[test]
    fn an_upload_for_an_unknown_host_is_refused_before_anything_is_sent() {
        let dir = std::env::temp_dir().join("rexc-ffi-upload-test");
        let rexc = Rexc::new(dir.to_string_lossy().into_owned(), "0".into(), None, Arc::new(Quiet));
        // The call is a pass-through to `Engine::upload_file`: a host that isn't there is the
        // one ending reachable without a server. The name and size checks live in the engine's
        // upload and run only once there is a host to send to, so an odd name still fails on
        // the host here rather than in the binding.
        let err = rexc.upload_file_to_session("nope".into(), "session:x".into(), "../x".into(), vec![1, 2, 3]).unwrap_err();
        assert!(matches!(err, RexcError::NoHost));
    }
}
