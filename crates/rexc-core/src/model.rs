//! What the UI reads: one tree per host, plus the inbox built from it.
//! Plain data, cloned out from behind the engine's locks.

use rexc_proto::model::{ProcessInfo, ProgramState, ProgramStatus, SessionSummary, SessionView};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum HostStatus {
    #[default]
    Offline,
    Connecting,
    Connected,
    Reconnecting,
}

#[derive(Debug, Clone, PartialEq, Default)]
pub struct HostState {
    pub host_id: String,
    pub name: String,
    pub address: String,
    pub status: HostStatus,
    /// Our client id on that server, once connected.
    pub client_id: Option<String>,
    /// The server's own host id (same machine as a block's `host_id`).
    pub server_host_id: Option<String>,
    pub error: Option<String>,
    pub sessions: Vec<SessionState>,
    /// Labels of other clients attached to any session, by client id.
    pub clients: HashMap<String, String>,
    /// `sessions` are not live: loaded from the cache at launch, or kept from before the
    /// connection went away. Cleared once a connect's full snapshot is in.
    pub stale: bool,
    /// When stale `sessions` were last known live (unix ms).
    pub as_of_ms: Option<i64>,
}

impl HostState {
    pub fn session(&self, id: &str) -> Option<&SessionState> {
        self.sessions.iter().find(|s| s.session_id == id)
    }

    pub fn session_mut(&mut self, id: &str) -> Option<&mut SessionState> {
        self.sessions.iter_mut().find(|s| s.session_id == id)
    }

    pub fn block(&self, session_id: &str, block_id: &str) -> Option<&BlockState> {
        self.session(session_id)?.block(block_id)
    }

    pub fn block_mut(&mut self, session_id: &str, block_id: &str) -> Option<&mut BlockState> {
        self.session_mut(session_id)?.block_mut(block_id)
    }

    /// Who holds a block, for people: "you", a client label, or none.
    pub fn owner_label(&self, owner: Option<&str>) -> Option<String> {
        let owner = owner?;
        if self.client_id.as_deref() == Some(owner) {
            return Some("this phone".into());
        }
        Some(self.clients.get(owner).cloned().unwrap_or_else(|| "another client".into()))
    }
}

#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
pub struct SessionState {
    pub session_id: String,
    pub label: String,
    pub revision: u64,
    /// The window the desktop shows; the phone keeps its own.
    pub active_window_id: Option<String>,
    pub windows: Vec<WindowState>,
    /// Metadata for blocks that are no longer in a window, kept until the block closes.
    #[serde(skip)]
    pub loaded: bool,
}

impl SessionState {
    pub fn window(&self, id: &str) -> Option<&WindowState> {
        self.windows.iter().find(|w| w.window_id == id)
    }

    pub fn block(&self, id: &str) -> Option<&BlockState> {
        self.windows.iter().flat_map(|w| w.blocks.iter()).find(|b| b.block_id == id)
    }

    pub fn block_mut(&mut self, id: &str) -> Option<&mut BlockState> {
        self.windows.iter_mut().flat_map(|w| w.blocks.iter_mut()).find(|b| b.block_id == id)
    }

    pub fn window_of(&self, block_id: &str) -> Option<&WindowState> {
        self.windows.iter().find(|w| w.blocks.iter().any(|b| b.block_id == block_id))
    }

    /// True while something in the session works or waits.
    pub fn busy(&self) -> bool {
        self.windows.iter().any(WindowState::busy)
    }

