//! The app's own Tailscale node: libtailscale in userspace, loaded by name.
//!
//! There is no VPN service behind it and no Tailscale app to install: the node lives in
//! this process and carries only the connections this app dials, so the phone's single VPN
//! slot stays free. It is the same arrangement Velo uses (github.com/yhzion/velo-android):
//! a Go c-shared library, built by `native/tailscale/build.sh` into `jniLibs`.
//!
//! Android only. Elsewhere the system network (or the Tailscale app) is the way, and every
//! function here answers "not running".

use std::io;
use std::net::TcpStream;

#[cfg(target_os = "android")]
mod imp {
    use std::ffi::{c_char, c_int, c_void, CStr, CString};
    use std::io;
    use std::net::TcpStream;
    use std::os::fd::FromRawFd;
    use std::sync::{Mutex, OnceLock};

    /// How long a tailnet dial may take, the wait for the node to be Running included.
    const DIAL_TIMEOUT_MS: i32 = 10_000;

    /// libtailscale's handle type: an index into its server table.
    type Ts = c_int;

    /// The functions this crate calls, resolved once from libtailscale.so.
    struct Lib {
        new: unsafe extern "C" fn() -> Ts,
        set_dir: unsafe extern "C" fn(Ts, *const c_char) -> c_int,
        set_hostname: unsafe extern "C" fn(Ts, *const c_char) -> c_int,
        set_control_url: unsafe extern "C" fn(Ts, *const c_char) -> c_int,
        set_logfd: unsafe extern "C" fn(Ts, c_int) -> c_int,
        start: unsafe extern "C" fn(Ts) -> c_int,
        close: unsafe extern "C" fn(Ts) -> c_int,
        status_json: unsafe extern "C" fn(Ts, *mut *mut c_char) -> c_int,
        errmsg: unsafe extern "C" fn(Ts, *mut c_char, usize) -> c_int,
        dial_timeout: unsafe extern "C" fn(Ts, *const c_char, c_int, *mut c_int) -> c_int,
        logout: unsafe extern "C" fn(Ts) -> c_int,
        setenv: unsafe extern "C" fn(*const c_char, *const c_char) -> c_int,
    }

    // A dlopen handle and resolved function pointers are safe to use from any thread.
    unsafe impl Send for Lib {}
    unsafe impl Sync for Lib {}

    /// The running node's handle; at most one exists at a time.
    static NODE: Mutex<Option<Ts>> = Mutex::new(None);

