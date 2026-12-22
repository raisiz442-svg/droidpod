[DroidPod](../README.md) / [Documentation](../README.md#documentation)

# Set up DroidPod

## Quick start

You need an Android 9+ device (`arm64-v8a`, `armeabi-v7a` or `x86_64`)
and a free [Tailscale](https://tailscale.com) account.
A spare phone is strongly recommended; see [Security and privacy](security.md).

### 1. Install the APK

> **Upgrading from v0.5.0?** Install v0.6.0 or later for security fixes.

Choose the APK for your Android system from [Releases](https://github.com/HyunSeob/droidpod/releases).

- 64-bit ARM (`arm64-v8a`, most phones) — `droidpod-<version>.apk`
- 32-bit ARM (`armeabi-v7a`) — `droidpod-<version>-armeabi-v7a.apk`
- 64-bit x86 (`x86_64`, including Android emulators) — `droidpod-<version>-x86_64.apk`

Check the file against `SHA256SUMS.txt` before installing it, or [build it yourself](development.md#build-from-source).
Android will ask you to allow installs from your browser or file manager.

### 2. Allow restricted settings (Android 13+)

Android blocks Accessibility and Notification access for apps installed outside the Play Store until you
lift the restriction by hand:

1. Open DroidPod and tap **Open App Info** in the setup prompt (or long-press the app icon → **App info**).
2. Open the **⋮** menu in the top right and choose **Allow restricted settings**, then confirm with your PIN.

If the menu entry is missing, try to switch on DroidPod under Accessibility once, dismiss the
"Restricted setting" dialog, and look again. The entry only appears after Android has blocked you once.

### 3. Grant the permissions

The first-run setup flow walks through five checks one step at a time and moves to **Home** automatically once all five are ready (re-accessible anytime under **Settings → System checks**):

| Step | Why DroidPod needs it |
| --- | --- |
| **Notifications** | Shows the status notification that keeps the server alive |
| **Accessibility service** | Reads the screen and performs taps, typing and scrolling |
| **Notification access** | Reads notifications and sends inline replies |
| **Battery optimization** | Stops Android from freezing the server in the background |
| **Tailscale & Funnel** | Puts the phone online (next step). Reads **Tailscale (Tailnet only)** in that mode |

### 4. Sign in to Tailscale and enable Funnel (once per tailnet)

Tap **Open Tailscale Login** and add the phone to your tailnet. Then, in the
[Tailscale admin console](https://login.tailscale.com/admin):

1. **DNS → MagicDNS:** enable it.
2. **DNS → HTTPS Certificates:** enable them.
3. **Access controls:** allow Funnel for the phone by adding a node attribute to the policy file:

   ```json
   "nodeAttrs": [
     { "target": ["autogroup:member"], "attr": ["funnel"] }
   ]
   ```

While something is missing the app shows **FUNNEL SETUP** with a button that opens the right page.
When everything is in place the badge turns **LIVE** and the MCP URL appears. The first certificate can
take a minute.

Step 3 is only needed for the default **Public Funnel** mode. If the clients you use all run on devices of
your own tailnet, switch to **Tailnet Only** instead and skip it; see
[Network mode](#network-mode-public-funnel-or-tailnet-only).

### 5. Connect a client

Before pairing, open **Home → Protected apps** and select any apps the agent should never access.
A new install starts with an empty list even when the guard is on. On upgrade, review the rules
copied from the previous version under **Protected apps**.

On your computer, open [Connect your agent](https://hyunseob.github.io/droidpod/install.html#connect).
Once Live, read **Device** and **Tailnet** under **MCP URL** on your phone. Match both names on
the page, including suffixes like `-1`. The browser builds the URL locally. Check it against the
phone, then choose **Copy setup prompt** for chat or **Copy URL** for connector settings.
If your agent is on the same phone, you can copy the prompt directly from DroidPod.
Keep the pairing code out of chat. If the client cannot register servers in chat or the button
is unavailable, add the **MCP URL** from the app as a remote MCP server (often called a *custom connector*):

- **Claude** (claude.ai, desktop, mobile): Settings → Connectors → *Add custom connector*, paste the URL.
- **Claude Code:** `claude mcp add --transport http droidpod https://droidpod.<your-tailnet>.ts.net/mcp`
- **ChatGPT:** enable developer mode under Settings → Apps & Connectors, then create a connector with the URL.
- **Meta Muse and other clients:** anywhere that accepts a remote (Streamable HTTP) MCP server with OAuth.

Menu names move around between app versions; look for "connector" or "remote MCP server".

The client opens DroidPod's consent page in your browser. Type the **6-digit pairing code** shown in the
app and tap **Approve and connect**. No separate DroidPod account or password is needed.

#### Connecting without a localhost callback (v0.7.0+)

Pickle has no custom MCP connector menu, so it may refuse on the first try if it looks only for
one. Ask it to use its shell or HTTP tool (`curl` or Python) to send HTTPS requests directly, save
the token privately in a workspace file (never in chat or logs), and follow the Device Flow
instructions. If Meta Muse or another agent says it cannot add an MCP server, ask it to check the
same direct HTTPS route. A Client ID comes from OAuth registration. Never enter the phone's pairing
code in a Client ID or secret field.

If Dots, Pickle or another agent shows a blocked localhost page, ask it to call `phone_status` first.
If that works, keep the connection. Otherwise, an agent that can make authenticated HTTP requests
and retain credentials can follow the [Device Flow instructions](agent-setup.md#device-flow-for-direct-http-clients-rfc-8628).
A built-in connector must implement this grant to use it.

Open the verification link on the same HTTPS host as the phone’s MCP URL. Match the request code
(e.g. `ABCD-EFGH-JKLM`) against the one your agent shows. Review the permissions and enter the
**six-digit phone code** only on that page. Decline unexpected requests. Return to the agent after
approval. It checks for a token every five seconds and has ten minutes to finish. No local callback
is needed. If a client omits `scope` in Device Flow, the server defaults to read-only (`phone:read`).
Clients requesting `phone:read phone:control` let you approve full access or narrow it to read-only
on the consent page (older releases up to v0.7.1 do not show this selector; request `phone:read`
directly or update DroidPod if you want read-only access).

### 6. Verify the connection

After pairing, tap **Copy first prompt** and paste it into the paired agent. It asks the agent
to call `phone_status` and suggest three tasks. After a successful check, agents that support skills
may offer to install the optional [DroidPod skill](../SKILL.md) for screen navigation, inline
replies and recovery from interrupted actions. Installation requires your explicit consent.
You can skip it and still use the phone.

The agent can wake the display on supported
devices and open a lock screen that needs no PIN, but you must enter a PIN, pattern or password
yourself. With control access, unlock the phone and ask
*"Open Calculator on my phone, calculate 123 × 456 and read back the result."* Expect **56,088**.

Once everything works, consider starring [DroidPod on GitHub](https://github.com/HyunSeob/droidpod) if you find it useful.

### Take Control

Use a personal browser on a separate device. Public Funnel works from Safari
without installing an app on the iPhone. Tailnet Only requires a route to
the tailnet. Android 9 and 10 also need local screen capture permission.
The phone must be unlocked. Once you take control, your signed-in browser
can see and operate DroidPod itself, including the pairing code and security
settings, as well as apps and notifications protected from agents. Use only
a browser you trust. Android still hides secure windows, including the
DroidPod window on Android 11 and 12. Take Control cannot dismiss a lock
screen or approve screen capture permission for you.

Taking and returning control leave the phone's AMOLED black screen in place.
On Android 13 the viewer waits until someone double-taps the phone to exit
black screen mode. On Android 14 and later the viewer can show a single
full-screen app while this mode is active. A keyboard or dialog can interrupt
the picture.

1. Before leaving home, approve the connection in your personal browser.
   On the client approval form, select **Remember this browser** to sign in
   as the owner at the same time. After Device Flow approval, choose **Set
   up Take Control with a passkey**. You can also replace `/mcp` in the
   phone’s HTTPS URL with `/take#setup`. If signed out, privately enter the
   phone’s pairing code. Signing in directly on `/take` with a pairing code
   or passkey keeps this browser signed in for up to 30 days.
2. Choose **Save a passkey**. On a PC, choose to save on another device if
   the browser offers it, then scan the system QR code with your iPhone.
   A key saved only on the PC might not be available on the phone.
   Test sign-in from Safari before leaving. Passkeys use the exact device
   hostname. A hostname change can require a new registration.
3. Open an agent invitation or bookmark `/take` on that same host. Sign in
   with a passkey if needed, check the host and client, then choose **Take
   control**. A link preview does nothing. Use the keyboard button to replace
   the focused field’s text. Two fingers zoom or pan the viewer.
4. Hide private information, including visible notifications, before confirming
   return. Existing agents can see the current screen again after return.
   Notifications posted during control are withheld from the notification
   feed and webhook. Content left in an app may still be readable later.
5. Closing the tab, losing the connection, pausing or restarting keeps agents
   blocked. Reopen `/take` and reconnect explicitly. If a previous connection
   is still active, wait 15 seconds. You can also end the session in the
   DroidPod app. **Revoke All** invalidates all owner sessions and removes
   passkey registrations on the phone. Use the pairing code for recovery.

In Public Funnel mode the browser and phone try a direct WebRTC connection
after the first screen arrives. They use Cloudflare STUN to learn their
public addresses. STUN sees the public IPs and ports and carries no screen
or input data. The authenticated browser receives the phone’s connection
addresses, which can include local addresses. **P2P** appears when direct
frames arrive. If the network prevents a direct connection, the existing
HTTPS stream continues. Tailnet Only uses HTTPS throughout. The viewer
never retries a tap whose outcome is uncertain.

The controls move beside or below the phone to fit the entire screen.
**End** or **Return** opens a confirmation showing the device address and, for
an agent request, the agent name. You can cancel to keep control.

The viewer sends taps independently of the screen stream. On Android 11 and
later the phone can send a JPEG of just the rectangle containing the changes.
Both HTTPS and WebRTC carry the JPEG as binary data. A browser tab opened
before an update can still use the older text format. The accessibility
capture interval limits updates to about three per second. A touch indicator
shows where you tapped. Check the Android screen for the result before
repeating a sensitive action, especially after a connection loss.

**TS Direct** and **TS Relay** show the current Tailscale route when the phone
can identify the active peer. This estimate refreshes every eight seconds.
**P2P** indicates that WebRTC is carrying the screen and inputs. The time in
milliseconds runs from sending the most recent input to processing its first
corresponding screen update in the browser. The update may still show the
previous image if the app is slow to react. The viewer keeps this measurement
in memory only.

### If setup stalls

- **“This client is not registered with DroidPod.”** The phone did not recognize the connector’s
  client ID. This check happens before the pairing code is checked. Compare the connector’s MCP URL
  with the current one on the phone, including any hostname suffix. Remove the existing connection from
  the client and add the URL again to start a new registration. If it still fails, report the client
  and app versions and the exact error text, not the consent URL, pairing code or tokens.
- **“Could not pick an IPv6 address: no IP available.”** Check whether the phone appeared in the
  Tailscale admin console. If not, retry sign-in before changing any Funnel settings. If the error
  persists, open **Settings → Network → Reset** in DroidPod to clear local Tailscale sign-in state
  and cached certificates without clearing Android permissions, paired clients, saved scripts or
  recent activity (if the device
  already appears in the Tailscale admin console, remove it there first to avoid a `-1` hostname
  suffix). Avoid Android’s **Clear storage**, which also revokes Accessibility and Notification
  access.
- **Paired but missing access.** Pairing does not grant Android permissions. The first-run setup
  checklist stays visible until all five checks are ready (unless you choose **Continue without
  all permissions** once Tailscale is live), and any missing permissions stay listed on the **Home**
  tab and under **Settings → System checks**. In particular, **Notifications** and **Notification
  access** are different settings. After restoring the permissions you need, ask the paired client
  to run `phone_status` again.

## Network mode: Public Funnel or Tailnet Only

The **Settings → Network** card in the app has a two-way switch. Both modes serve the same MCP URL with the same
Let's Encrypt certificate, provisioned on the phone; they differ in who can open a connection to it.

| | **Public Funnel** (default) | **Tailnet Only** |
| --- | --- | --- |
| Reachable from | The whole internet, through Tailscale Funnel | Only devices signed in to your tailnet |
| Pick it for | Cloud-hosted clients: Claude, ChatGPT and Meta Muse connectors call the phone from their own servers | Clients that run on your own machines: Claude Code, Cursor, scripts, a home server |
| Tailscale setup | MagicDNS, HTTPS certificates and the `funnel` node attribute | MagicDNS and HTTPS certificates. No Funnel policy needed |
| Exposure | Hostname is public; OAuth and the pairing code are what protect it | No public listener at all. OAuth and the pairing code still apply inside the tailnet |

Switching saves the choice and restarts the embedded server, which takes a few seconds; connected clients
keep their tokens. In Tailnet Only mode DroidPod opens no Funnel listener and clears any Funnel setting left
on its node, so the public side is closed, not merely unused. A cloud connector cannot reach a phone in
Tailnet Only mode: it is not a device of your tailnet.

The hostname still appears in public Certificate Transparency logs in both modes, because the certificate
is a public one.

### Accessibility disconnects

If screen controls stop but notification replies still work, open **Settings → Network → Connection
diagnostics** in DroidPod before restarting or changing settings. Compare the Accessibility setting
and connection, the UTC times of connection, unbind and service destruction, and **Last app exit**.
An unbind means Android disconnected the service. The app process can keep running. A process exit
may be older than the incident, and Android may omit callbacks when ending a process.

When the switch is on and the service remains disconnected for 15 seconds, the running bridge
posts an alert if notifications are allowed. Reconnecting or switching the service off clears it.
If the problem persists, switch DroidPod off and back on in Android Accessibility settings.
DroidPod never changes the switch itself.

On OxygenOS, if the clone chooser coincides with a disconnect, try opening the intended copy
manually and leaving it open. Check the connection before resuming screen controls. This is a
[reported workaround](https://github.com/HyunSeob/droidpod/issues/91). The trigger remains unconfirmed.

### Connection diagnostics

If a client cannot reconnect after an update, open **Settings → Network → Connection diagnostics**
on the phone before restarting anything. Leave the screen open, retry a read-only request such as
`phone_status` from the affected client, and allow a few seconds for the next local status poll.
Compare the client's attempt time with the UTC times on the phone. A dash means no observation.

- **Local control** shows the last sync with the embedded server. **RPC listening** and **Last RPC**
  describe the opposite direction, from the server to Android. Authenticated file uploads and
  downloads also count as RPC arrivals. A local port can be open while the
  two processes cannot communicate. A failed bind or a rejected local connection alone cannot tell
  you which process owns a port.
- **Listener ready** records startup on the phone. It cannot confirm that traffic reaches the phone.
  The sample shows Tailscale health, the last accepted connection, TLS successes and failures
  (including timeouts), and the latest HTTP and MCP arrivals. Counts cover one server run. If the
  control link fails, the app labels its saved sample separately. Its timestamp is the last
  successful observation, even if the counters stayed the same. Check its date and network mode.
  Tailscale shows **Online** only when the backend is running, the node is online and its key
  has not expired.
- **Last MCP request** advances even for a rejected request. Other clients can also move it.
  An existing connection can carry requests without a new handshake. If the client times out and
  none of the times change, the phone may never have seen that attempt.
- **Check Public Funnel** makes a fresh, anonymous HTTPS request to this phone's own `/health`
  endpoint, with a 15-second budget. It follows no redirects and sends no report. TCP and TLS
  times are measured from the start of the check. If a stage fails, later times stay blank.
  The check contributes to accepted connections and TLS counts. Its marked HTTP request is
  excluded from **Last HTTP**, and it never calls MCP. A success only confirms the route from this
  phone. DNS, routing and ingress can differ for another device or a cloud connector. A failure
  can also be local, for example when DNS returns a private address. Tailnet Only has no public check.

**Copy diagnostics** puts the displayed report on the clipboard, marked sensitive. Review it and
paste it only where you choose. It contains versions, Android API level, times, counts and fixed
status labels. It omits addresses, personal identifiers, credentials, request and screen contents,
and raw logs. No diagnostic server receives it. The report is unavailable to MCP, including through
DroidPod's own screen and clipboard tools.

The app keeps up to 24 recent events and the latest listener sample in private storage across
updates. Android 11 and later may also supply a previous app exit time and reason. Abrupt exits
can leave gaps, and older versions cannot supply events they never recorded. Diagnostics do not
restart the node, change network mode or reset pairing.

### Diagnosing TLS delays

Both network modes offer HTTP/2 and HTTP/1.1 keep-alive. With HTTP/2 a client can send commands
on the same connection as an open MCP event stream or Take Control screen stream. If you control
the client, use one HTTP client with a connection pool across calls. A new process per call loses the pool.

With Android debugging available, reproduce the delay and look for the next 30-second summary.
Only active intervals produce a line. Share only the numeric summary, never the full device log.

```sh
adb logcat -s DroidPod:I | grep -F '[Transport] tls_ok='
```

- `http1` and `http2` count requests. `reused` counts every request after the first on a connection,
  even if the first was in an earlier interval. All clients and routes contribute. A client can open
  a connection in advance and never send a request, so use `reused / (http1 + http2)` to estimate
  the share of requests that reused a connection when there is traffic.
- `tls_ok` counts completed handshakes, including `resumed` sessions on new connections.
  `tls_avg_ms` and `tls_max_ms` measure successful handshakes from acceptance on the phone.
  `failed` includes the `timeout` subset. Only errors reported as timeouts on the phone count toward
  `timeout`. A slow certificate lookup can end in another error even after the socket deadline.
  `failed_max_ms` measures the longest failed attempt.
- `hello_max_ms` measures time from acceptance to processing ClientHello,
  and `cert_max_ms` measures the certificate lookup. These maxima may come from different connections.

Compare these timings with the client's TLS timing. The phone cannot measure delays before it accepts
a connection. A client can time out before the phone sees an attempt at all.

## Updating

DroidPod looks for a new release on GitHub once a day. When there is one, a notification and a card on
**Home** say so, and **Settings → Updates** has a **Check now** button.

1. Tap **Update**. The first time, Android has to let DroidPod install apps: tap **Open Settings**, switch on
   **Allow from this source**, go back and tap **Update** again. On Android 11 DroidPod restarts when you
   flip that switch, and is back a few seconds later.
2. DroidPod downloads the release, checks it and installs it. Android 9 to 11 ask you to confirm; newer
   versions normally do not.
3. DroidPod restarts by itself and a notification names the new version. Paired clients, settings, the
   Tailscale sign-in and Android permissions stay; connected agents drop for about a minute.
   On Android 10 and older, tap **Enable screenshots** again: Android ends that consent whenever the app
   restarts.

An agent with control access hears about the new version too and can install it with
[`phone_update`](tools.md#updating-droidpod). Two switches under **Settings → Updates** turn off the daily
check and updates by agents.

**The first version that can do this has to be installed by hand**, over the version you have, like any
later one if you prefer: download the APK from [Releases](https://github.com/HyunSeob/droidpod/releases) and
open it. A copy you built yourself is signed with another key and cannot update itself; see
[Build from source](development.md#build-from-source).

## Tested on

DroidPod has run on devices from Samsung, Xiaomi, Motorola and OnePlus, with Android 10, 13, 15, 16 and 17.
They include vendor systems (One UI, ColorOS), custom ROMs and a 32-bit phone.

### By the project

| | |
| --- | --- |
| **Device** | POCO X3 Pro |
| **OS** | Android 17 (API 37), AOSP-based crDroid |
| **How** | Every tool and protection exercised over the public Funnel endpoint with a scripted OAuth 2.0 + MCP client; both network modes switched back and forth; webhook deliveries received and signature-checked on another tailnet device |

Updating from inside the app was also tested on emulators running Android 9, 11 and 16.

### By users

| Device | OS | DroidPod | What was reported |
| --- | --- | --- | --- |
| Galaxy S26 | Android 16, One UI 8.0 | v0.7.3 | Setup, HTTPS certificate and Public Funnel on mobile data alone ([#26](https://github.com/HyunSeob/droidpod/issues/26)) |
| Galaxy S25 series (SM-S936N) | Android 17, One UI | v0.7.18 | Tailnet Only and screen reading. A web page inside a Compose screen came back empty, since fixed in [#49](https://github.com/HyunSeob/droidpod/pull/49) ([#43](https://github.com/HyunSeob/droidpod/issues/43)) |
| Galaxy S24 Ultra | Not stated | v0.7.1 | Setup and both network modes. Pairing stopped in the client's own connector ([#14](https://github.com/HyunSeob/droidpod/issues/14)) |
| Galaxy A32 (SM-A325N) | Android 13, One UI 5 | v0.7.19 | Opening apps and links, screen reading, typing, keys, screenshots and scripts over Public Funnel ([#38](https://github.com/HyunSeob/droidpod/issues/38), [#50](https://github.com/HyunSeob/droidpod/issues/50)) |
| Galaxy Note9 (SM-N960N) | Android 10 | v0.7.17 | Screen reading, taps and typing. Submitting text did not work ([#42](https://github.com/HyunSeob/droidpod/issues/42)) |
| Galaxy M02s (SM-M025F) | Android 10, 32-bit | Own builds | Setup, Public Funnel, pairing and status ([#3](https://github.com/HyunSeob/droidpod/pull/3)); screenshots ([#22](https://github.com/HyunSeob/droidpod/pull/22)) |
| Xiaomi 2311DRK48G | Android 16 | v0.7.1 | Taps by an agent ([#10](https://github.com/HyunSeob/droidpod/issues/10)) |
| MI PAD 4 (tablet) | Android 15, custom ROM | v0.7.19 | Switching apps and screen reading over Public Funnel ([#50](https://github.com/HyunSeob/droidpod/issues/50)) |
| Redmi 9 | Android 17, LineageOS | v0.7.1 | Setup and Public Funnel. Pairing failed at first and worked later ([#21](https://github.com/HyunSeob/droidpod/issues/21)) |
| moto g (2026) | Android 16 | v0.7.1 | Status, opening apps and links, screen reading, notification access and Calculator control over Public Funnel, paired after manual registration ([#6](https://github.com/HyunSeob/droidpod/issues/6)) |
| OnePlus Ace (PJX110) | Android 16, ColorOS | Not stated | App control. WeChat and Bilibili gave an empty screen tree, so an agent needs screenshots there ([#11](https://github.com/HyunSeob/droidpod/issues/11), [#29](https://github.com/HyunSeob/droidpod/issues/29)) |

The project has not repeated these reports. Each row lists only what its reporter tried.

There are no reports for Android 12 and 14 yet, and Android 9 and 11 have only run on emulators.

Things to expect elsewhere:

- **Battery managers.** MIUI / HyperOS, One UI, ColorOS and others kill background apps far more
  aggressively than AOSP. Besides the in-app battery step you may need the vendor's own switches
  (autostart, "no restrictions", locking the app in recents). [dontkillmyapp.com](https://dontkillmyapp.com)
  lists them per manufacturer.
- **Waking the screen** from a background service works on the project's phone; some devices refuse it, in
  which case tools answer `wake_failed`.
- **Opening a lock screen that needs no PIN.** MIUI / HyperOS and others can keep apps from showing over the
  lock screen. DroidPod then swipes up instead, unless something covers the lock screen (a call, an alarm)
  or a protected app was in use when the phone locked. If neither works, the tools answer `device_locked`.
- **CPU architectures.** Use the [matching APK](#1-install-the-apk) for the Android system image.
  There is no 32-bit x86 build.
- **Older Android.** The minimum is Android 9. On Android 10 and older, screenshots work only after you tap
  **Enable screenshots** in the app. `phone_key` and reading a field's IME action need Android 13.

Reports from other devices, good or bad, are very welcome, above all for Android 9, 11, 12 and 14.

## Known limitations

- A field whose input type is `VISIBLE_PASSWORD` is masked too, which also hides a few non-secret fields
  that use it to disable autocorrect.
- Recent activity records calls that reached the MCP handler. Requests refused before that (while paused, or
  with an invalid token) are not listed.
- `last_actions`, `operation_id` results and the 60 s duplicate guard live in memory and reset when the app
  process restarts.
- Client registration is open (as dynamic registration requires). At most 50 registrations that never
  completed pairing are kept; beyond that the oldest are dropped, so a client that registered long ago
  without pairing may have to register again. Paired clients are never dropped, and only they count as
  connected.
- Webhook deliveries are not retried, and the last-delivery status line is not kept across app restarts.
- Sensitive App Guard works by package name. It does not recognize a bank's website in a browser. Apps of a
  work profile are not in the **Protected apps** list; type their package name there instead.
- Changes to the **Protected apps** list stay on the phone and, like the rest of DroidPod's data, are not
  backed up. Make them again after moving to another phone or clearing the app's storage.
