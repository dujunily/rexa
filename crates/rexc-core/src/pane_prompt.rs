//! The choice a pane's program is waiting on, read from the pane's screen.
//!
//! A pane that needs you is a pane whose program drew a dialog: Claude Code's permission
//! question, or an `AskUserQuestion` list. A terminal on a phone can show that screen, but a
//! list of choices is worth showing as choices, so this module reads the dialog as plain text
//! (`format`), shapes it into a [`PanePrompt`], and sends one number back with `write` when
//! the person picks.
//!
//! Only the bottom [`WINDOW`] rows are parsed: a dialog is drawn at the bottom of the screen,
//! and a dialog that was answered long ago has scrolled out of that window. The parser is a
//! plain function over the screen text, so the real screens this was written against are
//! unit-test fixtures below.
//!
//! The keys are the ones measured on Claude Code 2.1.347, and they are not interchangeable:
//! a numbered option commits on the digit alone, so Enter must never be sent after it unless
//! the cursor is known to sit on that option. An option that asks for typed text opens its box
//! on `\n` (Enter does nothing there), and the box commits on `\r`.
//!
//! A question with several parts shows a tab row above it (`Ask  Editor   Timezone   Submit`),
//! one part at a time; a part already answered is marked `✔`. When every part is answered the
//! program moves to a review step of its own, whose list submits or cancels the answers.
//!
//! The server's own `program_status` records say what a blocked program is waiting for
//! (`kind`: `permission` or `question`), and they are written by the program that asks. They
//! name the *first* question of a multi-part dialog and stay that way while later parts are on
//! screen, so the screen decides the title and the status only the kind.

use std::time::Duration;

use rexc_client::{ClientError, Control};
use rexc_proto::model::ProgramStatus;
use serde_json::json;

use crate::host::HostHandle;
use crate::{EngineError, ProgramState, Result};

/// The raw screen rows a dialog is read from. A prompt can be taller than it looks: an
/// AskUserQuestion with long option descriptions wraps over more than fifteen rows at a
/// narrow pane width, so the window must reach past the dialog's own rule.
const WINDOW: usize = 80;
/// The most of a title (or one option's label) the prompt carries.
const MAX_TITLE: usize = 300;
const MAX_LABEL: usize = 300;
/// The most typed text an answer carries, in characters.
const MAX_TEXT: usize = 2000;
/// How long a numbered choice gets to take effect before the screen is read again, and how
/// long each step of a typed answer gets before the next key.
const SETTLE: Duration = Duration::from_millis(400);
const TYPING: Duration = Duration::from_millis(200);

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PanePromptKind {
    /// A program asks to do something: Claude Code's permission dialog.
    Permission,
    /// A program asks a question with answers to pick from, such as `AskUserQuestion`.
    Question,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PanePromptOption {
    /// What an answer sends: the option's number (`"1"`, `"2"`) or `"y"`/`"n"`.
    pub id: String,
    /// What the person reads.
    pub label: String,
    /// The option's own explanation, when the dialog draws one under its label.
    pub description: Option<String>,
    /// A refusal (No, Deny, Cancel): the UI shows it in the danger color.
    pub is_danger: bool,
    /// The option opens a box for typed text instead of answering: send its id to
    /// `pane_prompt_answer_text`, never to `pane_prompt_answer`.
    pub is_custom: bool,
    /// A multi-select row's tick, when the dialog draws checkboxes (`[✔]`).
    pub checked: bool,
}

/// What a permission prompt asks to do, read from the lines above its question: the tool
/// line, its description, the command or diff, and any warnings.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PanePromptDetails {
    pub title: Option<String>,
    pub summary: Option<String>,
    /// The command or preview, one logical line each (terminal wraps joined).
    pub body: Vec<String>,
    /// The lines between the body and the question, warnings and auto-deny notes among them.
    pub notes: Vec<String>,
    /// Claude's auto-deny time as it printed it ("1:32", "about 2 minutes").
    pub deadline: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct PanePrompt {
    pub kind: PanePromptKind,
    pub title: String,
    pub options: Vec<PanePromptOption>,
    /// The dialog's own key hints, such as `1-3 选择 · enter 确认`.
    pub hint: Option<String>,
    /// The tab of the question on screen, for a dialog with several parts (`Editor`).
    pub header: Option<String>,
    /// Which part is on screen, counting from 1.
    pub index: Option<u32>,
    /// How many parts the dialog has.
    pub total: Option<u32>,
    /// Every part's name, in the tab row's order; `Submit` is not one of them.
    pub headers: Vec<String>,
    /// Whether each part is answered (marked `✔` in the tab row), as long as `headers`.
    pub answered: Vec<bool>,
    /// Some option takes typed text (`Type something else`).
    pub allows_custom: bool,
    /// The screen is the review step that submits or cancels the answers, not a question.
    pub is_submit: bool,
    /// The dialog's rows are checkboxes: ticking sends the digit and keeps the dialog open;
    /// `pane_prompt_submit` moves on to the next question or the Submit row.
    pub multi_select: bool,
    /// What is being approved, for a permission prompt; null for an AskUserQuestion.
    pub details: Option<PanePromptDetails>,
    /// The prompt's own start scrolled off the screen read, so its details could not be read.
    pub details_off_screen: bool,
}

/// Reads the dialog the pane is showing, or `None` when it shows none this module can shape
/// into choices. `status` is the block's most urgent program record, when the engine has one.
pub(crate) async fn read(host: &HostHandle, session_id: &str, block_id: &str, status: Option<ProgramStatus>) -> Result<Option<PanePrompt>> {
    let control = host.control().ok_or(EngineError::Offline)?;
    let screen = screen(&control, session_id, block_id).await?;
    Ok(parse(&screen).map(|prompt| with_status(prompt, status.as_ref())))
}

/// Takes a choice from `pane_prompt`'s options and sends it to the pane.
///
/// The number goes first and Enter follows only if the dialog is still there: this version of
/// Claude Code takes a bare number and commits at once (measured on 2.1.347), and a stray
/// Enter would answer the next question of a multi-question `AskUserQuestion` with its
/// default. A dialog that does want Enter still gets one.
pub(crate) async fn answer(host: &HostHandle, session_id: &str, block_id: &str, option_id: &str) -> Result<()> {
    let key = answer_key(option_id)?;
    let control = host.control().ok_or(EngineError::Offline)?;
    // A dialog that closed since the phone drew it must not take the keystroke: a number
    // typed at the prompt would become a message.
    let prompt = parse(&screen(&control, session_id, block_id).await?).ok_or(EngineError::NotWaiting)?;
    let Some(option) = prompt.options.iter().find(|o| o.id == key) else { return Err(EngineError::NotWaiting) };
    if option.is_custom {
        // The digit only puts the cursor on the box; the text arrives through `answer_text`.
        // Answering here would leave the box open or submit it empty.
        return Err(EngineError::Client(ClientError::Protocol("the option takes typed text: send it with pane_prompt_answer_text".into())));
    }
    if key == "y" || key == "n" {
        // A yes/no prompt always takes the letter and Enter together, and its line stays on
        // screen after the answer, so there is nothing to verify against.
        return write(&control, session_id, block_id, &format!("{key}\r")).await;
    }
    if prompt.multi_select {
        // A multi-select row is a checkbox: the digit ticks or unticks it and nothing is
        // submitted or closed. Enter belongs to the row under the cursor, never sent after it.
        write(&control, session_id, block_id, &key).await?;
        tokio::time::sleep(SETTLE).await;
        return Ok(());
    }
    write(&control, session_id, block_id, &key).await?;
    tokio::time::sleep(SETTLE).await;
    let Ok(after) = screen(&control, session_id, block_id).await else { return Ok(()) };
    let Some(now) = parse(&after) else { return Ok(()) };
    if !same_prompt(&now, &prompt) {
        // The next question of a multi-part dialog, the review step, or the program moved on.
        return Ok(());
    }
    // The number alone did not take it. Enter confirms whatever the cursor is on, so it goes
    // only when that is the choice that was made: a dialog that ignores number keys must not
    // be answered with its default.
    if marked_option(&after) != key.parse::<u32>().ok() {
        return Err(EngineError::Client(ClientError::Protocol("the pane did not take the choice".into())));
    }
    write(&control, session_id, block_id, "\r").await?;
    tokio::time::sleep(SETTLE).await;
    let still = screen(&control, session_id, block_id).await.ok().and_then(|s| parse(&s)).is_some_and(|now| same_prompt(&now, &prompt));
    if still {
        return Err(EngineError::Client(ClientError::Protocol("the pane did not take the choice".into())));
    }
    Ok(())
}

/// Answers a question with typed text, through the option that takes it (`Type something
/// else`): the digit puts the cursor on that option, `\n` opens its box (Enter does nothing
/// there), the text goes in, and `\r` commits it. Measured on Claude Code 2.1.347 and 2.1.353.
///
/// The text is written as it is — a path with spaces and slashes reaches the program
/// unchanged. Only line breaks and tabs are folded into spaces: the box is one line, and a
/// newline in it would break the layout instead of the answer.
pub(crate) async fn answer_text(host: &HostHandle, session_id: &str, block_id: &str, option_id: &str, text: &str) -> Result<()> {
    let key = answer_key(option_id)?;
    if key == "y" || key == "n" {
        return Err(EngineError::Client(ClientError::Protocol(format!("not an option with a text box: {option_id}"))));
    }
    let control = host.control().ok_or(EngineError::Offline)?;
    // The box only belongs to an option that asks for text; anything else would put the
    // text where the program reads commands.
    let before = parse(&screen(&control, session_id, block_id).await?).ok_or(EngineError::NotWaiting)?;
    if !before.options.iter().any(|o| o.id == key && o.is_custom) {
        return Err(EngineError::NotWaiting);
    }
    write(&control, session_id, block_id, &key).await?;
    match wait_picked(&control, session_id, block_id, &key, &before).await? {
        Picked::Box => {}
        Picked::Row => {
            // The cursor sits on the custom row: Enter opens its box.
            write(&control, session_id, block_id, "\n").await?;
            wait_box(&control, session_id, block_id, &key).await?;
        }
        Picked::Gone => return Err(box_not_open()),
    }
    write(&control, session_id, block_id, &one_line(text)).await?;
    tokio::time::sleep(TYPING).await;
    write(&control, session_id, block_id, "\r").await?;
    tokio::time::sleep(SETTLE).await;
    let after = screen(&control, session_id, block_id).await?;
    // Still in the box means the carriage return only moved within it; back on the same list
    // means the answer was dropped.
    let stuck = in_edit_mode(&after, &key) || parse(&after).is_some_and(|now| same_prompt(&now, &before));
    if stuck {
        return Err(EngineError::Client(ClientError::Protocol("the pane did not take the answer".into())));
    }
    Ok(())
}

/// How long each wait for the pane's redraw gets, and how many of them a box opening takes:
/// a large pane repaints its dialog more slowly than the 400ms a keystroke settles in, and a
/// read taken too early still shows the old screen.
const PICK_STEP: Duration = Duration::from_millis(250);
const PICK_TRIES: usize = 5;

/// Where the digit sent to a custom row landed.
enum Picked {
    /// The box opened without an Enter.
    Box,
    /// The cursor marks the custom row; Enter opens the box.
    Row,
    /// The dialog moved on without the box.
    Gone,
}

fn box_not_open() -> EngineError {
    EngineError::Client(ClientError::Protocol("the pane did not open the answer box".into()))
}

/// Waits until the digit lands: the box opens by itself or the cursor marks the custom row.
/// Enter must not be sent before the mark moves, or it would commit whatever row the cursor
/// was on — the same guard `answer` keeps for its numbered choice.
async fn wait_picked(control: &Control, session_id: &str, block_id: &str, key: &str, before: &PanePrompt) -> Result<Picked> {
    let key_number = key.parse::<u32>().ok();
    for attempt in 0..PICK_TRIES {
        if attempt > 0 {
            tokio::time::sleep(PICK_STEP).await;
        }
        let screen = screen(control, session_id, block_id).await?;
        if in_edit_mode(&screen, key) {
            return Ok(Picked::Box);
        }
        // Only positive evidence counts: a half-drawn screen parses as some other dialog,
        // and the old cursor is not where the digit put it. Anything else asks for a re-read.
        if let Some(now) = parse(&screen)
            && same_prompt(&now, before)
            && marked_option(&screen) == key_number
        {
            return Ok(Picked::Row);
        }
    }
    Ok(Picked::Gone)
}

/// Waits for the box Enter opened, the way its own redraw needs.
async fn wait_box(control: &Control, session_id: &str, block_id: &str, key: &str) -> Result<String> {
    for _ in 0..PICK_TRIES {
        tokio::time::sleep(PICK_STEP).await;
        let screen = screen(control, session_id, block_id).await?;
        if in_edit_mode(&screen, key) {
            return Ok(screen);
        }
    }
    Err(box_not_open())
}

/// Takes the review step that follows a multi-part question: its list submits or cancels the
/// answers, and the digit commits like any other list. Enter is the fallback, and only while
/// the cursor still sits on the submit option.
///
/// A multi-select dialog has a `Submit` row instead of a review menu: the right arrow moves
/// the cursor off the checkboxes onto it (or on to the next question), and Enter confirms it.
pub(crate) async fn submit(host: &HostHandle, session_id: &str, block_id: &str) -> Result<()> {
    let control = host.control().ok_or(EngineError::Offline)?;
    let before = screen(&control, session_id, block_id).await?;
    let Some(prompt) = parse(&before) else { return Err(EngineError::NotWaiting) };
    if prompt.multi_select {
        if submit_marked(&before) {
            write(&control, session_id, block_id, "\r").await?;
            tokio::time::sleep(SETTLE).await;
            return Ok(());
        }
        write(&control, session_id, block_id, ARROW_RIGHT).await?;
        tokio::time::sleep(SETTLE).await;
        let after = screen(&control, session_id, block_id).await?;
        // Moving on to another question is a valid end: that question is now the prompt.
        if parse(&after).is_none() || !submit_marked(&after) {
            return Ok(());
        }
        write(&control, session_id, block_id, "\r").await?;
        tokio::time::sleep(SETTLE).await;
        return Ok(());
    }
    if !prompt.is_submit {
        return Err(EngineError::NotWaiting);
    }
    let review = prompt;
    write(&control, session_id, block_id, "1").await?;
    tokio::time::sleep(SETTLE).await;
    let after = screen(&control, session_id, block_id).await?;
    if !parse(&after).is_some_and(|now| now.is_submit) {
        return Ok(());
    }
    if marked_option(&after) != Some(1) {
        return Err(EngineError::Client(ClientError::Protocol("the pane did not take the submit".into())));
    }
    write(&control, session_id, block_id, "\r").await?;
    tokio::time::sleep(SETTLE).await;
    let still = screen(&control, session_id, block_id).await.ok().and_then(|s| parse(&s)).is_some_and(|now| now.is_submit && now.title == review.title);
    if still {
        return Err(EngineError::Client(ClientError::Protocol("the pane did not take the submit".into())));
    }
    Ok(())
}

/// Switches a multi-part dialog to the part at `target` (counting from 0), with the arrow
/// keys the dialog itself offers (`←/→ to switch`): CSI D and CSI C, measured on 2.1.347.
/// Each key moves one part, so the screen is read after every one; the same target twice
/// moves nothing.
pub(crate) async fn switch(host: &HostHandle, session_id: &str, block_id: &str, target: u32) -> Result<()> {
    let control = host.control().ok_or(EngineError::Offline)?;
    let prompt = parse(&screen(&control, session_id, block_id).await?).ok_or(EngineError::NotWaiting)?;
    if prompt.headers.is_empty() {
        return Err(EngineError::Client(ClientError::Protocol("this dialog has no questions to switch between".into())));
    }
    if target as usize >= prompt.headers.len() {
        return Err(EngineError::Client(ClientError::Protocol(format!("no question {target} in this dialog"))));
    }
    // The review step sits after the last question, so it counts as one past it.
    let mut current = position(&prompt).ok_or(EngineError::Client(ClientError::Protocol("the pane's question cannot be told apart".into())))?;
    for _ in 0..3 {
        let Some(key) = switch_key(current, target + 1) else { return Ok(()) };
        write(&control, session_id, block_id, key).await?;
        tokio::time::sleep(SETTLE).await;
        let Some(now) = parse(&screen(&control, session_id, block_id).await?) else { break };
        if now.headers.len() != prompt.headers.len() {
            break;
        }
        current = match position(&now) {
            Some(p) => p,
            None => break,
        };
    }
    if switch_key(current, target + 1).is_none() {
        return Ok(());
    }
    Err(EngineError::Client(ClientError::Protocol("the pane did not switch question".into())))
}

/// Where the dialog stands, one number per place: a question's own number, or one past the
/// last question for the review step.
fn position(prompt: &PanePrompt) -> Option<u32> {
    match prompt.index {
        Some(i) => Some(i),
        None if prompt.is_submit => Some(prompt.headers.len() as u32 + 1),
        None => None,
    }
}

/// The key that moves one place from `current` toward `target`, or nothing at all when they
/// are the same place.
fn switch_key(current: u32, target: u32) -> Option<&'static str> {
    match target.cmp(&current) {
        std::cmp::Ordering::Less => Some(ARROW_LEFT),
        std::cmp::Ordering::Greater => Some(ARROW_RIGHT),
        std::cmp::Ordering::Equal => None,
    }
}