    fn lib() -> Option<&'static Lib> {
        static LIB: OnceLock<Option<Lib>> = OnceLock::new();
        LIB.get_or_init(|| unsafe { load().inspect_err(|e| tracing::info!("built-in tailnet: {e}")).ok() }).as_ref()
    }

    /// Resolves every function once. The library itself is already loaded by the app
    /// (`System.loadLibrary("tailscale")` runs before the first tailnet call), so opening
    /// it by name finds the copy the process holds.
    unsafe fn load() -> Result<Lib, String> {
        let name = CString::new("libtailscale.so").map_err(|e| e.to_string())?;
        let handle = unsafe { libc::dlopen(name.as_ptr(), libc::RTLD_NOW | libc::RTLD_LOCAL) };
        if handle.is_null() {
            return Err(format!("libtailscale.so did not load: {}", dlerror()));
        }
        unsafe fn sym<T: Copy>(handle: *mut c_void, name: &[u8]) -> Result<T, String> {
            let p = unsafe { libc::dlsym(handle, name.as_ptr() as *const c_char) };
            if p.is_null() {
                return Err(format!("libtailscale.so has no {}: {}", String::from_utf8_lossy(name), dlerror()));
            }
            Ok(unsafe { std::mem::transmute_copy(&p) })
        }
        Ok(unsafe {
            Lib {
                new: sym(handle, b"tailscale_new\0")?,
                set_dir: sym(handle, b"tailscale_set_dir\0")?,
                set_hostname: sym(handle, b"tailscale_set_hostname\0")?,
                set_control_url: sym(handle, b"tailscale_set_control_url\0")?,
                set_logfd: sym(handle, b"tailscale_set_logfd\0")?,
                start: sym(handle, b"tailscale_start\0")?,
                close: sym(handle, b"tailscale_close\0")?,
                status_json: sym(handle, b"tailscale_status_json\0")?,
                errmsg: sym(handle, b"tailscale_errmsg\0")?,
                dial_timeout: sym(handle, b"tailscale_dial_timeout\0")?,
                logout: sym(handle, b"tailscale_logout\0")?,
                setenv: sym(handle, b"tailscale_setenv\0")?,
            }
        })
    }

    fn dlerror() -> String {
        let msg = unsafe { libc::dlerror() };
        if msg.is_null() { "unknown error".into() } else { unsafe { CStr::from_ptr(msg) }.to_string_lossy().into_owned() }
    }

    fn c(value: &str) -> Result<CString, String> {
        CString::new(value).map_err(|e| format!("bad argument: {e}"))
    }

    /// The engine's message for the last failure, as libtailscale keeps it.
    fn errmsg(lib: &Lib, sd: Ts) -> String {
        let mut buf = vec![0u8; 1024];
        let n = unsafe { (lib.errmsg)(sd, buf.as_mut_ptr() as *mut c_char, buf.len()) };
        if n <= 0 {
            return "unknown error".into();
        }
        let text = unsafe { CStr::from_ptr(buf.as_ptr() as *const c_char) }.to_string_lossy().into_owned();
        if text.is_empty() { "unknown error".into() } else { text }
    }

    pub fn available() -> bool {
        lib().is_some()
    }

    pub fn start(dir: &str, hostname: &str, control_url: &str) -> Result<(), String> {
        let lib = lib().ok_or("the built-in Tailscale library is not in this build")?;
        let dir = c(dir)?;
        let hostname = c(hostname)?;
        let control = c(control_url)?;
        let mut node = NODE.lock().map_err(|_| "tailnet state is poisoned".to_string())?;
        if let Some(old) = node.take() {
            unsafe { (lib.close)(old) };
        }
        // The Go library reads these at every start, through the copy of the environment it
        // took when it loaded. The log state directory is required: without one, logpolicy
        // finds no directory in an app sandbox and panics ("no safe place found to store log
        // state"). No logs go to Tailscale.
        //
        // The netmap cache is on (the library's default): after a network switch its control
        // plane sits overseas, and a start that must hear from it before it can dial costs
        // many seconds on a relayed link. From the disk the node has the peer list and the
        // DERP map at once, so a dial goes out while the control plane is still being reached.
        // The cache can name a peer that moved; a dial to it fails and the engine retries,
        // which is the same outcome as waiting — just sooner.
        for (key, value) in [
            ("TS_LOGS_DIR", dir.to_str().unwrap_or_default()),
            ("TS_NO_LOGS_NO_SUPPORT", "true"),
            ("TS_USE_CACHED_NETMAP", "true"),
        ] {
            let key = c(key)?;
            let value = c(value)?;
            if unsafe { (lib.setenv)(key.as_ptr(), value.as_ptr()) } != 0 {
                return Err(format!("the node took no {key:?}"));
            }
        }
        let sd = unsafe { (lib.new)() };
        let fail = |what: &str, lib: &Lib, sd: Ts| {
            let msg = format!("{what}: {}", errmsg(lib, sd));
            unsafe { (lib.close)(sd) };
            msg
        };
        unsafe {
            for (rc, what) in [
                ((lib.set_dir)(sd, dir.as_ptr()), "set the state directory"),
                ((lib.set_hostname)(sd, hostname.as_ptr()), "set the node name"),
                ((lib.set_control_url)(sd, control.as_ptr()), "set the control server"),
                ((lib.set_logfd)(sd, -1), "quiet the log"),
                ((lib.start)(sd), "start the node"),
            ] {
                if rc != 0 {
                    return Err(fail(what, lib, sd));
                }
            }
        }
        *node = Some(sd);
        Ok(())
    }

    pub fn stop() {
        let Some(lib) = lib() else { return };
        if let Ok(mut node) = NODE.lock()
            && let Some(sd) = node.take()
        {
            unsafe { (lib.close)(sd) };
        }
    }

    pub fn logout() -> Result<(), String> {
        let Some(lib) = lib() else { return Err("the built-in Tailscale library is not in this build".into()) };
        let node = NODE.lock().map_err(|_| "tailnet state is poisoned".to_string())?;
        let Some(sd) = *node else { return Err("the node is not running".into()) };
        let rc = unsafe { (lib.logout)(sd) };
        if rc != 0 { Err(errmsg(lib, sd)) } else { Ok(()) }
    }

    pub fn status_json() -> String {
        let Some(lib) = lib() else { return String::new() };
        let Ok(node) = NODE.lock() else { return String::new() };
        let Some(sd) = *node else { return String::new() };
        let mut out: *mut c_char = std::ptr::null_mut();
        let rc = unsafe { (lib.status_json)(sd, &mut out) };
        if rc != 0 || out.is_null() {
            return String::new();
        }
        let text = unsafe { CStr::from_ptr(out) }.to_string_lossy().into_owned();
        unsafe { libc::free(out as *mut c_void) };
        text
    }

    /// Whether the node is on the tailnet right now (libtailscale's own backend state).
    fn running(lib: &Lib, sd: Ts) -> bool {
        let mut out: *mut c_char = std::ptr::null_mut();
        let rc = unsafe { (lib.status_json)(sd, &mut out) };
        if rc != 0 || out.is_null() {
            return false;
        }
        let text = unsafe { CStr::from_ptr(out) }.to_string_lossy().into_owned();
        unsafe { libc::free(out as *mut c_void) };
        let state = serde_json::from_str::<serde_json::Value>(&text)
            .ok()
            .and_then(|v| v.get("BackendState").and_then(|s| s.as_str()).map(str::to_owned));
        state.is_some_and(|s| s == "Running")
    }

    /// Dials `host:port` through the node; `None` when no node runs.
    pub fn dial(host: &str, port: u16) -> Option<io::Result<TcpStream>> {
        let lib = lib()?;
        // The handle is all the call needs, and the lock is released before it: the C call
        // can block for the whole DIAL_TIMEOUT_MS wait for the node to be Running, and
        // holding the lock across it would stall every other dial (opening a session dials
        // twice), the status poll, and the node's own stop/start after a network change.
        let sd = (*NODE.lock().ok()?)?;
        // A node that is still starting (or reconnecting after a network switch) would make
        // the C call block for the whole DIAL_TIMEOUT_MS and then fail — ten seconds per
        // attempt, retried with backoff, which is what a phone saw as "it never comes back".
        // Failing at once lets the engine retry in a second or two, and the app's status poll
        // kicks it the moment the node reaches Running.
        if !running(lib, sd) {
            return Some(Err(io::Error::other("the node is not on the tailnet yet")));
        }
        let addr = c(&format!("{}:{}", host.trim_matches(['[', ']']), port)).ok()?;
        let started = std::time::Instant::now();
        let mut fd: c_int = -1;
        let rc = unsafe { (lib.dial_timeout)(sd, addr.as_ptr(), DIAL_TIMEOUT_MS, &mut fd) };
        let took = started.elapsed();
        if rc != 0 || fd < 0 {
            let msg = errmsg(lib, sd);
            tracing::debug!("tailnet: dial {host}:{port} failed after {took:?}: {msg}");
            return Some(Err(io::Error::other(msg)));
        }
        // The time a dial takes is the relay-or-direct answer: single-digit milliseconds on a
        // direct path, hundreds over a DERP relay.
        tracing::debug!("tailnet: dial {host}:{port} took {took:?}");
        // libtailscale hands back one end of a socketpair bridged to its netstack: a plain
        // stream, but with no TCP options of its own to set.
        let stream = unsafe { TcpStream::from_raw_fd(fd) };
        Some(stream.set_nonblocking(true).map(|()| stream))
    }
}

