//! The chat host's line protocol: one JSON record per line over a terminal stream.
//!
//! `chat-host/host.js` writes these records to its stdout; the phone reads the block's
//! terminal data stream and parses each line. The ops the phone sends back live in
//! `rexc_core::chat`.
//!
//! A patch upserts items by id (replace whole, else append) unless the item carries
//! `d:1`, which merges it: `textAppend` appends to the item's text, `thinkingAppend`
//! to a thinking item's text. A record this crate does not know is [`Record::Other`],
//! so a newer host stays readable.

use serde::Deserialize;
use serde_json::Value;

/// A line longer than this without a newline is dropped rather than buffered.
/// The host caps a message near 32 KiB; this is only a guard against a runaway writer.
pub const MAX_LINE: usize = 8 << 20;

#[derive(Debug, Clone, PartialEq, Deserialize)]
#[serde(tag = "t")]
pub enum Record {
    #[serde(rename = "hello")]
    Hello(Hello),
    #[serde(rename = "snapshot")]
    Snapshot(Snapshot),
    #[serde(rename = "patch")]
    Patch(Patch),
    #[serde(rename = "ask")]
    Ask(Ask),
    #[serde(rename = "toast")]
    Toast(Toast),
    #[serde(rename = "bye")]
    Bye(Bye),
    /// A record kind this client does not know, such as `pong` or a newer addition.
    #[serde(other)]
    Other,
}

/// The first line after the host starts or the client reconnects.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct Hello {
    #[serde(default)]
    pub v: u32,
    #[serde(default)]
    pub chat: String,
    #[serde(default)]
    pub pid: Option<u32>,
    #[serde(default)]
    pub cwd: Option<String>,
    #[serde(default)]
    pub tty: Option<bool>,
}

/// The whole timeline, sent when the stream starts and after a `history` op.
#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
pub struct Snapshot {
    #[serde(default)]
    pub v: Option<u32>,
    #[serde(default)]
    pub chat: Option<String>,
    #[serde(default)]
    pub items: Vec<Item>,
    #[serde(default)]
    pub state: Option<State>,
}

/// Items to upsert by id and ids to drop; `state` is a partial update.
#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
pub struct Patch {
    #[serde(default)]
    pub upsert: Vec<Item>,
    #[serde(default)]
    pub remove: Vec<String>,
    #[serde(default)]
    pub state: Option<State>,
}

/// A tool that waits for the person's approval.
#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct Ask {
    pub id: String,
    pub tool: String,
    #[serde(default)]
    pub input: Option<Value>,
    #[serde(default)]
    pub description: Option<String>,
    /// How many permission suggestions the CLI offered; the phone does not use them yet.
    #[serde(default)]
    pub suggestions: Option<u32>,
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct Toast {
    #[serde(default)]
    pub level: Option<String>,
    #[serde(default)]
    pub text: String,
}

#[derive(Debug, Clone, PartialEq, Deserialize)]
pub struct Bye {
    #[serde(default)]
    pub reason: Option<String>,
}

/// One timeline entry as the host sends it. Which fields matter depends on `kind`:
/// `tool` items carry `name`, `input` and `toolUseId`, `result` items `isError` and the
/// `toolUseId` of the call they answer, and a `d:1` patch item only the append fields.
#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct Item {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub kind: String,
    #[serde(default)]
    pub text: Option<String>,
    #[serde(default)]
    pub name: Option<String>,
    #[serde(default)]
    pub input: Option<Value>,
    /// The transcript's id for the tool call: a `tool` item's own, or the one a `result`
    /// item answers.
    #[serde(default)]
    pub tool_use_id: Option<String>,
    #[serde(default)]
    pub is_error: Option<bool>,
    #[serde(default)]
    pub at: Option<i64>,
    /// Append to `text` when `d` is 1.
    #[serde(default)]
    pub text_append: Option<String>,
    /// Append to a thinking item's `text` when `d` is 1.
    #[serde(default)]
    pub thinking_append: Option<String>,
    /// 1 makes this a merge of the item already stored under `id`.
    #[serde(default)]
    pub d: Option<u8>,
}

