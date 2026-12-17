// SPDX-License-Identifier: GPL-3.0-or-later
//! The Coco MCP client: Linktou's side of the `coco-mcp` server (the
//! coco-mcp plan, Phase 2). Spawns `coco-mcp` as a child process over stdio
//! with the `rmcp` client, speaks the 12 `coco.*` tools, restarts the server
//! when it exits, and reports health and version.
//!
//! The Tier 0-3 gate, the workflow engine and the audit log live in the
//! server; this module is a thin pipe. It never reimplements them, and it
//! never links the server crate (plan section 9: process separation is what
//! keeps the MIT server MIT and Linktou GPL).

use std::path::PathBuf;
use std::sync::{Arc, OnceLock};
use std::time::{Duration, Instant};

use rmcp::model::CallToolRequestParams;
use rmcp::service::RunningService;
use rmcp::transport::{ConfigureCommandExt, TokioChildProcess};
use rmcp::{RoleClient, ServiceExt};
use serde_json::{json, Value};
use tokio::sync::Mutex;

/// The oldest server this tab talks to. The server reports its version in
/// `initialize`; anything older fails visibly with a mismatch message
/// instead of failing with confusing errors (plan section 10).
pub const MIN_SERVER_VERSION: &str = "0.1.0";
/// How long a restart is held off after a failed spawn, so a missing binary
/// does not spin the process table.
const RESTART_COOLDOWN: Duration = Duration::from_secs(2);
/// How long one tool call may take before the tab gives up on it. A hung
/// transport must never wedge the tab: the call fails, the next poll
/// re-checks the server, and the Run buttons come back.
const CALL_TIMEOUT: Duration = Duration::from_secs(30);
/// The Ops Deck as the PC reaches it: Tailscale Serve, not the VPS
/// loopback the deck's own env file names. The address is personal
/// infrastructure, so it comes from the `DECK_URL_TAILSCALE` environment
/// variable and is never baked into the public source.
fn deck_url_tailscale() -> String {
    std::env::var("DECK_URL_TAILSCALE").unwrap_or_default()
}
/// The server binary's name next to the Linktou install (plan section 6.3).
const SERVER_FILE: &str = if cfg!(windows) { "coco-mcp.exe" } else { "coco-mcp" };

/// What the tab shows about the server.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ServerState {
    /// No attempt has been made yet, or a spawn is in progress.
    Starting,
    /// The child is up and answered `initialize`.
    Running,
    /// The child is not up (never started, exited, or failed to spawn).
    Down,
    /// The child answered, but it is not `coco-mcp` or it is too old.
    Mismatch,
}

/// The one client for the whole app. The bridge calls into it from tasks
/// spawned on the core runtime; every call goes through [`CocoClient::call`],
/// which is the single place that restarts a dead server and turns a
/// transport failure into a plain-language error.
pub struct CocoClient {
    /// The live service, shared: `call` clones the Arc under the lock
    /// and awaits WITHOUT holding the mutex, so one slow tool can never
    /// wedge the tab or starve Run (the 2026-12-10 PC-verification
    /// blocker: Run/Dry-run went dead after a server restart).
    service: Mutex<Option<Arc<RunningService<RoleClient, ()>>>>,
    state: Mutex<ClientState>,
    /// Where the server binary lives (absolute settings path, else next
    /// to this exe; never PATH, see `resolve_server_path`). Cached once
    /// found; a miss is re-resolved so installing the server later works
    /// without restarting Linktou.
    server_path: Mutex<Option<PathBuf>>,
    /// When the last spawn was attempted (restart cooldown).
    last_spawn: Mutex<Option<Instant>>,
    /// Set when a running server died unexpectedly. While set, the tab
    /// does NOT silently respawn it: the "Coco server not running" card
    /// stays up and only an explicit Restart brings it back, so a dead
    /// server is never invisible. Cleared by `restart()`.
    manual_restart_required: Mutex<bool>,
}

#[derive(Debug, Clone)]
struct ClientState {
    status: ServerState,
    /// The server version from `initialize`, or "" while down.
    version: String,
    /// A plain-language note for the Status section (mismatch reason,
    /// spawn failure, ...). Empty when running.
    message: String,
}