const ARROW_LEFT: &str = "\u{1b}[D";
const ARROW_RIGHT: &str = "\u{1b}[C";

/// Whether two reads show the same dialog: the same question and the same options, ticks
/// included (a multi-select tick changes nothing else on screen).
fn same_prompt(a: &PanePrompt, b: &PanePrompt) -> bool {
    a.title == b.title
        && a.options.len() == b.options.len()
        && a.options.iter().zip(&b.options).all(|(x, y)| x.id == y.id && x.label == y.label && x.checked == y.checked)
}

/// The cursor sits on a multi-select dialog's `Submit` row (the right arrow moved it there).
fn submit_marked(screen: &str) -> bool {
    let window = window_of(screen);
    window.iter().rev().take(4).any(|line| {
        let t = line.trim_start();
        t.starts_with('❯').then(|| t.trim_start_matches('❯').trim()).is_some_and(|rest| rest.eq_ignore_ascii_case("submit"))
    })
}

/// Whether the screen shows the box of the option `key` opened for typed text: its line is
/// `❯ 4.` with nothing after the dot, and the text typed so far sits on the line below.
fn in_edit_mode(screen: &str, key: &str) -> bool {
    let needle = format!("❯ {key}.");
    window_of(screen).iter().any(|line| line.trim_start().strip_prefix(needle.as_str()).is_some_and(|rest| rest.trim().is_empty()))
}

/// The text as one line the box can hold: runs of whitespace become one space, and the rest
/// is cut to [`MAX_TEXT`] characters.
fn one_line(text: &str) -> String {
    cut(&text.split_whitespace().collect::<Vec<_>>().join(" "), MAX_TEXT)
}

/// The option the dialog's cursor sits on: the one its `❯` marks.
fn marked_option(screen: &str) -> Option<u32> {
    let window = window_of(screen);
    window.iter().rev().find_map(|line| {
        let rest = line.trim_start().strip_prefix('❯')?;
        option(rest).map(|o| o.number)
    })
}

/// The most bytes of a pane's text one read carries. A pane's scrollback can be megabytes and
/// the dialog is at its bottom, so only the last chunk is read.
const SCREEN_BYTES: u64 = 16 * 1024;

pub(crate) async fn screen(control: &Control, session_id: &str, block_id: &str) -> Result<String> {
    let args = json!({"format": "text", "trim": true, "max_bytes": SCREEN_BYTES});
    let v = control.call_block(session_id, block_id, "format", args).await?;
    let mut content = v["content"].as_str().unwrap_or_default().to_owned();
    // Long scrollback: the reply is only its head, so the tail is read instead.
    if let (Some(id), Some(total)) = (v["id"].as_u64(), v["total"].as_u64()) {
        let offset = total.saturating_sub(SCREEN_BYTES);
        let v = control.call_block(session_id, block_id, "blob_read", json!({"id": id, "offset": offset, "max_bytes": SCREEN_BYTES})).await?;
        content = v["data"].as_str().unwrap_or_default().to_owned();
        if offset > 0 {
            // The chunk starts mid-line; that partial line is not part of the dialog.
            content = content.split_once('\n').map(|(_, rest)| rest.to_owned()).unwrap_or_default();
        }
    }
    Ok(content)
}

async fn write(control: &Control, session_id: &str, block_id: &str, data: &str) -> Result<()> {
    control.call_block(session_id, block_id, "write", json!({"data": data})).await?;
    Ok(())
}

/// What an answer may send: one or two digits, or a single `y`/`n`. Anything else would be
/// text typed into the program, so it is refused here rather than sent.
fn answer_key(option_id: &str) -> Result<String> {
    let id = option_id.trim();
    let digits = !id.is_empty() && id.len() <= 2 && id.bytes().all(|b| b.is_ascii_digit()) && !id.starts_with('0');
    if digits {
        return Ok(id.to_string());
    }
    let lower = id.to_ascii_lowercase();
    if lower == "y" || lower == "n" {
        return Ok(lower);
    }
    Err(EngineError::Client(ClientError::Protocol(format!("not a choice: {option_id}"))))
}

