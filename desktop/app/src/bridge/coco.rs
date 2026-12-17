// SPDX-License-Identifier: GPL-3.0-or-later
//! `Coco`: QML singleton for the Coco tab (`CocoPage.qml`): the 5 workflows,
//! the pending approvals, the server status, and the last run record.
//!
//! Thin by design (plan section 6.2): display + approvals + run buttons
//! only. Anything needing new engine work goes in the `coco-mcp` server,
//! not here. Chat is a button that opens muse.ai in the browser; there is
//! no in-app chat in this phase (plan decision 3: browser button first).

use std::pin::Pin;
use std::sync::atomic::{AtomicBool, Ordering};

use cxx_qt::Threading;
use cxx_qt_lib::QString;
use serde_json::{json, Value};

/// One refresh at a time: the 2-second timer must not pile up refresh
/// tasks behind a slow call. A skipped tick is retried 2 seconds later.
static REFRESH_IN_FLIGHT: AtomicBool = AtomicBool::new(false);

#[cxx_qt::bridge]
pub mod qobject {
    unsafe extern "C++" {
        include!("cxx-qt-lib/qstring.h");
        type QString = cxx_qt_lib::QString;
    }

    unsafe extern "RustQt" {
        #[qobject]
        #[qml_element]
        #[qml_singleton]
        /// The workflows, as JSON `[{ id, name, description, steps, maxTier, dryRunSafe }]`.
        #[qproperty(QString, workflows)]
        /// Pending approvals, as JSON `[{ id, tool, summary, tier, requestedAt, waitedSeconds }]`.
        #[qproperty(QString, approvals)]
        /// Status, as JSON `{ serverVersion, transport, serverPath, httpEnabled,
        /// windowsMcp, bridge, trading, brain, audit }`.
        #[qproperty(QString, status)]
        /// The last run record, as JSON, or "".
        #[qproperty(QString, last_run, cxx_name = "lastRun")]
        /// "starting" | "running" | "down" | "mismatch".
        #[qproperty(QString, server_state, cxx_name = "serverState")]
        /// The server version from `initialize`, or "" while down.
        #[qproperty(QString, server_version, cxx_name = "serverVersion")]
        /// Approvals waiting (the rail badge).
        #[qproperty(i32, pending_count, cxx_name = "pendingCount")]
        /// A call is in flight.
        #[qproperty(bool, busy)]
        /// The last plain-language failure, or "".
        #[qproperty(QString, last_error, cxx_name = "lastError")]
        type Coco = super::CocoRust;
    }

    impl cxx_qt::Threading for Coco {}
    impl cxx_qt::Initialize for Coco {}

    unsafe extern "RustQt" {
        #[qinvokable]
        fn refresh(self: Pin<&mut Coco>);
        /// Run a workflow by id; `dry_run` runs it without actions and
        /// never needs approval. The result lands in `lastRun`.
        #[qinvokable]
        #[cxx_name = "runWorkflow"]
        fn run_workflow(self: Pin<&mut Coco>, id: &QString, dry_run: bool);
        /// Answer a pending approval: allow or deny. `pin` is the Tier 3
        /// PIN the user typed, or "" — only whether one was typed is sent.
        #[qinvokable]
        #[cxx_name = "resolveApproval"]
        fn resolve_approval(self: Pin<&mut Coco>, id: &QString, approved: bool, pin: &QString);
        /// Restart the `coco-mcp` server process.
        #[qinvokable]
        #[cxx_name = "restartServer"]
        fn restart_server(self: Pin<&mut Coco>);
        /// Open Muse chat (https://muse.ai) in the default browser.
        #[qinvokable]
        #[cxx_name = "openChat"]
        fn open_chat(self: &Coco);
    }
}

#[derive(Default)]
pub struct CocoRust {
    workflows: QString,
    approvals: QString,
    status: QString,
    last_run: QString,
    server_state: QString,
    server_version: QString,
    pending_count: i32,
    busy: bool,
    last_error: QString,
}

impl cxx_qt::Initialize for qobject::Coco {
    fn initialize(self: Pin<&mut Self>) {
        // No subscription: the page polls with a 2-second Timer while it is
        // open (plan section 4.2), which is also what starts the server
        // lazily on first refresh.
        self.refresh();
    }
}

/// What one refresh fetched, as the property values it sets.
struct Refresh {
    workflows: String,
    approvals: String,
    status: String,
    server_state: String,
    server_version: String,
    pending_count: i32,
    last_error: String,
}

