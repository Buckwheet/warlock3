# Lich MicroVM mode

Lich MicroVM mode runs Lich in a temporary remote session so you can use
Lich 5 with Warlock without installing or maintaining a local Lich runtime.

Warlock logs you in to Simutronics' SGE locally, then asks a Lich MicroVM
control-plane service you configure to provision a session. The service
returns a WebSocket endpoint for the session's agent, which runs Lich and
connects it to the game. A provisioned session comes with Lich 5, Lich
core files, and a map database; a local Lich installation is not required.

> **Temporary workspace:** Changes made inside the remote session,
> including changes to scripts or `lich.db3`, are not saved back to your
> device and do not survive disconnection.

## Requirements

- A Warlock 3 build with Lich MicroVM mode (see [Platform availability](#platform-availability)).
- An internet connection.
- A control-plane URL and API token from your service operator.
- A Simutronics (play.net) account and an eligible character (saved as a connection in Step 3 if you do not already have one).

## Setup

### 1. Configure the service

Open **Settings**, choose **General**, and find the **Lich MicroVM**
section.

| Field | What to enter |
| --- | --- |
| **Control-plane URL** | The URL of the MicroVM service, for example `https://lich.example.com`. |
| **API token** | The service credential issued by your operator. This is not your Simutronics password. |

Select **Save Lich MicroVM settings**. URL, API token, and any local-file
upload settings are saved together.

The control-plane URL must use `https://`. Plain `http://` is accepted
only for loopback development hosts (`localhost`, `127.x.x.x`, `::1`).
The URL must include a host name and must not embed a username or
password or include a query string or fragment. A trailing slash is
removed and path prefixes are kept. Invalid input is rejected without
changing the saved settings.

The API token is stored in plain text in `client.toml` in Warlock's local
config directory; it is not encrypted or held in an OS keychain. It is
also not part of MUD Mobile settings sync, which syncs only the
`characters/` tree. Keep the token private: it can start billable sessions.

The URL and API token are application-wide settings. Changing the URL to
a different deployment origin clears an unchanged saved token and, after
saving, shows "Re-enter the API token for the new Lich MicroVM URL." If
you enter a different token for the new deployment in the same save, the
new URL and new token are saved together without that prompt. A path
change on the same origin keeps the token. Clearing the URL also clears
its token.

### 2. Optionally upload local Lich files (desktop)

On Desktop, the same section includes **Local files**. Both uploads are
off by default:

| Control | What it uploads |
| --- | --- |
| **Upload local Lich scripts** | A directory chosen with **Browse...**, copied as a gzipped tar (`tar.gz`). |
| **Upload local Lich settings (lich.db3)** | A single SQLite database file chosen with **Browse...**. |

The scripts path must be a directory; the database path is the
`lich.db3` file itself. The upload checkboxes and chosen paths are part
of the same unsaved draft as the URL and token: they take effect only
after you select **Save Lich MicroVM settings**.

Before choosing a scripts directory, note that selecting a directory
authorizes uploading **every regular file and subdirectory beneath it**
(including files in nested subdirectories, not just top-level `.lic`
files). Symlinks (including a symlinked root directory) and special
files are skipped without following them. Selecting a database path
reads only that single `lich.db3` file. Files are read only when a
connection starts, not when browsing or saving settings.

Only choose files and directories you intend to send to the service;
scripts, unrelated files inside the chosen scripts directory, and
`lich.db3` may contain personal settings or credentials.

What happens for absent or invalid inputs when connecting:

- **Skipped without error:** blank paths, missing (nonexistent) paths
  for either scripts or `lich.db3`, a symlinked scripts root directory,
  or an empty scripts directory (including one with only symlinks or
  special files).
- **Stops the connection before SGE login or session creation:**
  - **Scripts:** a path that points to a file instead of a directory,
    unreadable files, unsafe archive paths, or exceeding the
    5,000-entry or 16 MiB expanded-size limits.
  - **`lich.db3`:** an existing file that is empty (0 bytes) or lacks
    the `SQLite format 3` header (rejected with
    `The configured lich.db3 is not a valid SQLite database.`), a
    directory or symlink instead of a regular file, an unreadable file,
    or a file larger than 8 MiB.

Upload limits: 5,000 entries and 16 MiB expanded for scripts, and 8 MiB
for a valid SQLite `lich.db3`.

### 3. Enable it on a connection

If you are on a fresh install (no saved connections yet):

1. Choose **Create a connection** on the welcome screen (if you already
   have other saved connections, choose **Create a new connection**).
2. Sign in with your Simutronics account, select a game, and select a
   character.
3. Selecting a character saves the connection row and immediately
   attempts a direct game connection (the wizard does not expose the
   Lich MicroVM option).
4. Return to the dashboard so you can edit the saved row:
   - If the direct game connection succeeds, select **Dashboard** in
     the title bar on Desktop, or open the top-bar menu on Mobile and
     select **Go to dashboard**.
   - If the direct connection attempt fails, select **OK** on the error
     screen. Warlock returns to the new-connection wizard instead of
     the dashboard; select **Cancel** there to go back to the dashboard.

Once you have a saved Simutronics connection in the dashboard, open its
overflow menu (**⋯** on Desktop, **⋮** on Mobile) and choose **Edit**
to open its settings dialog. Check **Connect via Lich MicroVM**, press
**OK** to save, then use that connection's **Login** action to start it.
The dashboard row then shows `code · Lich MicroVM`.

Lich MicroVM is for saved Simutronics connections only. It is refused for
telnet connections, and it is mutually exclusive with MUD Mobile and the
Lich proxy. Enabling it disables an enabled proxy while keeping the
proxy's saved details.

### 4. Connect

Start the connection. The progress dialog reports:

1. `Logging in to SGE...` — local Simutronics login; no session exists yet.
2. `Starting cloud session... (can take 10–30 s)` — session creation.
3. `Connecting to the game...` — agent WebSocket startup and startup acknowledgement.

A new session is provisioned for each connection, so expect another cold
start each time. **Cancel** stops the attempt; if a session had already
been created and its ID returned, Warlock asks the control plane to delete
it during cleanup.

## How a connection works

1. Warlock prepares any enabled local uploads.
2. Warlock logs in to Simutronics SGE locally and obtains the launch
   information (SAL lines, including the `KEY`). The SGE call disables any
   saved proxy.
3. Warlock sends `POST {control-plane URL}/v1/sessions` with the API token
   as a bearer credential. No password or SAL is sent in this request.
4. The service returns a session ID, a one-time WebSocket URL
   (`ws://` or `wss://`), and a 64-character hex session token.
5. Warlock opens the agent WebSocket with the session token as a bearer
   credential, sends a `start` frame containing the character, game code,
   `stormfront` frontend, SAL lines, and any base64 uploads, then waits
   for the agent's `started` reply.
6. The agent runs Lich and the game connection. Game output arrives on the
   WebSocket's game channel; redacted agent log lines go to Warlock's
   Debug output.

A single connection starts one character in its own session. To run several
characters together in one microVM, create a **Saved MicroVM Group** on the
dashboard's **Saved MicroVM Groups** tab (assign saved play.net characters, up
to 12) and use its **Launch** button: one session starts with every group
member, one tab per character. Multi-launch checkboxes remain for direct
connections.

### Disconnecting and reconnecting

Closing the game sends the agent a best-effort `stop` message (bounded to
2 seconds) and closes the WebSocket. After the game has started, Warlock
does not send a separate control-plane delete request. Cleanup of a
session abandoned by network loss or app termination depends on the
service, so do not assume immediate destruction.

Reconnect runs the whole flow again: a fresh local SGE login, fresh upload
preparation, and a new session. The previous microVM is not resumed.
Remote-only changes are lost.

## Privacy and temporary storage

### What is sent where

| Data | Destination | When |
| --- | --- | --- |
| Account password | Simutronics SGE, during local login | Every connection attempt; never sent to the MicroVM service. |
| API token | Control plane, as `Authorization: Bearer` | Session creation and delete requests. |
| SAL/KEY launch lines | The agent WebSocket in the `start` frame | Only in the session-specific `ws_url` returned by the control plane. |
| Scripts archive (`tar.gz`, base64) | The agent WebSocket in the `start` frame | Only if **Upload local Lich scripts** is enabled and a usable path is set. |
| `lich.db3` (base64) | The agent WebSocket in the `start` frame | Only if **Upload local Lich settings (lich.db3)** is enabled and a usable path is set. |

Control-plane traffic must use `https://` (plain `http://` only for
loopback development). Redirects are disabled for control-plane requests
and the WebSocket upgrade, and HTTP logging is disabled on the
control-plane client. The WebSocket uses the URL returned by the service:
use an operator you trust and one that returns `wss://` so game traffic,
launch information, and uploads are encrypted in transit.

Error messages and remote agent log lines shown by Warlock redact the
session token, SAL `KEY` value, and upload payloads; control-plane error
messages additionally redact the API token and bearer/hex token runs.

### What stays local

- Your Simutronics account password.
- Your original scripts and `lich.db3`; nothing is downloaded back into
  them.
- Local files outside the selected scripts directory tree and `lich.db3` file.

There is no database sync-back: changes to remote `lich.db3` or scripts do
not reach your device.

### Remote retention

Warlock sends uploads for the active session only and keeps no persistent
remote workspace. Whether the service retains operational logs, metrics,
or session metadata is outside Warlock's control; ask your service
operator about their retention policy. "Temporary" describes the session
workspace, not a guarantee that the service retains nothing about the
session.

## Troubleshooting

| Message or symptom | Likely cause | What to do |
| --- | --- | --- |
| `Configure the Lich MicroVM control-plane URL and API token in Settings.` | URL or token is missing. | Fill in both in **Settings → General** and save. |
| `The control-plane URL must use https://.` and similar save errors | URL is not https (or loopback http), lacks a host, or has credentials, query, or fragment. | Correct the URL and save again. |
| `Re-enter the API token for the new Lich MicroVM URL.` | URL moved to a different deployment origin. | Re-enter the API token and save. |
| `Cloud authentication failed. Check your MicroVM control token.` | Control plane returned HTTP 401: API token rejected or missing. | Check the saved API token and URL; request a replacement token if needed. |
| `The Lich MicroVM service is unavailable. Please try again later.` | Control plane returned HTTP 503 (service or endpoint disabled/unavailable). | Retry later or confirm service availability with your operator. |
| `The Lich MicroVM failed to start. Please try again.` | Control plane returned HTTP 502. | Retry; contact the operator if it persists. |
| `The Lich MicroVM timed out while starting.` | Control plane returned HTTP 504. | Retry; repeated timeouts may need service-side investigation. |
| `Could not start the Lich MicroVM session.` | Another HTTP status, malformed response, network failure, or the 120 s session-creation timeout. | Check connectivity, proxy, DNS, firewall, and service URL; retry. |
| `The Lich agent could not start the game.` | Agent WebSocket upgrade failed (including a rejected session token), the agent sent an `error` frame, the socket closed before `started`, or startup exceeded 30 s. | Retry. Startup agent error details are not shown separately in this build. |
| `Could not connect to SGE` | Warlock could not reach Simutronics' SGE login server; the MicroVM service was never contacted. | Check internet, DNS, firewall, and proxy settings and retry. This is not a control-plane or API-token error (a rejected API token shows `Cloud authentication failed. Check your MicroVM control token.`). |
| SGE login error, `Could not log in to SGE.`, `No password saved for ...`, or `SGE did not return game credentials.` | Local Simutronics login failed or was not attempted because no password is saved. | Check the saved account password and character; no MicroVM session was created. |
| `The Lich agent could not start the game.` after changing uploads | Upload settings or service startup issue. | Try connecting without optional uploads. |
| Upload error such as `The configured Lich scripts path is not a directory.`, `The configured lich.db3 is not a valid SQLite database.`, size/entry limit messages, or `Unable to read local Lich files. Check the configured paths and permissions.` | Local upload preparation failed. | Fix the path/permissions/contents; upload errors stop the attempt before login. |
| Scripts or database missing in the remote session | Checkbox is off, path is blank/missing, scripts directory is empty or a symlink, or the client is mobile. | Check **Local files** on Desktop and re-save. Missing paths are skipped silently. |
| Connection takes longer than a few seconds | New session is provisioning. | The dialog notes 10–30 seconds typical; uploads add time. A >30 s start is not automatically a failure; session creation may run up to 120 s. |
| Game window shows `Connection closed by server.` | The agent sent `exit`, closed the socket, or sent an `error` frame after startup, or the connection dropped. The game client logs the sanitized agent error from an `error` frame in its diagnostic log rather than showing it in the game window. | Reconnect provisions a new session; remote changes are lost. To read a post-startup agent error, check Warlock's application diagnostic log (on Desktop, start with `-d` to include debug-level entries). |
| `Lich MicroVM is not available for telnet connections...` or conflicting-mode errors | Connection is telnet or has MUD Mobile/proxy also enabled. | Edit connection settings so only one mode is selected. |
| Database changes disappear after reconnecting | No database sync-back and temporary workspace. | Keep your authoritative `lich.db3` locally and upload it again. |

### Reporting a problem

Include the Warlock version and OS, the displayed message or HTTP status,
whether optional uploads were enabled, roughly how long the attempt took,
and whether it also fails without uploads. Never include your account
password, API/control token, SAL/KEY, or unredacted upload files.

## Platform availability

| Capability | Desktop | Android / iOS |
| --- | --- | --- |
| Connection option (**Connect via Lich MicroVM**) | Yes | Yes |
| Control-plane URL and API token settings | Yes | Yes |
| Local SGE login and remote session connection | Yes | Yes |
| Local scripts directory upload | Yes | No |
| Local `lich.db3` upload | Yes | No |

Mobile builds show the **Lich MicroVM** settings section without
**Local files**, and the mobile app does not wire a local-file upload
preparer. Uploads are skipped on mobile even if settings were copied from
a desktop install.

## Known limitations

- A single connection uses one character per session; characters launched
  together from a Saved MicroVM Group share one session (up to 12).
- MicroVM group characters have no per-character reconnect: relaunch the group.
  Closing one character's tab ends its stream, while the shared session stops
  and syncs `lich.db3` once when the last character tab closes.
- Each connection or reconnect provisions a fresh session with a new cold
  start; previous workspaces are not resumed.
- Remote changes to scripts or `lich.db3` are not synchronized back and do
  not survive disconnection.
- The control token is stored unencrypted in `client.toml`, protected only
  by file permissions; it is excluded from MUD Mobile settings sync.
- No separate control-plane delete is sent when an already-running game
  disconnects; teardown relies on `stop`/WebSocket close and the service.
- Local file uploads are desktop-only, with a 5,000-entry/16 MiB scripts
  limit and an 8 MiB valid-SQLite database limit.
