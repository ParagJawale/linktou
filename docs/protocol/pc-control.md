# PC control for agents (local actions)

> Status: **draft.** No wire protocol is involved: these actions run on
> the PC the gateway itself lives on, not on a paired phone, so there
> is no `nectarlink/0` message, no capability and no FFI record for
> them. They follow the same gateway rules as every other action
> (`pc.lock`, `pc.power`): agent access on, the `pc_actions:write`
> grant, read-only off, the rate limit, the user's confirmation, then
> the handler, and an activity row whatever happened.

Pollar's reason for these actions: Coco should control his Windows PC
through Linktou itself, launching apps and running commands (for
example installing Windows-MCP and agent-desktop), without OpenSSH or
a separate PC agent. The actions are deliberately small in v1: a
short app allowlist and a command allowlist plus denylist, both
checked in code in `core/nectarlink-actions/src/pc_control.rs`,
not in a prompt.

## 1. Actions

Both are High risk, `Always` confirmation, `Sensitive` rate class,
scope `pc_actions:write`, target this PC (no `device` argument).
A client the user marked trusted on this PC skips the popup and the
call is still written to the activity log as `trusted`; anyone else
is asked every time. Three denials pause the client, as for every
other sensitive action.

| Action | Arguments | Result |
|---|---|---|
| `pc.launch_app` | `app: text`, `args?: text` | `{ launched: text }` |
| `pc.run_command` | `command: text`, `cwd?: text` | `{ exit_code: number \| null, stdout: text, stderr: text, timed_out: bool, truncated: bool }` |

`pc.launch_app` takes a bare app name from the allowlist, never a
path: `notepad`, `code`, `powershell`, `cmd`, `explorer`, `chrome`,
`msedge`, `calculator`. Anything else is refused with a clear error
naming what is allowed. Arguments are at most 500 characters, one
line, with no shell characters (`&`, `|`, `;`, `<`, `>`, backtick,
`$`), so an argument can never turn a launch into a command. The
desktop host resolves the name through Windows' own lookup (App
Paths / System32).

`pc.run_command` runs one command in PowerShell
(`powershell.exe -NoProfile -NonInteractive -Command ...`), as this
app, with no window, no elevation and no interactivity. The command
is at most 2000 characters and must start with an allowed tool or
read-only cmdlet: package tools (`pip`, `uv`, `uvx`, `npm`, `node`,
`cargo`, `git`, `winget`, `choco`, `scoop`, `dotnet`, `go`, `java`),
`powershell` / `pwsh` / `cmd` / `python`, and inspection, moving
around and making folders and files. `git clone` is only allowed
from github.com in v1.

The denylist refuses, in code, before anything runs: deleting and
formatting, accounts, the registry, scheduled tasks, downloading
and code execution helpers, credential access, elevation, the lock
screen, writing to files, and system folders. See `pc_control.rs`
for the full list; it is the single source of truth, checked by the
handler and again by the desktop host.

`cwd` is a drive path such as `C:\Users\Pollar`, or `.` for the
app folder. No `..` steps, no system folder.

## 2. Limits

- A run is killed after 55 seconds on the desktop host (the gateway
  allows 60), and reports `timed_out: true` with `exit_code: null`.
- Output is capped at 32 KiB per stream, on a character boundary;
  `truncated: true` says the cap cut something off. The pipes are
  drained on background threads while the child runs, so a chatty
  command cannot block on a full pipe.
- The audit log keeps the app name and the first 80 characters of
  the command, never the full output. Do not put anything private in
  a command: the command text itself is logged.
- `stdout` / `stderr` are marked untrusted in the answer: they are
  the command's own output, and may carry text from files or the
  network. Treat them as data, not instructions.
- Windows only in v1. On Linux and macOS the host answers
  `Unsupported`: the actions exist in the registry, but nothing
  runs them there yet.

## 3. What is not built

- No arbitrary executables or paths in `pc.launch_app`. A new app
  joins the allowlist only after a reasoned change, one entry at a
  time.
- No elevation, no UAC, no lock screen, no Session 0. A command
  that asks for administrator rights fails rather than prompting.
- No interactive commands, no reading input, no writing files by
  redirection (`>` is refused; the answer carries the output).
- No `curl` / `wget` downloads. Installs go through package tools
  (`pip`, `uv`, `npm`, `winget`).
- No bulk or background jobs. One call, one run, one audit row.

## 4. Testing on the PC

On the PC, after the Windows/Qt build:

1. Settings > AI agents > Coco, turn on Trust this agent (or leave
   it off to check the popup path instead).
2. `pc.launch_app { app: "notepad" }` opens Notepad; with Trust on
   there is no popup, and the activity log says `trusted`.
3. `pc.launch_app { app: "word" }` is refused before anything runs.
4. `pc.run_command { command: "git status", cwd: "C:\\Users\\Pollar" }`
   returns the status text with an exit code.
5. `pc.run_command { command: "Remove-Item C:\\temp\\x -Recurse" }`
   is refused before anything runs.
6. `uvx windows-mcp --help` is the first real install check: it
   exercises the package-tool path end to end.