    /// Replace structure from a new view, keeping per-block metadata.
    pub fn apply_view(&mut self, view: &SessionView) {
        if view.revision < self.revision && self.loaded {
            return;
        }
        let mut old: HashMap<String, BlockState> = self.windows.drain(..).flat_map(|w| w.blocks).map(|b| (b.block_id.clone(), b)).collect();
        self.revision = view.revision;
        if !view.label.is_empty() {
            self.label = view.label.clone();
        }
        self.active_window_id = view.active_window_id.clone();
        self.loaded = true;
        for w in &view.windows {
            let Some(window_id) = w.window_id.clone() else { continue };
            let tiled = w.layers.iter().find(|l| l.kind == "tiled").or(w.layers.first());
            let mut blocks = Vec::new();
            for b in w.tiled_blocks().into_iter().chain(w.blocks().filter(|b| !w.tiled_blocks().contains(b))) {
                let Some(id) = b.block_id.clone() else { continue };
                if blocks.iter().any(|x: &BlockState| x.block_id == id) {
                    continue;
                }
                let mut state = old.remove(&id).unwrap_or_else(|| BlockState { block_id: id.clone(), ..Default::default() });
                state.label = b.label.clone();
                state.flavor = b.flavor.clone();
                state.creator = b.creator_name.clone();
                state.owner = b.owner.clone();
                state.rect = tiled.and_then(|l| l.layout.as_ref()).and_then(|n| n.rect_of(&id)).unwrap_or([0.0, 0.0, 1.0, 1.0]);
                blocks.push(state);
            }
            blocks.sort_by(|a, b| a.rect[1].partial_cmp(&b.rect[1]).unwrap_or(std::cmp::Ordering::Equal).then(a.rect[0].partial_cmp(&b.rect[0]).unwrap_or(std::cmp::Ordering::Equal)));
            self.windows.push(WindowState {
                window_id,
                label: w.label.clone(),
                focused_block_id: w.focused_block_id.clone(),
                zoomed_block_id: w.zoomed_block_id.clone(),
                blocks,
            });
        }
    }
}

#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
pub struct WindowState {
    pub window_id: String,
    pub label: String,
    pub focused_block_id: Option<String>,
    pub zoomed_block_id: Option<String>,
    /// Blocks top-to-bottom, left-to-right as the layout places them.
    pub blocks: Vec<BlockState>,
}

impl WindowState {
    pub fn busy(&self) -> bool {
        self.blocks.iter().any(|b| matches!(b.program_state(), Some(ProgramState::Working | ProgramState::Blocked)))
    }

    pub fn focused(&self) -> Option<&BlockState> {
        self.focused_block_id.as_deref().and_then(|id| self.blocks.iter().find(|b| b.block_id == id)).or(self.blocks.first())
    }

    /// The name to show for a tab: a label a person set, the focused pane's
    /// title (if a program set it), the program, then the window's own label.
    pub fn display_name(&self) -> String {
        if !self.label.is_empty() && !is_generated_label(&self.label) {
            return self.label.clone();
        }
        if let Some(b) = self.focused() {
            if let Some(t) = b.display_title() {
                return t;
            }
            if let Some(p) = b.app_name() {
                return p;
            }
        }
        self.label.clone()
    }
}

/// Rex's generated window labels look like `Window 89abcdef`.
pub fn is_generated_label(label: &str) -> bool {
    label.strip_prefix("Window ").is_some_and(|rest| rest.len() == 8 && rest.chars().all(|c| c.is_ascii_hexdigit()))
}

#[derive(Debug, Clone, PartialEq, Default, Serialize, Deserialize)]
pub struct BlockState {
    pub block_id: String,
    pub label: String,
    pub creator: String,
    pub flavor: String,
    pub owner: Option<String>,
    /// [x, y, w, h] fractions of the window.
    pub rect: [f64; 4],
    pub title: Option<String>,
    pub pwd: Option<String>,
    /// Foreground process name (claude, nvim, zsh...).
    pub process: Option<String>,
    pub process_info: Option<ProcessInfo>,
    /// Program status records by id ("" is the root).
    pub programs: Vec<ProgramStatus>,
    pub exit_code: Option<i64>,
}

impl BlockState {
    /// The most urgent program status: blocked > error > working > done > idle.
    pub fn program(&self) -> Option<&ProgramStatus> {
        self.programs.iter().max_by_key(|p| match p.state {
            ProgramState::Blocked => 5,
            ProgramState::Error => 4,
            ProgramState::Working => 3,
            ProgramState::Done => 2,
            ProgramState::Idle => 1,
        })
    }

