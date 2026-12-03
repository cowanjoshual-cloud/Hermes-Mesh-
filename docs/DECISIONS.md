# Architecture decision records

These decisions capture the current operator direction. They are constraints for implementation, not claims that the corresponding runtime features already exist.

## ADR-001: P920 is the primary coordinator

**Status:** Accepted

The Lenovo ThinkStation P920 is the primary Hermes Mesh coordinator. It owns the durable node registry, task planning, delegation, operational history and project-level coordination.

Other computers operate as independent worker nodes. They retain local autonomy and local state, but they do not silently elect themselves coordinator when the P920 is unreachable.

The Android phone is a mobile control surface and may provide an opportunistic Phone Hub, but it is not the source of truth for mesh state.

**Consequences**
- Coordinator authority must be represented explicitly in authenticated device identity and policy, never inferred from a hostname, nickname or IP address.
- Worker nodes must queue or pause work safely when the coordinator is unavailable. They must not create conflicting coordinator state.
- Coordinator recovery and backup are required. A future failover mechanism needs an explicit operator-approved leader lease and fencing protocol; automatic multi-master behavior is out of scope.
- The P920 must be able to operate the mesh locally without requiring the phone or a cloud service to remain online.

## ADR-002: Cloud services are synchronization infrastructure, not mesh authority

**Status:** Accepted

Firebase and other cloud services may synchronize explicitly shared data and support remote connectivity, but they must not become the sole authority for local node operation or task execution.

**Consequences**
- Core coordination state must have a durable local representation on the P920.
- Cloud unavailability must not erase local task state or prevent local node-to-node work.
- Synchronization must define conflict handling, replay protection and provenance before it is trusted for privileged state.
- Private agent memory and local files are not shared by default.

## ADR-003: Human approval is the authority boundary for privileged actions

**Status:** Accepted

A model-generated plan, remote chat message, discovered node or capability advertisement is a proposal, not authorization.

**Consequences**
- Privileged actions must pass through a policy gateway bound to authenticated device identity and scoped permissions.
- High-impact actions require explicit operator approval.
- Until the approval system exists, side-effecting model actions remain blocked. Do not remove the existing fail-closed guard to make a demo appear functional.
- Approval decisions and execution results must be auditable.

## ADR-004: Evolve the existing Android application

**Status:** Accepted

Preserve the current Android/Compose application and its working local persistence and transport abstractions. Extend it incrementally rather than replacing it with a rewrite.

**Consequences**
- New protocol and coordinator services should be introduced behind versioned interfaces.
- Existing clients must reject unknown privileged message types safely.
- Protocol migrations require compatibility tests across old and new node versions.


## ADR-005: P920-owned device enrollment and cryptographic identity

**Status:** Accepted as the protocol direction; implementation pending.

The P920 is the sole enrollment authority and coordinator for the mesh. The Android Phone Hub is a mobile control surface and optional transport endpoint, not a root of trust. A worker may not enroll another worker or grant itself permissions. Loss of the P920 enrollment key requires an explicit operator-led recovery procedure; there is no automatic trust reset or multi-master enrollment.

Every node receives a stable random device ID and a locally generated P-256 signing key. Private keys remain non-exportable in Android Keystore or an equivalent OS-protected key store on desktop nodes. A node's display name, hostname, IP address, Tailscale identity and model name are metadata, never identity.

Enrollment is an operator-approved, short-lived, single-use pairing flow initiated by the P920. The pairing secret is conveyed out of band, expires quickly, is rate-limited, and can enroll only the device presenting the matching public-key proof. The P920 records the public key, certificate/fingerprint, permission scopes, enrollment time and revocation state. Pairing secrets are never placed in URLs, installer scripts, source control or logs.

Every connection uses authenticated TLS (WSS/HTTPS). The client verifies the server identity against trust material obtained during enrollment. The server verifies device proof of possession using a fresh random challenge signed by the enrolled device key. The signed transcript binds protocol version, server ID, device ID, nonce, connection purpose and expiry. Nonces are single-use. A valid network path or Tailscale address is not authentication.

The P920 registry grants explicit least-privilege scopes: Observe, Propose, Execute and Admin. New devices default to Observe. Privileged operations require policy evaluation; high-impact operations continue to require operator approval. Revocation is an immediate registry state change that invalidates future handshakes and active sessions. Revocation records are durable and auditable.

Protocol v2 is fail-closed. Unknown versions, unknown devices, invalid signatures, expired/reused challenges, revoked identities, missing scopes and downgrade attempts are rejected. No silent fallback to unauthenticated HTTP or WebSocket is permitted. Legacy clients must be migrated before the insecure listener is removed from normal operation; any temporary compatibility mode must be explicitly enabled, isolated, time-limited and visibly marked unsafe.

**Consequences**
- Implement enrollment registry and recovery before enabling authenticated transport by default.
- Keep discovery separate from trust: discovery may suggest a candidate but cannot enroll it.
- Bind each packet to authenticated device identity; never trust sender/name fields supplied in packet JSON.
- Use per-device monotonic sequence numbers and unique event IDs for durable replay rejection. Timestamps alone are insufficient.
- History and bootstrap endpoints require the same authentication policy as the WebSocket.
- Certificate rotation and revocation must be tested across Android, Linux and Windows clients.
- The P920 remains the only authority that can grant or revoke device identity and scopes.