impl qobject::Coco {
    pub fn refresh(self: Pin<&mut Self>) {
        // One refresh at a time: the 2-second timer must not pile up
        // refresh tasks behind a slow call (the 2026-12-10
        // PC-verification blocker left Run/Dry-run dead after a server
        // restart; a queue of stale refreshes is one way a tab wedges).
        if REFRESH_IN_FLIGHT.swap(true, Ordering::SeqCst) {
            return;
        }
        let qt = self.qt_thread();
        crate::core_host::spawn(async move {
            let fetched = fetch_refresh().await;
            REFRESH_IN_FLIGHT.store(false, Ordering::SeqCst);
            let _ = qt.queue(move |mut object| {
                // A pending run whose approval is gone (expired,
                // answered, or lost when the server restarted) is not
                // waiting any more: clear the stale "Waiting for
                // approval" line instead of showing it until the next
                // run.
                let current_last_run = String::from(object.as_ref().last_run());
                if stale_waiting_run(&current_last_run, &fetched.approvals) {
                    object.as_mut().set_last_run(QString::from(""));
                }
                object.as_mut().set_workflows(QString::from(&fetched.workflows));
                object.as_mut().set_approvals(QString::from(&fetched.approvals));
                object.as_mut().set_status(QString::from(&fetched.status));
                object.as_mut().set_server_state(QString::from(&fetched.server_state));
                object.as_mut().set_server_version(QString::from(&fetched.server_version));
                object.as_mut().set_pending_count(fetched.pending_count);
                object.as_mut().set_last_error(QString::from(&fetched.last_error));
            });
        });
    }

    pub fn run_workflow(mut self: Pin<&mut Self>, id: &QString, dry_run: bool) {
        self.as_mut().set_busy(true);
        self.as_mut().set_last_error(QString::from(""));
        let qt = self.qt_thread();
        let id = String::from(id);
        crate::core_host::spawn(async move {
            let client = crate::coco_mcp::client();
            let outcome = client.run_workflow(&id, dry_run).await;
            let outcome_error = match &outcome {
                Ok(_) => None,
                Err(e) => Some(e.clone()),
            };
            let fetched = fetch_refresh().await;
            let _ = qt.queue(move |mut object| {
                object.as_mut().set_busy(false);
                match outcome {
                    Ok(value) => {
                        // A Tier 2/3 run suspends and returns the pending
                        // object instead of a run record; the Approvals
                        // section shows it, and the refresh above already
                        // lists it.
                        object.as_mut().set_last_run(QString::from(&value.to_string()));
                        object.as_mut().set_last_error(QString::from(""));
                    }
                    Err(e) => object.as_mut().set_last_error(QString::from(&e)),
                }
                object.as_mut().set_workflows(QString::from(&fetched.workflows));
                object.as_mut().set_approvals(QString::from(&fetched.approvals));
                object.as_mut().set_status(QString::from(&fetched.status));
                object.as_mut().set_server_state(QString::from(&fetched.server_state));
                object.as_mut().set_server_version(QString::from(&fetched.server_version));
                object.as_mut().set_pending_count(fetched.pending_count);
                if outcome_error.is_none() && !fetched.last_error.is_empty() {
                    object.as_mut().set_last_error(QString::from(&fetched.last_error));
                }
            });
        });
    }

    pub fn resolve_approval(mut self: Pin<&mut Self>, id: &QString, approved: bool, pin: &QString) {
        self.as_mut().set_busy(true);
        let qt = self.qt_thread();
        let id = String::from(id);
        // Only whether a PIN was typed is sent to the server (see
        // `CocoClient::resolve_approval`): no PIN value is stored
        // anywhere to check against, in Companion or here.
        let pin_verified = !String::from(pin).trim().is_empty();
        crate::core_host::spawn(async move {
            let client = crate::coco_mcp::client();
            let outcome = client.resolve_approval(&id, approved, pin_verified).await;
            let fetched = fetch_refresh().await;
            let _ = qt.queue(move |mut object| {
                object.as_mut().set_busy(false);
                match outcome {
                    Ok(value) => {
                        // Approving resumes the suspended call; its result
                        // is the last run record.
                        object.as_mut().set_last_run(QString::from(&value.to_string()));
                        object.as_mut().set_last_error(QString::from(""));
                    }
                    Err(e) => object.as_mut().set_last_error(QString::from(&e)),
                }
                object.as_mut().set_workflows(QString::from(&fetched.workflows));
                object.as_mut().set_approvals(QString::from(&fetched.approvals));
                object.as_mut().set_status(QString::from(&fetched.status));
                object.as_mut().set_server_state(QString::from(&fetched.server_state));
                object.as_mut().set_server_version(QString::from(&fetched.server_version));
                object.as_mut().set_pending_count(fetched.pending_count);
            });
        });
    }

