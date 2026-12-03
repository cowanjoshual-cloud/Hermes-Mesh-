# Hermes Mesh architecture direction

## Product intent

Hermes Mesh should become a distributed operating environment for a human-directed collection of AI agents and compute nodes. Chat is a useful interface, but it is not the system's core abstraction.

The intended topology is:

- **P920 coordinator:** primary durable coordinator, task planner, registry and operational record.
- **Other computers:** independent worker nodes with their own compute, local tools and agent processes.
- **Phone:** mobile console, voice interface, alerts and optional opportunistic hub. It must be reconnectable and must not be the only source of truth.
- **Cloud services:** optional synchronization and remote access, not a requirement for local operation.

The app should retain its existing Android/Compose implementation. This is an evolution plan, not a rewrite proposal.

## Architectural layers

### 1. Identity and trust

A node has a stable cryptographic identity independent of its nickname, IP address, hostname or model name. Network discovery finds candidates; enrollment establishes identity; authentication proves it on each connection.

Discovery, reachability, authentication and authorization are separate states. The UI should never collapse them into a single "online" indicator.

### 2. Capability registry

Each node periodically advertises a versioned capability document. Suggested fields:

- Stable device ID and display label
- Operating system and runtime/agent version
- Available model IDs and inference backends
- GPU model, free VRAM and current utilization
- CPU capacity, available RAM and storage
- Embeddings, speech-to-text, text-to-speech and image-generation support
- Filesystem, development, browser and network-tool capabilities
- Privacy/data locality constraints
- Current workload, queue depth and estimated availability
- Capability-document timestamp and expiry

Telemetry is advisory and may be stale. A scheduler must re-check a node before assigning expensive or destructive work.

### 3. Task coordination

Use durable tasks rather than treating chat messages as the task queue. A task should contain:

```text
task_id
parent_task_id
objective
requester_device_id
assigned_device_id
required_capabilities[]
priority
dependencies[]
deadline
data_scope
permission_scope
status
created_at / updated_at
result_reference
verification_status
```

Suggested lifecycle:

`PROPOSED -> QUEUED -> ASSIGNED -> RUNNING -> WAITING -> COMPLETED`

Terminal alternatives: `FAILED`, `CANCELLED`, `REJECTED`, `EXPIRED`.

Assignments need leases/heartbeats so a disconnected or dead worker does not hold a task forever. Retries must be idempotent and bounded. A task result is data, not proof that the task succeeded.

### 4. Event transport and synchronization

Treat WebSocket, local network, Tailscale and cloud sync as transports for a common event envelope. A transport must not define authority.

Every event should include:

- Globally unique `event_id`
- `origin_device_id` and authenticated sender
- `event_type` and schema version
- Creation time and per-origin sequence number
- Optional `task_id`, `thread_id` and correlation ID
- Payload and declared data classification
- Signature/authentication metadata

Consumers persist accepted event IDs before applying side effects. Duplicate delivery must not repeat an action. Acknowledgements and retry state should be durable. Clock timestamps alone are not a replay defense.

### 5. Authority and policy

Keep the model separate from the authority to act. Model output becomes a proposed action. A policy gateway checks:

- Who requested it?
- Which authenticated device/agent is asking?
- What capability is required?
- Is the action allowed for this task and data scope?
- Is human approval required?
- Is the action idempotent and reversible?
- Has the event already been processed?

Use the Observe / Propose / Execute / Admin permission levels described in [SECURITY.md](SECURITY.md). Never infer permission from a prompt, a nickname, a presence packet or a model's confidence.

### 6. Memory and provenance

Separate memory by scope:

- **Private agent memory:** belongs to one agent/device and is not automatically shared.
- **Project memory:** explicitly shared notes, decisions, artifacts and constraints.
- **Operational memory:** current node state, task status, active leases and recent events.
- **Long-term history:** searchable completed tasks, conversations and decisions.
- **Temporary task context:** bounded working context that expires with the task.

Every shared memory item should record its source, author/device, timestamp, project/task scope, confidence and whether it is an observation, claim, inference or verified fact. Do not silently copy private chat histories into shared memory.

### 7. Verification and observability

Represent completion as distinct states:

1. **Claimed:** an agent says it completed the task.
2. **Evidence attached:** output, logs, commit, test report or artifact is available.
3. **Verified:** an independent check confirms the expected result.

The operations console should show connected devices, authentication state, capabilities, hardware telemetry, active tasks, task leases, pending approvals, sync lag, errors and last successful heartbeat. Preserve an append-only audit trail for security-sensitive actions.

## User interface direction

Keep the seven current visible agent slots as favorites/quick-access entries. The underlying registry should support an arbitrary number of devices and agents.

The mobile UI should be a control surface for the coordinator, not the only place where state lives. A dynamic operations console can render permission-controlled components such as task queues, node health, approvals, build status and resource utilization. Natural-language UI requests should create proposed layouts from a known component catalog, not execute arbitrary code.

## Reliability requirements

- P920 remains useful when the phone is offline.
- The phone can reconnect without losing coordinator state.
- Worker failure does not lose task state.
- Network partitions do not create duplicate side effects.
- Cloud sync is resumable and conflict behavior is explicit.
- Local-first operation remains possible when Firebase or internet access is unavailable.
- Services own their lifecycle explicitly; UI lifecycle must not accidentally own background networking.
- Errors are visible and actionable, not silently swallowed.

## Implementation sequence

### Phase 0: establish repeatable builds
- Add CI for Android unit tests and debug assembly.
- Capture the current build/test baseline.
- Keep Firebase rules tests in CI once their emulator setup is reproducible.

### Phase 1: secure the existing mesh
- Device enrollment and cryptographic identity.
- Authenticated WebSocket handshake and authenticated HTTP endpoints.
- Authorization on every packet and side effect.
- Remove unauthenticated installer/history access.
- Replay protection and event IDs.
- Keystore-backed credential storage and backup exclusions.
- Explicit approval for remote patches and high-impact Jarvis actions.

### Phase 2: make operations dependable
- Correct Tailscale-specific connectivity reporting.
- Complete or reject unsupported automation rule combinations.
- Recursive, resumable Firestore thread deletion.
- Durable event log, acknowledgements and deduplication.
- Explicit service/network lifecycle and visible diagnostics.

### Phase 3: coordination engine
- Capability registry and heartbeat.
- Durable task model, leases, dependencies and retries.
- Scheduler aware of hardware, model availability, privacy and workload.
- Evidence-based task verification.

### Phase 4: operations console and shared knowledge
- Node/task/resource dashboard.
- Approval inbox and audit log.
- Scoped project memory and provenance.
- Topology map and searchable task history.

## Decisions already settled before implementing Phase 1

- P920 is the sole primary coordinator and enrollment authority. There is no automatic coordinator election or multi-master enrollment.
- Firebase is synchronization infrastructure, not mesh authority; local P920 operation must continue when cloud services are unavailable.
- Device enrollment is operator-approved and P920-owned. Device identity is a stable cryptographic key, not a nickname, hostname or IP address.
- New nodes default to Observe. Execute and Admin scopes are explicit grants; high-impact actions require operator approval.
- Private agent memory and local files are not shared by default. Project data leaves a device only under an explicit sharing scope.

See [ADR-005](DECISIONS.md#adr-005-p920-owned-device-enrollment-and-cryptographic-identity) and [SECURITY.md](SECURITY.md) for the protocol and threat model.