/// The chat's state; every field is a partial update, so a patch may carry only `phase`.
#[derive(Debug, Clone, PartialEq, Default, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct State {
    #[serde(default)]
    pub phase: Option<String>,
    #[serde(default)]
    pub cwd: Option<String>,
    /// `Some(None)` for an explicit null, which clears the model; `None` leaves it alone.
    #[serde(default, deserialize_with = "explicit_null")]
    pub model: Option<Option<String>>,
    /// How many approvals wait; the timeline's [`Ask`] carries the one to show.
    #[serde(default)]
    pub pending: Option<u32>,
}

/// Tells a field sent as null from one left out: null becomes `Some(None)`, absent stays `None`.
fn explicit_null<'de, D>(de: D) -> Result<Option<Option<String>>, D::Error>
where
    D: serde::Deserializer<'de>,
{
    Option::<String>::deserialize(de).map(Some)
}

/// Parses one line. An unreadable line is the caller's to skip.
pub fn parse(line: &str) -> Result<Record, serde_json::Error> {
    serde_json::from_str(line)
}

/// Splits stream bytes into lines, holding a partial line until its newline arrives.
/// `\r\n` is accepted, empty lines are dropped, and a line over [`MAX_LINE`] is
/// discarded through its newline instead of growing without bound.
#[derive(Debug, Default)]
pub struct Lines {
    buf: Vec<u8>,
    dropping: bool,
}

impl Lines {
    pub fn new() -> Self {
        Self::default()
    }

    /// The complete lines in `chunk`, without their line endings.
    pub fn feed(&mut self, chunk: &[u8]) -> Vec<String> {
        let mut out = Vec::new();
        let mut start = 0;
        while let Some(pos) = chunk[start..].iter().position(|&b| b == b'\n') {
            let end = start + pos;
            if std::mem::take(&mut self.dropping) {
                self.buf.clear();
            } else {
                self.buf.extend_from_slice(&chunk[start..end]);
                let mut line = std::mem::take(&mut self.buf);
                if line.last() == Some(&b'\r') {
                    line.pop();
                }
                if !line.is_empty()
                    && let Ok(text) = String::from_utf8(line)
                {
                    out.push(text);
                }
            }
            start = end + 1;
        }
        if !self.dropping {
            self.buf.extend_from_slice(&chunk[start..]);
            if self.buf.len() > MAX_LINE {
                self.buf.clear();
                self.dropping = true;
            }
        }
        out
    }

