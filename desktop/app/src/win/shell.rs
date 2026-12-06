// SPDX-License-Identifier: GPL-3.0-or-later
//! Opening links, locking, sleeping and hibernating the PC.

use windows::{
    Win32::{
        Foundation::{LPARAM, WPARAM},
        System::{
            Power::{GetPwrCapabilities, SYSTEM_POWER_CAPABILITIES, SetSuspendState},
            Registry::{
                HKEY, HKEY_CLASSES_ROOT, HKEY_CURRENT_USER, KEY_READ, RegCloseKey, RegOpenKeyExW,
                RegQueryValueExW,
            },
            Shutdown::LockWorkStation,
        },
        UI::{
            Shell::ShellExecuteW,
            WindowsAndMessaging::{
                HWND_BROADCAST, PostMessageW, SC_MONITORPOWER, SW_SHOWNORMAL, WM_SYSCOMMAND,
            },
        },
    },
    core::{HSTRING, w},
};

/// Opens a link in the default browser.
pub fn open_url(url: &str) -> Result<(), String> {
    // SAFETY: plain ShellExecute with valid strings; the result is a
    // pseudo-handle that's only compared.
    let result = unsafe { ShellExecuteW(None, w!("open"), &HSTRING::from(url), None, None, SW_SHOWNORMAL) };
    // Values above 32 mean success.
    if result.0 as isize > 32 { Ok(()) } else { Err(format!("ShellExecute returned {}", result.0 as isize)) }
}

/// Opens a `mailto:` link in the default mail client.
pub fn open_mailto(email: &str) -> Result<(), String> {
    let trimmed = email.trim();
    if trimmed.is_empty() {
        return Err("empty email address".into());
    }
    open_url(&format!("mailto:{trimmed}"))
}

/// Opens a street address in the registered Windows maps handler if one is
/// installed, or in the default browser via a maps web URL otherwise
/// (Windows 11 deprecated the built-in Maps app, so `bingmaps:` / `ms-maps:`
/// are only used when an active handler is registered).
pub fn open_maps(address: &str) -> Result<(), String> {
    let trimmed = address.trim();
    if trimmed.is_empty() {
        return Err("empty address".into());
    }
    for scheme in ["bingmaps", "ms-maps"] {
        if is_url_scheme_registered(scheme) {
            let uri = format!("{scheme}:?where={}", nectarlink_core::clip_kind::percent_encode(trimmed));
            if open_url(&uri).is_ok() {
                return Ok(());
            }
        }
    }
    open_url(&nectarlink_core::maps_web_url(trimmed))
}

/// Returns `true` if `scheme` has an installed classic command handler or an
/// active `UserChoice` `ProgId` under `HKEY_CLASSES_ROOT`.
pub fn is_url_scheme_registered(scheme: &str) -> bool {
    let scheme = scheme.trim();
    if scheme.is_empty() || scheme.contains('\\') {
        return false;
    }
    // 1. Classic handler: HKCR\<scheme> has "URL Protocol" and shell\open\command exists.
    if key_has_value(HKEY_CLASSES_ROOT, scheme, "URL Protocol")
        && key_exists(HKEY_CLASSES_ROOT, &format!(r"{scheme}\shell\open\command"))
    {
        return true;
    }
    // 2. Modern AppX/MSIX handler: UserChoice ProgId exists and is registered in HKCR.
    let assoc_path =
        format!(r"Software\Microsoft\Windows\Shell\Associations\UrlAssociations\{scheme}\UserChoice");
    if let Some(prog_id) = read_reg_sz(HKEY_CURRENT_USER, &assoc_path, "ProgId")
        && !prog_id.is_empty()
        && key_exists(HKEY_CLASSES_ROOT, &prog_id)
    {
        return true;
    }
    false
}

fn key_exists(root: HKEY, subkey: &str) -> bool {
    let mut key = HKEY::default();
    // SAFETY: read-only RegOpenKeyExW; closed immediately on success.
    let status = unsafe { RegOpenKeyExW(root, &HSTRING::from(subkey), None, KEY_READ, &mut key) };
    if status.is_ok() {
        unsafe {
            let _ = RegCloseKey(key);
        }
        true
    } else {
        false
    }
}

