//! Files from the phone to the server, such as a pasted image for an agent to read.
//!
//! Rex has no file transfer, so a detached block (one no window shows) runs a short sh
//! script: it makes a private directory with `mktemp -d`, reports it on screen, reads base64
//! from its terminal in raw mode, decodes it and checks both lengths. A detached block goes
//! away as soon as its program exits, so the script reports the outcome on screen and then
//! waits for us to close the block; a watchdog ends it after ten minutes if we never do.

use std::time::Duration;

use base64::Engine as _;
use base64::engine::general_purpose::STANDARD;
use rexc_client::Control;
use serde_json::json;

use crate::{EngineError, Result};

/// The largest file sent. A pasted image is far smaller once the app has scaled it.
pub const MAX_BYTES: usize = 16 << 20;

const READY: &str = "rexc-ready:";
const DONE: &str = "rexc-done";
const FAIL: &str = "rexc-fail";
const READY_TIMEOUT: Duration = Duration::from_secs(10);
/// How long the server may take to decode and check the file after the last write.
const FINISH_TIMEOUT: Duration = Duration::from_secs(20);
const POLL_EVERY: Duration = Duration::from_millis(100);
/// Room in each write request for everything around the data.
const ENVELOPE: u64 = 1024;
const MAX_CHUNK: u64 = 256 * 1024;

/// `$1` the base64 length, `$2` the file length, `$3` the file name. The `rexc-*` lines are
/// what [`ready_dir`] and [`outcome`] look for.
const SCRIPT: &str = r#"umask 077
(sleep 600; kill $$) </dev/null >/dev/null 2>&1 &
stty raw -echo || exit 1
d=$(mktemp -d /tmp/rexc-XXXXXXXX) || exit 1
printf 'rexc-ready:%s\r\n' "$d"
if head -c "$1" > "$d/b64" && [ "$(wc -c < "$d/b64" | tr -d ' ')" = "$1" ] \
  && { base64 -d < "$d/b64" > "$d/$3" 2>/dev/null || base64 -D < "$d/b64" > "$d/$3"; } \
  && [ "$(wc -c < "$d/$3" | tr -d ' ')" = "$2" ]; then
  rm -f "$d/b64"; printf 'rexc-done\r\n'
else
  rm -rf "$d"; printf 'rexc-fail\r\n'
fi
exec sleep 600
"#;

/// Where the app keeps the chat host on the server, under the user's home (`$HOME` is the
/// server's, so the script reads it there).
const CHAT_HOST_DIR: &str = ".local/share/rexc";
const CHAT_HOST_NAME: &str = "chat-host.js";

/// `$1` the base64 length, `$2` the file length, `$3` the file name. Like [`SCRIPT`], but the
/// file goes to a fixed place under the home directory, which is made when missing, and it
/// replaces the old one only once the whole new file is there.
const INSTALL_SCRIPT: &str = r#"umask 077
(sleep 300; kill $$) </dev/null >/dev/null 2>&1 &
stty raw -echo || exit 1
h=$HOME
[ -n "$h" ] || h=$(cd ~ && pwd) || exit 1
d=$h/.local/share/rexc
mkdir -p "$d" || exit 1
printf 'rexc-ready:%s\r\n' "$d"
if head -c "$1" > "$d/.host.b64" && [ "$(wc -c < "$d/.host.b64" | tr -d ' ')" = "$1" ] \
  && { base64 -d < "$d/.host.b64" > "$d/.host.tmp" 2>/dev/null || base64 -D < "$d/.host.b64" > "$d/.host.tmp"; } \
  && [ "$(wc -c < "$d/.host.tmp" | tr -d ' ')" = "$2" ]; then
  mv "$d/.host.tmp" "$d/$3" && rm -f "$d/.host.b64" && printf 'rexc-done\r\n'
else
  rm -f "$d/.host.tmp" "$d/.host.b64"; printf 'rexc-fail\r\n'
fi
exec sleep 300
"#;

/// Sends `bytes` to the server as `name` in a new private directory under /tmp and returns
/// the file's path there.
pub(crate) async fn upload(control: &Control, session_id: &str, name: &str, bytes: &[u8]) -> Result<String> {
    if !valid_name(name) {
        return Err(EngineError::Upload(format!("bad file name: {name:?}")));
    }
    if bytes.is_empty() {
        return Err(EngineError::Upload("nothing to send".into()));
    }
    if bytes.len() > MAX_BYTES {
        return Err(EngineError::Upload(format!("the file is larger than {} MB", MAX_BYTES >> 20)));
    }
    let data = STANDARD.encode(bytes);
    let command = json!(["/bin/sh", "-c", SCRIPT, "rexc-upload", data.len().to_string(), bytes.len().to_string(), name]);
    let payload = json!({
        "session_id": session_id,
        "flavor": rexc_proto::SHELL_FLAVOR,
        "label": "rexc upload",
        "options": {"shell": "none", "command": command, "login": false},
    });
    let v = control.call("session.new_block", payload).await?;
    let block_id = v["block_id"].as_str().ok_or_else(|| EngineError::Upload("the server opened no terminal for the upload".into()))?.to_owned();
    let result = send(control, session_id, &block_id, name, &data).await;
    // Done, failed, or still waiting for data that will never come: end the script either way.
    if let Err(e) = control.call("block.close", json!({"session_id": session_id, "block_id": block_id})).await {
        tracing::debug!("closing upload block {block_id}: {e}");
    }
    result
}