    /// A new stream starts: forget anything half-read.
    pub fn reset(&mut self) {
        self.buf.clear();
        self.dropping = false;
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_snapshot_carries_items_and_state() {
        let line = r#"{"t":"snapshot","v":1,"chat":"abc","items":[{"id":"i1","kind":"user","text":"hi","at":1700000000000},{"id":"i2","kind":"assistant","text":"","streaming":true,"thinking":"hmm"}],"state":{"phase":"working","cwd":"/tmp/work","model":null,"pending":0}}"#;
        let Record::Snapshot(s) = parse(line).unwrap() else { panic!() };
        assert_eq!(s.v, Some(1));
        assert_eq!(s.chat.as_deref(), Some("abc"));
        assert_eq!(s.items.len(), 2);
        assert_eq!(s.items[0].id, "i1");
        assert_eq!(s.items[0].kind, "user");
        assert_eq!(s.items[0].text.as_deref(), Some("hi"));
        assert_eq!(s.items[0].at, Some(1_700_000_000_000));
        // Unknown fields (streaming, thinking) are ignored, not rejected.
        let st = s.state.unwrap();
        assert_eq!(st.phase.as_deref(), Some("working"));
        assert_eq!(st.cwd.as_deref(), Some("/tmp/work"));
        assert_eq!(st.model, Some(None), "an explicit null clears the model");
        assert_eq!(st.pending, Some(0));
        // A state that leaves the model out keeps whatever the reader had.
        let Record::Snapshot(s) = parse(r#"{"t":"snapshot","items":[],"state":{"phase":"idle"}}"#).unwrap() else { panic!() };
        assert_eq!(s.state.unwrap().model, None);
    }

    #[test]
    fn a_patch_carries_upserts_removes_and_a_partial_state() {
        let line = r#"{"t":"patch","upsert":[{"id":"i3","kind":"assistant","d":1,"textAppend":"more"},{"id":"i4","kind":"tool","name":"Bash","input":{"command":"ls"},"toolUseId":"tu_1","status":"running"},{"id":"i5","kind":"result","text":"ok","toolUseId":"tu_1","isError":true}],"remove":["i0"],"state":{"phase":"idle"}}"#;
        let Record::Patch(p) = parse(line).unwrap() else { panic!() };
        assert_eq!(p.upsert.len(), 3);
        assert_eq!(p.upsert[0].d, Some(1));
        assert_eq!(p.upsert[0].text_append.as_deref(), Some("more"));
        assert_eq!(p.upsert[1].name.as_deref(), Some("Bash"));
        assert_eq!(p.upsert[1].input.as_ref().unwrap()["command"], "ls");
        assert_eq!(p.upsert[1].tool_use_id.as_deref(), Some("tu_1"), "the call's id, for pairing its result");
        assert_eq!(p.upsert[2].tool_use_id.as_deref(), Some("tu_1"), "the result names the call it answers");
        assert_eq!(p.upsert[2].is_error, Some(true));
        assert_eq!(p.remove, ["i0"]);
        assert_eq!(p.state.unwrap().phase.as_deref(), Some("idle"));
    }

    #[test]
    fn hello_ask_toast_and_bye_parse() {
        let Record::Hello(h) = parse(r#"{"t":"hello","v":1,"chat":"abc","pid":42,"cwd":"/x","tty":true}"#).unwrap() else { panic!() };
        assert_eq!((h.v, h.chat.as_str(), h.pid), (1, "abc", Some(42)));

        let Record::Ask(a) = parse(r#"{"t":"ask","id":"req_1","tool":"Write","input":{"file_path":"/tmp/x"},"description":"write a file","suggestions":2}"#).unwrap() else { panic!() };
        assert_eq!(a.id, "req_1");
        assert_eq!(a.tool, "Write");
        assert_eq!(a.input.as_ref().unwrap()["file_path"], "/tmp/x");
        assert_eq!(a.description.as_deref(), Some("write a file"));

        let Record::Toast(t) = parse(r#"{"t":"toast","level":"warning","text":"gone"}"#).unwrap() else { panic!() };
        assert_eq!(t.level.as_deref(), Some("warning"));
        assert_eq!(t.text, "gone");

        let Record::Bye(b) = parse(r#"{"t":"bye","reason":"stopped"}"#).unwrap() else { panic!() };
        assert_eq!(b.reason.as_deref(), Some("stopped"));
    }

    #[test]
    fn unknown_records_are_other_and_malformed_lines_fail() {
        assert_eq!(parse(r#"{"t":"pong","n":1}"#).unwrap(), Record::Other);
        assert_eq!(parse(r#"{"t":"something_new","x":1}"#).unwrap(), Record::Other);
        assert!(parse("not json").is_err());
        assert!(parse(r#"{"no":"tag"}"#).is_err());
        // A record of a known kind with a missing required field is still an error.
        assert!(parse(r#"{"t":"ask","id":"x"}"#).is_err());
    }

    #[test]
    fn lines_join_chunks_across_crlf_and_character_boundaries() {
        let mut lines = Lines::new();
        assert!(lines.feed(b"{\"t\":\"toa").is_empty());
        let out = lines.feed(b"st\",\"text\":\"a\"}\r\n{\"t\":\"bye\"}\n\n");
        assert_eq!(out, [r#"{"t":"toast","text":"a"}"#, r#"{"t":"bye"}"#]);
        // A multibyte character split between two reads survives.
        let line = r#"{"t":"toast","text":"你好"}"#;
        let bytes = format!("{line}\n").into_bytes();
        let line = line.to_owned();
        let cut = bytes.iter().position(|&b| b >= 0x80).unwrap() + 1;
        let mut lines = Lines::new();
        assert!(lines.feed(&bytes[..cut]).is_empty());
        assert_eq!(lines.feed(&bytes[cut..]), [line]);
        // A reset drops a half-read line; the rest arrives as a line of its own, which the
        // parser then rejects, so nothing from the old stream reaches the timeline.
        let mut lines = Lines::new();
        lines.feed(b"{\"t\":\"toa");
        lines.reset();
        assert_eq!(lines.feed(b"st\"}\n"), ["st\"}"]);
        assert!(parse("st\"}").is_err());
    }

    #[test]
    fn an_overlong_line_is_dropped_through_its_newline() {
        let mut lines = Lines::new();
        assert!(lines.feed(&vec![b'x'; MAX_LINE + 1]).is_empty());
        assert!(lines.feed(b"tail\n").is_empty());
        assert_eq!(lines.feed(b"{\"t\":\"bye\"}\n"), [r#"{"t":"bye"}"#]);
    }
}
