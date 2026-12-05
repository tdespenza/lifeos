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
and generation. It is usable only when ready and paired with the corresponding
vault record. Markers are written through a forced temporary file and replaced
atomically. On POSIX the containing directory is forced. On Windows the
coordination directory must be private and on fixed NTFS. Replacement uses
`MoveFileExW` with write-through and no copy fallback.

Before login, refresh, or logout can change server or vault state, store a
pending marker. Login and refresh make the replacement resumable only after the
vault write and matching ready marker. Ambiguous refresh outcomes require a
fresh sign-in. The client sends a new idempotency key for each attempted
rotation and prevents retransmission of a POST body. It checks generation and
ready state around protected requests, refreshes before the access deadline,
and polls the authenticated Identity session list approximately every 30
seconds while the workspace is active. A failed poll hides the workspace and
invalidates the saved session.

Logout immediately hides the workspace and fences running callbacks. The
coordinator serializes durable invalidation, remote revocation, and vault
cleanup with other session operations. The UI reports a revocation failure
separately and directs the user to revoke the device from an authorized client.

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

The opt-in macOS journey passed on Java 25 using real JavaFX processes and a
disposable Keychain. It exercised restart after a process crash, second-instance
contention, idle revocation, and logout recovery. The injected HTTPS exchange
uses a private Unix socket and validates trust and hostnames. Request contract
tests cover the shared request construction. The production JDK network
exchange, Windows and Linux vaults, Windows coordination, and sudden power-loss
durability remain unverified by this fixture.
JNA's platform dispatch library, JNI, native interfaces, structure reflection,
and dynamic proxies need per-platform GraalVM reachability verification and
metadata as part of Story 15.4 packaging.