    /// The record that speaks for this pane: what needs you first, then the newest report.
    /// Unlike [`BlockState::program`] an agent that is working outranks one that reported an
    /// error, because the list is about what is running now and a subagent's old error should
    /// not hide the turn in progress.
    pub fn lead_program(&self) -> Option<&ProgramStatus> {
        fn rank(s: ProgramState) -> u8 {
            match s {
                ProgramState::Blocked => 5,
                ProgramState::Working => 4,
                ProgramState::Error => 3,
                ProgramState::Done => 2,
                ProgramState::Idle => 1,
            }
        }
        self.programs.iter().max_by(|a, c| {
            let at = |p: &ProgramStatus| p.updated_at.as_deref().and_then(time_ms);
            rank(a.state).cmp(&rank(c.state)).then_with(|| at(a).cmp(&at(c)))
        })
    }

    pub fn program_state(&self) -> Option<ProgramState> {
        self.program().map(|p| p.state)
    }

    /// The program's name: the most urgent record that names one, else the foreground process.
    pub fn app_name(&self) -> Option<String> {
        let urgent = self.program().and_then(|p| p.effective_app.clone().or(p.app.clone()));
        urgent.or_else(|| self.programs.iter().find_map(|p| p.effective_app.clone().or(p.app.clone()))).or_else(|| self.process.clone())
    }

    /// A title a program set, unless it's a shell's prompt-ish title.
    pub fn display_title(&self) -> Option<String> {
        let t = self.title.as_deref()?.trim();
        if t.is_empty() || looks_like_shell_title(t) {
            return None;
        }
        Some(t.to_string())
    }

    /// The pane's directory as a plain path: `file://mac/Users/me/src` → `/Users/me/src`.
    pub fn pwd_path(&self) -> Option<String> {
        let p = self.pwd.as_deref()?;
        Some(p.strip_prefix("file://").map(|rest| rest.split_once('/').map(|(_, path)| format!("/{path}")).unwrap_or_default()).unwrap_or(p.to_string()))
    }

    /// Home directory shortened: `/Users/me/src` → `~/src` is the UI's job; this just gives the last component.
    pub fn pwd_short(&self) -> Option<String> {
        let p = self.pwd_path()?;
        Some(p.trim_end_matches('/').rsplit('/').next().filter(|s| !s.is_empty()).unwrap_or("/").to_string())
    }
}

/// `user@host:dir`, `dir`, or a command line the shell wrote into the title.
fn looks_like_shell_title(t: &str) -> bool {
    let at_colon = t.contains('@') && t.contains(':');
    let path_only = t.starts_with('/') || t.starts_with('~');
    at_colon || path_only
}

/// A program that needs you, is working, or just finished.
#[derive(Debug, Clone, PartialEq)]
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
    /// Built from the host's stale state; see [`HostState::stale`].
    pub stale: bool,
}

pub fn inbox(hosts: &[HostState]) -> Vec<InboxItem> {
    let mut items = Vec::new();
    for h in hosts {
        for s in &h.sessions {
            for w in &s.windows {
                for b in &w.blocks {
                    let Some(p) = b.program() else { continue };
                    if p.state == ProgramState::Idle {
                        continue;
                    }
                    items.push(InboxItem {
                        host_id: h.host_id.clone(),
                        host_name: h.name.clone(),
                        session_id: s.session_id.clone(),
                        session_label: s.label.clone(),
                        window_id: w.window_id.clone(),
                        window_label: w.display_name(),
                        block_id: b.block_id.clone(),
                        app: b.app_name().unwrap_or_else(|| "program".into()),
                        state: p.state,
                        kind: p.kind.clone(),
                        title: p.title.clone(),
                        message: p.msg.clone(),
                        updated_at: p.updated_at.clone(),
                        stale: h.stale,
                    });
                }
            }
        }
    }
    let rank = |s: ProgramState| match s {
        ProgramState::Blocked => 0,
        ProgramState::Error => 1,
        ProgramState::Working => 2,
        ProgramState::Done => 3,
        ProgramState::Idle => 4,
    };
    items.sort_by(|a, b| rank(a.state).cmp(&rank(b.state)).then_with(|| b.updated_at.cmp(&a.updated_at)));
    items
}