impl Default for ClientState {
    fn default() -> Self {
        ClientState { status: ServerState::Starting, version: String::new(), message: String::new() }
    }
}

/// The app-wide client. Cheap to call; the first call that needs the server
/// spawns it.
pub fn client() -> &'static Arc<CocoClient> {
    static CLIENT: OnceLock<Arc<CocoClient>> = OnceLock::new();
    CLIENT.get_or_init(|| {
        Arc::new(CocoClient {
            service: Mutex::new(None),
            state: Mutex::new(ClientState::default()),
            server_path: Mutex::new(None),
            last_spawn: Mutex::new(None),
            manual_restart_required: Mutex::new(false),
        })
    })
}

impl CocoClient {
    /// A snapshot of the server state for the tab. Never blocks on the server.
    pub async fn snapshot(&self) -> (ServerState, String, String) {
        let s = self.state.lock().await;
        (s.status, s.version.clone(), s.message.clone())
    }

    async fn set_state(&self, status: ServerState, version: &str, message: &str) {
        let mut s = self.state.lock().await;
        s.status = status;
        s.version = version.to_owned();
        s.message = message.to_owned();
    }

    /// The resolved server path, for the Status section ("" when the
    /// server binary was not found in either trusted place).
    pub async fn server_path(&self) -> String {
        self.resolve_server_path().await.map(|p| p.to_string_lossy().into_owned()).unwrap_or_default()
    }

    /// Where the server binary lives: `coco.serverPath` from
    /// `desktop-settings.json` when set to an absolute path, else next
    /// to this executable (the deploy layout, plan section 6.3).
    ///
    /// Security fix (2026-12-15): there is deliberately no bare-name
    /// PATH fallback, and a relative settings path is refused. The child
    /// receives three secrets in its environment (see `spawn_env`) and
    /// its identity is only verified after spawn, so the binary must
    /// come from a place only Pollar controls: a planted `coco-mcp.exe`
    /// earlier on PATH would otherwise be handed the bridge token, the
    /// Windows-MCP key and the deck token before any check ran.
    async fn resolve_server_path(&self) -> Option<PathBuf> {
        if let Some(p) = self.server_path.lock().await.clone() {
            return Some(p);
        }
        let mut found = None;
        if let Some(dir) = crate::core_host::try_data_dir() {
            let settings = crate::settings::Settings::load(dir);
            let configured = settings.coco.server_path.trim();
            if !configured.is_empty() {
                let path = PathBuf::from(configured);
                if path.is_absolute() {
                    found = Some(path);
                } else {
                    tracing::warn!(
                        "coco-mcp: ignoring relative coco.serverPath {configured:?}; \
                         it must be an absolute path"
                    );
                }
            }
        }
        if found.is_none() {
            if let Ok(exe) = std::env::current_exe() {
                if let Some(dir) = exe.parent() {
                    let next_to_exe = dir.join(SERVER_FILE);
                    if next_to_exe.exists() {
                        found = Some(next_to_exe);
                    }
                }
            }
        }
        if let Some(path) = &found {
            *self.server_path.lock().await = Some(path.clone());
        }
        found
    }

