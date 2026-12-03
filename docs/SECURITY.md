# Hermes Mesh security model

## Security boundary

Tailscale provides network reachability and an encrypted tailnet path. Binding a listener to a Tailscale address reduces exposure, but it does not authenticate the application-level device or authorize an operation. A connected tailnet peer is not automatically a trusted Hermes Mesh node.

The current Android Phone Hub transport is still a prototype: its HTTP history/installer routes and WebSocket accept unauthenticated clients, and the client uses plain HTTP and `ws://`. Do not expose these ports outside a trusted development environment. Do not treat a nickname, hostname, IP address, presence packet or successful TCP probe as identity.

## Authority and roles

- **P920:** sole primary coordinator, enrollment authority and durable registry owner.
- **Android phone:** mobile control surface and optional hub; not a root of trust.
- **Worker nodes:** independently operated devices with only explicitly granted scopes.
- **Cloud services:** optional synchronization; never the authority for local node identity or task execution.

Permission scopes are cumulative only when explicitly granted:

| Scope | Meaning |
|---|---|
| Observe | Read approved node status and shared data |
| Propose | Submit messages, task proposals and requested changes |
| Execute | Perform specifically allowed, policy-checked task actions |
| Admin | Manage enrollment, permissions, coordinator configuration and revocation |

New devices default to Observe. Model output and remote messages are proposals, not authorization. High-impact actions require explicit operator approval. Until the approval gateway exists, those side effects remain blocked.

## Device identity and enrollment protocol

The accepted protocol direction is recorded in [ADR-005](DECISIONS.md#adr-005-p920-owned-device-enrollment-and-cryptographic-identity).

1. A node generates a stable random device ID and a P-256 signing key locally. Its private key remains non-exportable in Android Keystore or an equivalent OS-protected store.
2. The operator starts pairing from the P920. The P920 issues a high-entropy, short-lived, single-use pairing secret and displays it for out-of-band transfer.
3. The new node submits its device ID and public key over authenticated TLS, proving possession of the private key. Pairing is rate-limited and expires. The P920 operator confirms the device and assigns scopes.
4. The P920 stores the public key, device ID, certificate/fingerprint, scopes, enrollment timestamp, protocol version and revocation state in a durable registry.
5. Each later connection validates the server identity and performs a fresh challenge-response. The server supplies a cryptographically random nonce; the client signs a domain-separated transcript binding protocol version, server ID, device ID, nonce, connection purpose and expiry. The nonce is single-use.
6. The authenticated connection identity, not packet-supplied sender/name fields, becomes the sender identity for authorization and audit.

Pairing secrets, private keys and bearer credentials must never appear in URLs, installer scripts, source control, analytics or logs. There is no default password, shared fleet-wide token or automatic trust based on network location.

## Transport requirements

- Use HTTPS and WSS with TLS 1.2 or newer.
- Validate server identity against trust material obtained during operator-approved enrollment. Never install a trust-all certificate manager.
- Authenticate the device before exposing history, installer/bootstrap data or accepting a WebSocket packet.
- Apply the same identity and authorization policy to HTTP and WebSocket routes.
- Reject unknown protocol versions, unknown devices, invalid proofs, revoked keys, expired/reused nonces, missing scopes and downgrade attempts.
- Do not silently fall back to HTTP or `ws://`. Temporary legacy compatibility must be explicit, isolated, visibly unsafe and time-limited.
- Rotate server certificates and device credentials through an authenticated, auditable process.

## Event integrity and replay protection

A protocol-v2 event envelope should include:
- schema version and event type
- globally unique event ID
- authenticated origin device ID
- per-origin monotonic sequence number
- creation time (for diagnostics and expiry, not as the replay defense)
- optional task/thread/correlation IDs
- declared data classification and payload
- signature or authenticated-session integrity metadata

Persist accepted event IDs and per-device sequence state before applying side effects. Reject duplicates, stale sequence numbers, invalid signatures and events from revoked devices. Durable acceptance and side-effect execution need an idempotent transaction/outbox design so a process crash cannot turn a retry into a second action.

## Revocation and recovery

Revocation is a durable P920 registry change. It must prevent new sessions and terminate or invalidate existing sessions. Every authorization decision checks current device state and scope, not a stale cached nickname or enrollment claim. Revocation events are appended to the audit trail.

P920 recovery must restore the enrollment authority key and registry from protected backups, or require an explicit operator-led re-enrollment of the fleet. There is no automatic trust reset. Backups containing authority keys require encryption, access control and a tested recovery procedure.

## Current implementation status

Implemented protections:
- Phone Hub binds only to a detected Tailscale IPv4 address and fails closed without it.
- Defensive HTTP response headers are set.
- Tailnet API credentials are encrypted with AES-GCM and an Android Keystore key; the Tailnet DataStore is excluded from backup/device transfer.
- Remote patch application and model-generated side effects remain fail-closed pending approval.
- Duplicate event IDs are persisted in Room for 30 days, but this is not cryptographic sender authentication or complete replay protection.

Not yet implemented:
- P920 enrollment authority and durable device registry
- device key generation, proof-of-possession handshake and server identity validation
- per-device scopes and revocation enforcement
- authenticated HTTPS/WSS and authenticated history/bootstrap endpoints
- signed event envelopes and durable per-device sequence/replay checks
- approval inbox, policy gateway and append-only security audit UI

Until these items are implemented and tested, the Phone Hub transport must be treated as an unauthenticated prototype even when it is reachable only over Tailscale.

## Security test requirements

At minimum, automated and device tests must cover:
- unknown device, invalid signature, wrong server identity and revoked device
- nickname/hostname spoofing and cross-device identity substitution
- expired, reused and concurrently replayed challenge nonces
- missing permission scope and privilege escalation
- HTTP history/bootstrap access without authentication
- WebSocket packet before authentication and downgrade attempts
- duplicate event after restart and sequence rollback
- certificate rotation, device key rotation and P920 recovery
- TLS reconnect and network changes across Android, Linux and Windows
- absence of credentials/private keys in logs, backups and diagnostic exports