/// The server's status names the kind of prompt. It does not name the title: a multi-part
/// dialog's status keeps the first question's text while later parts are on screen (measured
/// on 2.1.347), so the screen's own question is the one to show. The status only fills a
/// title the screen could not give.
fn with_status(mut prompt: PanePrompt, status: Option<&ProgramStatus>) -> PanePrompt {
    let Some(status) = status.filter(|s| s.state == ProgramState::Blocked) else { return prompt };
    if prompt.is_submit {
        // The review step is not a question; the status still names the first one.
        return prompt;
    }
    match status.kind.as_deref() {
        Some("permission") => prompt.kind = PanePromptKind::Permission,
        Some("question") => prompt.kind = PanePromptKind::Question,
        _ => {}
    }
    if prompt.title.trim().is_empty()
        && let Some(msg) = status.msg.as_deref().map(str::trim).filter(|m| !m.is_empty())
    {
        prompt.title = cut(msg, MAX_TITLE);
    }
    prompt
}

/// The dialog in the bottom rows of `screen`, or `None` when there is none.
pub(crate) fn parse(screen: &str) -> Option<PanePrompt> {
    let raw_all: Vec<&str> = screen.lines().map(str::trim_end).collect();
    // Blank rows at the bottom are a screen that isn't full; they hide nothing.
    let end = raw_all.iter().rposition(|l| !l.trim().is_empty())? + 1;
    let raw = &raw_all[end.saturating_sub(WINDOW)..end];
    let cleaned: Vec<String> = raw.iter().map(|l| clean_line(l)).collect();
    let window: Vec<&str> = cleaned.iter().map(String::as_str).collect();
    numbered(&window, raw).or_else(|| yes_no(&window))
}

/// The cleaned rows of the screen's bottom window: trailing spaces gone, a panel's left
/// margin (`│ #5 …`) stripped so the question or option starts at its own text.
fn window_of(screen: &str) -> Vec<String> {
    let raw: Vec<&str> = screen.lines().collect();
    let Some(end) = raw.iter().rposition(|l| !l.trim().is_empty()).map(|i| i + 1) else { return Vec::new() };
    raw[end.saturating_sub(WINDOW)..end].iter().map(|l| clean_line(l)).collect()
}

fn clean_line(line: &str) -> String {
    let trimmed = line.trim_end();
    let start = trimmed.trim_start();
    for mark in ['│', '┃'] {
        if let Some(rest) = start.strip_prefix(mark) {
            return rest.strip_prefix(' ').unwrap_or(rest).trim_end().to_string();
        }
    }
    trimmed.to_string()
}

/// One numbered option line as the dialog draws it, before its description/continuation lines.
struct RawOption {
    number: u32,
    label: String,
    checked: Option<bool>,
    extra: Vec<String>,
}

/// Where a line's option text starts, past indentation, box borders and a cursor marker.
fn content_column(line: &str) -> usize {
    let chars: Vec<char> = line.chars().collect();
    let mut i = 0;
    while i < chars.len() && (chars[i] == ' ' || chars[i] == '\t' || "│┃|".contains(chars[i])) {
        i += 1;
    }
    if i < chars.len() && "❯›▶>→•*".contains(chars[i]) {
        i += 1;
        while i < chars.len() && (chars[i] == ' ' || chars[i] == '\t') {
            i += 1;
        }
    }
    i
}

/// A dialog of numbered options: a question, then `1. …`, `2. …`, in order, at the bottom.
fn numbered(window: &[&str], raw: &[&str]) -> Option<PanePrompt> {
    let last = window.iter().rposition(|l| option(l).is_some())?;
    let menu_column = content_column(window[last]);
    let is_option = |line: &str| option(line).is_some() && content_column(line) <= menu_column;
    // An option's description or wrapped label can run on below it, indented under the
    // option's text; the last option's does too. A multi-select dialog's `Submit` row sits
    // there as well, but is its own unnumbered row, not part of the option's label.
    let mut body_end = last;
    while let Some(next) = window.get(body_end + 1) {
        if next.trim().is_empty() || separator(next) || indent(next) <= 4 || is_submit_row(next) {
            break;
        }
        body_end += 1;
    }
    // A dialog ends the screen: only its key hints (and a multi-select `Submit` row) follow
    // the last option. A pane's own footer (a long rule with the session title set into it)
    // can sit under the hint; it belongs to the terminal chrome, not the dialog.
    let trailing_all: Vec<&str> = window[body_end + 1..].iter().map(|l| l.trim()).filter(|l| !l.is_empty()).collect();
    let mut trailing: Vec<&str> = Vec::new();
    let mut under_hint = false;
    for line in trailing_all {
        if under_hint {
            if is_footer_rule(line) {
                continue;
            }
            return None;
        }
        if hint(line) {
            under_hint = true;
        }
        trailing.push(line);
    }
    if trailing.len() > 2 || trailing.iter().any(|l| !hint(l) && !is_submit_row(l)) {
        return None;
    }
    let has_submit_row = trailing.iter().any(|l| is_submit_row(l));

    // Above the last option: the rest of the run counts down to 1. Wrapped description or
    // label lines sit between options and are skipped here, then joined to their option below.
    let mut first = last;
    let mut expected = option(window[last])?.number;
    for (i, line) in window[..last].iter().enumerate().rev() {
        if line.trim().is_empty() || separator(line) {
            break;
        }
        if is_option(line) {
            let n = option(line)?.number;
            if n + 1 != expected {
                return None;
            }
            expected = n;
            first = i;
        } else if indent(line) > 4 {
            continue;
        } else {
            break;
        }
    }
    // An option cut off at the top of the window leaves a list nobody can answer from.
    if expected != 1 {
        return None;
    }

    let mut raw_options: Vec<RawOption> = Vec::new();
    for line in &window[first..=body_end] {
        if is_option(line) {
            let parsed = option(line)?;
            raw_options.push(RawOption { number: parsed.number, label: parsed.label, checked: parsed.checked, extra: Vec::new() });
        } else if let Some(current) = raw_options.last_mut() {
            let text = line.trim();
            if !text.is_empty() && !separator(line) && !is_submit_row(line) {
                current.extra.push(text.to_string());
            }
        }
    }
    if raw_options.len() < 2 {
        return None;
    }

    let tabs = tabs(window, first);
    let ask_dialog = tabs.is_some();
    let any_checkbox = raw_options.iter().any(|o| o.checked.is_some());
    let multi_select = any_checkbox || has_submit_row;
    let options: Vec<PanePromptOption> = raw_options
        .into_iter()
        .map(|o| {
            let base = cut(&o.label, MAX_LABEL);
            let extra = o.extra.iter().fold(String::new(), |acc, line| if acc.is_empty() { line.clone() } else { join_wrapped(&acc, line) });
            let (label, description) = if ask_dialog {
                let desc = (!extra.is_empty() && extra != clean_check_mark(&base)).then(|| cut(&extra, MAX_LABEL));
                (base, desc)
            } else if extra.is_empty() {
                (base, None)
            } else {
                (cut(&join_wrapped(&base, &extra), MAX_LABEL), None)
            };
            let is_custom = custom_entry(&label) || description.as_deref().is_some_and(custom_entry);
            PanePromptOption {
                id: o.number.to_string(),
                is_danger: danger(&label),
                is_custom,
                checked: if multi_select { o.checked.unwrap_or(false) } else { false },
                label,
                description,
            }
        })
        .collect();

    let is_submit = tabs.as_ref().is_some_and(Tabs::is_submit) && options[0].label.to_lowercase().starts_with("submit");
    // The review step has no question of its own: its title is the answers it shows.
    let title = if is_submit { cut(&review(window, tabs.as_ref().map(|t| t.line), first), MAX_TITLE) } else { cut(&question(window, first)?, MAX_TITLE) };
    let headers: Vec<String> = tabs.iter().flat_map(|t| t.headers.iter().map(|(h, _)| h.clone())).collect();
    let answered: Vec<bool> = tabs.iter().flat_map(|t| t.headers.iter().map(|(_, a)| *a)).collect();
    let (header, index) = match (&tabs, is_submit) {
        (Some(t), false) => {
            let current = t.current(&title);
            (current.map(|i| t.headers[i].0.clone()), current.map(|i| i as u32 + 1))
        }
        _ => (None, None),
    };
    let total = (!headers.is_empty()).then_some(headers.len() as u32);
    let allows_custom = options.iter().any(|o| o.is_custom);
    let (details, details_off_screen) = if ask_dialog || is_submit {
        (None, false)
    } else {
        let start = question_start(window, first).unwrap_or(first);
        match parse_prompt_details(raw, start) {
            DetailsResult::None => (None, false),
            DetailsResult::OffScreen => (None, true),
            DetailsResult::Found(d) => (Some(d), false),
        }
    };
    Some(PanePrompt {
        kind: kind_of(&title),
        title,
        options,
        hint: hint_text(&trailing),
        header,
        index,
        total,
        headers,
        answered,
        allows_custom,
        is_submit,
        multi_select,
        details,
        details_off_screen,
    })
}

/// The tab row a multi-part dialog draws above its question, such as
/// `  Ask  Editor   Timezone   Submit`, or the `  Ask · Editor` line a single-part one draws.
struct Tabs {
    /// One entry per question, in order, and whether it is already answered (marked `✔`).
    headers: Vec<(String, bool)>,
    /// The row it was read from, for the lines under it.
    line: usize,
}

impl Tabs {
    /// Whether the row offers the review step and every question is answered.
    fn is_submit(&self) -> bool {
        !self.headers.is_empty() && self.headers.iter().all(|(_, answered)| *answered)
    }

    /// The question on screen: the header its text mentions, else the first unanswered one.
    fn current(&self, question: &str) -> Option<usize> {
        let text = question.to_lowercase();
        let named = self
            .headers
            .iter()
            .enumerate()
            .filter(|(_, (h, _))| !h.is_empty() && text.contains(&h.to_lowercase()))
            .max_by_key(|(_, (h, _))| h.chars().count())
            .map(|(i, _)| i);
        named.or_else(|| self.headers.iter().position(|(_, answered)| !answered))
    }
}

/// The tab row above `first`, if the dialog drew one. A row names `Ask` first; a multi-part
/// one ends with the `Submit` tab, a single-part one is `Ask · <header>`.
fn tabs(window: &[&str], first: usize) -> Option<Tabs> {
    let line = window[..first].iter().enumerate().rev().find_map(|(i, line)| {
        if indent(line) > 2 {
            return None;
        }
        let text = line.trim();
        let rest = text.strip_prefix("Ask")?;
        if rest.starts_with(|c: char| c.is_alphanumeric()) {
            return None;
        }
        Some((i, rest.trim()))
    })?;
    let (i, rest) = line;
    if let Some(header) = rest.strip_prefix('·') {
        return Some(Tabs { headers: vec![(header.trim().to_string(), false)], line: i });
    }
    let parts: Vec<&str> = rest.split("  ").map(str::trim).filter(|p| !p.is_empty()).collect();
    if parts.len() < 2 || parts.last() != Some(&"Submit") {
        return None;
    }
    let headers = parts[..parts.len() - 1]
        .iter()
        .map(|p| match p.strip_suffix('✔') {
            Some(h) => (h.trim().to_string(), true),
            None => (p.to_string(), false),
        })
        .collect();
    Some(Tabs { headers, line: i })
}