    /// Spawn the server if it is down, unless the last attempt was too
    /// recent, or a dead server is waiting for an explicit Restart (see
    /// `manual_restart_required`). Returns true when a service is (now)
    /// held.
    pub async fn ensure_running(&self) -> bool {
        if self.service.lock().await.is_some() {
            return true;
        }
        if *self.manual_restart_required.lock().await {
            return false;
        }
        if let Some(last) = *self.last_spawn.lock().await {
            if last.elapsed() < RESTART_COOLDOWN {
                return false;
            }
        }
        *self.last_spawn.lock().await = Some(Instant::now());
        self.set_state(ServerState::Starting, "", "").await;
        // No trusted binary, no spawn, and above all no secrets handed
        // to whatever PATH would have found (see `resolve_server_path`).
        let Some(path) = self.resolve_server_path().await else {
            let msg = format!(
                "{SERVER_FILE} not found next to Linktou and coco.serverPath is not set \
                 to an absolute path; not searching PATH"
            );
            tracing::warn!("coco-mcp: {msg}");
            self.set_state(ServerState::Down, "", &msg).await;
            return false;
        };
        // Secrets the PC already holds, passed to the child without
        // ever being logged (see `spawn_env`): the bridge token, the
        // Windows-MCP key, and the Ops Deck token.
        let env = spawn_env();
        let spawn = TokioChildProcess::new(
            tokio::process::Command::new(&path).configure(|cmd| {
                cmd.arg("--mode").arg("dispatch");
                cmd.stderr(std::process::Stdio::null());
                for (k, v) in &env {
                    cmd.env(k, v);
                }
                #[cfg(windows)]
                {
                    // The server is a console-subsystem binary; without
                    // this every spawn pops a console window to the front
                    // of Pollar's desktop and covers the app.
                    use std::os::windows::process::CommandExt;
                    cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
                }
            }),
        );
        let transport = match spawn {
            Ok(t) => t,
            Err(e) => {
                let msg = format!("Could not start {}: {e}", path.display());
                tracing::warn!("coco-mcp: {msg}");
                self.set_state(ServerState::Down, "", &msg).await;
                return false;
            }
        };
        match ().serve(transport).await {
            Ok(service) => {
                let (name, version) = service
                    .peer_info()
                    .and_then(|info| info.server_info.clone())
                    .map(|i| (i.name, i.version))
                    .unwrap_or_default();
                if name != "coco-mcp" {
                    let msg = format!("{} is not coco-mcp (it calls itself {name})", path.display());
                    drop(service);
                    self.set_state(ServerState::Mismatch, &version, &msg).await;
                    return false;
                }
                if version_less(&version, MIN_SERVER_VERSION) {
                    let msg = format!(
                        "coco-mcp {version} is too old for this tab (needs {MIN_SERVER_VERSION} or newer). Update the server next to Linktou."
                    );
                    drop(service);
                    self.set_state(ServerState::Mismatch, &version, &msg).await;
                    return false;
                }
                tracing::info!("coco-mcp: server {name} {version} up");
                *self.service.lock().await = Some(Arc::new(service));
                self.set_state(ServerState::Running, &version, "").await;
                true
            }
            Err(e) => {
                let msg = format!("coco-mcp did not answer initialize: {e}");
                tracing::warn!("coco-mcp: {msg}");
                self.set_state(ServerState::Down, "", &msg).await;
                false
            }
        }
    }

    /// Stop the server if it is running. The next call restarts it.
    pub async fn stop(&self) {
        if let Some(service) = self.service.lock().await.take() {
            match Arc::try_unwrap(service) {
                Ok(owned) => {
                    let _ = owned.cancel().await;
                }
                Err(shared) => {
                    // A call is still in flight holding the other Arc:
                    // cancel the token; the child is killed when the
                    // last Arc drops (rmcp's ChildWithCleanup).
                    shared.cancellation_token().cancel();
                }
            }
        }
        self.set_state(ServerState::Down, "", "").await;
    }

    /// Mark the server down after an unexpected death: drop the service
    /// so the next poll shows the "not running" card, and require an
    /// explicit Restart before any silent respawn.
    async fn mark_down(&self, message: &str) {
        if let Some(service) = self.service.lock().await.take() {
            service.cancellation_token().cancel();
        }
        *self.manual_restart_required.lock().await = true;
        self.set_state(ServerState::Down, "", message).await;
    }

    /// Restart the server: clear the manual-restart flag, stop it, then
    /// start it again on the next call. The tab's Restart button calls
    /// this.
    pub async fn restart(&self) {
        *self.manual_restart_required.lock().await = false;
        self.stop().await;
        *self.last_spawn.lock().await = None;
        self.ensure_running().await;
    }

