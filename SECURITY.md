# Security policy

## Current security posture

Hermes Mesh is an active prototype. **Do not expose the Phone Hub to an untrusted network or treat a connected node as trusted merely because it can reach the Tailscale network.** The hub now binds only to a detected Tailscale IPv4 address and refuses to start if one is unavailable. HTTP responses also set no-sniff, no-framing, no-referrer, same-origin resource and restrictive content-security headers. These are defense-in-depth only, not client authentication. This is network-interface restriction, not per-device application authentication: every peer allowed by the tailnet network policy can still reach the unauthenticated protocol.

The following findings were confirmed by static source inspection on 2026-12-03. This is not a penetration test or a runtime audit.

| Severity | Finding | Current evidence | Required remediation |
|---|---|---|---|
| High | Phone Hub accepts any peer that can reach its Tailscale interface | `PhoneHubServer.kt`: both listeners now bind only to the detected Tailscale IPv4 address; no per-device handshake or packet authentication exists | Add authenticated device enrollment, per-device keys, challenge/response, signed packets and authorization before accepting any packet |
| High | Phone Hub HTTP endpoints expose message history and installer assets to any peer allowed onto the tailnet | `/api/messages`, `/install.sh`, `/install.ps1` and `/bridge.py` remain without application-level caller authentication; the landing page now recommends downloading and inspecting installers rather than piping them directly to a shell | Require authenticated, authorized clients; replace shared tailnet reachability with device-scoped enrollment and signed downloads |
| High | Model-generated actions execute through app orchestration | Side-effecting Jarvis actions are now blocked unless an explicit approval workflow is added; read/discovery actions remain available | Implement an operator approval inbox and policy gateway; do not weaken the current fail-closed guard |
| High | Cleartext HTTP/WebSocket transport is enabled | `AndroidManifest.xml` sets `usesCleartextTraffic="true"`; the hub advertises `http://` and `ws://` endpoints | Move to authenticated TLS/WSS or a carefully scoped secure transport. Do not simply disable cleartext until all clients and endpoints have migrated |
| Medium | Legacy Tailnet API keys may have existed in plaintext DataStore | New writes are AES-GCM encrypted using a non-exportable Android Keystore key; a one-time migration encrypts legacy values; the DataStore file is excluded from cloud backup and device transfer | Verify migration on physical devices and define recovery behavior when the app is restored without its Keystore key |
| Medium | Legacy or cloud-synced automation rules may contain unsupported trigger/action pairs | A shared policy validates ViewModel and cloud writes; Firestore rules reject enabling unsupported trigger/action types. Existing legacy rules can remain disabled but cannot be re-enabled | Keep rule schema and evaluator capabilities in sync; add migration UI for obsolete definitions |
| Medium | Duplicate/replayed events are not consistently rejected before side effects | Non-empty packet IDs are now recorded in Room and rejected for 30 days, including across app restarts. Packets without IDs are not covered; sender identity remains unauthenticated; a crash after recording but before processing can lose an event | Authenticate origin device IDs, sign packets, add monotonic sequence numbers and acknowledgements, and replace tombstones with a recoverable event journal that tracks pending/applied state |
| Low | Generic VPN state previously appeared as Tailscale connectivity | The link-state field now requires a Tailscale IPv4/IPv6 address or a Tailscale MagicDNS domain; generic VPN presence alone no longer reports Tailscale online | Add explicit separate UI fields for generic VPN, Tailscale, peer reachability and authenticated bridge state |
| Low | Firestore parent deletion may leave message subcollections | Thread deletion now drains all message documents in repeated 200-document batches before deleting the parent | Add tests for large collections and partial failure/resume behavior |

## Immediate operating rules

Until the protocol is hardened:

1. Keep the Phone Hub on Tailscale. It now refuses to start without a Tailscale IPv4 address and binds both listeners to that address. Do not port-forward its HTTP or WebSocket ports.
2. Do not assume Tailscale reachability is application authorization. Tailnet membership is a network boundary, not a Hermes device identity.
3. Treat all tailnet peers as potentially untrusted until per-device authentication exists. Inspect installer scripts before running them; both the hub landing page and in-app bootstrap commands download scripts without executing them. Never pipe a remote installer directly into a shell.
4. Remote patch blocks are now treated as proposals and never applied automatically. Jarvis side-effect actions are blocked until an explicit operator approval workflow exists.
5. Treat presence names and device labels as display metadata, never as identity.
6. Tailnet API keys are now encrypted at rest with an Android Keystore key and excluded from backup. Rotate any credentials previously exposed in logs, backups, or shared files.

## Target device identity and authorization model

Each installation should have a persistent device identity generated locally. Private key material must remain on that device and be protected by the platform keystore where available.

Enrollment should be explicit:

1. An operator creates a short-lived, single-use enrollment challenge.
2. The joining device proves possession of its private key and receives a stable device ID.
3. The coordinator records the public key, human-readable label, capabilities and permission profile.
4. Every connection authenticates the device; every state-changing packet is integrity-protected and bound to its sender, destination, event ID and sequence number.
5. Revocation invalidates the device immediately and is checked before each privileged action.

Recommended permission levels:

- **Observe:** read permitted status and telemetry.
- **Propose:** submit messages, plans, patches and task results for review.
- **Execute:** perform explicitly granted actions within a narrow capability scope.
- **Admin:** enroll/revoke devices and change security policy. Keep this limited to the operator.

A device's nickname is not a permission. Permissions must attach to its cryptographic identity.

## Action safety model

All model-produced or remotely supplied actions should pass through one policy gateway. The model may suggest an action; it must not grant itself authority.

| Risk class | Examples | Default |
|---|---|---|
| Read-only | Status, capability lookup, local telemetry | Allow within data scope |
| Reversible local | Draft a message, create a proposed UI patch | Allow as proposal |
| External side effect | Send a message, relay to another agent, create an automation rule | Require configured permission; approval by default |
| High impact | Broadcast, modify security settings, delete data, execute shell/installer commands | Explicit operator approval every time |

Record the requesting device, action, policy decision, approval, execution result and event ID in an audit log.

## Reporting a vulnerability

Do not publish exploitable details in a public issue. Contact the repository owner privately through a trusted channel and include the affected version/commit, impact, reproduction conditions and any suggested mitigation.