pub fn summaries_to_sessions(list: &[SessionSummary]) -> Vec<SessionState> {
    list.iter().map(|s| SessionState { session_id: s.session_id.clone(), label: s.label.clone(), ..Default::default() }).collect()
}

/// One open pane, for the phone's list of everything running on a host.
#[derive(Debug, Clone, PartialEq)]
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
    /// The conversation's own name: the leading program record's `title`, else the terminal's
    /// title, else the pane's label.
    pub title: Option<String>,
    /// What the leading program says it is doing, one line, as it reported it.
    pub detail: Option<String>,
    /// When the leading program last reported, in unix milliseconds.
    pub updated_at_ms: Option<i64>,
}

/// Every pane a host has in a window, grouped session → window → pane as the tree holds them.
/// Detached blocks (no window shows them) are not panes a person can open.
pub fn panes(h: &HostState) -> Vec<PaneInfo> {
    let mut out = Vec::new();
    for s in &h.sessions {
        for w in &s.windows {
            for b in &w.blocks {
                // A window can hold a block that is not a terminal (an app's own pane); the
                // list is about terminals a chat can stand in for.
                if !b.flavor.is_empty() && !b.flavor.starts_with(rexc_proto::TERMINAL_CREATOR) {
                    continue;
                }
                let lead = b.lead_program();
                let block_label = b.display_title().unwrap_or_else(|| b.label.clone());
                // Nothing reported: no name of a conversation, nothing to say about it, no
                // time. A pane the list never groups has nothing to show on its line.
                // The terminal's own title is the pane's stable name. A program record's title
                // is the conversation's latest subject — agents rewrite it as the talk moves —
                // so it is only the fallback, for a block whose terminal has no title.
                let (title, detail, updated_at_ms) = match lead {
                    Some(p) => (
                        b.display_title()
                            .or_else(|| p.title.clone().filter(|t| !t.trim().is_empty()))
                            .or_else(|| Some(block_label.clone()).filter(|l| !l.trim().is_empty())),
                        p.msg.as_deref().map(str::trim).filter(|m| !m.is_empty()).map(str::to_owned),
                        p.updated_at.as_deref().and_then(time_ms),
                    ),
                    None => (None, None, None),
                };
                out.push(PaneInfo {
                    host_id: h.host_id.clone(),
                    session_id: s.session_id.clone(),
                    session_label: s.label.clone(),
                    window_id: w.window_id.clone(),
                    window_label: w.display_name(),
                    block_id: b.block_id.clone(),
                    block_label,
                    app: b.app_name(),
                    state: b.program_state().map(state_name).map(str::to_owned),
                    cwd: b.pwd_path(),
                    title,
                    detail,
                    updated_at_ms,
                });
            }
        }
    }
    out
}

fn state_name(s: ProgramState) -> &'static str {
    match s {
        ProgramState::Idle => "idle",
        ProgramState::Working => "working",
        ProgramState::Blocked => "blocked",
        ProgramState::Done => "done",
        ProgramState::Error => "error",
    }
}