/// Writes `bytes` to the chat host's fixed place under the server user's home, creating the
/// directory, and returns the file's path: `~/.local/share/rexc/chat-host.js`.
///
/// The app ships the script inside its binary (`include_str!`), so this is how it reaches the
/// server, with no asset to install by hand. The old file stays until the new one is complete.
pub(crate) async fn install_chat_host(control: &Control, session_id: &str, bytes: &[u8]) -> Result<String> {
    if bytes.is_empty() {
        return Err(EngineError::Upload("nothing to send".into()));
    }
    if bytes.len() > MAX_BYTES {
        return Err(EngineError::Upload(format!("the file is larger than {} MB", MAX_BYTES >> 20)));
    }
    let data = STANDARD.encode(bytes);
    let command = json!(["/bin/sh", "-c", INSTALL_SCRIPT, "rexc-install", data.len().to_string(), bytes.len().to_string(), CHAT_HOST_NAME]);
    let payload = json!({
        "session_id": session_id,
        "flavor": rexc_proto::SHELL_FLAVOR,
        "label": "rexc chat install",
        "options": {"shell": "none", "command": command, "login": false},
    });
    let v = control.call("session.new_block", payload).await?;
    let block_id = v["block_id"].as_str().ok_or_else(|| EngineError::Upload("the server opened no terminal for the chat host install".into()))?.to_owned();
    let result = install_send(control, session_id, &block_id, &data).await;
    // Done, failed, or still waiting for data that will never come: end the script either way.
    if let Err(e) = control.call("block.close", json!({"session_id": session_id, "block_id": block_id})).await {
        tracing::debug!("closing chat host install block {block_id}: {e}");
    }
    result
}

async fn install_send(control: &Control, session_id: &str, block_id: &str, data: &str) -> Result<String> {
    let dir = wait_for_screen(control, session_id, block_id, READY_TIMEOUT, installed_dir)
        .await
        .map_err(|e| EngineError::Upload(format!("the server didn't start the chat host install ({e}); it needs a Unix shell")))?;
    for piece in chunks(data, chunk_size(control.welcome().limits.max_message_bytes)) {
        control.call_block(session_id, block_id, "write", json!({"data": piece})).await?;
    }
    if wait_for_screen(control, session_id, block_id, FINISH_TIMEOUT, outcome).await? {
        Ok(format!("{dir}/{CHAT_HOST_NAME}"))
    } else {
        Err(EngineError::Upload("the server couldn't write the chat host".into()))
    }
}

/// The directory the installer made, once it is ready for data. The path becomes `node`'s
/// argument in the chat block, so it must be a plain absolute path ending where we expect.
fn installed_dir(screen: &str) -> Option<String> {
    let dir = screen.lines().find_map(|l| l.trim().strip_prefix(READY))?;
    let plain = dir.starts_with('/')
        && dir.ends_with(&format!("/{CHAT_HOST_DIR}"))
        && !dir.contains("//")
        && !dir.split('/').any(|part| part == "." || part == "..")
        && dir.bytes().all(|b| b.is_ascii_alphanumeric() || b"/._-".contains(&b));
    plain.then(|| dir.to_owned())
}

async fn send(control: &Control, session_id: &str, block_id: &str, name: &str, data: &str) -> Result<String> {
    let dir = wait_for_screen(control, session_id, block_id, READY_TIMEOUT, ready_dir)
        .await
        .map_err(|e| EngineError::Upload(format!("the server didn't start the upload ({e}); it needs a Unix shell")))?;
    for piece in chunks(data, chunk_size(control.welcome().limits.max_message_bytes)) {
        control.call_block(session_id, block_id, "write", json!({"data": piece})).await?;
    }
    if wait_for_screen(control, session_id, block_id, FINISH_TIMEOUT, outcome).await? {
        Ok(format!("{dir}/{name}"))
    } else {
        Err(EngineError::Upload("the server couldn't save the file".into()))
    }
}

/// Polls the block's screen until `found` reads something from it.
async fn wait_for_screen<T>(control: &Control, session_id: &str, block_id: &str, timeout: Duration, found: impl Fn(&str) -> Option<T>) -> Result<T> {
    let start = tokio::time::Instant::now();
    loop {
        let v = control.call_block(session_id, block_id, "format", json!({"format": "text", "trim": true})).await?;
        if let Some(t) = found(v["content"].as_str().unwrap_or_default()) {
            return Ok(t);
        }
        if start.elapsed() >= timeout {
            return Err(EngineError::Upload("timed out".into()));
        }
        tokio::time::sleep(POLL_EVERY).await;
    }
}