    pub fn restart_server(mut self: Pin<&mut Self>) {
        self.as_mut().set_busy(true);
        let qt = self.qt_thread();
        crate::core_host::spawn(async move {
            crate::coco_mcp::client().restart().await;
            let fetched = fetch_refresh().await;
            let _ = qt.queue(move |mut object| {
                object.as_mut().set_busy(false);
                object.as_mut().set_workflows(QString::from(&fetched.workflows));
                object.as_mut().set_approvals(QString::from(&fetched.approvals));
                object.as_mut().set_status(QString::from(&fetched.status));
                object.as_mut().set_server_state(QString::from(&fetched.server_state));
                object.as_mut().set_server_version(QString::from(&fetched.server_version));
                object.as_mut().set_pending_count(fetched.pending_count);
                object.as_mut().set_last_error(QString::from(&fetched.last_error));
            });
        });
    }

    pub fn open_chat(&self) {
        if let Err(e) = crate::links::open_here("https://muse.ai") {
            tracing::warn!("coco: could not open Muse chat: {e}");
        }
    }
}

/// True when the tab is showing a "waiting for approval" run whose
/// approval id is no longer in the pending list: it expired, was
/// answered elsewhere, or died with a server restart.
fn stale_waiting_run(last_run_json: &str, approvals_json: &str) -> bool {
    let last: Value = match serde_json::from_str(last_run_json) {
        Ok(v) => v,
        Err(_) => return false,
    };
    if last.get("pending").and_then(Value::as_bool) != Some(true) {
        return false;
    }
    let Some(id) = last.get("approvalId").and_then(Value::as_str) else {
        return false;
    };
    let pending: Value = match serde_json::from_str(approvals_json) {
        Ok(v) => v,
        Err(_) => return false,
    };
    !pending
        .as_array()
        .map(|a| {
            a.iter()
                .any(|e| e.get("id").and_then(|v| v.as_str()) == Some(id))
        })
        .unwrap_or(false)
}

/// Fetch everything the tab shows, best effort per call: a failed call
/// leaves that section empty and records the first error, instead of
/// failing the whole refresh.
async fn fetch_refresh() -> Refresh {
    let client = crate::coco_mcp::client();
    let (state, version, message) = client.snapshot().await;
    let state_name = match state {
        crate::coco_mcp::ServerState::Starting => "starting",
        crate::coco_mcp::ServerState::Running => "running",
        crate::coco_mcp::ServerState::Down => "down",
        crate::coco_mcp::ServerState::Mismatch => "mismatch",
    };
    let mut error = message.clone();
    let mut take = |result: Result<Value, String>| -> Value {
        match result {
            Ok(v) => v,
            Err(e) => {
                if error.is_empty() {
                    error = e;
                }
                Value::Null
            }
        }
    };
    let workflows = take(client.list_workflows().await);
    let approvals = take(client.pending_approvals().await);
    let health = take(client.health().await);
    let brain = take(client.brain_status().await);
    let audit = take(client.audit_verify().await);
    let audit_tail = take(client.audit_tail(5).await);
    let http_enabled = crate::core_host::try_data_dir()
        .map(|dir| crate::settings::Settings::load(dir).coco.http_enabled)
        .unwrap_or(false);
    let server_path = client.server_path().await;
    let status = json!({
        "serverVersion": version,
        "transport": "stdio",
        "serverPath": server_path,
        "httpEnabled": http_enabled,
        "windowsMcp": health.get("windowsMcp").cloned().unwrap_or(Value::Null),
        "bridge": health.get("linktou").cloned().unwrap_or(Value::Null),
        "trading": health.get("tradingStatusFile").cloned().unwrap_or(Value::Null),
        "brain": brain,
        "audit": audit,
        "auditTail": audit_tail.get("entries").cloned().unwrap_or(Value::Null),
    });
    let pending_list = approvals.get("pending").and_then(|p| p.as_array());
    Refresh {
        workflows: workflows
            .get("workflows")
            .map(|w| w.to_string())
            .unwrap_or_else(|| "[]".to_owned()),
        approvals: pending_list.map(|p| Value::Array(p.clone()).to_string()).unwrap_or_else(|| "[]".to_owned()),
        status: status.to_string(),
        server_state: state_name.to_owned(),
        server_version: version,
        pending_count: pending_list.map(|p| p.len() as i32).unwrap_or(0),
        last_error: error,
    }
}