    /// Call one `coco.*` tool and return its structured result. This is the
    /// single choke point: it restarts a dead server, and a transport
    /// failure marks the server down (the next poll restarts it) instead of
    /// leaving the tab on a dead connection. A Tier 2/3 call that suspends
    /// returns the pending object (`{ pending: true, approvalId, ... }`),
    /// not an error — the server returns it as a success (Phase 1
    /// deviation 1), and the tab answers it with
    /// [`CocoClient::resolve_approval`].
    pub async fn call(&self, tool: &str, args: Value) -> Result<Value, String> {
        if !self.ensure_running().await {
            let (_, _, message) = self.snapshot().await;
            return Err(if message.is_empty() {
                "Coco server not running".to_owned()
            } else {
                message
            });
        }
        // Clone the service under the lock, then call WITHOUT holding
        // the mutex: a slow tool (a 30 s health probe) must never wedge
        // the tab or starve Run, and concurrent calls multiplex over
        // the one stdio transport by request id.
        let service = {
            let mut guard = self.service.lock().await;
            let Some(service) = guard.as_ref() else {
                return Err("Coco server not running".to_owned());
            };
            if service.is_closed() {
                // The child exited since the last call; drop it so the
                // tab shows the card instead of calling a dead process.
                guard.take();
                drop(guard);
                self.mark_down("Coco server stopped. Press Restart server to bring it back.")
                    .await;
                return Err("Coco server not running".to_owned());
            }
            service.clone()
        };
        let params = CallToolRequestParams::new(tool.to_owned())
            .with_arguments(args.as_object().cloned().unwrap_or_default());
        match tokio::time::timeout(CALL_TIMEOUT, service.call_tool(params)).await {
            Ok(Ok(result)) => {
                if result.is_error == Some(true) {
                    return Err(tool_error_text(&result));
                }
                Ok(tool_result_value(&result))
            }
            Ok(Err(e)) => {
                // A transport failure means the child is gone: drop it
                // so the next poll shows the card instead of calling
                // into a dead process.
                self.mark_down("Coco server stopped. Press Restart server to bring it back.")
                    .await;
                Err(format!("Coco server call failed: {e}"))
            }
            Err(_) => Err(format!(
                "Coco server call timed out after {}s: {}",
                CALL_TIMEOUT.as_secs(),
                tool
            )),
        }
    }

    /// The 5 workflows, as the server lists them.
    pub async fn list_workflows(&self) -> Result<Value, String> {
        self.call("coco.workflow.list", json!({})).await
    }

    /// Approvals currently waiting for Pollar. The tab polls this every
    /// 2 seconds while it is open (plan section 4.2).
    pub async fn pending_approvals(&self) -> Result<Value, String> {
        self.call("coco.approval.pending", json!({})).await
    }

    /// Windows-MCP reachable? Bridge healthy? Trading status file present?
    pub async fn health(&self) -> Result<Value, String> {
        self.call("coco.tools.health", json!({})).await
    }

    /// The last `n` audit entries.
    pub async fn audit_tail(&self, n: u32) -> Result<Value, String> {
        self.call("coco.audit.tail", json!({ "n": n })).await
    }

    /// Verify the audit hash chain.
    pub async fn audit_verify(&self) -> Result<Value, String> {
        self.call("coco.audit.verify", json!({})).await
    }

    /// Which fallback brain is active; `muse` reports unavailable headless
    /// (plan section 3.4). Read-only status, no chat.
    pub async fn brain_status(&self) -> Result<Value, String> {
        self.call("coco.brain.status", json!({})).await
    }

    /// Run one workflow by id. `dry_run` skips action nodes and never
    /// needs approval. Returns the run record — or the pending object when
    /// a Tier 2/3 step suspends it.
    pub async fn run_workflow(&self, id: &str, dry_run: bool) -> Result<Value, String> {
        let tool = if dry_run { "coco.workflow.dry_run" } else { "coco.workflow.run" };
        self.call(tool, json!({ "id": id })).await
    }

    /// Answer one pending approval. `pin_verified` must be true for Tier 3:
    /// the tab collects the PIN locally and sends only the boolean — no PIN
    /// value is stored anywhere to check against (Companion never stored
    /// one either; its frontend passed the boolean through). A non-empty
    /// PIN entry counts as verified here; the check itself is "someone at
    /// this PC typed a PIN", not a password match.
    pub async fn resolve_approval(
        &self,
        id: &str,
        approved: bool,
        pin_verified: bool,
    ) -> Result<Value, String> {
        self.call(
            "coco.approval.resolve",
            json!({ "approvalId": id, "approved": approved, "pinVerified": pin_verified }),
        )
        .await
    }
}

