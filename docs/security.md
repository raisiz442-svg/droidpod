[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Security and privacy

DroidPod gives whoever holds a token the ability to operate your phone. Treat it accordingly.

**What protects the endpoint**

- **OAuth 2.0 only.** `/mcp` accepts nothing but access tokens issued through the authorization-code flow or [Device Flow](https://www.rfc-editor.org/rfc/rfc8628.html)
  with dynamic client registration, as MCP clients use it. There is no static API key or admin token.
- **PKCE S256 is mandatory for authorization codes.** An authorization request must carry a `code_challenge` with
  `code_challenge_method=S256`; a missing challenge, a missing method, `plain` or anything else is answered
  with `400` before the pairing form is even shown. The token endpoint then requires the matching
  `code_verifier`. A client that intercepts an authorization code cannot redeem it. The server metadata
  advertises `S256` only.
- **Pairing code.** Approving a client requires the 6-digit code displayed in the app, compared in constant
  time. After 5 wrong attempts pairing locks for 30 seconds, doubling on each further failure up to
  15 minutes. The limit is global, so spreading guesses across addresses does not help, and it is stored, so
  a restart does not reset it. Because it is global, wrong codes from anyone lock pairing for you too:
  the app shows the lockout under the code, and **Unlock** lifts it and clears the count. Someone who keeps
  sending wrong codes can lock it again, so unlock right before you enter the code. Regenerating the code
  takes effect immediately and does not disconnect approved clients.
- **Bounded requests.** The server limits request bodies to 64 KB for OAuth and 1 MB for MCP.
  It allows 30 seconds to receive a body, 10 seconds to read HTTP/1.x headers and 10 seconds for TLS
  handshake I/O. Certificate lookup has its own timeout and may outlast the socket deadline.
  The server accepts up to 256 open connections. In both network modes each HTTP/2
  connection can carry up to eight concurrent streams. Across both protocols the server runs at most 256
  request handlers at once. Idle connections close after 2 minutes. The server imposes no overall time
  limit on the MCP event stream or running tool calls.
- **Scopes are enforced.** A client asks for `phone:read`, `phone:control` or both, and the consent page says
  in words what it will be able to do. A token approved for `phone:read` alone can read the screen, apps and
  notifications; the tools that tap, type, scroll, open apps or links, or reply are left out of its tool list
  and answer `insufficient_scope` without anything being sent to the phone. `phone:control` includes reading.
  With no explicit scope, the authorization-code flow grants both scopes. Device Flow defaults to read-only.
  On the consent page, you can narrow a full request to read-only (`phone:read`) before approving; a read-only
  request cannot be widened through the consent selector. Re-approving a client as read-only does not downgrade
  already-issued full tokens — revoke the client first to lower existing access.
- **The code never reaches an agent.** It is redacted from every screen tree, DroidPod's own screen cannot be
  screenshotted, tapped or typed into through MCP, and on Android 13+ it is left out of the recents
  thumbnail. A connected agent therefore cannot read the code and hand it to someone else.
- **Revoke All.** One button (with confirmation) deletes every client registration, access token, refresh
  token and pending approval, and signs every browser out of the owner pages. Tokens stop working on the
  next request.
- **Pause.** A kill switch in the top card: while paused, `/mcp` answers `503 server_paused`, no new client
  can be approved, no token is issued or refreshed, and the app refuses local commands as a second layer.
  It stays paused across restarts and reboots until you tap **Resume**.
- **Recent activity.** **Home → Access & Protection → Recent activity** lists which client called which tool
  when and how it ended, plus pairing, wrong codes, revokes, pauses and script decisions. It never holds an
  argument, screen content, typed text, a notification, an app name, a URL or script code: only a client's
  name and the start of its id, the tool, the outcome, an error code from a fixed list, the duration, and for
  scripts the saved script's name and the number of steps. A client picks its own name; one that holds a link
  or a package name is left out, and the entry goes by the client's id. The list shows the last 400 calls
  that sent input or changed something, 100 other calls, 100 access changes and 20 wrong codes. Each has its
  own limit, so reads cannot push inputs out and wrong codes cannot push access changes out; a client that
  keeps sending inputs can still push out older ones. The file is in the app's private storage, and entries
  that left the list can stay in it until it is next compacted, at 1,240 lines at the latest. Revoking,
  restarting and resetting the Tailscale node keep the log; **Clear** deletes it. It can be read and cleared
  only on the phone: there is no tool for it, and screen trees leave the list out.
- **Recents screen.** DroidPod's window is kept out of the app switcher's thumbnails, which a screenshot could
  otherwise capture. On Android 11 and 12 this also blocks your own screenshots of the DroidPod app.
- **Clipboard.** Clients with control access, including existing ones, can read and replace clipboard text.
  On Android 10 and later a read briefly moves focus to DroidPod and may dismiss the keyboard.
  Empty or non-text clips return `clipboard_unavailable`. Sensitive clips, Tailscale keys containing `tskey-`, the saved auth key, DroidPod secrets and recognized
  protected notification text return `clipboard_protected`. A clip can outlive its source app. Sensitive
  App Guard cannot identify every clip copied from a protected app after you leave it. Keyboard history
  may retain written text.
- **Loopback control plane.** The app and the embedded server talk over `127.0.0.1` with a random secret
  generated at every app start. None of it is reachable through the Funnel or the tailnet, and the webhook
  sender refuses to connect to loopback addresses.
- **Tailnet Only mode.** If no cloud client needs the phone, take it off the public internet altogether:
  see [Network mode](setup.md#network-mode-public-funnel-or-tailnet-only).

- **Scripts run under the owner's policy.** `phone_script` and saved scripts use the same phone functions
  as the tools, with the same scope checks, guards and outcome contract; a script cannot do anything a
  client could not do step by step. The policy (`off`, `saved_only`, `run_approve_save` by default, `full`)
  is set only on the phone or on the owner pages, never through MCP. Saving a script, and under
  `saved_only` running one, needs the owner's approval; an *allow once* approval covers one run of that
  exact code with those exact arguments from that client. Approvals, switches and deletes apply only to the
  version of a script the owner was shown (`script_changed` otherwise). `off` is strict: nothing runs, is
  saved or deleted, no approval can be requested, and no temporary full access applies; agents can only
  list and read saved scripts. Temporary full access lasts at most 60 minutes. A policy change that cannot
  be written to disk is undone. A script stops for good, whatever it catches, on owner stop, request cancellation,
  an explicit timeout, Pause, Revoke, an `unknown` outcome or any protection refusal,
  including one nested in a step's answer (`screen.error`, `stopped_by`). Script code, arguments and error
  codes a script chose are never written to the log.
- **The owner decides how much to automate.** A long batch can be legitimate, and even a short loop
  can repeat a mistake. DroidPod therefore leaves the stopping condition to the script author and lets
  the caller set an optional deadline. It imposes no default run duration or input quota. A script
  without an exit condition can keep using CPU and holding the screen until interrupted.
  In **Settings → Scripts**, **Stop all running scripts** cancels current runs across clients.
  It leaves the policy and other requests alone. An input already sent may still take effect.
  To prevent new runs as well, switch the script policy to **Off** or pause DroidPod.
- **The script engine is contained.** Scripts run in goja, a pure-Go JavaScript engine, with no file,
  network, process or timer access. Source maps are disabled, so a `//# sourceMappingURL=` comment cannot
  make the parser read a file. A value leaving a script (its result, an output, a log line, a phone
  function's options) is converted within fixed limits (depth 16, 4,096 entries, 64 KiB per string,
  256 KiB in all) without running any script code: getters and proxies are skipped. One regular-expression
  search is cut off after 1 second.
- **Owner approval page.** `/approve/<id>` (one pending script request) is served on the same listener.
  Signing in takes the pairing code, under the same lockout as pairing; a browser that approves a client
  with the code is signed in only if the owner ticks *Remember this browser* (off by default; never tick
  it in a browser on the DroidPod phone itself). The sign-in is a `droidpod_owner` cookie (HttpOnly,
  SameSite=Strict, and Secure on the Funnel and tailnet listeners) kept for 30 days; the server stores
  only its hash, and at most 10 sign-ins. Opening `/approve/<id>` never changes anything, not even a
  sign-in's last use: every decision is a form post that carries a token bound to that sign-in, and the
  sign-in is checked again together with the change. An approval request expires after 5 minutes.
  Revoke All and Pause close the approval page; the app offers Revoke All while any owner browser is
  signed in, and manages policies and saved scripts directly on the phone. Agents cannot open DroidPod's
  own address on the phone (`protected_ui`).
- **[Take Control](setup.md#take-control).** A signed-in owner can explicitly
  take over an unlocked phone from a separate browser. A remembered owner
  session grants this ability too. Signing in directly on `/take` with a pairing
  code or passkey starts a 30-day owner session for both Take Control and script
  approvals. Using it does not extend the expiry. The viewer can see the pairing code, change
  settings in DroidPod, and use apps and notifications protected from agents.
  Android still enforces the lock screen, capture consent and secure windows.
  Only the active viewer receives private frames. Agent reads, inputs, scripts
  and notification webhooks stay blocked across disconnects until the owner
  explicitly returns control. An invitation or an MCP token cannot grant
  viewer access. Revoke All also removes registered passkeys on the phone.

**What protects your data on the phone**

- **Sensitive App Guard.** The switch is on by default, but **new installs start with no apps selected**.
  Before pairing, open **Home → Protected apps**. Check installed apps or enter a package name or a
  prefix such as `com.example.*`. You can uncheck individual apps covered by a prefix.
  When you upgrade from a version with a built-in list, DroidPod copies the previous rules into your
  settings once, preserving additions, exceptions and the switch state. You can remove any copied rule.
  Agents cannot launch protected apps, read or capture their screens, interact with them, or read or
  answer their notifications. Blocked app calls return `blocked_app`.
  A change counts at once, also for notifications that are already showing. Only the owner
  can edit the list in DroidPod, either locally or through Take Control. The system UI, the
  home screen and the current keyboard cannot be protected, because they are part of every screen and
  protecting one would block the whole phone. A protected app also shows up outside its own windows, and the
  guard follows it there as far as it can tell: text of its notifications is left out of the tree of the
  notification shade, the lock screen and heads-up banners (`hidden_protected` counts the rows), and a
  screenshot requested by an agent is refused while the text of such a notification is visible (`blocked_notification`; its icon
  in the status bar alone does not count), and while a widget or another view of the app, or a large preview
  named after it such as its card on the recents screen, is showing (`blocked_app`). A screen that holds too
  much to check all of it is not captured either (`screenshot_failed`).
  Notifications are recognized by their text, which needs notification access, so a notification with a
  fully custom layout can slip through, and so can one that arrives while Android has DroidPod's
  notification listener disconnected, such as right after an update.
- **No backups.** DroidPod's data (the Tailscale node key, the paired clients' token hashes, the pairing
  code, the webhook secret) is kept out of cloud backups and device-to-device transfers. On a new or
  restored phone DroidPod starts empty: set it up and pair your clients again.
- **Password masking.** Password fields are flagged `password` and their contents are never read back, not
  even their length. Agents can still type into them.
- **Short-lived file handles & Share Inbox.** Only the client that received a screenshot or uploaded a
  file via `POST /files` can use its `file_id`, for up to 5 minutes. Screenshot handles stay in memory
  (at most 8 files / 8 MiB per client, 32 MiB total) and are cleared on pause, screen off, client
  revocation, protected-app detection, protected-app list changes, and service restart. Uploaded handles
  (up to 8 MiB per file, 16 MiB per client, 32 MiB total) stay in memory and are cleared on pause,
  client revocation, revoke-all, and service restart. Inline `phone_files` `write` and `get` are capped
  at 700 KiB; `POST /files` and `GET /files/{id}` require OAuth Bearer with `phone:control`, check pause
  and revocation, validate MIME allowlists plus magic-byte sniffing, never log file IDs/names/contents,
  and travel over the sealed loopback link. Reverse file access never reads arbitrary gallery or
  Download folders: agents can only read their own handles or files in the private Share Inbox
  (`no_backup/inbox`, max 32 files / 64 MiB, 24 h retention) that the phone owner explicitly confirmed
  on DroidPod's own Share confirmation dialog (`protected_ui`, unreachable by remote input).
- **Narrow launch surface.** `phone_open_url` opens `http(s)` only unless a deep link is explicitly allowed,
  and never `intent:`, `file:` or `content:` URLs.
- **The lock screen holds.** DroidPod stores no PIN, pattern or password and never enters one, so a phone that
  asks for a credential stays locked until you open it. A client with control access can open a lock screen
  that asks for nothing (set to Swipe, while Extend Unlock holds the phone open, or right after your face or
  fingerprint unlocked it), and can lock the phone.

**Updates**<a id="updates"></a>

DroidPod can replace itself with a newer release, started by you in the app or by a client with control access.

- **What may be installed.** Only the latest release of this repository, at an address built into the app.
  Nothing a client, a link or another app sends can change the address, the version or the file. Before
  Android's installer gets the file, DroidPod checks it against the release's checksums and requires its own
  package name, a higher version code, the version the release names, and exactly the signing certificate of
  the installed app. Android checks the certificate again. So neither a tampered download nor someone who
  can publish a release, but does not hold the signing key, can install anything. The key is a secret of this
  repository's release workflow, so you trust the repository with updates as you did with the first install.
- **The permission to install apps.** Android has one switch for all app installs and none for "its own
  updates only". DroidPod uses it for nothing else, and the file stays in its private storage, where no other
  app can replace it. You can switch it off again after an update.
- **Updates by agents.** On by default for clients with control access; **Settings → Updates** turns it off,
  and only there. An agent can also operate Android's own screens for it, the install permission and the
  question before an update: all it can reach that way is the update DroidPod has already checked. Pause,
  Revoke and the switch stop an update a client started, until Android is installing it.
- **What GitHub learns.** The daily check is one request for the address of the latest release. GitHub sees the
  phone's IP address and that the app is DroidPod, not the installed version, the phone's model or any
  identifier. Switch it off under **Settings → Updates** and DroidPod asks only when you or an agent start it.

**What you should know before relying on it**

- **Use a dedicated spare phone.** Everything outside the guard list (messages, mail, photos, browser
  sessions, the Settings app) is fully visible and operable. Text on screen is also untrusted input to the
  agent: a web page or a chat message can try to steer it (prompt injection). The safest setup is a phone
  that only holds the accounts you are willing to hand to an agent.
- **The endpoint is public in the default mode.** Funnel exposes the hostname to the internet, and the
  certificate puts `droidpod.<your-tailnet>.ts.net` in public Certificate Transparency logs. Authentication
  is what protects it, not obscurity. Without a token, `/health` reveals only
  `{"ok":true,"service":"droidpod"}`. Tailnet Only mode removes the public listener.
- **TLS ends on the phone.** Tailscale's Funnel servers relay the encrypted stream and do not hold the
  certificate key. No DroidPod server exists; nothing is sent to the author.
  New versions are looked up on GitHub (see [updates](#updates)).
- **A webhook sends notification content off the phone,** to the URL you configured and nowhere else. It is
  off until you enter a URL. See [Notification webhook](webhook.md) for exactly what is sent.
- **Tokens** live in the app's private storage, as SHA-256 hashes: the state file holds nothing that can be
  presented to the server, for tokens and client secrets alike. The file is written atomically and synced,
  and a file that cannot be read is kept under another name instead of being overwritten. Access tokens expire after 30 days and are renewed with a
  refresh token. Every refresh hands out a new refresh token and retires the one that was used (it keeps
  working for 60 seconds, in case the answer was lost). A refresh token that is not used for 90 days expires,
  so a client that has been away that long has to be paired again. Expired tokens are deleted. A client
  registered with a `client_secret` has to send it to the token endpoint.
- **Accessibility is powerful.** The service can see everything on screen. That is the feature, and the
  reason the guard, the pause switch and the spare-phone advice exist.

To report a vulnerability, please open a private security advisory on GitHub rather than a public issue.