/// The review step's own words: the answers listed between its tab row and its options.
fn review(window: &[&str], tabs_line: Option<usize>, first: usize) -> String {
    let from = tabs_line.map(|l| l + 1).unwrap_or(0);
    let mut out = String::new();
    for line in &window[from..first] {
        let text = line.split_whitespace().collect::<Vec<_>>().join(" ");
        if text.is_empty() || separator(line) {
            continue;
        }
        if out.is_empty() {
            out = text;
        } else if out.ends_with(':') {
            out = format!("{out} {text}");
        } else {
            out = format!("{out} · {text}");
        }
    }
    if out.is_empty() { "Submit answers".to_string() } else { out }
}

/// A bare `Continue? [y/n]` confirmation, for programs that ask without numbering anything.
fn yes_no(window: &[&str]) -> Option<PanePrompt> {
    let last = window.iter().rposition(|l| !l.trim().is_empty())?;
    let mut question = None;
    // The prompt is at the bottom: below it there is only a hint or a bare prompt mark.
    for line in window[..=last].iter().rev() {
        let text = line.trim();
        if text.is_empty() || hint(text) || prompt_mark(text) {
            continue;
        }
        question = Some(text).filter(|t| marker(t));
        break;
    }
    let title = cut(question?, MAX_TITLE);
    Some(PanePrompt {
        kind: PanePromptKind::Permission,
        title,
        options: vec![
            PanePromptOption { id: "y".into(), label: "Yes".into(), description: None, is_danger: false, is_custom: false, checked: false },
            PanePromptOption { id: "n".into(), label: "No".into(), description: None, is_danger: true, is_custom: false, checked: false },
        ],
        hint: None,
        header: None,
        index: None,
        total: None,
        headers: Vec::new(),
        answered: Vec::new(),
        allows_custom: false,
        is_submit: false,
        multi_select: false,
        details: None,
        details_off_screen: false,
    })
}

/// The line that asks: the contiguous lines above the options, up to a blank line, a rule or
/// the tab row, joined back into one title. A wrapped question at a narrow width is read whole.
fn question(window: &[&str], first: usize) -> Option<String> {
    let start = question_start(window, first)?;
    let mut i = start;
    let mut lines: Vec<&str> = Vec::new();
    while i < first {
        let text = window[i].trim();
        if text.is_empty() || separator(window[i]) {
            i += 1;
            continue;
        }
        lines.push(text);
        i += 1;
    }
    if lines.is_empty() {
        return None;
    }
    let mut out = String::new();
    for line in lines {
        out = if out.is_empty() { line.to_string() } else { join_wrapped(&out, line) };
    }
    Some(out)
}

/// The first line of the question above `first` (the option it belongs to).
fn question_start(window: &[&str], first: usize) -> Option<usize> {
    let mut i = first;
    while i > 0 && window[i - 1].trim().is_empty() {
        i -= 1;
    }
    let end = i;
    if end == 0 {
        return None;
    }
    // A wrapped question keeps its first line's indent; a line further left is another
    // program's output above it, not the question going on.
    let base = indent(window[end - 1]);
    loop {
        if i == 0 {
            break;
        }
        let line = window[i - 1];
        let text = line.trim();
        if text.is_empty() || separator(line) || ask_row(text) || option(line).is_some() || indent(line) > 4 || indent(line) < base {
            break;
        }
        i -= 1;
    }
    (i < end).then_some(i)
}

/// The dialog's own tab row (`Ask · Checks` or `Ask  Fruit   Drink   Submit`).
fn ask_row(text: &str) -> bool {
    text.strip_prefix("Ask").is_some_and(|rest| !rest.starts_with(|c: char| c.is_alphanumeric()) && rest.starts_with(' '))
}

/// `1. Yes`, `❯ 2. [ ] Lint` → (1, "Yes") / (2, "Lint", unchecked). The checkbox is read off
/// the label and kept as the tick state.
fn option(line: &str) -> Option<OptionLine> {
    let raw = line.trim_start();
    let text = raw.strip_prefix('❯').map(str::trim_start).unwrap_or(raw);
    let digits = text.bytes().take_while(u8::is_ascii_digit).count();
    if digits == 0 || digits > 2 {
        return None;
    }
    let n: u32 = text[..digits].parse().ok()?;
    let rest = text[digits..].strip_prefix('.')?.trim();
    if n == 0 || rest.is_empty() {
        return None;
    }
    let (label, checked) = split_checkbox(rest);
    if label.is_empty() {
        return None;
    }
    Some(OptionLine { number: n, label: label.to_string(), checked })
}

struct OptionLine {
    number: u32,
    label: String,
    checked: Option<bool>,
}

/// `[ ] Lint` / `[✔] Type check` / `☐ Lint` → (label, Some(checked)); anything else has none.
fn split_checkbox(text: &str) -> (&str, Option<bool>) {
    for (open, close) in [('[', ']'), ('☐', '\0'), ('☑', '\0')] {
        if let Some(rest) = text.strip_prefix(open) {
            if close == '\0' {
                return (rest.trim_start(), Some(open == '☑'));
            }
            if let Some(after) = rest.find(close) {
                let inner = rest[..after].trim();
                if inner.chars().count() <= 1 && inner.chars().all(|c| matches!(c, ' ' | 'x' | 'X' | '✔' | '✓')) {
                    return (rest[after + 1..].trim_start(), Some(!inner.trim().is_empty() && inner != " "));
                }
            }
        }
    }
    (text, None)
}

/// A multi-select dialog's `Submit` row, drawn unnumbered under the last checkbox option.
fn is_submit_row(line: &str) -> bool {
    let text = line.trim_start();
    let text = text.strip_prefix('❯').map(str::trim_start).unwrap_or(text);
    text.eq_ignore_ascii_case("submit")
}

/// A label without the check mark the pane draws on a chosen row, for comparing a description.
fn clean_check_mark(label: &str) -> String {
    label.replace('✔', "").split_whitespace().collect::<Vec<_>>().join(" ")
}

fn indent(line: &str) -> usize {
    line.chars().take_while(|c| *c == ' ').count()
}

/// Joins a wrapped line back onto its label: a line broken between two CJK characters was
/// broken by the terminal's width and reads wrong with a space in it, while two words of a
/// Latin label need one.
fn join_wrapped(label: &str, next: &str) -> String {
    let wide = |c: char| matches!(c as u32, 0x2E80..=0x9FFF | 0xF900..=0xFAFF | 0xFE30..=0xFE4F | 0xFF00..=0xFFEF);
    match (label.chars().last(), next.chars().next()) {
        (Some(a), Some(b)) if wide(a) && wide(b) => format!("{label}{next}"),
        _ => format!("{label} {next}"),
    }
}

/// A line drawn with rules only, such as the box between a diff and its question.
fn separator(line: &str) -> bool {
    let text = line.trim();
    !text.is_empty() && text.chars().all(|c| "─━╌┄┈│┃╎…·-—=_ ".contains(c))
}

/// A refusal: the option that says no. UI shows these in the danger color.
fn danger(label: &str) -> bool {
    let text = label.trim_start().to_lowercase();
    ["no", "deny", "cancel", "reject", "never", "not now"].iter().any(|word| {
        text == *word || text.starts_with(&format!("{word} ")) || text.starts_with(&format!("{word},"))
    }) || ["取消", "拒绝", "否", "不要", "放弃"].iter().any(|word| text.contains(word))
}

// ---- what a permission prompt asks to do ----

/// What reading a prompt's lines above its question came to.
enum DetailsResult {
    None,
    OffScreen,
    Found(PanePromptDetails),
}

const RULE_CHARS: &str = "─━▔╌╍┄┅┈┉";
const WRAP_SLACK: usize = 2;

/// Reads the tool line, summary, command/diff body and notes above the question at `q_start`.
/// Only Claude's rule-framed prompts are read; an AskUserQuestion is handled by its tab row.
fn parse_prompt_details(raw: &[&str], q_start: usize) -> DetailsResult {
    let mut framed = false;
    for i in (0..q_start).rev() {
        let line = raw[i];
        if is_opening_rule(line) {
            return opened_at(raw, i, q_start);
        }
        if is_rule_line(line) || margin_line(line) {
            framed = true;
        }
    }
    if framed { DetailsResult::OffScreen } else { DetailsResult::None }
}

/// The details of a prompt opened by the rule at `rule`; anything else is not this prompt's.
fn opened_at(raw: &[&str], rule: usize, q_start: usize) -> DetailsResult {
    let opening = raw[rule];
    let boxed = opening.trim_start().starts_with('╭') || opening.trim_start().starts_with('┌');
    let segment = &raw[rule + 1..q_start];
    // A box already closed above the question is not this prompt's frame.
    if boxed && segment.iter().any(|l| l.trim_start().starts_with('╰') || l.trim_start().starts_with('└')) {
        return DetailsResult::None;
    }
    let Some(first) = segment.first() else { return DetailsResult::None };
    // A command's own margin straight under a rule: the prompt's top has scrolled away.
    if !boxed && margin_line(first) {
        return DetailsResult::OffScreen;
    }
    let width = if boxed { usize::MAX } else { opening.trim_end().chars().count() };
    match read_block(segment, width) {
        Some(d) => DetailsResult::Found(d),
        None => DetailsResult::None,
    }
}

/// A prompt's line with its frame gone, and how far across the terminal it ran.
#[derive(Clone)]
struct FrameRow {
    text: String,
    /// Whether it sat in a command's left-only `│ ` margin.
    margin: bool,
    /// The column its text ended at, borders included.
    used: usize,
}