/// A program's report time, such as `2026-12-16T18:28:51.914682+08:00`, in unix milliseconds.
/// The offset is part of the stamp: the same instant written in UTC reads the same, which is
/// what lets two reports be compared. Anything else yields `None` rather than a wrong time.
fn time_ms(s: &str) -> Option<i64> {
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
        for (i, c) in frac.chars().take(3).enumerate() {
            ms += (c as i64 - i64::from(b'0')) * 10i64.pow(2 - i as u32);
        }
    }
    let offset = match b.get(at)? {
        b'Z' | b'z' => {
            at += 1;
            0
        }
        sign @ (b'+' | b'-') => {
            let oh = num(at + 1, at + 3)?;
            let rest = s.get(at + 3..)?;
            let (om, width) = match rest.strip_prefix(':') {
                Some(mins) => (mins.get(0..2)?.parse::<i64>().ok()?, 3),
                None => (rest.get(0..2)?.parse::<i64>().ok()?, 2),
            };
            if oh > 23 || om > 59 {
                return None;
            }
            at += 3 + width;
            let offset = oh * 3600 + om * 60;
            if *sign == b'-' { -offset } else { offset }
        }
        _ => return None,
    };
    if at != b.len() {
        return None;
    }
    Some((crate::pane_chat::days_from_civil(y, mo, d) * 86_400 + h * 3600 + mi * 60 + sec - offset) * 1000 + ms)
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn view_keeps_metadata_and_orders_blocks() {
        let mut s = SessionState { session_id: "session:a".into(), ..Default::default() };
        let v1: SessionView = serde_json::from_value(json!({"revision": 1, "windows": [{"window_id": "window:1", "label": "Window 89abcdef", "focused_block_id": "block:1",
            "layers": [{"kind": "tiled", "bounds": [0,0,1,1], "layout": {"rect": [0,0,1,1], "block_id": "block:1"}, "blocks": [{"block_id": "block:1", "creator_name": "com.superlogical.terminal"}]}]}]})).unwrap();
        s.apply_view(&v1);
        s.block_mut("block:1").unwrap().title = Some("π - rexc".into());
        let v2: SessionView = serde_json::from_value(json!({"revision": 2, "windows": [{"window_id": "window:1", "label": "Window 89abcdef", "focused_block_id": "block:1",
            "layers": [{"kind": "tiled", "bounds": [0,0,1,1], "layout": {"rect": [0,0,1,1], "split": {"direction": "vertical", "ratio": 0.5,
                "before": {"rect": [0,0,1,0.5], "block_id": "block:2"}, "after": {"rect": [0,0.5,1,0.5], "block_id": "block:1"}}},
             "blocks": [{"block_id": "block:1", "creator_name": "com.superlogical.terminal", "owner": "client:9"}, {"block_id": "block:2", "creator_name": "com.superlogical.terminal"}]}]}]})).unwrap();
        s.apply_view(&v2);
        let w = &s.windows[0];
        assert_eq!(w.blocks.iter().map(|b| b.block_id.as_str()).collect::<Vec<_>>(), ["block:2", "block:1"]);
        assert_eq!(s.block("block:1").unwrap().title.as_deref(), Some("π - rexc"));
        assert_eq!(s.block("block:1").unwrap().owner.as_deref(), Some("client:9"));
        assert_eq!(w.display_name(), "π - rexc");
        // An older view is ignored.
        s.apply_view(&v1);
        assert_eq!(s.windows[0].blocks.len(), 2);
    }

    #[test]
    fn titles_and_inbox() {
        let mut b = BlockState { title: Some("nam@mac:~/src".into()), process: Some("zsh".into()), pwd: Some("file://mac/Users/nam/src".into()), ..Default::default() };
        assert_eq!(b.display_title(), None);
        assert_eq!(b.pwd_short().as_deref(), Some("src"));
        b.programs.push(ProgramStatus { state: ProgramState::Working, app: Some("claude".into()), ..Default::default() });
        b.programs.push(ProgramStatus { id: "x".into(), state: ProgramState::Blocked, kind: Some("permission".into()), msg: Some("Allow?".into()), ..Default::default() });
        assert_eq!(b.program_state(), Some(ProgramState::Blocked));
        assert_eq!(b.app_name().as_deref(), Some("claude"));
        let host = HostState {
            host_id: "h".into(),
            name: "mac".into(),
            sessions: vec![SessionState { session_id: "s".into(), label: "work".into(), windows: vec![WindowState { window_id: "w".into(), label: "Window 89abcdef".into(), blocks: vec![b], ..Default::default() }], ..Default::default() }],
            ..Default::default()
        };
        let items = inbox(std::slice::from_ref(&host));
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].state, ProgramState::Blocked);
        assert_eq!(items[0].window_label, "claude");
        assert!(is_generated_label("Window 89abcdef"));
        assert!(!is_generated_label("Window notes"));
    }

    #[test]
    fn panes_group_by_session_and_window_and_skip_what_is_not_a_terminal() {
        let agent = BlockState {
            block_id: "b1".into(),
            label: "shell".into(),
            title: Some("⠋ claude".into()),
            flavor: "com.superlogical.terminal.shell".into(),
            pwd: Some("file://mac/Users/me/src".into()),
            process: Some("claude".into()),
            programs: vec![ProgramStatus { state: ProgramState::Working, app: Some("claude-code".into()), title: Some("a subject the agent rewrote".into()), ..Default::default() }],
            ..Default::default()
        };
        let plain = BlockState { block_id: "b2".into(), label: "shell".into(), flavor: "com.superlogical.terminal.shell".into(), ..Default::default() };
        let foreign = BlockState { block_id: "b3".into(), flavor: "com.example.editor".into(), ..Default::default() };
        let host = HostState {
            host_id: "h".into(),
            name: "mac".into(),
            sessions: vec![SessionState {
                session_id: "s".into(),
                label: "work".into(),
                windows: vec![WindowState { window_id: "w".into(), label: "main".into(), blocks: vec![agent, plain, foreign], ..Default::default() }],
                ..Default::default()
            }],
            ..Default::default()
        };
        let got = panes(&host);
        assert_eq!(got.iter().map(|p| p.block_id.as_str()).collect::<Vec<_>>(), ["b1", "b2"], "a non-terminal block is not a pane");
        assert_eq!(got[0].session_label, "work");
        assert_eq!(got[0].window_label, "main");
        assert_eq!(got[0].block_label, "⠋ claude", "the pane shows the title its program set");
        assert_eq!(got[0].app.as_deref(), Some("claude-code"));
        assert_eq!(got[0].state.as_deref(), Some("working"));
        assert_eq!(got[0].cwd.as_deref(), Some("/Users/me/src"));
        assert_eq!(got[0].title.as_deref(), Some("⠋ claude"), "the terminal's own title is the stable name; a record title the agent rewrites is not");
        assert_eq!(got[0].detail, None);
        assert_eq!(got[0].updated_at_ms, None);
        assert_eq!(got[1].app, None);
        assert_eq!(got[1].state, None);
        assert_eq!(got[1].cwd, None);
        assert_eq!((got[1].title.as_deref(), got[1].detail.as_deref(), got[1].updated_at_ms), (None, None, None));
        assert_eq!(got[1].block_label, "shell", "without a title the label stands in");
    }

    #[test]
    fn pwd_path_unwraps_the_file_url() {
        let mut b = BlockState { pwd: Some("file://mac/Users/me/src".into()), ..Default::default() };
        assert_eq!(b.pwd_path().as_deref(), Some("/Users/me/src"));
        assert_eq!(b.pwd_short().as_deref(), Some("src"));
        b.pwd = Some("/srv/app/".into());
        assert_eq!(b.pwd_path().as_deref(), Some("/srv/app/"));
        assert_eq!(b.pwd_short().as_deref(), Some("app"));
        b.pwd = None;
        assert_eq!(b.pwd_path(), None);
    }

    fn pane_of(block: BlockState) -> PaneInfo {
        let host = HostState {
            host_id: "h".into(),
            name: "mac".into(),
            sessions: vec![SessionState {
                session_id: "s".into(),
                label: "work".into(),
                windows: vec![WindowState { window_id: "w".into(), label: "main".into(), blocks: vec![block], ..Default::default() }],
                ..Default::default()
            }],
            ..Default::default()
        };
        panes(&host).remove(0)
    }

    #[test]
    fn a_pane_line_leads_with_what_needs_you_then_with_what_is_newest() {
        let mut b = BlockState { label: "claude".into(), ..Default::default() };
        b.programs.push(ProgramStatus { state: ProgramState::Working, msg: Some("busy".into()), updated_at: Some("2026-12-16T18:21:17.306764+08:00".into()), ..Default::default() });
        b.programs.push(ProgramStatus { id: "sub".into(), state: ProgramState::Blocked, kind: Some("permission".into()), msg: Some("approve Bash".into()), updated_at: Some("2026-12-16T18:10:00.000000+08:00".into()), ..Default::default() });
        let info = pane_of(b);
        assert_eq!(info.state.as_deref(), Some("blocked"));
        assert_eq!(info.detail.as_deref(), Some("approve Bash"), "a blocked subagent outranks a newer working record");
        assert_eq!(info.updated_at_ms, Some(1_797_415_800_000), "18:10 +08:00 is 10:10 UTC");
        assert_eq!(info.title.as_deref(), Some("claude"));

        // Two records of one rank: the newer one speaks.
        let mut b = BlockState { label: "claude".into(), ..Default::default() };
        b.programs.push(ProgramStatus { id: "a".into(), state: ProgramState::Working, msg: Some("older".into()), updated_at: Some("2026-12-16T18:10:00+08:00".into()), ..Default::default() });
        b.programs.push(ProgramStatus { id: "b".into(), state: ProgramState::Working, msg: Some("newer".into()), updated_at: Some("2026-12-16T18:21:17+08:00".into()), ..Default::default() });
        assert_eq!(pane_of(b).detail.as_deref(), Some("newer"));

        // An agent that is working outranks one that reported an error: the list is about what
        // runs now. `state` keeps its own order, where an error is the more urgent alert.
        let mut b = BlockState { label: "claude".into(), ..Default::default() };
        b.programs.push(ProgramStatus { state: ProgramState::Error, msg: Some("boom".into()), updated_at: Some("2026-12-16T18:21:17+08:00".into()), ..Default::default() });
        b.programs.push(ProgramStatus { id: "sub".into(), state: ProgramState::Working, msg: Some("editing".into()), updated_at: Some("2026-12-16T18:10:00+08:00".into()), ..Default::default() });
        let info = pane_of(b);
        assert_eq!(info.detail.as_deref(), Some("editing"));
        assert_eq!(info.state.as_deref(), Some("error"));
    }

    #[test]
    fn a_pane_line_names_the_conversation_from_its_terminal_then_its_record_then_the_label() {
        let working = |title: Option<&str>| ProgramStatus { state: ProgramState::Working, title: title.map(Into::into), ..Default::default() };
        // The terminal's own title wins: it is the stable name, where a record title is a
        // subject the agent rewrites as the conversation moves.
        let b = BlockState { label: "claude".into(), title: Some("π - rexc".into()), programs: vec![working(Some("rexc UI 六项优化"))], ..Default::default() };
        assert_eq!(pane_of(b).title.as_deref(), Some("π - rexc"));
        // Without one, the record's title.
        let b = BlockState { label: "claude".into(), title: Some("jundu@mac:~/src".into()), programs: vec![working(Some("rexc UI 六项优化"))], ..Default::default() };
        assert_eq!(pane_of(b).title.as_deref(), Some("rexc UI 六项优化"));
        // A shell's own prompt-ish title is not a name, and neither is nothing.
        let b = BlockState { label: "claude".into(), title: Some("jundu@mac:~/src".into()), programs: vec![working(None)], ..Default::default() };
        assert_eq!(pane_of(b).title.as_deref(), Some("claude"));
        // Nothing reported at all: no name, nothing to say, no time.
        let b = BlockState { label: "claude".into(), title: Some("π - rexc".into()), ..Default::default() };
        let info = pane_of(b);
        assert_eq!((info.title, info.detail, info.updated_at_ms, info.state), (None, None, None, None));
    }

    #[test]
    fn report_times_keep_their_offset() {
        assert_eq!(time_ms("2026-12-16T18:10:00+08:00"), Some(1_797_415_800_000));
        assert_eq!(time_ms("2026-12-16T10:10:00.000Z"), Some(1_797_415_800_000));
        assert_eq!(time_ms("2026-12-16T05:10:00-05:00"), Some(1_797_415_800_000));
        assert_eq!(time_ms("2026-12-16T18:10:00.123456+0800"), Some(1_797_415_800_123));
        // A stamp whose offset this cannot place is no time at all.
        assert_eq!(time_ms("2026-12-16T18:10:00"), None);
        assert_eq!(time_ms("2026-12-16T18:10:00+08:00 "), None);
        assert_eq!(time_ms("yesterday"), None);
    }
}
