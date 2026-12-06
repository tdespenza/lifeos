# ADR-052: Coordinate desktop sessions per API origin

## Status

Implemented in the JavaFX JVM application for the supported email/password flow,
including registration followed by sign-in. See the verification section for
platform evidence.

## Context and decision

ADR-020 makes Identity the authority for access tokens, refresh rotation, and
revocation. A consumed refresh token may invalidate its token family if replayed.
Desktop requests use a canonical HTTPS origin with the JVM's certificate and
hostname validation, no redirects, and no cookie store. The access token stays
in memory. The only saved credential is one versioned record containing the
refresh token, session ID, and random record generation.

Use JNA 5.18.1 to reach each platform vault. macOS uses a generic password in
the default Keychain through Security.framework. Windows uses a local-machine
generic credential in the current user's Credential Manager. Linux uses
libsecret and the default persistent collection of the user's Secret Service.
Linux calls run off the JavaFX thread with a GCancellable deadline. If the OS
store is locked, unavailable, or invalid, the workspace stays hidden. There is
no file-based credential store.

Each process acquires an exclusive OS lock on an origin-keyed file under
`~/.lifeos-desktop` before it accesses local credentials or Identity. The
persistent lock file is separate from the marker and stays in place across
processes. The marker contains only the format version, origin digest, phase,
and generation. It permits refresh only when ready and paired with the
corresponding vault record. Markers are written through a forced temporary file and replaced
atomically. On POSIX the containing directory is forced. On Windows the
coordination directory must be private and on fixed NTFS. Replacement uses
`MoveFileExW` with write-through and no copy fallback.

Before login or refresh can change server or vault state, store a pending
marker. Before logout can change that state, persist a marker that blocks
refresh. Login and refresh make the replacement resumable only after the vault
write and matching ready marker. Ambiguous refresh outcomes require a
fresh sign-in. The client sends a new idempotency key for each attempted
rotation and prevents retransmission of a POST body. It checks generation and
ready state around protected requests and refreshes when a user request needs
a new access token. While the workspace is visible, the client polls the
authenticated session list about every 30 seconds using the current bearer.
Idle polls consume no refresh rotations.

A rejected bearer hides the workspace and clears the saved session. A
temporary read-only validation failure also hides it but leaves the ready
credential available for retry. Access-token expiry hides the workspace and
offers the same retry. Retry revalidates an unexpired bearer or asks Identity
to rotate an expired one. Identity decides whether the saved session still
permits a refresh. A rejected or uncertain rotation requires sign-in again.

Authentication POSTs use HTTP 100 Continue, which adds an acknowledgement
before the JDK publishes the credential body. If the transport fails before
publication, the client atomically disables publication and restores the
previous ready marker. The gateway's rate-limit problems also establish that
the request was never forwarded to Identity, even after HTTP 100 Continue.
Definitive password login rejections (HTTP 400, 401, 409, or 429) restore the
previous marker. A failed account-creation step also restores it because the
client has yet to send the password login that could replace the session.
Once a refresh body may have reached Identity, an uncertain result leaves
the marker pending and requires sign-in. A vault that cannot be read at
startup leaves a ready record eligible for retry after access is restored.
Vault failures while the workspace is visible hide protected content and
invalidate the session locally.
Before looking for a record, the macOS adapter checks that the configured
Keychain is unlocked, readable and writable. This distinguishes an empty
locked Keychain from a vault ready to save a new sign-in.

Logout immediately hides the workspace and fences running callbacks. The
coordinator serializes durable invalidation, remote revocation, and vault
cleanup with other session operations. If a refresh returns during logout,
the coordinator revokes with the successor bearer and reports Identity's
result. Recovery also offers local sign-out when the workspace is hidden.
The client uses a bearer when one is available, without rotating just to sign
out. If remote revocation cannot be confirmed, the UI reports it separately
from local sign-out. It displays the session ID as a copyable reference when
available, so the account holder can target that exact session through the
[remote logout recovery procedure](../clients.md#remote-logout-recovery).
The reference grants no authorization and the application does not write it
to ordinary files or logs.
When the vault cannot be read during sign-out and no reference is in memory,
a durable reference-only marker keeps the matching record in the vault and
blocks refresh, sign-in, and account creation across restarts. After unlocking,
the user can display the exact reference. Copying it successfully or explicitly
discarding it clears the reference-only marker and attempts to delete the
record before exposing sign-in. Neither action contacts Identity.

## Consequences

One cooperating process per origin removes competition over rotation at the
cost of denying a second workspace for that origin. Separate origins have
separate locks and credentials. Deleting the coordination directory while an
instance is running or independently editing vault records falls outside the
coordination protocol. Simultaneous failure of marker invalidation and vault
deletion can leave saved local state uncertain. The client hides data and
reports the failure even if it cannot confirm local cleanup.

Each request incurs constant local state checks and at most one refresh before
dispatch. The session work runs serially off the UI thread and the Identity
transport bounds response size and network wait. Session messages report
recoverable steps without including tokens or server response payloads.

## Verification and packaging

The opt-in macOS journey launches the normal desktop startup, credential-store
selector, and JDK HTTPS transport. A test-only native shim redirects TCP connect
calls to a private Unix socket and default Keychain lookup to a disposable
Keychain. The JDK performs the TLS handshake and checks certificate trust and
hostname identity. The journey checks for session material in ordinary profile
files and exercises restart, expiry, temporary validation failure, revocation,
and logout with a populated workspace. The separate ownership test covers
second-instance contention. Windows and Linux vaults, Windows coordination,
and sudden power-loss durability remain unverified.
JNA's platform dispatch library, JNI, native interfaces, structure reflection,
and dynamic proxies need per-platform GraalVM reachability verification and
metadata as part of Story 15.4 packaging.
