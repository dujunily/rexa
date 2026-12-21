//! The answer an agent is writing right now, read off the pane's visible screen.
//!
//! Transcripts are turn-granular: an assistant message reaches the file when the turn settles,
//! so a phone that only reads the transcript shows nothing while the agent works. The pane's
//! screen has the words as they are printed. This module extracts the prose block just above
//! Claude's spinner line and drops the terminal's chrome, the way HerdrChat does; a wrong
//! preview reads as the agent's answer, so anything that is not clearly prose yields `None`
//! and the caller shows a plain working line instead.

use crate::host::HostHandle;
use crate::{EngineError, Result};

/// How many lines of prose a preview carries at most.
const MAX_PREVIEW_LINES: usize = 8;
/// Anything shorter is chrome that slipped through, not an answer.
const MIN_PREVIEW_CHARS: usize = 20;

/// The pane's in-progress answer, when its screen holds one.
pub(crate) async fn preview(host: &HostHandle, session_id: &str, block_id: &str) -> Result<Option<String>> {
    let control = host.control().ok_or(EngineError::Offline)?;
    let screen = crate::pane_prompt::screen(&control, session_id, block_id).await?;
    Ok(extract(&screen))
}

/// The prose block above the working spinner, or `None` when the screen holds no answer.
pub(crate) fn extract(raw: &str) -> Option<String> {
    let mut lines: Vec<String> = raw.lines().map(scrub).collect();
    // A queued-follow-up panel is UI, not the answer.
    if let Some(queued) = last_index_where(&lines, queued_panel) {
        lines.truncate(queued);
    }
    // Everything under the composer's footer is chrome: the agents pane, notices.
    if let Some(footer) = last_index_where(&lines, is_composer_footer) {
        lines.truncate(footer + 1);
    }
    let anchor = last_index_where(&lines, is_spinner_line)
        .or_else(|| last_index_where(&lines, is_status_line))
        .or_else(|| last_index_where(&lines, is_spinner_like));
    let composer = last_index_where(&lines, |line| line.starts_with('❯') || line.starts_with('›'));
    let end = anchor.or(composer).unwrap_or(lines.len());
    // Codex's tool output may hold blank lines; a line that starts a tool entry is not an answer.
    if let Some(entry) = last_index_where(&lines[..end], |line| line.starts_with("• ")) {
        let line = &lines[entry];
        if ["• Ran", "• Running", "• Viewed Image", "• Explored", "• Searched"].iter().any(|prefix| line.starts_with(prefix)) {
            return None;
        }
    }
    let mut collected: Vec<&str> = Vec::new();
    let mut index = end;
    while index > 0 && collected.len() < MAX_PREVIEW_LINES {
        index -= 1;
        let line = lines[index].as_str();
        if line.is_empty() {
            if collected.is_empty() {
                continue;
            }
            break;
        }
        // The prompt this turn answers: what is above it belongs to an earlier turn.
        if line.starts_with('❯') || line.starts_with('›') {
            break;
        }
        // A tool's output, so the block is a tool call, not the answer.
        if line.starts_with('⎿') {
            return None;
        }
        if is_chrome(line) {
            continue;
        }
        collected.push(line);
    }
    collected.reverse();
    let mut text = collected.join("\n");
    text = text.trim().to_string();
    for bullet in ['⏺', '●', '⏵'] {
        if let Some(rest) = text.strip_prefix(bullet) {
            text = rest.trim().to_string();
            break;
        }
    }
    (text.chars().count() >= MIN_PREVIEW_CHARS).then_some(text)
}

/// Trim a line's ends and normalise interior box-drawing bars, so the chrome checks see one
/// shape instead of two.
fn scrub(line: &str) -> String {
    line.trim().replace(['│', '┃'], "|")
}

fn queued_panel(line: &str) -> bool {
    let line = line.trim_start_matches(['•', '●']).trim_start();
    line.eq_ignore_ascii_case("Queued follow-up inputs")
}

/// The footer under the composer that announces the agents pane.
fn is_composer_footer(line: &str) -> bool {
    line.contains("← for agents")
}

const SPINNER_GLYPHS: &str = "✳✽✻✢✶✷✸✹✺⚹∗·";

/// A glyph, a space and a word start a status line; a line merely containing `·` is prose.
fn is_spinner_like(line: &str) -> bool {
    let mut chars = line.chars();
    let Some(first) = chars.next() else { return false };
    let braille = ('\u{2801}'..='\u{28ff}').contains(&first);
    if !braille && !SPINNER_GLYPHS.contains(first) {
        return false;
    }
    let rest: Vec<char> = chars.collect();
    let second = rest.first().copied();
    let third = rest.get(1).copied();
    second == Some(' ') && third.is_some_and(|c| c.is_alphabetic())
}