fn key_has_value(root: HKEY, subkey: &str, value_name: &str) -> bool {
    let mut key = HKEY::default();
    // SAFETY: read-only RegOpenKeyExW + RegQueryValueExW; key closed below.
    if unsafe { RegOpenKeyExW(root, &HSTRING::from(subkey), None, KEY_READ, &mut key) }.is_err() {
        return false;
    }
    let exists = unsafe { RegQueryValueExW(key, &HSTRING::from(value_name), None, None, None, None) }.is_ok();
    unsafe {
        let _ = RegCloseKey(key);
    }
    exists
}

fn read_reg_sz(root: HKEY, subkey: &str, value_name: &str) -> Option<String> {
    let mut key = HKEY::default();
    // SAFETY: read-only RegOpenKeyExW + RegQueryValueExW; key closed below.
    if unsafe { RegOpenKeyExW(root, &HSTRING::from(subkey), None, KEY_READ, &mut key) }.is_err() {
        return None;
    }
    let val_h = HSTRING::from(value_name);
    let mut size: u32 = 0;
    let status = unsafe { RegQueryValueExW(key, &val_h, None, None, None, Some(&mut size)) };
    if status.is_err() || size < 2 {
        unsafe {
            let _ = RegCloseKey(key);
        }
        return None;
    }
    let mut buf = vec![0u16; (size as usize).div_ceil(2)];
    let mut byte_len = (buf.len() * 2) as u32;
    let status = unsafe {
        RegQueryValueExW(key, &val_h, None, None, Some(buf.as_mut_ptr().cast::<u8>()), Some(&mut byte_len))
    };
    unsafe {
        let _ = RegCloseKey(key);
    }
    if status.is_err() {
        return None;
    }
    let len = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    Some(String::from_utf16_lossy(&buf[..len]))
}

/// Starts a program with arguments (Windows asks for permission when it
/// needs administrator rights).
pub fn run(program: &std::path::Path, arguments: &str) -> Result<(), String> {
    // SAFETY: as in `open_url`.
    let result = unsafe {
        ShellExecuteW(
            None,
            w!("open"),
            &HSTRING::from(program.as_os_str()),
            &HSTRING::from(arguments),
            None,
            SW_SHOWNORMAL,
        )
    };
    if result.0 as isize > 32 { Ok(()) } else { Err(format!("ShellExecute returned {}", result.0 as isize)) }
}

/// Locks the PC (shows the sign-in screen).
pub fn lock() -> Result<(), String> {
    // SAFETY: no arguments.
    unsafe { LockWorkStation() }.map_err(|e| e.to_string())
}

/// Puts the PC to sleep (not hibernate; wake events stay allowed).
///
/// Most laptops now sleep the Modern Standby way, without S3, where
/// `SetSuspendState` does nothing (#542). There, as with the power button,
/// the screen goes off and Windows takes the PC into standby.
pub fn sleep() -> Result<(), String> {
    if modern_standby() {
        return screen_off();
    }
    // SAFETY: plain arguments.
    if unsafe { SetSuspendState(false, false, false) } {
        Ok(())
    } else {
        tracing::warn!("SetSuspendState failed; turning the screen off instead");
        screen_off()
    }
}

/// Whether the PC sleeps as Modern Standby (S0 low power idle) and has no S3.
fn modern_standby() -> bool {
    let mut caps = SYSTEM_POWER_CAPABILITIES::default();
    // SAFETY: GetPwrCapabilities fills the struct it's given.
    let read = unsafe { GetPwrCapabilities(&mut caps) };
    read && caps.AoAc && !caps.SystemS3
}

/// Turns the screen off, which on a Modern Standby PC starts standby.
fn screen_off() -> Result<(), String> {
    // 2 is "off". Posted, not sent: a broadcast send waits on every window.
    // SAFETY: a plain message post.
    unsafe { PostMessageW(Some(HWND_BROADCAST), WM_SYSCOMMAND, WPARAM(SC_MONITORPOWER as usize), LPARAM(2)) }
        .map_err(|e| e.to_string())
}

/// Hibernates the PC (#355).
pub fn hibernate() -> Result<(), String> {
    // SAFETY: plain arguments.
    if unsafe { SetSuspendState(true, false, false) } { Ok(()) } else { Err("SetSuspendState failed".into()) }
}

/// Shuts the PC down the way Start's Shut down does (D372). Not forced: an
/// app with unsaved work can still stop it.
pub fn shutdown() -> Result<(), String> {
    request_shutdown("/s")
}

/// Restarts Windows without forcing apps to close.
pub fn restart() -> Result<(), String> {
    request_shutdown("/r")
}