#[cfg(not(target_os = "android"))]
mod imp {
    use std::io;
    use std::net::TcpStream;

    pub fn available() -> bool {
        false
    }
    pub fn start(_dir: &str, _hostname: &str, _control_url: &str) -> Result<(), String> {
        Err("the built-in Tailscale node is Android only".into())
    }
    pub fn stop() {}
    pub fn logout() -> Result<(), String> {
        Err("the built-in Tailscale node is Android only".into())
    }
    pub fn status_json() -> String {
        String::new()
    }
    pub fn dial(_host: &str, _port: u16) -> Option<io::Result<TcpStream>> {
        None
    }
}

/// Whether this build carries the embedded node at all.
pub fn available() -> bool {
    imp::available()
}

/// Starts (or restarts) the node with its state in `dir`, under `hostname` on `control_url`
/// (empty for Tailscale's own control server). The call returns once the node is starting;
/// status and dialing tell when it is up.
pub fn start(dir: &str, hostname: &str, control_url: &str) -> Result<(), String> {
    imp::start(dir, hostname, control_url)
}

/// Stops the node; the login stays in `dir`.
pub fn stop() {
    imp::stop()
}

/// Logs the node out; the next start needs a new login.
pub fn logout() -> Result<(), String> {
    imp::logout()
}

/// The node's status as libtailscale reports it (its own JSON), empty when none runs.
pub fn status_json() -> String {
    imp::status_json()
}

/// Dials `host:port` through the node: `None` when no node runs (the caller falls back to
/// the system network), `Some(Err)` when a running node could not make the connection.
pub async fn dial(host: &str, port: u16) -> Option<io::Result<TcpStream>> {
    let host = host.to_string();
    // The C call blocks until the node is Running or the timeout runs out.
    tokio::task::spawn_blocking(move || imp::dial(&host, port)).await.ok().flatten()
}