/// The spinner while a turn is being written ("✶ Propagating…"), not a finished turn's line.
fn is_spinner_line(line: &str) -> bool {
    is_spinner_like(line) && line.contains('…')
}

/// A working agent's status hint where there is no spinner, as Codex's.
fn is_status_line(line: &str) -> bool {
    if line.is_empty() || is_composer_footer(line) {
        return false;
    }
    let lower = line.to_lowercase();
    lower.contains("esc to interrupt")
        || lower.contains("tokens)")
        || lower.contains("token · ")
        || (lower.contains("↓ ") && lower.contains("token"))
}

/// Terminal chrome that is not the agent's answer: the composer, rules, hints, the agents pane.
fn is_chrome(line: &str) -> bool {
    let trimmed = line.trim();
    if trimmed.starts_with('❯') || trimmed.starts_with('›') || trimmed.starts_with('>') {
        return true;
    }
    if is_spinner_like(trimmed) {
        return true;
    }
    if !trimmed.is_empty() && trimmed.chars().all(|c| matches!(c, '-' | '─' | '=')) {
        return true;
    }
    // A braille-only field (Codex's animation), a scrollbar column, or a box rule.
    if !trimmed.is_empty()
        && trimmed.chars().all(|c| {
            c.is_whitespace() || ('\u{2800}'..='\u{28ff}').contains(&c) || ('\u{2580}'..='\u{259f}').contains(&c)
        })
    {
        return true;
    }
    let lower = trimmed.to_lowercase();
    lower.contains("manual mode")
        || lower.contains("for agents")
        || lower.contains("/effort")
        || trimmed.contains('◉')
        || lower.contains("esc to")
        || lower.contains("ctrl+")
        || trimmed.contains('⏸')
        || lower.contains("resume this session")
        || lower.contains("? for shortcuts")
        || lower.contains("restart to update")
        || lower.contains("auto-update")
        || (trimmed.contains('@') && trimmed.split('|').count() >= 3)
        || lower.contains("ctx:")
}

fn last_index_where(lines: &[String], predicate: impl Fn(&str) -> bool) -> Option<usize> {
    lines.iter().rposition(|line| predicate(line.as_str()))
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A working pane: an earlier reply, the prompt, the new reply being written, the spinner,
    /// the composer and a tip under it. Trimmed from a real Claude Code 2.1.347 screen.
    const WORKING: &str = r#"
> 帮我改一下这个函数

我先看一下现有的实现，然后再决定怎么改。

改法有两处，第一处是把判断提前：

⏺ Read(alpha/beta.kt)
  ⎿  Read 40 lines

我会把空分支先返回，再处理正常路径，这样缩进会少一层，后面的逻辑也更容易读。

✻ Pondering… (esc to interrupt · 1m 12s · ↓ 3.2k tokens)

──────────────────────────────────────────────
❯
──────────────────────────────────────────────
  ? for shortcuts
"#;

    #[test]
    fn a_working_reply_is_read_above_the_spinner() {
        let preview = extract(WORKING).expect("the answer being written");
        assert!(preview.starts_with("我会把空分支先返回"), "{preview}");
        assert!(preview.ends_with("后面的逻辑也更容易读。"), "{preview}");
        assert!(!preview.contains("Pondering"), "the spinner is not the answer");
        assert!(!preview.contains("Read"), "a tool call above a blank line is not the answer");
    }

    #[test]
    fn an_idle_or_tool_only_screen_has_no_preview() {
        let idle = "> 你好\n\n你好！有什么可以帮你？\n\n────────────────\n❯ \n";
        assert_eq!(extract(idle), None, "nothing is being written");
        let tool = "⏺ Bash(cargo test)\n  ⎿  ok\n\n✻ Running… (esc to interrupt)\n\n────\n❯ \n";
        assert_eq!(extract(tool), None, "tool output is not an answer");
        let short = "好\n\n✻ Pondering…\n";
        assert_eq!(extract(short), None, "too short to be prose");
    }

    #[test]
    fn a_footer_and_agents_pane_are_cut_before_the_anchor_search() {
        let screen = "我先说明这次改动的范围，然后再动手改代码。\n\n✻ Working…\n\n⏺ main\n  1 running agent · ↓ 3.2k tokens\n\n← for agents\n";
        let preview = extract(screen).expect("prose above the spinner");
        assert_eq!(preview, "我先说明这次改动的范围，然后再动手改代码。");
    }
}