fn request_shutdown(action: &str) -> Result<(), String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let system =
        std::env::var_os("SystemRoot").map_or_else(|| "C:\\Windows".into(), std::path::PathBuf::from);
    std::process::Command::new(system.join("System32").join("shutdown.exe"))
        .args([action, "/t", "0"])
        .creation_flags(CREATE_NO_WINDOW)
        .spawn()
        .map(|_| ())
        .map_err(|e| format!("shutdown.exe: {e}"))
}

/// Whether the PC can hibernate now: supported, and turned on (`powercfg /h`
/// leaves no hibernation file when it's off).
pub fn can_hibernate() -> bool {
    let mut caps = SYSTEM_POWER_CAPABILITIES::default();
    // SAFETY: GetPwrCapabilities fills the struct it's given.
    let read = unsafe { GetPwrCapabilities(&mut caps) };
    read && caps.SystemS4 && caps.HiberFilePresent
}

/// Launches a `.exe` or `.lnk` file on the PC via `ShellExecuteW` with no
/// command-line arguments (`lpParameters = None`).
pub fn launch_app(path: &std::path::Path) -> Result<(), String> {
    let ext = path.extension().and_then(|e| e.to_str()).map(str::to_ascii_lowercase).unwrap_or_default();
    if ext != "exe" && ext != "lnk" {
        return Err("only .exe and .lnk files can be launched".into());
    }
    let file = HSTRING::from(path.as_os_str());
    let dir = path.parent().map(|p| HSTRING::from(p.as_os_str()));
    // SAFETY: plain ShellExecuteW with `lpParameters = None` so no arguments are passed.
    let result = unsafe {
        match &dir {
            Some(d) => ShellExecuteW(None, w!("open"), &file, None, d, SW_SHOWNORMAL),
            None => ShellExecuteW(None, w!("open"), &file, None, None, SW_SHOWNORMAL),
        }
    };
    if result.0 as isize > 32 { Ok(()) } else { Err(format!("ShellExecute returned {}", result.0 as isize)) }
}

/// Opens a directory in File Explorer.
pub fn open_folder(path: &std::path::Path) -> Result<(), String> {
    std::process::Command::new("explorer.exe").arg(path).spawn().map(|_| ()).map_err(|e| e.to_string())
}

/// Runs a PC-configured shell command (`cmd.exe /C <command>`) without flashing
/// a console window.
pub fn run_command(command: &str) -> Result<(), String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let trimmed = command.trim();
    if trimmed.is_empty() {
        return Err("empty command".into());
    }
    // Exactly as typed: Rust's usual argument quoting is for programs that
    // parse their command line like C programs do, which cmd.exe doesn't.
    std::process::Command::new("cmd.exe")
        .raw_arg("/C ")
        .raw_arg(trimmed)
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::null())
        .stderr(std::process::Stdio::null())
        .spawn()
        .map(|_| ())
        .map_err(|e| format!("failed to run command: {e}"))
}