/// The directory the script made, once it is ready for data. The path is typed into the
/// user's prompt later, so anything but a plain path is refused.
fn ready_dir(screen: &str) -> Option<String> {
    let dir = screen.lines().find_map(|l| l.trim().strip_prefix(READY))?;
    let plain = dir.starts_with("/tmp/rexc-") && dir.bytes().all(|b| b.is_ascii_alphanumeric() || b"/._-".contains(&b));
    plain.then(|| dir.to_owned())
}

/// Whether the script saved the file, once it has said.
fn outcome(screen: &str) -> Option<bool> {
    screen.lines().map(str::trim).find_map(|l| match l {
        DONE => Some(true),
        FAIL => Some(false),
        _ => None,
    })
}

/// A name the script can use as is: no path, no quoting, not hidden.
fn valid_name(name: &str) -> bool {
    !name.is_empty() && name.len() <= 64 && !name.starts_with('.') && name.bytes().all(|b| b.is_ascii_alphanumeric() || b"._-".contains(&b))
}

/// Base64 per write, so that each request stays under the server's message limit.
fn chunk_size(max_message_bytes: u64) -> usize {
    max_message_bytes.saturating_sub(ENVELOPE).clamp(4096, MAX_CHUNK) as usize
}

/// `data` in pieces of `size` bytes. Base64 is ASCII, so any byte offset is a char boundary.
fn chunks(data: &str, size: usize) -> impl Iterator<Item = &str> {
    (0..data.len()).step_by(size).map(move |i| &data[i..(i + size).min(data.len())])
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_ready_line_gives_the_directory_and_nothing_else() {
        let screen = "Last login: Sat Nov  7 20:20:49 on ttys002\nrexc-ready:/tmp/rexc-AX5vIKLK\n";
        assert_eq!(ready_dir(screen).as_deref(), Some("/tmp/rexc-AX5vIKLK"));
        assert_eq!(ready_dir("Last login: today\n"), None);
        // Anything that could type more than a path into the prompt is refused.
        assert_eq!(ready_dir("rexc-ready:/tmp/rexc-a b"), None);
        assert_eq!(ready_dir("rexc-ready:/tmp/rexc-a\u{1b}[A"), None);
        assert_eq!(ready_dir("rexc-ready:/home/me"), None);
    }

    #[test]
    fn the_outcome_is_read_from_its_own_line() {
        assert_eq!(outcome("rexc-ready:/tmp/rexc-x\nrexc-done"), Some(true));
        assert_eq!(outcome("rexc-ready:/tmp/rexc-x\r\nrexc-fail\r\n"), Some(false));
        assert_eq!(outcome("rexc-ready:/tmp/rexc-x"), None);
        assert_eq!(outcome("echo rexc-done"), None);
    }

    #[test]
    fn the_install_dir_is_a_plain_path_where_the_host_belongs() {
        let screen = "Last login: Tue Dec 16 10:00:00 on ttys001\nrexc-ready:/Users/me/.local/share/rexc\n";
        assert_eq!(installed_dir(screen).as_deref(), Some("/Users/me/.local/share/rexc"));
        // A failed install still prints no directory, and anything odd is refused: the path
        // is handed to the chat block as `node`'s argument.
        assert_eq!(installed_dir("Last login: today\n"), None);
        assert_eq!(installed_dir("rexc-ready:/Users/me/.local/share/rexc;rm -rf /\n"), None);
        assert_eq!(installed_dir("rexc-ready:/Users/me/.local/share/other\n"), None);
        assert_eq!(installed_dir("rexc-ready:/Users/me/../root/.local/share/rexc\n"), None);
        assert_eq!(installed_dir("rexc-ready:relative/.local/share/rexc\n"), None);
        assert_eq!(installed_dir("rexc-ready:/Users/a b/.local/share/rexc\n"), None);
    }

    #[test]
    fn names_are_plain_file_names() {
        assert!(valid_name("image.jpg"));
        assert!(valid_name("paste-2_1.png"));
        for bad in ["", ".hidden", "../x", "a/b", "a b", "$(id)", "x'y", &"a".repeat(65)] {
            assert!(!valid_name(bad), "{bad:?}");
        }
    }

    #[test]
    fn chunks_fit_the_message_limit_and_cover_the_data() {
        assert_eq!(chunk_size(65_536), 64_512);
        assert_eq!(chunk_size(1 << 20), 256 * 1024);
        assert_eq!(chunk_size(0), 4096);
        let data = STANDARD.encode(vec![7u8; 10_000]);
        let pieces: Vec<&str> = chunks(&data, 4096).collect();
        assert_eq!(pieces.len(), data.len().div_ceil(4096));
        assert!(pieces.iter().all(|p| p.len() <= 4096));
        assert_eq!(pieces.concat(), data);
        assert_eq!(chunks("", 4096).count(), 0);
    }
}