/// Title, summary, body and notes from a prompt's lines, title first.
fn read_block(raws: &[&str], width: usize) -> Option<PanePromptDetails> {
    let mut rows: Vec<FrameRow> = raws.iter().map(|l| frame_row(l)).collect();
    while rows.last().is_some_and(|r| r.text.trim().is_empty()) {
        rows.pop();
    }
    let first = rows.first()?;
    let title = first.text.trim().to_string();
    if title.is_empty() || title.starts_with("Ask") || question_header(&title) || is_frame_line(&title) || conversation_marker(&first.text) {
        return None;
    }
    // The header runs to a blank line, a rule, or the body's margin.
    let mut index = 1;
    let mut header: Vec<FrameRow> = Vec::new();
    while index < rows.len() {
        let row = &rows[index];
        if row.text.trim().is_empty() || row.margin || is_frame_line(&row.text) || is_plain_rule(&row.text) {
            break;
        }
        header.push(row.clone());
        index += 1;
    }
    let prose: Vec<String> = unwrap(&header, width).into_iter().map(|l| l.trim().to_string()).filter(|l| !l.is_empty() && !is_tip(l)).collect();
    let mut summary = (!prose.is_empty()).then(|| prose.join("\n"));

    let rest = &rows[index..];
    let rules: Vec<usize> = rest.iter().enumerate().filter(|(_, r)| !r.margin && is_plain_rule(&r.text)).map(|(i, _)| i).collect();
    let last_rule = rules.last().copied();
    let body_rows: Vec<FrameRow> = match last_rule {
        Some(at) => rest[..at].iter().filter(|r| !is_frame_line(&r.text)).cloned().collect(),
        None => rest.to_vec(),
    };
    let notes_rows: &[FrameRow] = match last_rule {
        Some(at) => &rest[at + 1..],
        None => &[],
    };
    let mut notes: Vec<String> = unwrap(notes_rows, width).into_iter().map(|l| l.trim().to_string()).filter(|l| !l.is_empty() && !is_tip(l)).collect();
    let mut body_lines = unwrap(&body_rows, width);
    // Without a separator, a warning paragraph at the end is still notes.
    if last_rule.is_none() {
        let mut trailing: Vec<String> = Vec::new();
        while let Some(last) = body_lines.last() {
            let line = last.trim().to_string();
            if line.is_empty() && !trailing.is_empty() {
                break;
            }
            if !line.is_empty() && !is_warning(&line) {
                break;
            }
            body_lines.pop();
            if !line.is_empty() {
                trailing.insert(0, line);
            }
        }
        trailing.append(&mut notes);
        notes = trailing;
    }
    let deadline = notes.iter().find_map(|line| extract_deadline(line));
    let mut body = dedent(&body_lines);
    // Older Claude drew a Bash prompt's description under the command with no line between.
    if summary.is_none()
        && title.starts_with("Bash")
        && body.len() > 1
        && !body[body.len() - 2].is_empty()
        && body.last().is_some_and(|l| is_prose(l))
    {
        summary = body.pop().map(|l| l.trim().to_string());
    }
    Some(PanePromptDetails { title: Some(title), summary, body, notes, deadline })
}

/// The prompt's line with box sides and trailing padding dropped, keeping its margin flag.
fn frame_row(raw: &str) -> FrameRow {
    let mut line = raw.trim_end().to_string();
    let used = line.chars().count();
    loop {
        let t = line.trim_start();
        let Some(rest) = t.strip_prefix('│').or_else(|| t.strip_prefix('┃')) else { break };
        let t2 = rest.trim_end();
        let Some(inner) = t2.strip_suffix('│').or_else(|| t2.strip_suffix('┃')) else { break };
        if inner.trim().is_empty() {
            break;
        }
        line = inner.trim_end().to_string();
    }
    if margin_line(&line) {
        let after = line.trim_start();
        let after = after.strip_prefix('│').or_else(|| after.strip_prefix('┃')).unwrap_or(after);
        FrameRow { text: after.strip_prefix(' ').unwrap_or(after).trim_end().to_string(), margin: true, used }
    } else {
        FrameRow { text: line, margin: false, used }
    }
}

/// A command's left-only `│ ` margin, never a closed box side.
fn margin_line(line: &str) -> bool {
    let t = line.trim_end();
    let s = t.trim_start();
    let is_mark = s.starts_with('│') || s.starts_with('┃');
    let ends_open = !(t.ends_with('│') || t.ends_with('┃'));
    let next_space = s.chars().nth(1).is_none_or(|c| c.is_whitespace());
    is_mark && ends_open && next_space
}

/// Joins the lines the terminal wrapped. A line wrapped when the next one's first word would
/// not have fitted after it; a word broken mid-word joins without a space.
fn unwrap(rows: &[FrameRow], width: usize) -> Vec<String> {
    let mut out: Vec<String> = Vec::new();
    let mut previous: Option<&FrameRow> = None;
    for row in rows {
        let text = &row.text;
        let next = first_word(text);
        let trimmed = text.trim();
        let wrap_limit = width.saturating_sub(WRAP_SLACK);
        let wrapped = previous.is_some_and(|p| {
            out.last().is_some_and(|before| !before.trim().is_empty())
                && !next.is_empty()
                && p.margin == row.margin
                && !is_warning(trimmed)
                && !is_tip(trimmed)
                && p.used + 1 + next.chars().count() > wrap_limit
        });
        if wrapped {
            let before = out.last().cloned().unwrap_or_default();
            let broken = previous.is_some_and(|p| p.used >= wrap_limit)
                && last_word(&before).chars().count() + next.chars().count() > width.saturating_sub(WRAP_SLACK * 2);
            let joined = format!("{before}{}{}", if broken { "" } else { " " }, text.trim_start());
            if let Some(last) = out.last_mut() {
                *last = joined;
            }
        } else {
            out.push(text.clone());
        }
        previous = Some(row);
    }
    out
}

fn first_word(line: &str) -> &str {
    line.trim_start().split(' ').next().unwrap_or("")
}

fn last_word(line: &str) -> &str {
    line.trim_end().split(' ').next_back().unwrap_or("")
}

/// Removes the indent every non-blank line shares; blank lines become empty.
fn dedent(lines: &[String]) -> Vec<String> {
    let mut trimmed: Vec<String> = lines.to_vec();
    while trimmed.first().is_some_and(|l| l.trim().is_empty()) {
        trimmed.remove(0);
    }
    while trimmed.last().is_some_and(|l| l.trim().is_empty()) {
        trimmed.pop();
    }
    let common = trimmed.iter().filter(|l| !l.trim().is_empty()).map(|l| indent(l)).min().unwrap_or(0);
    trimmed.iter().map(|l| if l.trim().is_empty() { String::new() } else { l.chars().skip(common).collect() }).collect()
}

/// Whether a line reads as a sentence rather than a shell command.
fn is_prose(line: &str) -> bool {
    let text = line.trim();
    let mut chars = text.chars();
    matches!((chars.next(), chars.next()), (Some(a), Some(b)) if a.is_ascii_uppercase() && b.is_ascii_lowercase())
        && text.contains(' ')
        && !text.chars().any(|c| "|&;<>$`\\=(){}*".contains(c))
}

/// Claude's auto-deny line, as it printed the time.
fn extract_deadline(line: &str) -> Option<String> {
    let at = line.find("automatically deny this request in ")?;
    let rest = &line[at + "automatically deny this request in ".len()..];
    let cut = rest.split([',', ';']).next().unwrap_or(rest).trim().trim_end_matches('.');
    (!cut.is_empty()).then(|| cut.to_string())
}

fn is_warning(line: &str) -> bool {
    line.starts_with('⚠') || extract_deadline(line).is_some()
}

fn is_tip(line: &str) -> bool {
    line.trim_start().starts_with("Tip:")
}

fn is_plain_rule(text: &str) -> bool {
    let t = text.trim();
    t.chars().count() >= 3 && t.chars().all(|c| RULE_CHARS.contains(c))
}

fn is_rule_line(raw: &str) -> bool {
    let t = raw.trim();
    t.chars().count() >= 8 && t.chars().all(|c| RULE_CHARS.contains(c)) || is_box_top(t)
}

fn is_opening_rule(raw: &str) -> bool {
    let t = raw.trim();
    t.chars().count() >= 8 && t.chars().all(|c| "─━▔".contains(c)) || is_box_top(t)
}

fn is_box_top(t: &str) -> bool {
    let chars: Vec<char> = t.chars().collect();
    let Some(&first) = chars.first() else { return false };
    let Some(&last) = chars.last() else { return false };
    (first == '╭' || first == '┌') && (last == '╮' || last == '┐') && chars.len() >= 8 && chars[1..chars.len() - 1].iter().all(|c| *c == '─' || *c == '━')
}

fn is_frame_line(text: &str) -> bool {
    let t = text.trim();
    t.chars().count() >= 3 && t.chars().all(|c| RULE_CHARS.contains(c) || "╭╮╰╯┌┐└┘├┤┬┴┼".contains(c))
}

fn question_header(title: &str) -> bool {
    title.starts_with(|c: char| "←→☐☒☑✔✓□■●◯".contains(c))
}

/// Conversation marks that never belong to a prompt's own lines.
fn conversation_marker(text: &str) -> bool {
    let t = text.trim_start_matches(' ');
    let leading = text.len() - t.len();
    leading <= 2 && t.starts_with(|c: char| "⏺⎿❯›•✻✳✢✶✽>".contains(c))
}

/// An option that opens a box for typed text instead of answering: Claude Code appends
/// `Type something else` to a question's list, and other programs say `Something else`,
/// `Other`, or `其他`/`自定义`.
fn custom_entry(label: &str) -> bool {
    let text = label.trim().to_lowercase();
    let word = |w: &str| text == w || text.starts_with(&format!("{w} ")) || text.starts_with(&format!("{w}:")) || text.starts_with(&format!("{w}（"));
    ["type something else", "something else", "other", "none of these", "custom"].iter().any(|w| word(w))
        || ["其他", "自定义", "自行输入", "输入其他", "自己输入"].iter().any(|w| text.contains(w))
}

/// The dialog's key hints, which is all that follows its options.
fn hint(line: &str) -> bool {
    let text = line.to_lowercase();
    text.len() <= 200
        && ["esc", "enter", "↑", "↓", "tab to", "space to", "shift+tab", "to select", "to navigate", "to cancel", "to confirm", "to amend"]
            .iter()
            .any(|k| text.contains(k))
}

/// A terminal footer drawn as a long horizontal rule, sometimes with the session's title set
/// into it (`──── herdr-chat ────`). It is chrome under the dialog, never part of one.
fn is_footer_rule(line: &str) -> bool {
    line.chars().filter(|c| "─━═".contains(*c)).count() >= 10
}

/// A prompt's own `>` or `❯`, alone on its line below the question.
fn prompt_mark(text: &str) -> bool {
    matches!(text, ">" | "$" | "❯" | ":" | "?" | "#")
}

/// Whether the line asks a yes/no question.
fn marker(text: &str) -> bool {
    let lower = text.to_lowercase();
    ["y/n]", "y/n)", "y/n", "yes/no]", "yes/no)", "yes/no"].iter().any(|m| lower.ends_with(m))
}

fn kind_of(title: &str) -> PanePromptKind {
    let text = title.to_lowercase();
    let permission = ["do you want", "allow", "approve", "permission", "deny", "是否允许", "允许"].iter().any(|k| text.contains(k));
    if permission { PanePromptKind::Permission } else { PanePromptKind::Question }
}

fn hint_text(trailing: &[&str]) -> Option<String> {
    let joined = trailing.join(" · ");
    (!joined.is_empty()).then_some(joined)
}