/// Runs one agent-checked command in PowerShell and returns its output,
/// capped and timed out (docs/protocol/pc-control.md).
///
/// Never elevated: PowerShell runs as this app, with no `-Verb RunAs`
/// and no window. The command itself was already checked by
/// `nectarlink_actions::pc_control` before it reaches here, and is
/// checked again, so this never runs a command the gateway refused.
/// Output is read on background threads while the child runs, so a
/// chatty command cannot block on a full pipe; the child is killed
/// after [`DESKTOP_WAIT_SECS`] and the run reports `timed_out`.
pub fn run_command_capture(
    command: &str,
    cwd: Option<&str>,
) -> Result<nectarlink_actions::pc_control::PcRunOutput, String> {
    use nectarlink_actions::pc_control::{DESKTOP_WAIT_SECS, PcRunOutput, truncate_output};
    use std::{
        os::windows::process::CommandExt,
        time::{Duration, Instant},
    };
    const CREATE_NO_WINDOW: u32 = 0x0800_0000;
    let checked = nectarlink_actions::pc_control::validate_run_command(command, cwd)?;
    let mut cmd = std::process::Command::new("powershell.exe");
    cmd.args(["-NoProfile", "-NonInteractive", "-Command", &checked.command])
        .creation_flags(CREATE_NO_WINDOW)
        .stdin(std::process::Stdio::null())
        .stdout(std::process::Stdio::piped())
        .stderr(std::process::Stdio::piped());
    if let Some(dir) = &checked.cwd {
        cmd.current_dir(dir);
    }
    let mut child = cmd.spawn().map_err(|e| format!("failed to run command: {e}"))?;
    // Read both pipes on their own threads, keeping only the cap and
    // draining the rest, so the child never blocks on a full pipe.
    let stdout_thread = {
        let mut out = child.stdout.take();
        std::thread::spawn(move || read_pipe_capped(&mut out))
    };
    let stderr_thread = {
        let mut err = child.stderr.take();
        std::thread::spawn(move || read_pipe_capped(&mut err))
    };
    let started = Instant::now();
    let mut timed_out = false;
    loop {
        match child.try_wait() {
            Ok(Some(_)) => break,
            Ok(None) => {
                if started.elapsed() >= Duration::from_secs(DESKTOP_WAIT_SECS) {
                    timed_out = true;
                    let _ = child.kill();
                    break;
                }
                std::thread::sleep(Duration::from_millis(50));
            }
            Err(e) => return Err(format!("failed to wait for command: {e}")),
        }
    }
    let status = child.wait().map_err(|e| format!("failed to wait for command: {e}"))?;
    let (stdout_bytes, stdout_truncated) =
        stdout_thread.join().map_err(|_| "failed to read command output".to_owned())?;
    let (stderr_bytes, stderr_truncated) =
        stderr_thread.join().map_err(|_| "failed to read command output".to_owned())?;
    let (stdout, stdout_cut) = truncate_output(String::from_utf8_lossy(&stdout_bytes).into_owned());
    let (stderr, stderr_cut) = truncate_output(String::from_utf8_lossy(&stderr_bytes).into_owned());
    Ok(PcRunOutput {
        exit_code: if timed_out { None } else { status.code() },
        stdout,
        stderr,
        timed_out,
        truncated: stdout_truncated || stderr_truncated || stdout_cut || stderr_cut,
    })
}

/// Reads a child's pipe to the end, keeping the first
/// [`OUTPUT_MAX_BYTES`] bytes and draining the rest.
fn read_pipe_capped(pipe: &mut Option<impl std::io::Read>) -> (Vec<u8>, bool) {
    use nectarlink_actions::pc_control::OUTPUT_MAX_BYTES;
    let mut kept = Vec::new();
    let mut truncated = false;
    let mut buf = [0u8; 8192];
    let Some(pipe) = pipe.as_mut() else { return (kept, false) };
    loop {
        match pipe.read(&mut buf) {
            Ok(0) => break,
            Ok(n) => {
                if kept.len() < OUTPUT_MAX_BYTES {
                    let room = OUTPUT_MAX_BYTES - kept.len();
                    kept.extend_from_slice(&buf[..n.min(room)]);
                    if n > room {
                        truncated = true;
                    }
                } else {
                    truncated = true;
                }
            }
            Err(_) => break,
        }
    }
    (kept, truncated)
}

/// Moves `path` to the Recycle Bin. On a drive without one, such as a network
/// share, Windows deletes it instead.
pub fn recycle_file(path: &std::path::Path) -> Result<(), String> {
    use windows::Win32::UI::Shell::{
        FO_DELETE, FOF_ALLOWUNDO, FOF_NO_UI, FOF_SILENT, SHFILEOPSTRUCTW, SHFileOperationW,
    };
    // It wants backslashes, and a list ending in two NULs.
    let mut from: Vec<u16> = path.to_string_lossy().replace('/', "\\").encode_utf16().collect();
    from.extend([0, 0]);
    let mut operation = SHFILEOPSTRUCTW {
        wFunc: FO_DELETE,
        pFrom: windows::core::PCWSTR(from.as_ptr()),
        fFlags: (FOF_ALLOWUNDO.0 | FOF_NO_UI.0 | FOF_SILENT.0) as u16,
        ..Default::default()
    };
    // SAFETY: `from` is double-NUL terminated and outlives the call.
    let code = unsafe { SHFileOperationW(&raw mut operation) };
    if code != 0 {
        return Err(format!("the Recycle Bin refused {}: {code:#x}", path.display()));
    }
    if operation.fAnyOperationsAborted.as_bool() {
        return Err(format!("moving {} to the Recycle Bin was cancelled", path.display()));
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn url_scheme_registration_distinguishes_registered_and_unregistered_schemes() {
        assert!(is_url_scheme_registered("http"));
        assert!(!is_url_scheme_registered("nectarlink-nonexistent-scheme"));
        assert!(!is_url_scheme_registered(""));
    }
}
