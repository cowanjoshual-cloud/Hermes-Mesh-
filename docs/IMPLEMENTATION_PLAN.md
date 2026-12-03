# Implementation plan and review checklist

This checklist is intentionally ordered by risk. Feature work that increases remote authority should wait until the earlier security work is complete.

## P0 - protect the current prototype

- [x] Stop exposing the Phone Hub on wildcard interfaces: both listeners now bind only to the detected Tailscale IPv4 address and fail closed if unavailable. Per-device authentication remains open.
- [ ] Implement P920-owned, operator-approved device enrollment, durable registry and revocation (protocol decision recorded in ADR-005).
- [ ] Implement versioned challenge-response authentication with device-key proof before accepting WebSocket packets.
- [ ] Authenticate and authorize HTTP history and bootstrap endpoints; remove unauthenticated installer/script disclosure.
- [ ] Bind packet sender identity and permissions to the authenticated stable device ID, not nickname fields.
- [ ] Add versioned signed event envelopes, per-device sequence numbers, unique event IDs and durable replay rejection.
- [x] Stop automatic remote patch application; incoming patches are announced as proposals and left unapplied. A dedicated approval inbox remains open.
- [x] Fail closed on model-generated message, thread, rule, widget, relay and blueprint side effects until approval exists. A reusable policy gateway and approval UI remain open.
- [x] Encrypt Tailnet API credentials with AES-GCM and a non-exportable Android Keystore key; migrate legacy plaintext values on startup.
- [x] Exclude the Tailnet DataStore file from cloud backup and device transfer. Physical-device migration/recovery testing remains open.
- [ ] Migrate HTTP/WebSocket transport to authenticated HTTPS/WSS with server identity validation and no insecure downgrade.

## P1 - correct reliability defects

- [x] Tailscale online state now requires a Tailscale IPv4/IPv6 address or a Tailscale MagicDNS domain, not merely any active Android VPN.
- [x] Enforce implemented automation trigger/action combinations in the ViewModel, cloud repository and Firestore rules; disabled legacy rules remain disable-able but cannot be re-enabled.
- [x] Delete Firestore message subcollections before deleting a thread parent (now drains in 200-document batches).
- [ ] Make large deletion resumable and test more than 200 messages.
- [x] Persist non-empty event IDs in Room and reject duplicate IDs across process restarts; retain tombstones for 30 days. This is deduplication only: origin identity is unauthenticated, packets without IDs are not covered, and pending work is not recoverable after a crash between recording and processing.
- [ ] Define background-service ownership of transport start/stop and process restart recovery.
- [x] Replace silent repository coroutine exception handling with Android error logging; visible diagnostics remain open.
- [ ] Add reconnect, network-switch, process-death and duplicate-delivery tests.

## Changes already made in this branch

- Phone Hub refuses to bind without a detected Tailscale IPv4 address and binds HTTP and WebSocket listeners to that address rather than all interfaces.
- In-app Linux/macOS and Windows bootstrap commands now download installer scripts for inspection instead of piping remote code directly to a shell.
- Phone Hub HTTP responses now include defensive content-type, framing, referrer, cross-origin resource and content-security headers; this does not replace per-device authentication.
- Remote `[MESH_PATCH]` content is no longer applied automatically.
- Jarvis model plans cannot send messages, create threads/rules/widgets, alter relay state, or change the blueprint without a future operator approval workflow.
- Automation rules share one supported-combination policy across the ViewModel and cloud repository; Firestore rules enforce it server-side. Unsupported legacy rules can remain disabled for safe migration but cannot be re-enabled.
- Tailnet API keys are encrypted with AES-GCM using a non-exportable Android Keystore key; legacy plaintext values are migrated asynchronously.
- The Tailnet DataStore file is excluded from Android cloud backup and device transfer.
- Tailscale online state now requires a tailnet address or MagicDNS domain and no longer treats an unrelated Android VPN as a Tailscale connection.
- Duplicate packets with IDs are suppressed by a bounded in-process cache and a Room-backed 30-day tombstone table. This prevents ordinary duplicate delivery across restarts but is not cryptographic replay protection because sender identity is still unauthenticated.
- Repository coroutine failures are logged rather than silently discarded.
- Thread deletion drains all message documents in repeated batches of 200 before deleting the parent.
- GitHub Actions now use Node 24-compatible releases of checkout, setup-java and Gradle actions; Gradle caching stays on the open-source basic provider. Android CI runs unit tests, debug APK assembly, Android lint and Firestore emulator rules tests.
- Firestore security-rule tests run in a dedicated CI job using the Firestore emulator, including unsupported automation combinations and safe handling of disabled legacy rules. The test toolchain is pinned in `package.json`, resolved transitives are locked in `package-lock.json`, and CI uses `npm ci` on Node 24.12+.
- Successful GitHub Actions Android builds publish the debug APK as a seven-day artifact for installation and emulator/physical-device testing.

The hardening branch passed Android unit tests/debug APK assembly and Firestore rules tests on GitHub Actions run #73 at commit `b9105fc` (JDK 21, Robolectric SDK 36, CI-only Firebase placeholder and throwaway debug signing key). Later branch commits still require their own CI verification. Physical-device and production Firebase sign-in testing remain outstanding.

## P2 - coordination foundations

- [ ] Define versioned node capability schema.
- [ ] Add device heartbeat, capability expiry and workload telemetry.
- [ ] Add durable task records and explicit lifecycle states.
- [ ] Add worker leases, dependency handling, bounded retries and idempotency keys.
- [ ] Add policy checks to task assignment and execution.
- [ ] Add evidence references and independent verification status.

## P3 - operator experience

- [ ] Keep favorite agent slots while supporting an unbounded node registry.
- [ ] Add an operations dashboard for nodes, tasks, resource usage and sync health.
- [ ] Add approval inbox and security audit trail.
- [ ] Add shared project memory with provenance and explicit sharing scopes.
- [ ] Add topology visualization and event/task history search.

## Acceptance criteria for security completion

- Unenrolled devices cannot establish an authenticated session.
- A device cannot impersonate another device by changing its nickname or presence payload.
- A valid packet replayed later is rejected and cannot trigger a second side effect.
- Revoked devices lose access without reinstalling the app.
- Remote nodes cannot silently alter app rules, permissions or UI behavior.
- Every privileged action records requester, policy decision, approval and result.
- History and installer endpoints disclose nothing to unauthenticated clients.
- Secrets do not appear in logs, backups or exported diagnostic bundles.

## Test matrix

| Area | Minimum test |
|---|---|
| Identity | Unknown device, invalid proof, revoked key, nickname spoof |
| Transport | Disconnect/reconnect, Wi-Fi to mobile, Tailscale unavailable, malformed packet |
| Replay | Same event twice, stale sequence, duplicate after app restart |
| Authorization | Observe-only node attempts send, rule change, broadcast and admin action |
| Automation | Every declared trigger/action pair; unsupported pair rejected |
| Firestore | Delete empty, small, 200+, and partially failed thread deletion |
| Lifecycle | Background/foreground, process death, service restart, user disables mesh |
| Sync | Offline queue, duplicate delivery, stale update, cloud unavailable |
| Verification | Claimed success without evidence must not display as verified |

## Scope notes

The existing app has useful foundations: Compose UI, local persistence, Firebase ownership rules/tests, transport abstractions and a working hub/bridge concept. Preserve them. Do not begin with a rewrite.

This plan records intended work; unchecked items are not implemented merely because they are documented here.