/// `text` cut to `max` characters, the last an ellipsis when it was cut.
fn cut(text: &str, max: usize) -> String {
    if text.chars().count() <= max {
        return text.to_string();
    }
    let mut out: String = text.chars().take(max - 1).collect();
    out.push('…');
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A real screen: Claude Code v2.1.347 in a Rex block (2026-12-16), asked to write a file
    /// outside its directory and stopped at the permission dialog.
    const PERMISSION: &str = "\
⏺ 操作说明（文件写入属于有副作用的操作，但由你明确指定，直接执行）：

  - 工具：Write
  - 目标文件：/Users/jundu/Desktop/rexc-sample-write.txt
  - 内容：hello
  - 影响：在桌面创建（或覆盖）该文本文件，不影响其他文件

⏺ Write(~/Desktop/rexc-sample-write.txt)

────────────────────────────────────────────────────────────────────────────────
 Create file
 ../../../Users/jundu/Desktop/rexc-sample-write.txt
╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
  1 hello
╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
 Do you want to create rexc-sample-write.txt?
 ❯ 1. Yes
   2. Yes, and switch to accept edits (auto-approve file edits and common file
      commands) for this session; Yes, and always allow access to
      /Users/jundu/Desktop for this session (shift+tab)
   3. No

 tab to amend · esc to cancel";

    /// A real screen: the same pane, stopped at an `AskUserQuestion` with three answers.
    const QUESTION: &str = "\
⏺ 执行完成，输出如下：

  rexc-sample-2

✻ Worked for 9s · done 18:17

❯ Use the AskUserQuestion tool to ask me which color I prefer, with three
  options: Red, Green, Blue.

  Thought for 3s

────────────────────────────────────────────────────────────────────────────────
  Ask · 颜色偏好

  你更喜欢哪种颜色？
  ❯ 1. Red
       红色，热烈醒目
    2. Green
       绿色，自然平和
    3. Blue
       蓝色，冷静沉稳
    4. Type something else

  ↑/↓ to navigate · enter to select · esc to cancel";

    /// A real screen (2026-12-16, Claude Code 2.1.347): a two-part `AskUserQuestion`, its
    /// first part on screen. The rule above the tab row is shortened here and in the screens
    /// below; every other character is as the pane printed it, with the home path desensitised.
    const MULTI_Q1: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Fruit   Drink   Submit

  Which fruit do you prefer?
  ❯ 1. Apple
       Crisp, sweet fruit
    2. Banana
       Soft, sweet tropical fruit
    3. Type something else

  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";

    /// The same dialog after Apple was picked: the first part is marked answered, and the
    /// second part is on screen.
    const MULTI_Q2: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Fruit ✔   Drink   Submit

  Which drink do you prefer?
  ❯ 1. Tea
       Hot brewed beverage
    2. Coffee
       Caffeinated brewed beverage
    3. Type something else

  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";

    /// The second part with its custom option chosen: the cursor sits on it, and the box has
    /// not opened yet (it opens on a newline).
    const MULTI_CUSTOM_PICKED: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Fruit ✔   Drink   Submit

  Which drink do you prefer?
    1. Tea
       Hot brewed beverage
    2. Coffee
       Caffeinated brewed beverage
  ❯ 3. Type something else

  ↑/↓ to navigate · enter to submit · ctrl+g to edit in Vim · esc to cancel";

    /// The answer box, empty: the option's line lost its label and became the input slot.
    const MULTI_EDIT_BOX: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Fruit ✔   Drink   Submit

  Which drink do you prefer?
    1. Tea
       Hot brewed beverage
    2. Coffee
       Caffeinated brewed beverage
  ❯ 3.


  ↑/↓ to navigate · enter to submit · ctrl+g to edit in Vim · esc to cancel";

    /// The same box holding a typed answer.
    const MULTI_EDIT_TYPED: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Fruit ✔   Drink   Submit

  Which drink do you prefer?
    1. Tea
       Hot brewed beverage
    2. Coffee
       Caffeinated brewed beverage
  ❯ 3.
       Oolong tea, /Users/me/Desktop/rexc sample.png

  ↑/↓ to navigate · enter to submit · ctrl+g to edit in Vim · esc to cancel";

    /// The review step both answers lead to: one more list submits or cancels them.
    const MULTI_REVIEW: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Fruit ✔   Drink ✔   Submit

  Fruit:  Apple
  Drink:
          Oolong tea, /Users/me/Desktop/rexc sample.png

  ❯ 1. Submit answers
    2. Cancel

  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";

    /// A real screen: the same two-part dialog switched back to its answered first part with
    /// `←` (CSI D). The chosen option carries its own `✔`, and the tab row marks the part.
    const SWITCHED_BACK: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Season ✔   Sport   Submit

  Which season do you like?
  ❯ 1. Spring ✔
       Spring
    2. Autumn
       Autumn
    3. Type something else

  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";

    /// A real screen: switched on again to the second part with `→` (CSI C).
    const SWITCHED_FORWARD: &str = "\
────────────────────────────────────────────────────────────────────────────────
  Ask  Season ✔   Sport   Submit

  Which sport do you play?
  ❯ 1. Tennis
       Tennis
    2. Swimming
       Swimming
    3. Type something else

  ↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel";

    /// A real screen shape: an `AskUserQuestion` whose long question and option descriptions wrap
    /// in a narrow pane past what a short window would keep, with the question inside its box.
    const LONG_QUESTION: &str = "\
────────────────────────────────────────────
  Ask · 合 release
  │ #5 快照文案无法在 yunwei 页面验证（无快照
  │ 数据），只有单测覆盖。release-20261218
  │ 怎么合？
  ❯ 1. 现在就合（推荐）
       四项页面 PASS + 快照文案仅单测覆盖，接受
       这个缺口直接 cherry-pick 到
       release-20261218 并推送；快照效果下次
       support 发布后你自然能看到。
    2. 先合 UI 主修复
       只把页面已验证的三个提交（UI 主修复）合
       release；快照文案（a369fa2cb）等下次
       support 有快照数据验过再合。
    3. 暂不合 release
       两条都先不合 release，等你另外造快照数据
       或在 support 验过再说。先留着本地分支，
       等下一次 support 发布后，有快照数据再验
       证也行。
    4. Type something else

  ↑/↓ to navigate · enter to select · esc to cancel";

    /// A real screen shape (Claude Code 2.1.347): a multi-select `AskUserQuestion`, all boxes
    /// empty, with its unnumbered `Submit` row under the options.
    const MULTI_SELECT: &str = "\
────────────────────────────────────────────
  Ask · Checks

  Which checks should run before merging?
  ❯ 1. [ ] Type check
       tsc --noEmit
    2. [ ] Lint
       eslint over src and app
    3. [ ] Unit tests
       jest
    4. [ ] Type something else
     Submit

  ↑/↓ to navigate · space to toggle · esc to cancel";

    /// The same dialog after a digit ticked the first row: its box is checked and the cursor
    /// has moved to `Submit`.
    const MULTI_SELECT_TICKED: &str = "\
────────────────────────────────────────────
  Ask · Checks

  Which checks should run before merging?
    1. [✔] Type check
       tsc --noEmit
    2. [ ] Lint
       eslint over src and app
    3. [ ] Unit tests
       jest
    4. [ ] Type something else
  ❯  Submit

  ↑/↓ to navigate · enter to confirm · esc to cancel";

    /// A real screen (Claude Code 2.1.299, 2026-10-14): a Bash permission dialog with the
    /// command in a margin and its description under it.
    const PERMISSION_BASH: &str = "\
⏺ Bash(date +%s > stamp.txt)
  ⎿  Waiting…

────────────────────────────────────────────────────────────────────────────────
 Bash command

   date +%s > stamp.txt
   Get current Unix timestamp and write to stamp.txt

 Do you want to proceed?
 ❯ 1. Yes
   2. Yes, and always allow access to
      /home/me/work/askq
      from this project
   3. No

 Esc to cancel · Tab to amend";

    /// A real screen shape (Claude Code 2.1.299 at 80 columns): a Bash permission with a Tip,
    /// a separately framed command, a warning, and an auto-deny deadline.
    const PERMISSION_BASH_DEADLINE: &str = "\
⏺ Bash(cd /home/me/work/cap && for f in a b; do bash -c \"echo $f > out-$f.txt && rm…)
  ⎿  Waiting…

────────────────────────────────────────────────────────────────
 Bash command
 Tip: auto mode handles these prompts for you — choose \"switch to auto mode\"
 below
 Create and remove two temp files, then print epoch time
╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
 │ cd /home/me/work/cap && for f in a b; do bash -c \"echo $f > out-$f.txt && rm
 │ out-$f.txt\"; done; date +%s
╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌╌
 A variable in this command can't be checked before it runs
 ⚠ Claude Code will automatically deny this request in 1:32, to avoid blocking
 progress on an unattended session

 Do you want to proceed?
 ❯ 1. Yes
   2. Yes, and switch to auto mode · auto mode handles these prompts for you
   3. No

 Esc to cancel · Tab to amend";

    /// A real screen: the same Claude Code just after start, at its prompt.
    const IDLE: &str = "\
 ▐▛███▛█   Claude Code v2.1.347
▝▜██████▀  Opus 5 with max effort · API Usage Billing
 ▝▝   ▝▝   /private/tmp/rexc-prompt-sample













────────────────────────────────────────────────────────────────────────────────
❯
────────────────────────────────────────────────────────────────────────────────
  Context ░░░░░░ 0% (0/500k)
  [deepseek-v4.1-flash] │ rexc-prompt-sample +rexc-prompt-sample +研发设计
  1 CLAUDE.md | 5 MCPs | 7 hooks
  ⏸ manual mode on · ← 4 agents";

    #[test]
    fn a_permission_dialog_becomes_a_choice() {
        let prompt = parse(PERMISSION).expect("a permission dialog");
        assert_eq!(prompt.kind, PanePromptKind::Permission);
        assert_eq!(prompt.title, "Do you want to create rexc-sample-write.txt?");
        let options: Vec<(&str, &str, bool)> = prompt.options.iter().map(|o| (o.id.as_str(), o.label.as_str(), o.is_danger)).collect();
        assert_eq!(options.len(), 3);
        assert_eq!(options[0], ("1", "Yes", false));
        // A wrapped label is one label, not three lines or three options.
        assert_eq!(options[1].0, "2");
        assert!(options[1].1.starts_with("Yes, and switch to accept edits (auto-approve file edits and common file commands) for this session; Yes, and always allow access to /Users/jundu/Desktop for this session (shift+tab)"));
        assert_eq!(options[2], ("3", "No", true));
        assert_eq!(prompt.hint.as_deref(), Some("tab to amend · esc to cancel"));
    }

    #[test]
    fn a_question_list_keeps_each_options_description() {
        let prompt = parse(QUESTION).expect("a question dialog");
        assert_eq!(prompt.kind, PanePromptKind::Question);
        assert_eq!(prompt.title, "你更喜欢哪种颜色？");
        let options: Vec<(&str, &str, bool)> = prompt.options.iter().map(|o| (o.id.as_str(), o.label.as_str(), o.is_danger)).collect();
        assert_eq!(options, [("1", "Red", false), ("2", "Green", false), ("3", "Blue", false), ("4", "Type something else", false)]);
        let descriptions: Vec<Option<&str>> = prompt.options.iter().map(|o| o.description.as_deref()).collect();
        assert_eq!(descriptions, [Some("红色，热烈醒目"), Some("绿色，自然平和"), Some("蓝色，冷静沉稳"), None]);
        assert_eq!(prompt.hint.as_deref(), Some("↑/↓ to navigate · enter to select · esc to cancel"));
    }

    #[test]
    fn a_footer_rule_under_the_hint_belongs_to_the_chrome() {
        // Screenshot from a real pane (2026-12-17): Claude Code draws a rule with the session
        // title as its footer under the dialog; it was reading as extra trailing text and
        // hid the whole question from the phone.
        let footer = format!("{QUESTION}\n{} herdr-chat能力复用 {}", "─".repeat(240), "─".repeat(40));
        let prompt = parse(&footer).expect("a question dialog with a footer");
        assert_eq!(prompt.title, "你更喜欢哪种颜色？");
        assert_eq!(prompt.options.len(), 4);
        assert_eq!(prompt.hint.as_deref(), Some("↑/↓ to navigate · enter to select · esc to cancel"));
        // Anything else under the hint is still a screen that is not ending in a dialog.
        let other = format!("{QUESTION}\nsome output after the dialog");
        assert_eq!(parse(&other), None);
    }

    #[test]
    fn the_cursor_is_read_from_the_dialogs_own_marker() {
        assert_eq!(marked_option(QUESTION), Some(1));
        assert_eq!(marked_option(PERMISSION), Some(1));
        // A dialog whose marker sits on another option.
        let moved = QUESTION.replace("  ❯ 1. Red", "    1. Red").replace("    2. Green", "  ❯ 2. Green");
        assert_eq!(marked_option(&moved), Some(2));
        assert_eq!(marked_option(IDLE), None);
    }

    #[test]
    fn a_plain_yes_no_confirmation_gets_y_and_n() {
        let prompt = parse("Saving this will overwrite config.yaml.\nOverwrite config.yaml? [y/n] ").expect("a y/n prompt");
        assert_eq!(prompt.kind, PanePromptKind::Permission);
        assert_eq!(prompt.title, "Overwrite config.yaml? [y/n]");
        let options: Vec<(&str, &str, bool)> = prompt.options.iter().map(|o| (o.id.as_str(), o.label.as_str(), o.is_danger)).collect();
        assert_eq!(options, [("y", "Yes", false), ("n", "No", true)]);
        // A prompt mark under the question does not hide it.
        assert!(parse("Continue? (y/n)\n> ").is_some());
    }

    #[test]
    fn a_screen_without_a_dialog_is_nothing() {
        assert_eq!(parse(IDLE), None);
        assert_eq!(parse(""), None);
        assert_eq!(parse("\n\n\n"), None);
    }

    #[test]
    fn options_cut_off_at_the_top_are_not_offered() {
        // The same dialog with its first option scrolled out of the window: answering "2"
        // would be answering a list the person cannot see.
        let headless: Vec<&str> = QUESTION.lines().filter(|l| !l.trim_start().starts_with("❯ 1.")).collect();
        assert_eq!(parse(&headless.join("\n")), None);
        // A gap in the numbers is just as unusable.
        let gap = QUESTION.replace("    2. Green", "    5. Green");
        assert_eq!(parse(&gap), None);
    }

    #[test]
    fn chinese_options_and_refusals_are_read() {
        let screen = "\
 是否允许该程序访问网络？

  1. 允许一次
  2. 始终允许
  3. 拒绝

  ↑/↓ 选择 · enter 确认 · esc 取消";
        let prompt = parse(screen).expect("a permission dialog");
        assert_eq!(prompt.kind, PanePromptKind::Permission);
        assert_eq!(prompt.title, "是否允许该程序访问网络？");
        let danger: Vec<bool> = prompt.options.iter().map(|o| o.is_danger).collect();
        assert_eq!(danger, [false, false, true]);
        assert_eq!(prompt.hint.as_deref(), Some("↑/↓ 选择 · enter 确认 · esc 取消"));
    }

    #[test]
    fn a_numbered_list_in_the_transcript_is_not_a_dialog() {
        // A list an answer wrote, with the prompt box under it: the options are not the last
        // thing on the screen, so nothing is offered.
        let screen = "\
 Done. Next steps:
 1. Run the tests
 2. Push the branch

────────────────────────────────────────────────────────────────────────────────
❯
────────────────────────────────────────────────────────────────────────────────
  Context ░░░░░░ 12% (60k/500k)";
        assert_eq!(parse(screen), None);
    }

    #[test]
    fn only_the_bottom_of_a_long_screen_is_parsed() {
        let mut screen = String::new();
        for i in 0..40 {
            screen.push_str(&format!("old line {i}\n"));
        }
        // A dialog answered long ago, already above the window.
        screen.push_str(" Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n tab to amend · esc to cancel\n");
        for i in 0..20 {
            screen.push_str(&format!("later output {i}\n"));
        }
        assert_eq!(parse(&screen), None);
        // The same dialog at the bottom is found.
        screen.push_str(" Do you want to proceed?\n ❯ 1. Yes\n   2. No\n\n tab to amend · esc to cancel\n");
        let prompt = parse(&screen).expect("the dialog at the bottom");
        assert_eq!(prompt.title, "Do you want to proceed?");
    }

    #[test]
    fn the_server_status_names_the_kind_but_not_the_question() {
        let screen = " Continue with this action?\n 1. Yes\n 2. No\n";
        let status = |state, kind: &str, msg: Option<&str>| ProgramStatus { state, kind: Some(kind.into()), msg: msg.map(Into::into), ..Default::default() };
        let asked = parse(screen).expect("a list");
        assert_eq!(asked.kind, PanePromptKind::Question, "the screen alone reads as a question");
        let named = with_status(asked.clone(), Some(&status(ProgramState::Blocked, "permission", Some("approve Write: notes.txt"))));
        assert_eq!(named.kind, PanePromptKind::Permission, "the status knows the kind");
        assert_eq!(named.title, "Continue with this action?", "the screen knows the question");
        // A program that moved on says nothing about the dialog on screen.
        let moved_on = with_status(asked, Some(&status(ProgramState::Working, "permission", Some("approve Write"))));
        assert_eq!(moved_on.title, "Continue with this action?", "the screen's own question stays");
    }

    #[test]
    fn a_two_part_question_names_the_part_on_screen() {
        let first = parse(MULTI_Q1).expect("the first part");
        assert_eq!(first.kind, PanePromptKind::Question);
        assert_eq!(first.title, "Which fruit do you prefer?");
        assert_eq!((first.header.as_deref(), first.index, first.total), (Some("Fruit"), Some(1), Some(2)));
        assert!(!first.is_submit);
        let second = parse(MULTI_Q2).expect("the second part");
        assert_eq!(second.title, "Which drink do you prefer?");
        assert_eq!((second.header.as_deref(), second.index, second.total), (Some("Drink"), Some(2), Some(2)), "the answered part is marked ✔ and skipped");
        assert!(!second.is_submit);
        // A question the headers do not name falls back to the first part still unanswered.
        let unnamed = MULTI_Q2.replace("Which drink do you prefer?", "Pick one:");
        let prompt = parse(&unnamed).expect("the second part");
        assert_eq!((prompt.header.as_deref(), prompt.index), (Some("Drink"), Some(2)));
        // A single-part question draws its header beside `Ask`, and is the only part.
        let single = parse(QUESTION).expect("a question dialog");
        assert_eq!((single.header.as_deref(), single.index, single.total), (Some("颜色偏好"), Some(1), Some(1)));
        // Dialogs without a tab row report none of this.
        let permission = parse(PERMISSION).expect("a permission dialog");
        assert_eq!((permission.header.as_deref(), permission.index, permission.total), (None, None, None));
    }

    #[test]
    fn the_custom_option_is_the_one_that_takes_typed_text() {
        let prompt = parse(MULTI_Q1).expect("the first part");
        assert!(prompt.allows_custom);
        let custom: Vec<(&str, &str)> = prompt.options.iter().filter(|o| o.is_custom).map(|o| (o.id.as_str(), o.label.as_str())).collect();
        assert_eq!(custom, [("3", "Type something else")], "the id stays the option's own, for answer_text");
        // A list without one says so.
        let plain = MULTI_Q1.replace("    3. Type something else", "    3. Cherry\n       Sour red fruit");
        assert!(!parse(&plain).expect("a list").allows_custom);
        assert!(!parse(PERMISSION).expect("a permission dialog").allows_custom);
        // Other programs' own words for it.
        for label in ["Something else", "Other", "Other (please specify)", "其他", "自定义答案"] {
            assert!(custom_entry(label), "{label}");
        }
        for label in ["Otherwise", "Nothing", "Yes", "No"] {
            assert!(!custom_entry(label), "{label}");
        }
    }

    #[test]
    fn the_review_step_is_a_prompt_of_its_own() {
        let prompt = parse(MULTI_REVIEW).expect("the review step");
        assert!(prompt.is_submit);
        assert_eq!((prompt.index, prompt.total), (None, Some(2)), "the review is not one of the parts");
        assert_eq!(prompt.title, "Fruit: Apple · Drink: Oolong tea, /Users/me/Desktop/rexc sample.png");
        let options: Vec<(&str, &str, bool)> = prompt.options.iter().map(|o| (o.id.as_str(), o.label.as_str(), o.is_danger)).collect();
        assert_eq!(options, [("1", "Submit answers", false), ("2", "Cancel", true)]);
        assert_eq!(prompt.hint.as_deref(), Some("↑/↓ to navigate · ←/→ to switch · enter to select · esc to cancel"));
    }

    #[test]
    fn the_answer_box_is_recognised_and_is_no_longer_a_list() {
        // The box is open and empty, then holds the typed answer.
        assert!(in_edit_mode(MULTI_EDIT_BOX, "3"));
        assert!(in_edit_mode(MULTI_EDIT_TYPED, "3"));
        assert!(!in_edit_mode(MULTI_EDIT_TYPED, "2"), "another option's line is not the box");
        assert!(!in_edit_mode(MULTI_CUSTOM_PICKED, "3"), "the option list before the box opens");
        // While the box is open the screen is not a list: an answer must not be taken as one.
        assert_eq!(parse(MULTI_EDIT_BOX), None);
        assert_eq!(parse(MULTI_EDIT_TYPED), None);
    }

    #[test]
    fn typed_text_is_written_as_one_line() {
        // A path with spaces and slashes reaches the program untouched.
        assert_eq!(one_line("/Users/me/Desktop/rexc sample.png"), "/Users/me/Desktop/rexc sample.png");
        // Line breaks and tabs would break the box's layout; they become spaces.
        assert_eq!(one_line("first line\nsecond\tthird"), "first line second third");
        assert_eq!(one_line("  padded  "), "padded");
        // A long answer is cut, by characters, with an ellipsis.
        let long = one_line(&"答".repeat(MAX_TEXT + 10));
        assert_eq!(long.chars().count(), MAX_TEXT);
        assert!(long.ends_with('…'));
    }

    #[test]
    fn the_status_a_multi_part_dialog_keeps_does_not_name_a_later_part() {
        // The server still reports the first question while the second is on screen.
        let stale = ProgramStatus { state: ProgramState::Blocked, kind: Some("question".into()), msg: Some("answer: Which fruit do you prefer? (Apple · Banana)".into()), ..Default::default() };
        let second = with_status(parse(MULTI_Q2).expect("the second part"), Some(&stale));
        assert_eq!(second.title, "Which drink do you prefer?");
        assert_eq!(second.header.as_deref(), Some("Drink"));
        // The review step is not a question at all, so the status leaves it alone.
        let review = with_status(parse(MULTI_REVIEW).expect("the review step"), Some(&stale));
        assert!(review.is_submit);
        assert_eq!(review.title, "Fruit: Apple · Drink: Oolong tea, /Users/me/Desktop/rexc sample.png");
    }

    #[test]
    fn every_part_is_listed_with_whether_it_is_answered() {
        let first = parse(MULTI_Q1).expect("the first part");
        assert_eq!(first.headers, ["Fruit", "Drink"]);
        assert_eq!(first.answered, [false, false]);
        let second = parse(MULTI_Q2).expect("the second part");
        assert_eq!((second.headers.clone(), second.answered.clone()), (vec!["Fruit".to_string(), "Drink".to_string()], vec![true, false]));
        // The review step lists the same parts, all answered; `Submit` is not a part.
        let review = parse(MULTI_REVIEW).expect("the review step");
        assert_eq!((review.headers.clone(), review.answered.clone()), (vec!["Fruit".to_string(), "Drink".to_string()], vec![true, true]));
        // A single-part question is a list of one; a dialog without a tab row has none.
        let single = parse(QUESTION).expect("a question dialog");
        assert_eq!((single.headers.clone(), single.answered.clone()), (vec!["颜色偏好".to_string()], vec![false]));
        let permission = parse(PERMISSION).expect("a permission dialog");
        assert_eq!((permission.headers, permission.answered), (Vec::<String>::new(), Vec::<bool>::new()));
    }

    #[test]
    fn a_switched_dialog_reports_the_part_it_landed_on() {
        let back = parse(SWITCHED_BACK).expect("the first part again");
        assert_eq!((back.header.as_deref(), back.index, back.total), (Some("Season"), Some(1), Some(2)));
        assert_eq!(back.answered, [true, false], "its answer is kept, and the part on screen is the answered one");
        assert_eq!(back.options[0].label, "Spring ✔", "the chosen option is marked on the screen");
        assert_eq!(back.options[0].description, None, "its description repeats the label, so it is not shown twice");
        let forward = parse(SWITCHED_FORWARD).expect("the second part");
        assert_eq!((forward.header.as_deref(), forward.index), (Some("Sport"), Some(2)));
    }

    #[test]
    fn a_switch_moves_one_place_at_a_time_and_nowhere_when_already_there() {
        assert_eq!(switch_key(1, 2), Some(ARROW_RIGHT));
        assert_eq!(switch_key(2, 1), Some(ARROW_LEFT));
        assert_eq!(switch_key(2, 2), None, "asking for the part on screen moves nothing");
        assert_eq!((ARROW_LEFT, ARROW_RIGHT), ("\u{1b}[D", "\u{1b}[C"), "the arrows the dialog names in its own hint");
        // The review step stands one place past the last question, so `←` leaves it.
        let review = parse(MULTI_REVIEW).expect("the review step");
        assert_eq!(position(&review), Some(3));
        let first = parse(MULTI_Q1).expect("the first part");
        assert_eq!(position(&first), Some(1));
        assert_eq!(switch_key(position(&review).unwrap(), 2), Some(ARROW_LEFT));
    }

    #[test]
    fn an_answer_is_a_number_or_a_letter_and_nothing_else() {
        for ok in ["1", "2", "12", "y", "N"] {
            assert!(answer_key(ok).is_ok(), "{ok}");
        }
        for bad in ["", "0", "01", "123", "yes", "❯", "rm -rf /", "\u{1b}", "1 2"] {
            assert!(answer_key(bad).is_err(), "{bad:?}");
        }
        // Space around a key is dropped, never typed: only the key itself reaches the pane.
        assert_eq!(answer_key(" 2 ").unwrap(), "2");
        assert_eq!(answer_key("n\n").unwrap(), "n");
        assert_eq!(answer_key("1\r").unwrap(), "1");
    }

    #[test]
    fn a_long_wrapped_ask_dialog_is_still_read_whole() {
        // The dialog is taller than fifteen rows and its question sits in a `│ ` box.
        let prompt = parse(LONG_QUESTION).expect("the long question");
        assert_eq!(prompt.kind, PanePromptKind::Question);
        assert_eq!(prompt.title, "#5 快照文案无法在 yunwei 页面验证（无快照数据），只有单测覆盖。release-20261218 怎么合？");
        assert_eq!(prompt.header.as_deref(), Some("合 release"));
        assert_eq!(prompt.index, Some(1));
        assert_eq!(prompt.options.len(), 4);
        assert_eq!(prompt.options[0].id, "1");
        assert_eq!(prompt.options[0].label, "现在就合（推荐）");
        assert_eq!(prompt.options[0].description.as_deref().map(|d| d.starts_with("四项页面 PASS")), Some(true));
        assert_eq!(prompt.options[2].label, "暂不合 release");
        assert!(prompt.options[2].description.as_deref().is_some_and(|d| d.contains("等下一次 support")));
        assert!(prompt.options[3].is_custom);
        assert!(prompt.details.is_none(), "an AskUserQuestion has no tool details");
    }

    #[test]
    fn a_multi_select_dialog_shows_checkboxes_and_a_submit_row() {
        let prompt = parse(MULTI_SELECT).expect("the multi-select dialog");
        assert!(prompt.multi_select);
        assert_eq!(prompt.title, "Which checks should run before merging?");
        let options: Vec<(&str, &str, Option<&str>, bool)> =
            prompt.options.iter().map(|o| (o.id.as_str(), o.label.as_str(), o.description.as_deref(), o.checked)).collect();
        assert_eq!(
            options,
            [
                ("1", "Type check", Some("tsc --noEmit"), false),
                ("2", "Lint", Some("eslint over src and app"), false),
                ("3", "Unit tests", Some("jest"), false),
                ("4", "Type something else", None, false),
            ]
        );
        assert!(prompt.allows_custom);
        assert!(!prompt.is_submit);
        // Once a row is ticked its `✔` is read, and the cursor on `Submit` is recognised.
        let ticked = parse(MULTI_SELECT_TICKED).expect("the ticked dialog");
        assert!(ticked.options[0].checked);
        assert!(!ticked.options[1].checked);
        assert!(submit_marked(MULTI_SELECT_TICKED));
        assert!(!submit_marked(MULTI_SELECT));
        // Ticking is a change to the same prompt, so a re-read keeps the dialog instead of
        // treating it as answered.
        assert_ne!(ticked, prompt);
        assert!(!same_prompt(&ticked, &prompt), "the tick is part of the prompt's identity");
    }

    #[test]
    fn a_permission_prompt_carries_what_it_asks_to_do() {
        let bash = parse(PERMISSION_BASH).expect("a bash permission");
        assert_eq!(bash.kind, PanePromptKind::Permission);
        assert!(!bash.multi_select);
        let details = bash.details.expect("tool details");
        assert_eq!(details.title.as_deref(), Some("Bash command"));
        assert_eq!(details.summary.as_deref(), Some("Get current Unix timestamp and write to stamp.txt"));
        assert_eq!(details.body, ["date +%s > stamp.txt"]);
        assert!(details.notes.is_empty());
        assert_eq!(details.deadline, None);

        let write = parse(PERMISSION).expect("a write permission");
        let details = write.details.expect("tool details");
        assert_eq!(details.title.as_deref(), Some("Create file"));
        assert_eq!(details.summary.as_deref(), Some("../../../Users/jundu/Desktop/rexc-sample-write.txt"));
        assert_eq!(details.body, ["1 hello"]);
        assert!(details.notes.is_empty());
    }

    #[test]
    fn a_framed_command_is_unwrapped_and_its_deadline_read() {
        let prompt = parse(PERMISSION_BASH_DEADLINE).expect("a bash permission");
        let details = prompt.details.expect("tool details");
        assert_eq!(details.title.as_deref(), Some("Bash command"));
        assert_eq!(details.summary.as_deref(), Some("Create and remove two temp files, then print epoch time"));
        assert_eq!(
            details.body,
            ["cd /home/me/work/cap && for f in a b; do bash -c \"echo $f > out-$f.txt && rm out-$f.txt\"; done; date +%s"]
        );
        assert_eq!(details.notes, ["A variable in this command can't be checked before it runs", "⚠ Claude Code will automatically deny this request in 1:32, to avoid blocking progress on an unattended session"]);
        assert_eq!(details.deadline.as_deref(), Some("1:32"));
    }

    #[test]
    fn a_prompt_whose_top_scrolled_off_is_marked_off_screen() {
        let screen = "\
────────────────────────────────────────────
 │ tail -n 5 out.log
 Do you want to proceed?
 ❯ 1. Yes
   2. No
";
        let prompt = parse(screen).expect("a permission dialog");
        assert!(prompt.details_off_screen);
        assert!(prompt.details.is_none());
    }

    #[test]
    fn labels_and_titles_are_cut_by_characters() {
        assert_eq!(cut("abc", 3), "abc");
        let cut_off = cut(&"é".repeat(10), 4);
        assert_eq!(cut_off.chars().count(), 4);
        assert!(cut_off.ends_with('…'));
    }

    #[test]
    fn a_wrapped_label_joins_without_breaking_chinese() {        // The terminal broke a Chinese description between 偏高 and 。; it reads as one word.
        assert_eq!(join_wrapped("樱桃：酸甜多汁，价格通常偏高", "。"), "樱桃：酸甜多汁，价格通常偏高。");
        // A Latin label broken between words gets its space back.
        assert_eq!(join_wrapped("Yes, and always allow access to", "/Users/jundu"), "Yes, and always allow access to /Users/jundu");
    }
}