/// The tool result as JSON: the structured content when the server sent
/// one, else the text content parsed as JSON, else the raw text.
fn tool_result_value(result: &rmcp::model::CallToolResult) -> Value {
    if let Some(structured) = &result.structured_content {
        return structured.clone();
    }
    let mut text = String::new();
    for block in &result.content {
        if let Some(t) = block.as_text() {
            text.push_str(&t.text);
        }
    }
    serde_json::from_str(&text).unwrap_or_else(|_| json!({ "text": text }))
}

/// A tool error as one plain-language line: the text content, or "the tool
/// failed" when the server sent nothing readable.
fn tool_error_text(result: &rmcp::model::CallToolResult) -> String {
    let value = tool_result_value(result);
    value
        .get("error")
        .or_else(|| value.get("message"))
        .and_then(|v| v.as_str())
        .map(str::to_owned)
        .or_else(|| value.get("text").and_then(|v| v.as_str()).map(str::to_owned))
        .unwrap_or_else(|| "The Coco server reported an error".to_owned())
}

/// Env for the server child: secrets the PC already holds, passed through
/// without ever being logged. Nothing here prints a value; callers must
/// keep it that way. Precedence everywhere is process env first, then the
/// PC's own config files.
///
/// - `LINKTOU_BRIDGE_TOKEN`: the bridge's own password, a persistent user
///   env var on the PC (`BRIDGE_AUTH_TOKEN`, set when the bridge was
///   installed). Without it every bridge call answers 401, including
///   /health, so `linktou-send` can never confirm a send.
/// - `WINDOWS_MCP_API_KEY`: process env first, else `auth_key` from the
///   Windows-MCP server's own config (`%USERPROFILE%\.windows-mcp\
///   config.toml`). Without it every Windows-MCP call answers 401, so
///   file writes and PowerShell steps fail.
/// - `DECK_TOKEN` / `DECK_URL`: process env first, else
///   `%USERPROFILE%\.coco\deck.env` (delivered from the VPS; it holds
///   only DECK_TOKEN). From the PC the deck is reached over Tailscale
///   Serve, never the VPS loopback, so a loopback URL in the file is
///   replaced with the Serve URL.
fn spawn_env() -> Vec<(String, String)> {
    let mut out: Vec<(String, String)> = Vec::new();
    let push = |out: &mut Vec<(String, String)>, k: &str, v: String| {
        if !v.trim().is_empty() {
            out.push((k.to_string(), v));
        }
    };
    if let Ok(t) = std::env::var("BRIDGE_AUTH_TOKEN") {
        push(&mut out, "LINKTOU_BRIDGE_TOKEN", t);
    }
    match std::env::var("WINDOWS_MCP_API_KEY") {
        Ok(k) => push(&mut out, "WINDOWS_MCP_API_KEY", k),
        Err(_) => {
            if let Some(k) = windows_mcp_key_from_config() {
                push(&mut out, "WINDOWS_MCP_API_KEY", k);
            }
        }
    }
    let mut deck_token = std::env::var("DECK_TOKEN").ok();
    let mut deck_url = std::env::var("DECK_URL").ok();
    if deck_token.as_deref().map(str::trim).unwrap_or("").is_empty() {
        if let Some((t, u)) = read_deck_env() {
            deck_token = Some(t);
            if deck_url.is_none() {
                deck_url = u;
            }
        }
    }
    if let Some(t) = deck_token {
        if !t.trim().is_empty() {
            push(&mut out, "DECK_TOKEN", t);
            let url = match deck_url {
                Some(u) if !u.trim().is_empty() && !is_loopback_url(&u) => u,
                _ => deck_url_tailscale(),
            };
            if !url.trim().is_empty() {
                push(&mut out, "DECK_URL", url);
            }
        }
    }
    out
}

/// The user's home dir on this platform.
fn home_dir() -> Option<PathBuf> {
    dirs::home_dir()
}

