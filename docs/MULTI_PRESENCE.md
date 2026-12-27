# Device names and active Messenger sessions

Msngr sends the Android device name in MSNP18's `UUX PrivateEndpointData/EpName`.
The application reads `Settings.Global`'s `device_name` on every sign-in, including
reconnections. Missing, blank, or inaccessible settings fall back to `Build.MODEL`,
then `Android` if the model is also unavailable. No Bluetooth permission is needed.
This follows [Android's own device-name lookup](https://android.googlesource.com/platform/packages/apps/Settings/+/master/src/com/android/settings/development/AdbDeviceNamePreferenceController.java).

The name belongs to the device, so switching accounts does not change it. Devices
with identical configured names can still have identical labels; their protocol
endpoint GUIDs distinguish their sessions. Names retain Unicode and are XML escaped.

Each MSNP18 sign-in (including reconnections and background restores) generates a
fresh endpoint GUID for `USR SSO S` and publishes that same GUID in `UUX MachineGuid`
before presence. This prevents MSNP18 servers (such as Escargot and CrossTalk Azul)
from interpreting a reconnect over a half-open network drop as a duplicate-endpoint
login and booting all other sessions with `OUT OTH`. Graceful local disconnects send
MSNP `OUT` before closing the socket, and legacy `msnp_endpoint.xml` preferences are
excluded from Android cloud backup and device transfer. Recent local endpoint GUIDs
are tracked per account in `noBackupFilesDir` (`msnp_session_endpoints`) so that if an
abrupt drop or process restart leaves a stale session from this device listed in `UBX`,
Msngr skips it for sibling presence checks and own-display-picture fetches, sends a
single bounded best-effort `UUN` logout for that stale GUID, and prunes it once a
non-empty account `UBX` publication drops it. Still-listed predecessors remain visible
and manually actionable in the active session list until the server confirms removal.
Best-effort background retirement shares per-endpoint revocation coordination with manual
and opt-in sign-out so they do not issue competing `UUN` requests for the same
predecessor. The opt-in **Sign me out of all other places when I sign in to Msngr**
setting always checks and confirms logout against the full server-reported session list,
and still accepts a zero-byte own-account `UBX` as a current-device-only publication
without prematurely pruning stored endpoint history.

## Messages from other sessions

While Msngr is signed in and joined to a private conversation (or group chat), text,
handwriting, nudges, voice clips, and winks sent from another session of the same account
appear in that conversation's Android history. Desktop text is shown as sent by you; your
desktop nudges say **You sent a nudge.** These messages do not add unread counts or trigger
incoming-message/nudge alerts, and your other sessions' typing indicators are ignored.
Replying from another session also marks that conversation read on Android, clearing its
unread count/badge, dismissing its active Android notifications and in-app banner, and
clearing pending nudge shakes, winks, and emotion sounds.

Msngr accepts switchboard invitations from its own account. The contact is resolved
from the switchboard's initial roster or a later join, since desktop clients can
invite the owner's devices before calling the contact. Messages received before
that join are held until the conversation can be identified. Blocked contacts
remain blocked. This is live session delivery; it does not download older desktop
history or messages sent while Msngr was disconnected.

## Session management

Msngr consumes the account's own `UBX Data` publications as complete session lists.
`EndpointData` provides endpoint GUIDs; `PrivateEndpointData` supplies device names and
presence. Publications for contacts do not enter the account's session list. The current
device remains identified even before its first server publication, and absent remote
endpoints are removed when the next account publication arrives.

When more than one session is active, the menu shows the session count and **Log out…**
opens a Material dialog. Each session has a labeled logout action; the current session
is marked **This device**. The dialog also offers **Log out other sessions** and
**Log out all sessions**. It updates while open, supports scrolling and enlarged text,
disables actions while a request is in progress, and announces errors and completion.
With one session, the existing logout confirmation remains in use.

Settings includes **Sign me out of all other places when I sign in to Msngr**, off
by default and saved separately for each account. Enabling it applies on the next
new sign-in, including background restoration and reconnection. Msngr waits for the
server's account session list, revokes every other endpoint, and keeps this connection.
Sign-in only completes after the other endpoints have confirmed logout; a failed
request closes the new connection and reports an error so it can be retried.

Individual revocation sends `UUN <trid> <email>;{<endpoint-guid>} 4 14` with the
`goawyplzthxbye` payload. Bulk actions target remote endpoints individually before
closing the current connection when requested. A successful request requires both a
server acknowledgement and the endpoint disappearing from the live session list.
If a remote request fails, the dialog reports the error and keeps the current session.
These formats follow the original [MSNPSharp owner implementation](https://github.com/RayTF/MSNPSharp/blob/master/MSNPSharp/Owner.cs).

### Escargot and invisible sessions

When every session appears offline (`HDN`), Escargot rejects remote sign-out with
MSNP error `217` (principal not online). This also affects native Windows Live Messenger
2009. It is a service restriction: Escargot's
[`UUN` handler](https://gitlab.com/escargot-chat/server/-/blob/master/front/msn/msnp_ns.py)
checks the account's aggregate offline status before routing the notification to an endpoint.

Change one session to **Online**, then retry remote sign-out. The target session can
remain invisible. Msngr explains this workaround when the server returns `217`; it
keeps the sessions listed and leaves the chosen presence under the user's control.

Incoming same-account `UBN` type 4 (`goawyplzthxbye`, including the `-nomorempop`
variant) and type 8 (`gtfo`) end this session. The server routes targeted notifications
only to the named endpoint. Other accounts and the client's own broadcast echoes
cannot revoke this session. Server `OUT` commands are terminal except `OUT SSD`,
which indicates maintenance and permits reconnection.

Remote sign-out closes notification and switchboard connections, cancels automatic
reconnection, clears the active local session, stops the background service, and returns
authenticated screens to login with an explanation. It disables automatic sign-in and
saves an account-scoped revocation marker so queued notification work cannot recreate
the session after a process restart. Explicit successful sign-in clears that marker;
remembered credentials and conversation history are retained.

## Testing

MsnpSessionsTest, DeviceEndpointNameTest, and LiveMsnp18ClientContractTest cover endpoint names,
session publications, and logout handling with in-memory transports. SessionsDialogInstrumentedTest
and SessionSettingsInstrumentedTest exercise the Android UI with synthetic device names.

A live Escargot check on October 24, 2026 used native WLM 2009 on Windows and Msngr's
real MSNP18 client on the Android emulator. With both sessions invisible, Msngr received
`217` and the native client's remote sign-out delivered no notification. After Android
changed to Online, the native client's type-4 notification reached Android and emitted
`SignedOut`. In the reverse direction, Android signed in as Online successfully
logged out the invisible WLM endpoint: the server acknowledged `UUN OK`, the desktop
returned to sign-in, and the session count fell from two to one.
The contract tests cover the `217` explanation, retained sessions and
presence, and a successful retry after explicitly changing presence.

LiveMsnp18ClientContractTest also covers desktop replies, desktop-created switchboards
with initial or delayed contact joins, saved history, formatting, unread counts,
incoming alerts, and blocked contacts.

## Listening status (`<CurrentMedia>`) across sessions

MSNP18 publishes `<CurrentMedia>` inside account-level `UUX Data` / `UBX Data` payloads alongside
`<PSM>`. Server implementations such as Escargot store media at the account level and do not
reliably distinguish which endpoint originally sent the active track when two clients are signed in.

To coordinate multiple clients safely without losing another device's listening status:

- **Latest playback event wins:** `NowPlayingController` tracks each Android media session's state
  and track identity. Only a fresh playback start, track change, or resume from an inactive state
  replaces an active track from another client. Duplicate metadata callbacks, buffering transitions
  (`Transitioning`), reconnections, and personal message or display picture `UUX` updates preserve
  the latest observed account media.
- **Non-destructive clearing and settings changes:** Pausing local playback, losing notification
  access, or disabling **Show what I'm listening to** clears `<CurrentMedia>` only when this device
  is the unambiguous owner of the current track. Changing the per-app source filter updates the
  local preview immediately and only republishes or clears when this device owns the account status.
- **Upgrade setup pause:** Accounts that already had sharing enabled before per-app filtering was
  added pause local `<CurrentMedia>` publication and clearing (including during background sign-in
  and reconnection) until the user confirms **All apps**, saves **Selected apps only** (including
  an explicit empty selection), or chooses **Turn off sharing**.
- **Known limit with identical tracks:** Because `<CurrentMedia>` carries no reliable client
  provenance, if another signed-in device publishes the same track that this device already
  published (or already owns it when this device starts the same track), Msngr treats ownership as
  ambiguous and avoids a destructive clear on pause or disable. This can leave that shared title
  visible until another client clears or replaces it.

`NowPlayingMonitorTest`, `LiveMsnp18ClientContractTest`, and `NowPlayingUiInstrumentedTest`
verify per-app filtering, upgrade setup gating, incoming `UBX` preservation across `PSM`/picture
updates, and the multi-client playback sequence using in-memory transports and synthetic media
sessions.
