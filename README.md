<p align="center">
  <img src="docs/media/hero.png" alt="rexa: your Rex terminals on Android" width="100%">
</p>

# rexa

An Android client for the [Rex](https://rex.app) terminal multiplexer: your desktop sessions, tabs and panes on the phone, with alerts when a program (Claude Code, Codex, a build) needs you.

rexa is [DuJun](https://github.com/dujunily)'s own distribution of [rexc](https://github.com/Nam0101/rexc), built to be installed and used day to day: its own application id, its own icon, and the features below on top of upstream.

<p align="center">
  <a href="docs/media/rexa-intro.mp4"><img src="docs/media/rexa-intro.gif" alt="A 39-second tour of rexa: the inbox, answering an agent from a notification, a pane's conversation as a timeline, the terminal, and adding a server by QR" width="100%"></a>
  <br>
  <sub>A 39-second tour of rexa. Click it for the full-quality MP4.</sub>
</p>

## What it does

- **An inbox for what needs you.** A blocked agent or a failed build rises to the top of Home with the pane's last lines and a reply field, so you answer without opening the terminal.
- **Every session, every agent.** Each server lists its sessions with the coding agent running in them (Claude Code, Codex, Gemini, Copilot) and a live dot: blue while it works, amber when it waits for you, green when it's done, red when it fails.
- **Alerts in the background,** in Chinese: approve, decline or type a reply straight from the notification.
- **Pane conversations.** Read a Claude Code session as a message timeline instead of a terminal: tool calls collapse to one line, questions show as cards, long history loads as you scroll back. A brand-new agent shows a waiting page — say something and the chat attaches itself.
- **A real terminal.** libghostty-vt restores the desktop's exact screen and scrollback. Tabs follow the desktop's windows, and a key dock gives you esc, tab, ctrl, alt and arrows. Selection is readable in both themes and copying confirms with a toast.
- **Mirror or take over.** Watch a pane at the desktop's size while another client owns it, or take it over and it reflows to fit the phone.
- **Reach the server from anywhere.** A built-in Tailscale node (tsnet) runs inside the app, so no VPN slot is needed; tailnet names resolve even when the phone's DNS doesn't. Peer Relay servers in your tailnet cut the latency when the phone is on cellular.
- **Add a server with one scan.** `rexc qr` prints a code on the desktop, and the app's bundled ML Kit scanner fills in the address — no Google Play Services required.

## What rexa adds over rexc

- **Own application id.** Build with `-Prexc.applicationId=cn.yiweiqiu.rex` to replace the id as a whole, so rexa installs beside the official app and updates itself independently.
- **Own icon.** The mascot with shades at a laptop, drawn inside the adaptive-icon safe circle, with a monochrome layer.
- **Pane conversations** (as above), including following a session that Claude Code continued into a new transcript.
- **Windows hosts.** Panes on a Windows machine work without `/bin/sh` or Python: a Node reader is probed for its version stamp and uploaded only when missing. New terminals open beside the server's working directory.
- **One-tap Claude Code.** A new conversation starts `claude` in the pane by default (`claude` on Windows) and falls back to a plain terminal when the pane isn't an agent.
- **Chinese alerts and quick actions**, and question alerts that don't offer a terminal reply that cannot land.
- **Faster reconnects.** Control and data streams ping every 10 s and are considered dead after 30 s; a tailnet dial fails fast unless the local backend is Running.

## Screenshots

| Home | Conversation | Terminal | Alert | Add server |
|:-:|:-:|:-:|:-:|:-:|
| <img src="docs/media/home.png" width="160" alt="Home: the Needs you inbox above each server's sessions"> | <img src="docs/media/chat.png" width="160" alt="A pane's conversation: tool calls folded to one line, a question as a card, the sub-agent strip above the composer"> | <img src="docs/media/terminal.png" width="160" alt="Terminal: Claude Code asking to edit Dock.kt, with the key dock"> | <img src="docs/media/alert.png" width="160" alt="Notification: replying to Claude from the shade"> | <img src="docs/media/add-server.png" width="160" alt="Add server sheet with the QR scan button"> |
| What needs you, then every session | The pane as a chat, questions as cards | The desktop pane, with a dock for keys phones lack | Answer from the notification shade | Type an address or scan the desktop's code |

## Following herdr-chat

The pane conversation's shape — a message timeline that folds tool calls one per row, pages
history in as you scroll back, and lists a card per running sub-agent that opens its own
conversation — follows [herdr-chat](https://github.com/cobanov/herdrchat) (Apache-2.0), adapted
to this client's protocol and the phone.

## How it's built

```text
╭──────────────────────── android/ (Kotlin) ────────────────────────╮
│ Jetpack Compose · Hilt · Navigation 3 · MVI                       │
│ Canvas grid renderer · key dock · inbox · alert service           │
╰─────────────────────────────────┬─────────────────────────────────╯
                                  │ UniFFI: librexc_ffi.so + bindings
╭─────────────────────────────────┴───────── crates/ (Rust) ────────╮
│ rexc-ffi     Kotlin-friendly records, per-row dirty frames        │
│ rexc-core    engine: hosts, reconnects, ownership, input, alerts  │
│ rexc-term    terminal state on libghostty-vt                      │
│ rexc-client  tokio + rustls: WebSocket control, data streams      │
│ rexc-proto   the Rex wire protocol, plain data, no I/O            │
╰───────────────────────────────────────────────────────────────────╯
```

Everything that isn't drawing lives in Rust. The Kotlin side calls plain engine methods, gets coarse events back, and pulls the frame it needs to draw.

`crates/rexc-cli` pokes a server with the same crates: `ls`, `watch`, `screen`, `preview`, `reply` and `qr`.

## Build

Rust for Android needs zig (libghostty) and the NDK: `scripts/build-android.sh` produces `librexc_ffi.so` and the Kotlin bindings, then `cd android && ./gradlew assembleDebug`.

For the rexa build, pass the application id through:

```sh
cd android && ./gradlew assembleRelease -Prexc.applicationId=cn.yiweiqiu.rex
```

`scripts/m4.sh` runs the same on a remote build machine.

Quality gates: `cargo test --workspace`, `./gradlew spotlessCheck detekt testDebugUnitTest`.

Releases: pushing a `vX.Y.Z` tag runs `.github/workflows/release.yml`, which builds the arm64 APK signed with the upload key from the repo secrets (`REXC_KEYSTORE_BASE64`, `REXC_KEYSTORE_PASSWORD`, `REXC_KEY_PASSWORD`; alias `rexc`) and publishes it as a GitHub Release. Run the workflow by hand to get the APK as a run artifact without a release. A fresh clone of rexa needs those secrets re-created before its first tagged release.

## Adding a server from the desktop

On the machine that runs Rex, print a code with the address the phone should use (tailnet name or `host:port`), then tap the scan icon in the app's "Add server" sheet:

```sh
rexc qr my-mac.tail1234.ts.net "my mac"
```

Any QR code whose text is just an address works too.

## Peer Relay for low latency

When the phone is on cellular and cannot punch through, Tailscale falls back to the nearest DERP. A peer relay in the tailnet (any always-on, non-mobile device with a forwarded UDP port) keeps that traffic fast. On the relay device:

```sh
tailscale set --relay-server-port=40000
tailscale set --relay-server-static-endpoints=<public-ip>:40000
```

and grant it in the tailnet policy file:

```json
{
  "src": ["autogroup:member"],
  "dst": ["<relay tailscale ip>"],
  "app": { "tailscale.com/cap/relay": [] }
}
```

Verify with `tailscale debug peer-relay-servers` on a client and `tailscale debug peer-relay-sessions` on the relay.

## Screenshots and video

The images and the intro video are drawn, not captured: no device screenshots. [`docs/promo`](docs/promo) recreates the app's screens in React from the Compose theme's colors and spacing, and [Remotion](https://www.remotion.dev) renders them; the film carries its own music. See its README to change a screen and render again.

## License

rexa is a fork of [rexc](https://github.com/Nam0101/rexc) and is licensed under the [Apache License 2.0](LICENSE). Code adapted from other projects and the bundled terminal themes keep their own licenses; see [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). The app lists every library it ships under Settings > About > Open-source licenses.