/// `auth_key` from the Windows-MCP server's own config on the PC. Only
/// the value is returned; the caller passes it straight to the child env
/// and never logs it.
fn windows_mcp_key_from_config() -> Option<String> {
    let text = std::fs::read_to_string(
        home_dir()?.join(".windows-mcp").join("config.toml"),
    )
    .ok()?;
    for line in text.lines() {
        let line = line.trim();
        let Some(rest) = line.strip_prefix("auth_key") else {
            continue;
        };
        let rest = rest.trim().strip_prefix('=')?.trim();
        let value = rest.trim_matches(|c| c == '"' || c == '\'');
        if !value.is_empty() {
            return Some(value.to_string());
        }
    }
    None
}

/// `DECK_TOKEN` and optional `DECK_URL` from `%USERPROFILE%\.coco\
/// deck.env`. Same `KEY=value` shape as the deck's own deck.env.
fn read_deck_env() -> Option<(String, Option<String>)> {
    let text =
        std::fs::read_to_string(home_dir()?.join(".coco").join("deck.env")).ok()?;
    let mut token: Option<String> = None;
    let mut url: Option<String> = None;
    for line in text.lines() {
        let line = line.trim();
        if line.is_empty() || line.starts_with('#') {
            continue;
        }
        let Some((k, v)) = line.split_once('=') else {
            continue;
        };
        let v = v.trim().trim_matches(|c| c == '"' || c == '\'');
        match k.trim() {
            "DECK_TOKEN" => token = Some(v.to_string()),
            "DECK_URL" => url = Some(v.to_string()),
            _ => {}
        }
    }
    token.map(|t| (t, url))
}

/// Loopback URLs (the VPS's own view of the deck) are not reachable
/// from the PC.
fn is_loopback_url(url: &str) -> bool {
    let lower = url.trim().to_ascii_lowercase();
    lower.contains("127.0.0.1") || lower.contains("localhost") || lower.contains("[::1]")
}

