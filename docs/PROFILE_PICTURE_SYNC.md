# Display pictures across Messenger sessions

MSNP18 has three related mechanisms:

* `CHG` advertises this endpoint's MSNObject; contacts receive it through `NLN`/`ILN`.
  `0` explicitly means no picture. Missing or malformed metadata is not a removal.
* `UUX`/`UBX` publish personal messages and endpoint data. Endpoint GUIDs distinguish
  places signed in to the same account. P2Pv2 also uses those GUIDs in `P2P-Src`,
  `P2P-Dest`, and MSNSLP addresses. Picture bytes travel separately over P2P and
  are checked against the advertised MSNObject size and hash.
* The authenticated roaming storage service retains a profile and picture between
  sign-ins. A successful presence announcement does not prove a storage write succeeded.

Windows Live Messenger's **Use the same display picture and personal message wherever
I sign in** enables roaming identity (`MSN.IM.RoamLiveProperties`). It saves/loads the
picture and **personal message**, rather than forcing every endpoint's Online, Busy,
Away, or invisible state to match. **Show my display picture and allow others to see
it** is a separate visibility setting. Selecting **(None)** advertises an explicit
removal; hiding a picture or a failed image download is not proof that a roaming file
was deleted.

These distinctions are visible in the original implementations of
[picture publication](https://github.com/RayTF/MSNPSharp/blob/master/MSNPSharp/Owner.cs),
[roaming storage](https://github.com/RayTF/MSNPSharp/blob/master/MSNPSharp/Services/StorageService.cs),
and [roaming preferences](https://github.com/RayTF/MSNPSharp/blob/master/MSNPSharp/Services/ContactService.cs).

## Msngr behavior

Msngr fetches its own picture at sign-in and foreground entry, listens for account
publications and address-book invalidations, and checks every 30 seconds while in the
foreground. Background events retain unresolved choices for the foreground UI.
The existing incoming/local/ask policy applies equally to replacement and removal.
Dismissal suppresses repeated prompts for the same pair until a later foreground entry.

If storage is unavailable, Msngr can fetch the original from another endpoint of its
own account. Only a valid announcement from a known other endpoint can establish a
picture or removal. This uses the same P2P transport as contact pictures; it does not
add a self-contact or turn echoed messages/nudges into incoming chat events. A saved
local picture also remains available to P2P peers during a storage outage.

Transfers honor the destination endpoint and route replies to the requesting peer.
Another place can request a picture through either its own switchboard or one shared
with a contact. The original image bytes and GIF animation are preserved.

Explicit edits, comparison downloads, conflict choices, and durable snapshot writes
are serialized. A delayed download cannot replace a newer saved edit. Choices are
rechecked before applying so an old dialog cannot silently adopt a superseded picture.
Picture updates retain personal messages received from another place when republishing
`UUX`, and the account's local personal-message preference follows those publications.

Before a storage mutation Msngr refreshes the owner's CID/profile/photo identifiers.
It verifies a removal before discarding the saved original. Incomplete photo metadata
and failed downloads leave the picture state unknown. When the profile service is
unavailable, Msngr can still announce and serve an explicit edit for the current
session. It tells the user that it could not save a roaming copy for future sign-ins.
If an upload is rejected or a removal cannot be confirmed, Msngr keeps the saved
original and reports an error.

## Service behavior and live verification

On December 13, 2026, both CrossTalk and Escargot accepted `DeleteRelationships`
but continued returning the old picture. The [CrossTalk Azul storage handler](https://git.ugnet.xyz/CrossTalk/azul/src/commit/b89e1932bbbc222b00f066c93efd18c5d987ebc2/front/msn/http/schematizedstore.py)
returns a response without deleting the relationship. Escargot also advertised a
legacy HTTP contact-card URL on another host. Msngr keeps the storage endpoint
that supplied the profile ID. If discovery is needed, it accepts HTTPS storage
URLs or HTTP URLs from the same origin as the final configuration response
after redirects, for both GET and SOAP requests.

Msngr first requests deletion and checks `GetProfile` up to three times. If the same
photo is still attached with unchanged resource IDs and bytes, Msngr uses
`UpdateDocument` to replace it with a transparent 96×96 PNG. The same checks
apply to custom servers. Msngr tracks picture announcements from before its first
profile read, stops the fallback if another endpoint announces a replacement,
and verifies the result before advertising `CHG` with `0`.
Without a server-side conditional write, an unannounced edit between the final
read and the write can still be overwritten.

Only the exact marker bytes count as a cleared tile on sign-in, refresh and
contact tile downloads. Accepting a cleared contact tile cancels the old download,
discards the old announcement and invalidates older storage polls for that contact.
New announcements and later polls can still supply a picture.
Other clients may show a blank tile. This changes the active picture and cannot
guarantee deletion of historical files held by the provider.

Live checks used the MSNP18 client with a separate test account on each service.
Both services returned the exact marker. Msngr advertised no picture after clearing
and again at the next sign-in. Repeating the clear succeeded on both accounts.
The original full-size images were restored and checked byte for byte. Display names
and personal messages were unchanged.

Escargot's [presence generator](https://gitlab.com/escargot-chat/server/-/blob/master/front/msn/misc.py)
can advertise the first signed-in session's picture. A later endpoint's new upload may
therefore be masked by the older object's metadata. Msngr ignores an unchanged earlier
publication after its own successful upload until a new remote picture is announced.
It cannot make another client adopt a picture that the service has not advertised.

Services whose roaming storage re-encodes or flattens `UserTileStatic` uploads (such as
CrossTalk) return different image bytes—and flatten animated GIFs to a static frame—when
read back from `GetProfile`. After uploading, Msngr reads back the stored `UserTileStatic`
image, verifies it matches the uploaded picture (exact bytes or visual/first-frame match),
and persists the confirmed server SHA-256 alongside the saved original in
`OwnDisplayPictureStore` (leaving the hash unconfirmed if retries only observe an unrelated
or stale image). Subsequent polls and sign-in restores that fetch bytes matching that
server hash keep and advertise the local original (preserving full quality and GIF
animation) without raising a conflict or re-uploading, while genuine remote changes or
removals still reconcile normally.

Escargot's storage handler (`front/msn/http/other.py`) stores uploads as `{uuid}.{mime}`
without deleting earlier extensions and resolves `GetProfile` and `/storage/usertile`
readbacks from the first directory entry (typically `.png`, especially after a removal
writes the clear marker as `.png`). When a non-PNG upload (JPEG or GIF) cannot be
confirmed on readback—because storage either fails to return the non-PNG tile or keeps
serving the unchanged prior `.png` / clear marker without an intervening remote change—Msngr
uploads a PNG fallback copy within WLM's size and pixel limits, confirms its SHA-256 on
readback, and records that confirmed server hash alongside the original JPEG or animated GIF
in `OwnDisplayPictureStore`. The original bytes remain local, advertised via `CHG`, and
served over P2P, preventing conflict loops on subsequent refreshes and sign-ins.

When signing in as a secondary client on services whose roaming storage flattens animated
GIFs into static PNGs (such as CrossTalk):
- If `OwnDisplayPictureStore` already holds a saved original whose bytes, `synced_server` hash,
  or visual first frame match the fetched storage tile, Msngr advertises the saved original in
  the initial `CHG` rather than broadcasting storage's flattened static PNG over the account.
- Otherwise, when another active session may be advertising the full animated original over P2P,
  Msngr omits the MSNObject from its initial `CHG`, waits briefly for `UBX`/`NLN` session
  discovery, and inspects all announced remote endpoints (prioritizing online endpoints and
  fast-failing past `603 Decline` responses via P2P) before advertising the resolved picture.
- Echoes of Msngr's own advertised MSNObject are ignored, and adopting a sibling endpoint's
  animated GIF whose flattened static copy matches roaming storage persists `synced_server`
  so later storage polls after the sibling logs out do not raise a static-picture conflict.

On October 24, 2026, native WLM 2009 and the Android emulator were checked with the
same account. Roaming `GetProfile` returned HTTP 404 despite successful Messenger
authentication. With that real failure present, Android fetched the desktop's
25,050-byte picture over P2P, fetched its 28,689-byte replacement, and detected the
desktop's **(None)** selection. The storage failure was not interpreted as a removal.
The opt-in device test then opened the actual MainActivity comparison dialog for that
native removal and successfully adopted it without a storage upload.
No private picture, credential, raw trace, or account identity is bundled with tests.

Unit tests cover owner CID handles, incomplete/empty storage profiles, storage outages
and no-op removals, replaced resource IDs, same-account transfers, endpoint isolation,
and personal-message retention. Device tests exercise foreground polling, background
invalidations, stale downloads, refreshed choices, explicit local edits, launch/resume,
and the actual comparison UI.

`MultiPresencePictureLiveInstrumentedTest` is opt-in with
`-e multiPresencePictureInterop true`. It requires an encrypted saved real account and
a same-account desktop advertising **(None)**. It checks the real MainActivity prompt
and adopts the removal without uploading a picture, then restores the local baseline
and policy. It never captures private screenshots or prints credentials.
