# ADR-052: Coordinate desktop sessions per API origin

## Status

Proposed; the session components are not wired into the JavaFX client. Platform
credential-store adapters, Windows coordination, idle validation, and end-to-end
verification remain outstanding. The existing desktop shell is still memory-only.

## Context and decision

ADR-020 makes the identity service the authority for access, refresh rotation,
and revocation. Desktop access tokens must travel over TLS and refresh credentials
belong in platform secure storage. The current rotation protocol rejects reuse of
a consumed predecessor and can revoke its family. Two local processes must not
independently rotate a shared credential.

Use one session coordinator per canonical HTTPS origin. A process holds an
exclusive operating-system file lock for that origin throughout its lifetime.
The lock file is never replaced or removed. A separate non-secret marker records
the session generation and whether a credential is ready or an operation is
pending. Before a rotation or replacement, persist the pending marker; after a
successful identity response, write the successor to the platform store before
committing the matching ready marker. A missing, invalid, pending, or mismatched
marker must never restore a session. An ambiguous refresh is not retried.

The new coordinator and POSIX ownership implementation are preparatory only.
The ownership implementation checks file ownership, permissions and links,
uses atomic replacement, and forces the marker and directory. It deliberately
rejects systems that cannot provide these operations; Windows ACL and durability
support must be implemented before enabling this design on Windows. Real
power-loss durability has not been established by unit tests.

The intended stores are macOS Keychain, Windows Credential Manager and Linux
Secret Service, with no plaintext fallback. Native adapters must bound or cancel
their work: [libsecret documents that synchronous calls can block indefinitely](https://gnome.pages.gitlab.gnome.org/libsecret/func.password_storev_sync.html).
Native bindings and any GraalVM reachability metadata require independent
platform verification; no native-image compatibility is claimed here.

## Consequences

Only one cooperating process may use an origin's stored session. Deleting its
coordination directory while it runs or modifying its OS store independently is
outside this protocol. Uncertain rotation or a crash during a pending operation
requires sign-in again. A failed local invalidation plus failed credential
deletion cannot prove durable logout; a failed remote revocation must be reported
separately. These tradeoffs avoid silently replaying a one-time credential or
claiming a remote session has ended without confirmation.