/// Numeric dotted-version compare: "0.1.0" < "0.2.0". Non-numeric parts
/// compare as 0; a missing part is 0. Good enough for a minimum-version
/// gate (no `semver` dependency for one comparison).
fn version_less(a: &str, b: &str) -> bool {
    let parse = |v: &str| {
        v.split('.').map(|p| p.parse::<u64>().unwrap_or(0)).collect::<Vec<_>>()
    };
    let (a, b) = (parse(a), parse(b));
    let len = a.len().max(b.len());
    for i in 0..len {
        let (x, y) = (a.get(i).copied().unwrap_or(0), b.get(i).copied().unwrap_or(0));
        if x != y {
            return x < y;
        }
    }
    false
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn version_gate_accepts_newer_and_equal() {
        assert!(!version_less("0.1.0", "0.1.0"));
        assert!(!version_less("0.2.0", "0.1.0"));
        assert!(!version_less("1.0.0", "0.1.0"));
        assert!(version_less("0.0.9", "0.1.0"));
        assert!(version_less("0.1.0", "0.1.1"));
        assert!(version_less("", "0.1.0"));
    }

    #[test]
    #[allow(unsafe_code)] // env mutation is test-only; suite runs single-threaded
    fn spawn_env_passes_pc_secrets_without_logging_them() {
        // Fake values only; never real tokens. Saves and restores the
        // process env the test touches.
        let keys = ["BRIDGE_AUTH_TOKEN", "WINDOWS_MCP_API_KEY", "DECK_TOKEN", "DECK_URL", "DECK_URL_TAILSCALE"];
        let saved: Vec<(String, Option<String>)> = keys
            .iter()
            .map(|k| (k.to_string(), std::env::var(k).ok()))
            .collect();
        let get = |env: &[(String, String)], k: &str| {
            env.iter().find(|(ek, _)| ek == k).map(|(_, v)| v.clone())
        };
        // `set_var` is unsafe in edition 2024 (process env is shared
        // mutable state); the suite runs single-threaded, so the
        // mutation is safe here, and the vars are restored below.
        unsafe {
            std::env::set_var("BRIDGE_AUTH_TOKEN", "fake-bridge-token-0123456789");
            std::env::set_var("WINDOWS_MCP_API_KEY", "fake-mcp-key-0123456789");
            std::env::set_var("DECK_TOKEN", "fake-deck-token-0123456789");
            std::env::set_var("DECK_URL", "https://deck.example.invalid/");
        }
        let env = spawn_env();
        assert_eq!(
            get(&env, "LINKTOU_BRIDGE_TOKEN").as_deref(),
            Some("fake-bridge-token-0123456789")
        );
        assert_eq!(
            get(&env, "WINDOWS_MCP_API_KEY").as_deref(),
            Some("fake-mcp-key-0123456789")
        );
        assert_eq!(
            get(&env, "DECK_TOKEN").as_deref(),
            Some("fake-deck-token-0123456789")
        );
        assert_eq!(
            get(&env, "DECK_URL").as_deref(),
            Some("https://deck.example.invalid/")
        );
        // A loopback deck URL (the VPS's own view) is replaced with
        // the Tailscale Serve URL the PC can actually reach.
        unsafe {
            std::env::set_var("DECK_URL", "http://127.0.0.1:8787");
            std::env::set_var("DECK_URL_TAILSCALE", "https://deck.tailnet.example.invalid/");
        }
        let env = spawn_env();
        assert_eq!(
            get(&env, "DECK_URL").as_deref(),
            Some("https://deck.tailnet.example.invalid/")
        );
        for (k, v) in saved {
            match v {
                Some(v) => unsafe { std::env::set_var(&k, v) },
                None => unsafe { std::env::remove_var(&k) },
            }
        }
        assert!(is_loopback_url("http://127.0.0.1:8787"));
        assert!(is_loopback_url("http://localhost:8787"));
        assert!(!is_loopback_url("https://deck.tailnet.example.invalid/"));
    }

    #[test]
    fn the_server_binary_name_is_pinned() {
        // Since the 2026-12-15 security fix a missing binary resolves to
        // None (no PATH fallback); this pins the name looked for next to
        // the Linktou executable.
        assert_eq!(SERVER_FILE, if cfg!(windows) { "coco-mcp.exe" } else { "coco-mcp" });
    }

    /// Reproduction for the Phase 2 PC-verification blocker (2026-12-10):
    /// after the server process is killed and the tab respawns it, Run and
    /// Dry-run must work again. Drives the real client against the real
    /// server binary: list, live Tier 2 run (pending), kill -9 the server,
    /// respawn, dry run, live run again (fresh pending).
    ///
    /// Needs the `coco-mcp` debug binary built (`cargo build` in
    /// ~/workspace/coco-mcp-server). Skips quietly when it is missing.
    /// Uses a scratch data dir (XDG_DATA_HOME) so the real audit log is
    /// never touched. Run alone: the client is a process-wide singleton.
    ///   cargo test -p nectarlink-desktop --offline coco_kill_restart -- --nocapture --test-threads=1
    #[tokio::test]
    #[allow(unsafe_code)] // env mutation is test-only; suite runs single-threaded
    async fn client_survives_server_kill_and_runs_again() {
        use std::time::Duration;
        let server_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("../../../coco-mcp-server/target/debug");
        let server_bin = server_dir.join(SERVER_FILE);
        if !server_bin.is_file() {
            eprintln!("SKIP: no server binary at {}", server_bin.display());
            return;
        }
        let scratch = std::env::temp_dir()
            .join(format!("coco-kill-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&scratch);
        // `set_var` is unsafe in edition 2024; the suite runs
        // single-threaded, so the mutation is safe here.
        unsafe {
            std::env::set_var("XDG_DATA_HOME", &scratch);
        }
        let path = format!(
            "{}:{}",
            server_dir.display(),
            std::env::var("PATH").unwrap_or_default()
        );
        unsafe {
            std::env::set_var("PATH", &path);
        }

        let client = client();
        let to = |d: Duration| d;
        // 1. List works against the first server.
        let list = tokio::time::timeout(to(Duration::from_secs(30)), client.list_workflows())
            .await
            .expect("list_workflows hung")
            .expect("list_workflows failed");
        assert_eq!(
            list["workflows"].as_array().map(|a| a.len()),
            Some(5),
            "expected 5 workflows, got {}",
            list
        );
        // 2. Live Tier 2 run suspends with a pending approval.
        let run = tokio::time::timeout(
            to(Duration::from_secs(30)),
            client.run_workflow("file-to-whatsapp", false),
        )
        .await
        .expect("live run hung")
        .expect("live run failed");
        assert_eq!(run["pending"], Value::Bool(true), "expected pending, got {}", run);
        let pending = tokio::time::timeout(
            to(Duration::from_secs(30)),
            client.pending_approvals(),
        )
        .await
        .expect("pending hung")
        .expect("pending failed");
        assert_eq!(pending["pending"].as_array().map(|a| a.len()), Some(1));

        // 3. Kill the server process out from under the client.
        let pids = killed_server_pids();
        assert_eq!(pids.len(), 1, "expected exactly one server process, got {:?}", pids);
        for pid in &pids {
            let _ = std::process::Command::new("kill")
                .args(["-9", &pid.to_string()])
                .status();
        }
        // 4. After the kill the client must NOT silently respawn: the
        // tab shows the "not running" card until an explicit Restart.
        // A call now fails, and the state is Down.
        let failed = tokio::time::timeout(to(Duration::from_secs(10)), client.list_workflows())
            .await
            .expect("list_workflows hung after kill");
        assert!(
            failed.is_err(),
            "expected list to fail while the server is down, got {:?}",
            failed
        );
        let (state, _, _) = client.snapshot().await;
        assert_eq!(
            state,
            ServerState::Down,
            "expected Down state after kill, got {:?}",
            state
        );
        // 4b. An explicit Restart (what the tab's Restart button does)
        // brings it back.
        client.restart().await;
        let listed = tokio::time::timeout(to(Duration::from_secs(30)), client.list_workflows())
            .await
            .expect("list_workflows hung after restart")
            .expect("list_workflows failed after restart");
        assert_eq!(listed["workflows"].as_array().map(|a| a.len()), Some(5));
        // The new server starts with an empty pending store: the old
        // approval died with the old process.
        let pending = tokio::time::timeout(
            to(Duration::from_secs(30)),
            client.pending_approvals(),
        )
        .await
        .expect("pending hung")
        .expect("pending failed");
        assert_eq!(pending["pending"].as_array().map(|a| a.len()), Some(0));

        // 5. Dry run works against the respawned server.
        let dry = tokio::time::timeout(
            to(Duration::from_secs(30)),
            client.run_workflow("file-to-whatsapp", true),
        )
        .await
        .expect("dry run hung after respawn")
        .expect("dry run failed after respawn");
        assert_eq!(dry["ok"], Value::Bool(true), "dry run: {}", dry);
        // 6. Live run works again and produces a FRESH pending approval.
        let run2 = tokio::time::timeout(
            to(Duration::from_secs(30)),
            client.run_workflow("file-to-whatsapp", false),
        )
        .await
        .expect("live run hung after respawn")
        .expect("live run failed after respawn");
        assert_eq!(run2["pending"], Value::Bool(true), "expected fresh pending, got {}", run2);
        let pending = tokio::time::timeout(
            to(Duration::from_secs(30)),
            client.pending_approvals(),
        )
        .await
        .expect("pending hung")
        .expect("pending failed");
        assert_eq!(pending["pending"].as_array().map(|a| a.len()), Some(1));

        // Leave no server behind for the next test run.
        for pid in killed_server_pids() {
            let _ = std::process::Command::new("kill")
                .args(["-9", &pid.to_string()])
                .status();
        }
        let _ = std::fs::remove_dir_all(&scratch);
    }

    /// PIDs of running `coco-mcp` server processes (exact name match).
    fn killed_server_pids() -> Vec<i32> {
        let out = std::process::Command::new("pgrep")
            .args(["-x", "coco-mcp"])
            .output()
            .map(|o| String::from_utf8_lossy(&o.stdout).into_owned())
            .unwrap_or_default();
        out.lines()
            .filter_map(|l| l.trim().parse::<i32>().ok())
            .collect()
    }
}
