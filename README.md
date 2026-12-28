# Multi-Channel Notification Fallback Engine

A portfolio-grade backend service that delivers notifications reliably across **Push → SMS → Email** using ordered, policy-driven fallback plans. It is built as a durable, database-backed workflow in Java: no message broker required, safe to run on multiple nodes, and observable through an audit trail, Actuator, and Prometheus.

The focus is not on integrating with a real SMS or email vendor. It is on the system-design problems around delivery: *what happens when a channel fails, when a provider only accepts a message asynchronously, when a receipt never arrives, when a recipient is asleep or has opted out, when two requests race with the same idempotency key, or when a worker dies halfway through a send?*

---

## Table of contents

- [Highlights](#highlights)
- [Quick start](#quick-start)
- [Architecture](#architecture)
- [Domain model and database](#domain-model-and-database)
- [How the engine works](#how-the-engine-works)
  - [Intake, idempotency, and plan snapshot](#intake-idempotency-and-plan-snapshot)
  - [Priority, consent, and quiet hours](#priority-consent-and-quiet-hours)
  - [Retries, backoff, and expiry](#retries-backoff-and-expiry)
  - [Three-phase worker, leases, and crash recovery](#three-phase-worker-leases-and-crash-recovery)
  - [Asynchronous receipts and confirmation timeouts](#asynchronous-receipts-and-confirmation-timeouts)
  - [Cancellation](#cancellation)
  - [Circuit breaker](#circuit-breaker)
- [Seeded catalog](#seeded-catalog)
- [Simulated providers and demo recipients](#simulated-providers-and-demo-recipients)
- [API reference](#api-reference)
- [Error model](#error-model)
- [Configuration](#configuration)
- [Observability](#observability)
- [Terminal UI dashboard](#terminal-ui-dashboard)
- [Testing](#testing)
- [CI and auto-merge](#ci-and-auto-merge)
- [Running with PostgreSQL](#running-with-postgresql)
- [Design decisions and trade-offs](#design-decisions-and-trade-offs)
- [Limitations and production roadmap](#limitations-and-production-roadmap)
- [Project layout](#project-layout)

---

## Highlights

- **Ordered fallback plans** resolved from a versioned policy and a content template, then **snapshotted and rendered at intake** so catalog changes never affect in-flight notifications.
- **Durable workflow without a broker**: a database table is the queue; the notification row stores the state machine, lease, plan snapshot, and next run time.
- **At-least-once processing with fencing**: three-phase worker (transactional prepare → provider call outside any transaction → transactional complete), atomic lease claims, stale-worker fencing, and orphaned-attempt recovery after a crash.
- **Idempotent intake**: `Idempotency-Key` header plus a canonical SHA-256 request fingerprint. Same key + same payload replays the original notification; same key + different payload returns `409`.
- **Retries with exponential backoff**, rate-limit hint support, retry-vs-expiry awareness, and fallback that happens immediately when a retry would land after expiry.
- **Asynchronous delivery receipts** for providers that accept a message before confirming delivery, with confirmation timeouts, late-delivery reconciliation, and idempotent receipt handling.
- **Consent and preferences**: per-channel opt-outs and missing destinations are skipped before dispatch; recipients with quiet hours are deferred in their own timezone; only `CRITICAL` notifications bypass quiet hours.
- **Per-channel circuit breakers**: repeated provider failures open the circuit and fail fast into the next fallback channel; recovery is probed in half-open state.
- **Safe-by-default API surface**: response DTOs never return rendered content from the plan snapshot (which may hold OTPs), destinations are masked, errors use RFC 9457 Problem Details with stable machine-readable codes.
- **Audit trail and metrics**: every state transition appends an event; Micrometer counters/timers are exposed through Actuator and Prometheus.
- **Deterministic simulated providers**, demo recipients, and a zero-dependency **terminal UI dashboard** (`tools/dashboard.mjs`) make every failure mode reproducible locally.
- **91 tests** covering state transitions, concurrency/fencing, quiet hours (incl. DST spring-forward and fall-back), receipts, circuit breaking (incl. epoch fencing), and the HTTP API.

---

## Quick start

**Requirements:** JDK 21 or newer. Maven does not need to be installed; the Maven Wrapper downloads Maven 3.9.11 on first use. The application uses an embedded H2 database (PostgreSQL compatibility mode) stored under `./data` by default.

```bash
# Unix / macOS
./mvnw spring-boot:run

# Windows (PowerShell / cmd)
.\mvnw.cmd spring-boot:run
```

The service starts on <http://localhost:8080>.

- Swagger UI: <http://localhost:8080/swagger-ui.html>
- OpenAPI JSON: <http://localhost:8080/v3/api-docs>
- Health: <http://localhost:8080/actuator/health>
- Prometheus scrape: <http://localhost:8080/actuator/prometheus>

Run the test suite and build the executable jar:

```bash
./mvnw clean test
./mvnw clean package
java -jar target/notification-fallback-engine-1.0.0.jar
```

The first startup seeds starter policies, templates, and demo recipients into the H2 file database. Delete `./data` to start from a clean database.

---

## Architecture

```mermaid
flowchart LR
    Client["API client"] -->|"POST /api/v1/notifications"| API["REST API<br/>Spring MVC + Bean Validation"]
    API --> Intake["NotificationService<br/>idempotency · plan resolution · rendering"]
    Intake --> DB[("Relational database<br/>H2 (PostgreSQL mode) or PostgreSQL")]

    Scheduler["WorkerScheduler<br/>poll every 500 ms"] --> Worker["NotificationProcessor<br/>claim → prepare → send → complete"]
    Worker --> DB
    Worker --> Gateway["ChannelGateway<br/>circuit breakers · exception translation"]
    Gateway --> Push["PUSH adapter"]
    Gateway --> SMS["SMS adapter"]
    Gateway --> Email["EMAIL adapter"]

    Provider["Provider webhook"] -->|"POST /api/v1/receipts/{channel}"| Receipts["ReceiptService<br/>delivery reconciliation"]
    Receipts --> DB

    Recipients["Recipient API"] --> RecipientSvc["RecipientService"] --> DB
    Catalog["Catalog API"] --> CatalogSvc["CatalogService"] --> DB

    Worker -. "audit events + metrics" .-> Obs["Actuator / Prometheus"]
    Receipts -. metrics .-> Obs
```

**Core components**

| Component | Responsibility |
|---|---|
| `NotificationService` | Intake, validation, idempotency replay/conflict, priority checks, plan resolution + rendering, cancellation, search/detail queries. |
| `NotificationProcessor` | Durable worker: claims due notifications, handles quiet hours, expiry, skips, orphan recovery, timeouts, and three-phase send execution. |
| `NotificationWorkflow` | Shared state transitions (`advanceStep`, `finishExhausted`, `fail`, `recordDelivered`) that append audit events and metrics. |
| `ReceiptService` | Applies `DELIVERED` / `FAILED` receipts, enforces idempotency, promotes on-time or late delivery, and schedules fallback after a delivery failure. |
| `ChannelGateway` + `ChannelSender` | Single boundary around provider adapters: circuit breaking, exception translation, empty-response handling. |
| `ProviderCircuitBreaker` | Small, dependency-free circuit breaker per channel (closed → open → half-open). |
| `WorkerScheduler` | Scheduled polling trigger with bounded draining per tick. |
| `RecipientService`, `CatalogService` | Recipient upsert/get/list and read-only catalog access. |
| `QuietHoursCalculator`, `TemplateRenderer`, `IdempotencyHasher` | Pure, unit-tested helpers for local-time windows, `{{placeholder}}` rendering, and canonical request hashing. |

---

## Domain model and database

The schema lives in [`V1__init.sql`](src/main/resources/db/migration/V1__init.sql) and is managed by Flyway.

| Table | Purpose |
|---|---|
| `recipients` | Contact details per channel, opt-out flags, IANA timezone, locale, optional quiet-hours window (`quiet_hours_start`, `quiet_hours_end`). |
| `policies` / `policy_steps` | Versioned fallback policy header and ordered steps (channel, max attempts, retry delay, backoff multiplier, confirmation timeout). |
| `templates` / `template_variants` | Template metadata (default policy, default priority, expiry) and per-channel content (`subject`, `title`, `body`) with `{{variable}}` placeholders. |
| `notifications` | Aggregate root: status, current step/attempt cursor, `plan_json` snapshot, schedule/expiry, lease (`locked_by`, `locked_until`), winning channel, failure info, unique idempotency key + request hash. |
| `notification_attempts` | Every attempt (including `SKIPPED` ones) for a step/attempt slot; stores masked destination, provider idempotency key, provider message id, status, error, acceptance time, confirmation deadline. |
| `notification_events` | Append-only audit trail of every significant transition. |

**Why a single aggregate row?** All state needed to resume a notification after a crash lives in `notifications`. The plan is a JSON snapshot of resolved steps *with rendered content*, so later catalog edits cannot change an in-flight notification and the worker does not need to re-read templates. The API deliberately never exposes the rendered content (see [Security and privacy](#security-and-privacy-notes)).

**Notification statuses**

| Status | Terminal? | Meaning |
|---|---|---|
| `QUEUED` | No | Due to be evaluated by a worker at `nextRunAt` (immediately, at a scheduled time, after quiet hours, or at a retry time). |
| `AWAITING_RECEIPT` | No | A provider accepted the current attempt and the engine is waiting for an asynchronous receipt or confirmation timeout. |
| `SUCCEEDED` | Yes | Delivered on `winningChannel` (directly or via receipt). |
| `FAILED` | Yes | Terminal failure: `ALL_CHANNELS_EXHAUSTED`, `EXPIRED`, etc. A late `DELIVERED` receipt can still promote it to `SUCCEEDED`. |
| `CANCELLED` | Yes | Cancelled by client before completion. Never changes status afterwards. |
| `SUPPRESSED` | Yes | No eligible channel in the plan (no destination or opted out) and no dispatch attempt was ever made. |

**Attempt statuses**

| Status | Meaning |
|---|---|
| `SENDING` | Persisted in the prepare phase; provider call may be in flight or the worker may have crashed. |
| `ACCEPTED` | Provider accepted the message; awaiting asynchronous delivery receipt. |
| `DELIVERED` | Provider delivered synchronously or a receipt confirmed delivery. |
| `FAILED` | Provider rejected the attempt, failure receipt received, or orphaned attempt recovered as `WORKER_LOST` / `LEASE_LOST`. |
| `TIMED_OUT` | Confirmation deadline passed without a receipt (`CONFIRMATION_TIMEOUT`), or notification expired while waiting (`NOTIFICATION_EXPIRED`). |
| `SKIPPED` | Recipient was not eligible for the channel (`NO_DESTINATION` / `OPTED_OUT`). |

**State machine**

```mermaid
stateDiagram-v2
    [*] --> QUEUED: intake (eligible plan or scheduled)
    [*] --> SUPPRESSED: immediate intake, no eligible channel

    QUEUED --> QUEUED: retry scheduled / fallback queued / quiet-hours deferred
    QUEUED --> AWAITING_RECEIPT: provider ACCEPTED
    QUEUED --> SUCCEEDED: provider DELIVERED
    QUEUED --> SUPPRESSED: all steps skipped, no dispatch ever made
    QUEUED --> FAILED: EXPIRED or ALL_CHANNELS_EXHAUSTED
    QUEUED --> CANCELLED: client cancel

    AWAITING_RECEIPT --> SUCCEEDED: DELIVERED receipt
    AWAITING_RECEIPT --> QUEUED: FAILED receipt or timeout with fallback
    AWAITING_RECEIPT --> FAILED: failure/timeout with no steps left, or EXPIRED
    AWAITING_RECEIPT --> CANCELLED: client cancel

    FAILED --> SUCCEEDED: late DELIVERED receipt
    SUCCEEDED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    SUPPRESSED --> [*]
```

---

## How the engine works

### Intake, idempotency, and plan snapshot

1. The client sends `POST /api/v1/notifications` with a required `Idempotency-Key` header.
2. The request is canonicalized into a SHA-256 **request fingerprint** over `recipientId`, `templateKey`, explicit `policyKey`, explicit `priority`, `variables` (keys sorted for hashing), `scheduledAt`, and `expiresAt`.
3. If the idempotency key already exists:
   - same fingerprint → return the existing notification with `200 OK` (`created=false`);
   - different fingerprint → `409 IDEMPOTENCY_KEY_REUSED`.
4. Otherwise the engine resolves:
   - the recipient (must exist);
   - the template (default policy/priority/expiry);
   - the policy (explicit override or template default);
   - the effective priority (explicit or template default; escalation is rejected);
   - the schedule: `scheduledAt` if in the future, otherwise "now"; `expiresAt` if provided, otherwise `firstRunAt + template.expirySeconds`.
5. The plan is resolved step by step. For each policy step, the template must define a usable variant for that channel:
   - `EMAIL` requires `subject` + `body`;
   - `PUSH` requires `title` + `body`;
   - `SMS` requires `body`.
   Missing variants produce `422 TEMPLATE_POLICY_INCOMPATIBLE`.
6. Only variables referenced by channels **in the resolved plan** are required. Missing variables are reported together in `errors` with `422 MISSING_TEMPLATE_VARIABLES`. Each variant is rendered once (`TemplateRenderer`), and the result is stored as an immutable `plan_json` snapshot.
7. If the notification is immediately due and **none** of the plan's channels is eligible for the recipient, it is stored as `SUPPRESSED` with `NO_ELIGIBLE_CHANNEL`. If it is scheduled for the future, it is stored as `QUEUED` and eligibility is evaluated when it becomes due (the recipient might gain or lose a destination or consent in the meantime).
8. The insert and initial event (`NOTIFICATION_ACCEPTED` or `NOTIFICATION_SUPPRESSED`) happen in one transaction. A unique constraint on `idempotency_key` resolves concurrent duplicates: the loser catches the integrity violation and replays the winner's row.

Template variables are rendered as plain text: `$` and `\` in values are not interpreted, and a value that looks like `{{other}}` is not re-expanded.

### Priority, consent, and quiet hours

- **Priority order:** `CRITICAL > HIGH > NORMAL > LOW` (enum ordinal; lower ordinal = higher priority).
- **No client-driven escalation:** a request may keep or lower the template's default priority, but not raise it. For example, `weekly-digest` (default `LOW`) cannot be requested as `HIGH` or `CRITICAL` just to bypass quiet hours or trigger a more aggressive send. Rejected with `422 PRIORITY_ESCALATION_NOT_ALLOWED`. Downgrading is allowed.
- **Quiet hours and expiry:** only `CRITICAL` bypasses quiet hours. Non-critical notifications inside the recipient's local quiet window are deferred to the window end (`QUIET_HOURS_DEFERRED`, lease released, no attempt created). If the window ends at or after `expiresAt`, the notification fails immediately with `EXPIRED` instead of being deferred.
- Quiet windows are timezone-aware (IANA zone per recipient), may cross midnight (e.g. `22:00` → `08:00`), treat start as inclusive and end as exclusive, and compute the end instant with `ZonedDateTime` (including DST fall-back overlap handling via `withLaterOffsetAtOverlap()`). A missing start/end or `start == end` disables quiet hours.
- **Consent:** a channel is ineligible when the destination is missing (`NO_DESTINATION`) or the recipient has opted out (`OPTED_OUT`). Missing destination takes precedence. Ineligible steps are recorded as `SKIPPED` attempts + `STEP_SKIPPED` events and skipped without calling the provider.
- If every remaining step is skipped and no dispatch attempt was ever made, the notification ends as `SUPPRESSED` (`NO_ELIGIBLE_CHANNEL`). If something was already dispatched, it ends as `FAILED` (`ALL_CHANNELS_EXHAUSTED`).

### Retries, backoff, and expiry

- Only `RETRYABLE_FAILURE` and `RATE_LIMITED` outcomes are retried on the same step. `PERMANENT_FAILURE`, failure receipts, confirmation timeouts, and provider circuit-open responses move to the next step immediately.
- Delay after attempt *n*: `min(3600s, round(retryDelaySeconds × backoffMultiplier^(n-1)))`.
  - Example (TRANSACTIONAL EMAIL, base 10s, ×2, max 3 attempts): failures after attempts 1 and 2 schedule retries in 10s and 20s.
- For `RATE_LIMITED`, the provider's `retryAfter` hint overrides the computed delay for that retry (the simulators return 2s). A null/negative hint falls back to normal backoff.
- **Retry vs expiry:** if no attempts remain, **or** the candidate retry instant is not before `expiresAt`, no retry is scheduled; the step advances (or the notification fails if it was the last step). Because of this, a retryable failure near expiry falls through to the next channel immediately instead of waiting for a retry that could never run.
- If a notification expires while queued (including while waiting for a retry, during quiet-hours deferral, or while the worker was down), the next evaluation marks it `FAILED` / `EXPIRED` without attempting any further send.
- Provider call exceptions in the gateway become `RETRYABLE_FAILURE` (`PROVIDER_EXCEPTION`), and an empty response becomes `PROVIDER_EMPTY_RESPONSE`.

### Three-phase worker, leases, and crash recovery

`NotificationProcessor.processDue()` fetches up to `batch-size` due candidate IDs and claims each notification immediately before processing it with a fresh timestamp, unique lease token, and full `lease-duration` (so slow calls early in a batch never cause later items' leases to expire before they start). Each claimed notification runs in three phases:

1. **Prepare (short DB transaction).** Lock the notification row, verify lease ownership, and:
   - handle `AWAITING_RECEIPT` timeout/expiry or resume safely if woken early;
   - recover any orphaned `SENDING` attempts from a crashed worker;
   - evaluate expiry and quiet hours;
   - skip ineligible steps in the plan;
   - persist a new `SENDING` attempt with a provider idempotency key `{notificationId}:s{stepIndex}:a{attemptNumber}`, advance the attempt counter, and refresh the lease.
   The transaction commits **before** the provider call.
2. **Send (no open transaction).** Call `ChannelGateway.send(command)`. No database connection is held during network I/O.
3. **Complete (short DB transaction).** Re-lock the notification and verify the lease token (`locked_by`):
   - if the token matches, apply the outcome (delivered, accepted, retry scheduled, fallback, or failed) using the current step snapshot;
   - if the token does **not** match, the worker has been fenced: its outcome is discarded, an attempt still in `SENDING` is closed as `LEASE_LOST` without touching the notification, and `notifications.lease_lost` is incremented. An attempt already recovered by another worker is left untouched.

**Claims and leases.** A claim is a conditional `UPDATE` on a due, unlocked-or-expired row (`status IN (QUEUED, AWAITING_RECEIPT)`, `next_run_at <= now`, `locked_until IS NULL OR locked_until <= now`). Each poll uses a lease token `workerId:uuid` and `locked_until = now + lease-duration` (default 30s). Multiple app instances can run the scheduler safely: only one claim wins. Lease expiry is evaluated at the exact boundary (`locked_until <= now` makes the row claimable).

**Crash recovery.** If a worker dies after committing an attempt (`SENDING`) but before recording the provider outcome, the next worker to claim the notification after lease expiry marks that orphaned attempt `FAILED` / `WORKER_LOST` (counted as a retryable failure). If the step still has attempt budget, the next attempt number is used; if not, the workflow advances to the next step. Unexpected exceptions during processing release the lease and retry the notification 5 seconds later via `releaseAfterUnexpectedFailure`.

**Delivery semantics.** The engine is **at-least-once**, not exactly-once. A worker whose lease expired may still have delivered the message, and recovery may send again on the same or next channel. To let real providers deduplicate, every attempt carries a deterministic provider idempotency key. The simulated providers do not deduplicate (they return a fresh provider message id per call), which is why tests use a blocking sender to prove the stale worker's outcome is discarded and only the new worker's outcome is applied.

**Timeouts inside one lease.** When a confirmation timeout advances to another step, the worker continues in the same lease: it re-checks expiry and quiet hours and sends the next step immediately, or defers it if quiet hours have started.

### Asynchronous receipts and confirmation timeouts

Some providers respond `ACCEPTED` rather than `DELIVERED`: the message is queued on the provider side and a receipt arrives later via webhook.

1. On `ACCEPTED`, the attempt becomes `ACCEPTED` with `acceptedAt` and `confirmationDeadline = now + step.confirmationTimeoutSeconds`. The notification becomes `AWAITING_RECEIPT`, its `nextRunAt` is `min(confirmationDeadline, expiresAt)`, and the lease is released (so a receipt can be applied immediately without waiting for a lock).
2. Receipts arrive at `POST /api/v1/receipts/{channel}` with `providerMessageId` and `status` (`DELIVERED` or `FAILED`). Lookup is scoped by `(channel, provider_message_id)`.
3. If the confirmation deadline passes without an applicable receipt, the worker marks the attempt `TIMED_OUT` / `CONFIRMATION_TIMEOUT` and advances to the next step. **Expiry wins over confirmation timeout:** if `expiresAt` is reached first, the attempt is marked `TIMED_OUT` / `NOTIFICATION_EXPIRED` and the notification fails with `EXPIRED` — no fallback is attempted.
4. Lock order is always notification first, then attempt, in both the worker and the receipt handler, avoiding deadlocks.

**Receipt semantics**

| Receipt | Attempt status before | Effect | `applied` | `notificationChanged` | `reason` |
|---|---|---|---|---|---|
| `DELIVERED` | `ACCEPTED` | Attempt → `DELIVERED`. If notification is `AWAITING_RECEIPT` on this step → `SUCCEEDED`. | `true` | `true` | `DELIVERED` |
| `DELIVERED` | `TIMED_OUT` | Attempt → `DELIVERED`. If notification is still active or `FAILED` → promoted to `SUCCEEDED` with `RECEIPT_LATE_DELIVERY`. | `true` | `true` | `LATE_DELIVERY_PROMOTED` |
| `DELIVERED` | `ACCEPTED` / `TIMED_OUT` on a step whose notification already `SUCCEEDED` | Attempt updated; notification unchanged. | `true` | `false` | `ALREADY_SUCCEEDED` |
| `DELIVERED` | `ACCEPTED` / `TIMED_OUT` on a `CANCELLED` notification | Attempt updated; notification stays `CANCELLED`. | `true` | `false` | `CANCELLED_NOTIFICATION_UNCHANGED` |
| `DELIVERED` | `DELIVERED` | No change. | `false` | `false` | `ALREADY_DELIVERED` |
| `DELIVERED` | Anything else | No change. | `false` | `false` | `ATTEMPT_STATUS_<status>` |
| `FAILED` | `ACCEPTED` while `AWAITING_RECEIPT` on this step | Attempt → `FAILED`; fallback queued immediately (lease released). | `true` | `true` | `FALLBACK_SCHEDULED` / `ALL_CHANNELS_EXHAUSTED` |
| `FAILED` | `ACCEPTED` in any other notification state | Attempt → `FAILED`; notification unchanged. | `true` | `false` | `RECORDED_WITHOUT_STATE_CHANGE` |
| `FAILED` | `FAILED` | No change. | `false` | `false` | `ALREADY_FAILED` |
| `FAILED` | Anything else | No change. | `false` | `false` | `ATTEMPT_STATUS_<status>` |

Notes:

- A `DELIVERED` receipt is treated as ground truth: a late confirmation can rescue a notification that already fell back to another channel, or even one that already ended `FAILED` (`RECEIPT_LATE_DELIVERY`). It never resurrects a `CANCELLED` notification.
- A `FAILED` receipt is accepted only for an `ACCEPTED` attempt. A `FAILED` receipt on a `TIMED_OUT` attempt is ignored (`ATTEMPT_STATUS_TIMED_OUT`).
- Replayed receipts are safe: they return `200` with `applied=false` and a reason.

### Cancellation

`POST /api/v1/notifications/{id}/cancel`:

- `QUEUED` or `AWAITING_RECEIPT` with no live lease → `CANCELLED` with `failureCode=CANCELLED_BY_CLIENT`; no retries or fallback steps run afterwards. Any orphaned `SENDING` attempt on the current step (left behind if a previous worker crashed and its lease expired) is also closed as `FAILED` / `CANCELLED_BY_CLIENT` with an `ATTEMPT_FAILED` audit event.
- Already `CANCELLED` → returns the notification unchanged (`200`, idempotent).
- `SUCCEEDED`, `FAILED`, or `SUPPRESSED` → `409 CANNOT_CANCEL`.
- A live worker lease exists (provider call in flight) → `409 ATTEMPT_IN_FLIGHT`; retry cancellation shortly. Once a notification is `AWAITING_RECEIPT` the lease is released, so it is cancellable.
- Already-accepted messages cannot be recalled at the provider. If a delivery receipt arrives later, the attempt is updated for audit but the notification stays `CANCELLED`.

### Circuit breaker

Each channel is wrapped by an in-memory `ProviderCircuitBreaker` inside `ChannelGateway` (enabled by default):

- **Closed → Open:** after `failure-threshold` (default 5) consecutive provider failures. Failures are `RETRYABLE_FAILURE`, `RATE_LIMITED`, and provider exceptions/empty responses.
- **Not failures:** `DELIVERED`, `ACCEPTED`, and `PERMANENT_FAILURE` all prove the provider is reachable. They reset the failure count. A rejected push token or bounced email therefore never trips the breaker.
- **Open:** calls fail fast *without* invoking the sender, returning `PERMANENT_FAILURE` with `PROVIDER_CIRCUIT_OPEN`. The worker treats this like any permanent failure and immediately falls back to the next plan step. It does not count as another provider failure.
- **Half-open:** after `open-duration` (default 30s), the next call becomes a probe (at most `half-open-max-calls`, default 1, in flight). Other calls fail fast while the probe is running. A successful probe closes the circuit; a failed probe reopens it for another full cooldown.
- **Epoch fencing:** each state transition (and `reset()`) advances a generation token returned by `acquireToken()`. Callbacks from stale pre-open calls or superseded half-open probes are ignored so they cannot prematurely close or reopen the circuit.
- `GET /api/v1/providers` exposes the current state per channel (`CLOSED`, `OPEN`, `HALF_OPEN`).

---

## Seeded catalog

Catalog rows are seeded on startup only when missing, so operator-made changes survive restarts. Default policy `version` is `1`.

**Policies**

| Policy | Step | Channel | Max attempts | Base retry delay | Backoff | Confirmation timeout |
|---|---|---|---|---|---|---|
| `TRANSACTIONAL` | 1 | `PUSH` | 1 | 5s | ×2 | 15s |
| | 2 | `SMS` | 2 | 5s | ×2 | 30s |
| | 3 | `EMAIL` | 3 | 10s | ×2 | 120s |
| `CRITICAL_SECURITY` | 1 | `SMS` | 2 | 3s | ×2 | 20s |
| | 2 | `PUSH` | 1 | 3s | ×2 | 15s |
| | 3 | `EMAIL` | 2 | 10s | ×2 | 120s |
| `ENGAGEMENT` | 1 | `EMAIL` | 2 | 30s | ×2 | 300s |
| | 2 | `PUSH` | 1 | 30s | ×2 | 60s |

**Templates**

| Template | Default policy | Default priority | Default expiry | Variants |
|---|---|---|---|---|
| `otp-code` | `CRITICAL_SECURITY` | `CRITICAL` | 5 minutes (300s) | PUSH, SMS, EMAIL |
| `payment-failed` | `TRANSACTIONAL` | `HIGH` | 24 hours (86 400s) | PUSH, SMS, EMAIL |
| `order-shipped` | `TRANSACTIONAL` | `NORMAL` | 7 days (604 800s) | PUSH, SMS, EMAIL |
| `weekly-digest` | `ENGAGEMENT` | `LOW` | 7 days (604 800s) | PUSH, EMAIL (no SMS) |

Because `weekly-digest` has no SMS variant, using it with `TRANSACTIONAL` or `CRITICAL_SECURITY` fails with `TEMPLATE_POLICY_INCOMPATIBLE`.

**Template variables** (only those used by channels in the chosen policy are required):

| Template | Variables |
|---|---|
| `otp-code` | `name`, `code`, `purpose` |
| `payment-failed` | `name`, `amount`, `invoiceId` |
| `order-shipped` | `name`, `orderId`, `trackingUrl` |
| `weekly-digest` | `name`, `highlights`, `unsubscribeUrl` |

> The templates are seeded data, not API-managed content. There is no template authoring endpoint in this project.

---

## Simulated providers and demo recipients

The `ChannelSender` implementations are **deterministic** and in-process, so failure scenarios are reproducible. They run instantly; scheduling happens through the database timestamps.

### Provider rules

Rules are evaluated top to bottom; the first match wins. Provider message ids are returned only for `DELIVERED` and `ACCEPTED` results and look like `sim-push-<uuid>`, `sim-sms-<uuid>`, `sim-email-<uuid>`.

**PUSH — rules on token prefix (case-insensitive)**

| Destination starts with | Outcome | Error code | Extra |
|---|---|---|---|
| `invalid` | `PERMANENT_FAILURE` | `PUSH_TOKEN_INVALID` | |
| `retry` | attempt 1: `RETRYABLE_FAILURE`; attempt ≥ 2: `DELIVERED` | `PUSH_PROVIDER_UNAVAILABLE` | |
| `flaky` | `RETRYABLE_FAILURE` on every attempt | `PUSH_PROVIDER_UNAVAILABLE` | |
| `ratelimit` | `RATE_LIMITED` | `PUSH_RATE_LIMITED` | `retryAfter = 2s` |
| `accepted` or `offline` | `ACCEPTED` | | Await receipt |
| anything else | `DELIVERED` | | |

**SMS — rules on phone number**

| Rule | Outcome | Error code | Extra |
|---|---|---|---|
| ends with `0000` | `PERMANENT_FAILURE` | `SMS_UNROUTABLE` | |
| ends with `0001` | attempt 1: `RETRYABLE_FAILURE`; attempt ≥ 2: `DELIVERED` | `SMS_TEMPORARILY_UNAVAILABLE` | |
| ends with `0002` | `RETRYABLE_FAILURE` on every attempt | `SMS_TEMPORARILY_UNAVAILABLE` | |
| starts with `+1888` | `RATE_LIMITED` | `SMS_RATE_LIMITED` | `retryAfter = 2s` |
| starts with `+1999` | `ACCEPTED` | | Await receipt |
| anything else | `DELIVERED` | | |

**EMAIL — rules on local part (before `@`, case-insensitive prefix)**

| Local part starts with | Outcome | Error code | Extra |
|---|---|---|---|
| `bounce` | `PERMANENT_FAILURE` | `MAILBOX_BOUNCED` | |
| `retry` | attempt 1: `RETRYABLE_FAILURE`; attempt ≥ 2: `DELIVERED` | `EMAIL_PROVIDER_UNAVAILABLE` | |
| `flaky` | `RETRYABLE_FAILURE` on every attempt | `EMAIL_PROVIDER_UNAVAILABLE` | |
| `accepted` | `ACCEPTED` | | Await receipt |
| anything else | `DELIVERED` | | |

In addition, if an attempt is made against an open circuit, the gateway returns `PERMANENT_FAILURE` / `PROVIDER_CIRCUIT_OPEN` without calling the simulator.

### Demo recipients

Seeded when `notifications.demo-data.enabled=true` (default). Disable for clean deployments.

| Recipient id | Email | Phone | Push token | Timezone | Quiet hours | Opt-outs |
|---|---|---|---|---|---|---|
| `demo-user` | `asha@example.com` | `+919876543210` (delivered) | `device-token-asha` (delivered) | `Asia/Kolkata` | 22:00–08:00 | — |
| `demo-email-only` | `rahul@example.com` (delivered) | — | — | `Asia/Kolkata` | 23:00–07:00 | — |
| `demo-unreachable` | — | — | — | `UTC` | — | EMAIL, SMS, PUSH |
| `demo-fallback` | `neha@example.com` (delivered) | `+15550000001` (fails once, then delivered on retry) | `invalid-device-token` (permanent failure) | `America/New_York` | — | — |
| `demo-accepted` | `accepted-vikram@example.com` (accepted) | `+19990001111` (accepted) | `accepted-device-vikram` (accepted) | `Asia/Kolkata` | — | — |

`demo-user` has quiet hours, so non-critical notifications sent between 22:00 and 08:00 IST are deferred until 08:00 IST. Use `demo-fallback` or `demo-accepted` for deterministic delivery within a few seconds at any time of day; `otp-code` is `CRITICAL` and always bypasses quiet hours.

---

## API reference

All endpoints are under `/api/v1`, unless noted. Timestamps are ISO-8601 instants in UTC (`2026-01-15T10:00:00Z`). Errors use `application/problem+json`.

| Method & path | Description | Success | Errors |
|---|---|---|---|
| `POST /notifications` | Create a notification. Requires `Idempotency-Key` header. | `201` (new) or `200` (replay), `Location` header | `400`, `404` (recipient), `409`, `422` |
| `GET /notifications/{id}` | Full detail with plan summary, attempts, and audit events. | `200` | `404` |
| `GET /notifications` | List summaries. Optional `status`, `recipientId`, `limit` (1–100, default 20), `offset` (≥ 0, default 0). Newest first. | `200` with `items`, `total`, `limit`, `offset` | `400` |
| `POST /notifications/{id}/cancel` | Cancel a notification (idempotent if already cancelled). | `200` detail | `404`, `409` |
| `POST /receipts/{channel}` | Apply an asynchronous `DELIVERED` / `FAILED` receipt (`channel` is `PUSH`, `SMS`, or `EMAIL`, case-insensitive). | `200` receipt result | `400`, `404` |
| `PUT /recipients/{id}` | Create or fully replace a recipient. Omitted fields are cleared. | `200` recipient | `400` |
| `GET /recipients/{id}` | Get one recipient. | `200` | `404` |
| `GET /recipients` | List recipients. | `200` array | |
| `GET /policies` | List fallback policies with ordered steps. | `200` | |
| `GET /policies/{policyKey}` | Get one policy. | `200` | `404` |
| `GET /templates` | List templates with channel variants. | `200` | |
| `GET /templates/{templateKey}` | Get one template. | `200` | `404` |
| `GET /providers` | Current circuit-breaker state per channel. | `200` map | |

### Create a notification

Request body (`CreateNotificationRequest`):

| Field | Required | Notes |
|---|---|---|
| `recipientId` | yes | Must reference an existing recipient (max 64 chars). |
| `templateKey` | yes | Must reference an existing template (max 64 chars). |
| `variables` | no | Map of template variable name → string value (max 100 keys; values max 4000 chars). |
| `policyKey` | no | Overrides the template's default policy. Must be compatible with the template. |
| `priority` | no | `CRITICAL`, `HIGH`, `NORMAL`, `LOW`. Defaults to the template's default. May not be higher than the template default. |
| `scheduledAt` | no | Future instant to start evaluation. Past instants are treated as "now". |
| `expiresAt` | no | Must be in the future and strictly after the effective first run time. Defaults to `firstRunAt + template.expirySeconds`. |

**Example: fallback from a rejected push token to SMS (`demo-fallback`)**

```bash
curl -sS -D - -X POST http://localhost:8080/api/v1/notifications \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: order-ORD-1001-shipped' \
  -d '{
    "recipientId": "demo-fallback",
    "templateKey": "order-shipped",
    "variables": {
      "name": "Neha",
      "orderId": "ORD-1001",
      "trackingUrl": "https://track.example/ORD-1001"
    }
  }'
```

The response is `201 Created` with a `Location: .../api/v1/notifications/{id}` header. Replaying the identical request returns `200 OK` with the same body and no new row.

What happens next (with the default worker enabled):

1. `PUSH` is attempted with `invalid-device-token` → `PERMANENT_FAILURE` (`PUSH_TOKEN_INVALID`).
2. The engine falls back to `SMS` on `+15550000001` (ends in `0001`); attempt 1 fails with `RETRYABLE_FAILURE` (`SMS_TEMPORARILY_UNAVAILABLE`).
3. A retry is scheduled 5 seconds later. Attempt 2 is `DELIVERED`; the notification ends `SUCCEEDED` with `winningChannel=SMS`.

`GET /api/v1/notifications/{id}` shows the plan, attempts, and events (`NOTIFICATION_ACCEPTED`, `ATTEMPT_STARTED`, `ATTEMPT_FAILED`, `FALLBACK_STARTED`, `ATTEMPT_STARTED`, `ATTEMPT_FAILED`, `RETRY_SCHEDULED`, `ATTEMPT_STARTED`, `ATTEMPT_DELIVERED`, `NOTIFICATION_SUCCEEDED`). Allow a few seconds for the 5-second retry delay.

**Example: asynchronous OTP with a delivery receipt (`demo-accepted`)**

All three channels of `demo-accepted` simulate an asynchronous provider (`ACCEPTED`): SMS is accepted first, then Push, then Email.

```bash
# Create the OTP notification. Policy CRITICAL_SECURITY is chosen by the template.
curl -sS -X POST http://localhost:8080/api/v1/notifications \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: otp-login-user-42-001' \
  -d '{
    "recipientId": "demo-accepted",
    "templateKey": "otp-code",
    "variables": {"name": "Vikram", "code": "482913", "purpose": "login"}
  }'
```

Within about a second the detail shows `status=AWAITING_RECEIPT`, `currentStepIndex=0`, and `attempts[0]` with `channel=SMS`, `status=ACCEPTED`, and a `providerMessageId` such as `sim-sms-...`. The attempt also has `acceptedAt` and `confirmationDeadline` (20 seconds after acceptance, because `CRITICAL_SECURITY` SMS timeout is 20s). Fetch it with:

```bash
curl -sS http://localhost:8080/api/v1/notifications/<id>
```

Then send the provider receipt using that message id:

```bash
curl -sS -X POST http://localhost:8080/api/v1/receipts/SMS \
  -H 'Content-Type: application/json' \
  -d '{"providerMessageId": "sim-sms-...", "status": "DELIVERED"}'
```

Response:

```json
{
  "providerMessageId": "sim-sms-...",
  "channel": "SMS",
  "receiptStatus": "DELIVERED",
  "attemptStatus": "DELIVERED",
  "notificationId": "<id>",
  "notificationStatus": "SUCCEEDED",
  "applied": true,
  "notificationChanged": true,
  "reason": "DELIVERED"
}
```

Replaying the same receipt returns `applied=false`, `notificationChanged=false`, `reason=ALREADY_DELIVERED`. If no receipt arrives before the 20-second deadline, the worker marks the SMS attempt `TIMED_OUT` and falls back to Push; if you send the SMS receipt after that, it is still accepted as a late delivery (`reason=LATE_DELIVERY_PROMOTED`) and the notification becomes `SUCCEEDED` via SMS.

To demonstrate a delivery failure receipt instead, send `"status": "FAILED"` with optional `errorCode` and `errorMessage` while the attempt is `ACCEPTED`; the engine immediately queues the next step (`FALLBACK_SCHEDULED`) or fails the notification if no steps remain (`ALL_CHANNELS_EXHAUSTED`).

### Other operations

**List with filters**

```bash
curl -sS 'http://localhost:8080/api/v1/notifications?recipientId=demo-fallback&status=SUCCEEDED&limit=10&offset=0'
```

**Cancel**

```bash
curl -sS -X POST http://localhost:8080/api/v1/notifications/<id>/cancel
```

Returns `409` with `code=CANNOT_CANCEL` for terminal non-cancelled notifications, or `code=ATTEMPT_IN_FLIGHT` while a worker holds a live lease for a send.

**Upsert a recipient**

`PUT /api/v1/recipients/{id}` is a full replace. `optedOutChannels` lists channels the recipient refuses; omitting it means no opt-outs. Quiet hours require both `quietHoursStart` and `quietHoursEnd` in `HH:mm` (24-hour) format and they must differ.

```bash
curl -sS -X PUT http://localhost:8080/api/v1/recipients/user-42 \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "Meera Nair",
    "email": "meera@example.com",
    "phone": "+15557654321",
    "pushToken": "device-token-meera",
    "timezone": "Asia/Kolkata",
    "locale": "en-IN",
    "quietHoursStart": "22:00",
    "quietHoursEnd": "08:00",
    "optedOutChannels": ["SMS"]
  }'
```

Recipient ids must match `[A-Za-z0-9._-]{1,64}`. `timezone` defaults to `UTC` and must be a valid IANA zone; `locale` defaults to `en`.

**Create a scheduled notification**

```bash
curl -sS -X POST http://localhost:8080/api/v1/notifications \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: digest-week-03-user-42' \
  -d '{
    "recipientId": "user-42",
    "templateKey": "weekly-digest",
    "scheduledAt": "2026-02-02T02:00:00Z",
    "expiresAt": "2026-02-09T02:00:00Z",
    "variables": {
      "name": "Meera",
      "highlights": "3 new updates and 1 unread comment",
      "unsubscribeUrl": "https://example.com/unsubscribe/abc"
    }
  }'
```

The notification is accepted (`QUEUED`) now and evaluated at `scheduledAt`. `weekly-digest` defaults to `ENGAGEMENT` (EMAIL then PUSH). If the recipient has no usable EMAIL or PUSH at due time, it becomes `SUPPRESSED`.

**Catalog and provider state**

```bash
curl -sS http://localhost:8080/api/v1/policies
curl -sS http://localhost:8080/api/v1/templates/otp-code
curl -sS http://localhost:8080/api/v1/providers
```

### Response shapes

**Notification detail** (`NotificationDetailResponse`):

```json
{
  "id": "9f0c...",
  "recipientId": "demo-user",
  "templateKey": "order-shipped",
  "policyKey": "TRANSACTIONAL",
  "policyVersion": 1,
  "priority": "NORMAL",
  "status": "SUCCEEDED",
  "currentStepIndex": 0,
  "totalSteps": 3,
  "attemptsOnCurrentStep": 1,
  "nextRunAt": "2026-01-15T10:00:00Z",
  "expiresAt": "2026-01-22T10:00:00Z",
  "createdAt": "2026-01-15T10:00:00Z",
  "updatedAt": "2026-01-15T10:00:00Z",
  "completedAt": "2026-01-15T10:00:00Z",
  "winningChannel": "PUSH",
  "winningAttemptId": "a1b2...",
  "plan": [
    {"channel": "PUSH", "maxAttempts": 1, "retryDelaySeconds": 5, "backoffMultiplier": 2.0, "confirmationTimeoutSeconds": 15},
    {"channel": "SMS", "maxAttempts": 2, "retryDelaySeconds": 5, "backoffMultiplier": 2.0, "confirmationTimeoutSeconds": 30},
    {"channel": "EMAIL", "maxAttempts": 3, "retryDelaySeconds": 10, "backoffMultiplier": 2.0, "confirmationTimeoutSeconds": 120}
  ],
  "attempts": [
    {
      "id": "a1b2...",
      "stepIndex": 0,
      "attemptNumber": 1,
      "channel": "PUSH",
      "destinationMasked": "***asha",
      "status": "DELIVERED",
      "providerMessageId": "sim-push-...",
      "acceptedAt": null,
      "confirmationDeadline": null,
      "completedAt": "2026-01-15T10:00:00Z",
      "createdAt": "2026-01-15T10:00:00Z"
    }
  ],
  "events": [
    {"id": 1, "type": "NOTIFICATION_ACCEPTED", "stepIndex": null, "attemptId": null, "channel": null,
     "message": "Notification accepted with policy TRANSACTIONAL v1 (3 step(s))", "occurredAt": "2026-01-15T10:00:00Z"}
  ]
}
```

Field notes:

- **Plan steps never include rendered content.** `PlanStepResponse` only exposes the channel and timing/retry parameters. This keeps OTP codes and other rendered secrets out of API responses and logs.
- `destinationMasked`: email keeps the first character and domain (`a***@example.com`); SMS/PUSH keep the last four characters (`***3210`, `***en-1`) when long enough, otherwise `***`.
- Null fields are omitted from JSON (`spring.jackson.default-property-inclusion=non_null`). For example, `lockedBy` is not exposed at all by the API, and `failureCode` is absent on succeeded notifications.
- `events` are ordered by `occurredAt` then insertion id. Event `type` values: `NOTIFICATION_ACCEPTED`, `NOTIFICATION_SUPPRESSED`, `QUIET_HOURS_DEFERRED`, `STEP_SKIPPED`, `ATTEMPT_STARTED`, `ATTEMPT_ACCEPTED`, `ATTEMPT_DELIVERED`, `ATTEMPT_FAILED`, `ATTEMPT_TIMED_OUT`, `RETRY_SCHEDULED`, `FALLBACK_STARTED`, `RECEIPT_APPLIED`, `RECEIPT_LATE_DELIVERY`, `NOTIFICATION_SUCCEEDED`, `NOTIFICATION_FAILED`, `NOTIFICATION_CANCELLED`.
- The idempotency key and stored request hash are internal and not returned in API responses. The API never returns recipient contact details in notification responses.

**Receipt request** (`POST /api/v1/receipts/{channel}`):

```json
{
  "providerMessageId": "sim-sms-...",
  "status": "DELIVERED",
  "errorCode": "optional, used with FAILED",
  "errorMessage": "optional, used with FAILED"
}
```

`providerMessageId` is required and non-blank; `status` is required. A missing `errorCode` on a `FAILED` receipt defaults to `DELIVERY_FAILED`.

---

## Error model

Errors are returned as RFC 9457 Problem Details with `Content-Type: application/problem+json`:

```json
{
  "type": "about:blank",
  "title": "Unprocessable Entity",
  "status": 422,
  "detail": "Missing required template variable(s): name, trackingUrl",
  "instance": "/api/v1/notifications",
  "code": "MISSING_TEMPLATE_VARIABLES",
  "timestamp": "2026-01-15T10:00:00Z",
  "errors": {
    "name": "required template variable is missing",
    "trackingUrl": "required template variable is missing"
  }
}
```

`code` is a stable machine-readable identifier; `errors` is present for validation and missing-variable failures.

| HTTP | `code` | When |
|---|---|---|
| 400 | `MISSING_HEADER` | Required header (e.g. `Idempotency-Key`) absent. |
| 400 | `VALIDATION_FAILED` | Bean Validation failure on a request body (`errors` map provided). |
| 400 | `INVALID_REQUEST` | Malformed JSON, bad enum/query parameter value, bad time format, etc. |
| 400 | `INVALID_IDEMPOTENCY_KEY` | Header present but blank or longer than 200 characters. |
| 400 | `INVALID_EXPIRY` | `expiresAt` not in the future, or not after `scheduledAt`/now. |
| 400 | `INVALID_PAGE` | `limit` outside 1–100 or negative `offset`. |
| 400 | `INVALID_RECIPIENT_ID` | Recipient id fails `[A-Za-z0-9._-]{1,64}`. |
| 400 | `INVALID_RECIPIENT` | Recipient name missing at the service boundary. |
| 400 | `INVALID_TIMEZONE` | Unknown IANA timezone. |
| 400 | `INVALID_QUIET_HOURS` | Only one of start/end given, or start equals end. |
| 400 | `UNSUPPORTED_CHANNEL` | Receipt channel path is not `PUSH`, `SMS`, or `EMAIL`. |
| 400 | `INVALID_RECEIPT` | Receipt status missing at the service boundary. |
| 404 | `NOTIFICATION_NOT_FOUND` | Unknown notification id (detail/cancel). |
| 404 | `RECIPIENT_NOT_FOUND` | Unknown recipient (recipient API or notification intake). |
| 404 | `POLICY_NOT_FOUND` | Unknown policy on `GET /policies/{key}`. |
| 404 | `TEMPLATE_NOT_FOUND` | Unknown template on `GET /templates/{key}`. |
| 404 | `RECEIPT_UNKNOWN_MESSAGE` | No attempt exists for that `(channel, providerMessageId)`. |
| 409 | `IDEMPOTENCY_KEY_REUSED` | Same idempotency key with a different request fingerprint. |
| 409 | `CANNOT_CANCEL` | Notification is already `SUCCEEDED`, `FAILED`, or `SUPPRESSED`. |
| 409 | `ATTEMPT_IN_FLIGHT` | Cancel attempted while a worker holds a live lease. |
| 422 | `TEMPLATE_NOT_FOUND` | Unknown template on notification intake. |
| 422 | `POLICY_NOT_FOUND` | Unknown policy on notification intake. |
| 422 | `PRIORITY_ESCALATION_NOT_ALLOWED` | Requested priority is higher than the template's default priority. |
| 422 | `MISSING_TEMPLATE_VARIABLES` | One or more variables required by planned channels are missing (`errors` map provided). |
| 422 | `TEMPLATE_POLICY_INCOMPATIBLE` | Template lacks a usable variant for a channel in the chosen policy. |
| 422 | `EMPTY_POLICY` | Selected policy has no steps. |

Framework-level errors (unknown URL, method not allowed) fall back to Spring Boot's standard Problem Details without the `code` field.

---

## Configuration

Key properties in [`application.yml`](src/main/resources/application.yml):

| Property | Default | Description |
|---|---|---|
| `server.port` | `8080` | HTTP port. |
| `spring.datasource.url` | H2 file DB `./data/notification-engine` in PostgreSQL mode | Swap for PostgreSQL via the `postgres` profile. |
| `notifications.worker.enabled` | `true` | Enables the polling scheduler. Disable to run API-only nodes or manual processing. |
| `notifications.worker.poll-interval-ms` | `500` | Delay between polls. |
| `notifications.worker.batch-size` | `25` | Max notifications claimed per `processDue()` call / drain loop. |
| `notifications.worker.lease-duration` | `30s` | Lease length for a claimed notification. In production this must comfortably exceed the provider call timeout. |
| `notifications.circuit-breaker.enabled` | `true` | Toggle circuit breaking. |
| `notifications.circuit-breaker.failure-threshold` | `5` | Consecutive provider failures needed to open a circuit. |
| `notifications.circuit-breaker.open-duration` | `30s` | Cooldown before a half-open probe is allowed. |
| `notifications.circuit-breaker.half-open-max-calls` | `1` | Concurrent probe calls allowed in half-open state. |
| `notifications.demo-data.enabled` | `true` | Seeds the demo recipients on startup. Disable outside local demos. |

`Clock` is a bean (`ClockConfig`), which is what lets the test suite drive retries, timeouts, leases, and quiet hours with a mutable clock instead of sleeping.

---

## Observability

**Audit trail.** Every notification exposes its events through `GET /api/v1/notifications/{id}`. Events include a human-readable message, optional step index, attempt id, and channel, with timestamps from the engine clock.

**Metrics.** `NotificationMetrics` records Micrometer meters; Prometheus names are shown alongside.

| Micrometer meter | Prometheus series | Type / tags | Meaning |
|---|---|---|---|
| `notifications.intake` | `notifications_intake_total` | counter (`policy`, `status`) | Notifications accepted or suppressed at intake. |
| `notifications.completed` | `notifications_completed_total` | counter (`status`, `channel`, `failure_code`) | Terminal outcomes (including `CANCELLED`, `SUPPRESSED`, and failures with their code). |
| `notifications.attempts` | `notifications_attempts_total` | counter (`channel`, `outcome`) | Provider attempt outcomes (`DELIVERED`, `ACCEPTED`, `PERMANENT_FAILURE`, `RETRYABLE_FAILURE`, `RATE_LIMITED`, `UNKNOWN`, `TIMED_OUT`, `EXPIRED_AWAITING_RECEIPT`). |
| `notifications.attempt.duration` | `notifications_attempt_duration_seconds` | timer (`channel`, `outcome`) | Time spent in the provider call (or until timeout/recovery). |
| `notifications.retries` | `notifications_retries_total` | counter (`channel`, `reason`) | Retries scheduled (`RATE_LIMITED` / `RETRYABLE_FAILURE`). |
| `notifications.fallbacks` | `notifications_fallbacks_total` | counter (`from`, `to`, `reason`) | Step transitions (`PERMANENT_FAILURE`, `RETRYABLE_FAILURE`, `RATE_LIMITED`, `CONFIRMATION_TIMEOUT`, `RECEIPT_FAILED`, `RETRIES_EXHAUSTED`, `WORKER_LOST`, etc.). |
| `notifications.skipped_steps` | `notifications_skipped_steps_total` | counter (`channel`, `reason`) | Steps skipped due to `NO_DESTINATION` / `OPTED_OUT`. |
| `notifications.receipts` | `notifications_receipts_total` | counter (`channel`, `receipt_status`, `applied`) | Receipts applied or ignored. |
| `notifications.lease_lost` | `notifications_lease_lost_total` | counter | Provider outcomes discarded because the worker lost its lease. |
| `notifications.processing_errors` | `notifications_processing_errors_total` | counter | Unexpected exceptions while processing a claimed notification. |

The meter name `notifications.intake` intentionally avoids `.created`: Micrometer's Prometheus naming convention strips a `created` suffix before appending `_total`, which would collapse `notifications.created` into the ambiguous `notifications_total`.

**Endpoints.**

- `GET /actuator/health` — includes database health details.
- `GET /actuator/metrics/{meterName}` — e.g. `/actuator/metrics/notifications.intake`.
- `GET /actuator/prometheus` — Prometheus scrape format.
- `GET /api/v1/providers` — circuit states per channel.
- Application logs intentionally contain notification ids, channels, and error codes, never rendered message bodies or raw destinations.

---

## Terminal UI dashboard

An interactive, zero-dependency terminal UI is included at [`tools/dashboard.mjs`](tools/dashboard.mjs) (requires Node.js 20+ using built-in `fetch` and ANSI box drawing — no `npm install` needed).

Start the engine in one terminal, then launch the dashboard in a second terminal:

```bash
node tools/dashboard.mjs
```

Options:

- `--url http://host:port` (or `ENGINE_URL` env var) — target a different engine instance (default `http://localhost:8080`).
- `--interval 1000` — set auto-refresh interval in milliseconds (default `1500`).
- `--once` — render a single non-interactive snapshot and exit.

Tabs and actions:

- **`1` Live**: split-pane feed and detail view (fallback pipeline, attempts, masked destinations, error codes, audit timeline) with status filtering (`f`).
- **`2` Recipients**: contact summary, timezone, quiet hours, and `P`/`S`/`E` eligibility/opt-out indicators; upsert with `c`.
- **`3` Catalog**: seeded policies and templates.
- **`4` Metrics**: live Prometheus bar charts parsed from `/actuator/prometheus`.
- **`d` Demos**: one-key scenarios covering fallback + retry, async OTP receipts, quiet hours, suppression, idempotency replay/conflict (`201` → `200` → `409`), priority escalation rejection (`422`), missing template variables (`422`), and tripping the SMS circuit breaker `OPEN`.
- **`n`** send wizard · **`e`** replay last send with the same `Idempotency-Key` · **`r`** send `DELIVERED` / `FAILED` receipt · **`x`** cancel selected · **`p`** pause/resume · **`?`** help · **`q`** quit.

---

## Testing

```bash
./mvnw clean test
```

Current suite: **91 tests, 0 failures** (unit + full Spring Boot integration tests). Tests use JUnit 5, AssertJ, and Spring Boot Test; there are no mocked repositories or mocked gateways in the integration tests — they run against the real H2 database, the real worker, and real HTTP via `MockMvc`. A `MutableClock` replaces the system clock so time-dependent behavior is deterministic without sleeping.

| Test class | Tests | Focus |
|---|---|---|
| `NotificationEngineIntegrationTest` | 9 | Primary delivery + audit trail, permanent-failure fallback, retries with backoff, retry exhaustion, rate-limit hints, skipped channels, immediate and scheduled suppression, cancellation. |
| `AsyncReceiptAndTimeoutIntegrationTest` | 6 | Confirmation timeout with same-lease fallback, on-time delivered receipt, failed receipt, late-delivery promotion, expiry beating timeout, receipt on cancelled notification. |
| `IntakeAndIdempotencyIntegrationTest` | 9 | Idempotent replay (including reordered variables), key reuse conflict, concurrent duplicate race, plan snapshot immutability vs. catalog edits, priority escalation/downgrade, missing variables, incompatible template/policy, schedule/expiry defaults. |
| `QuietHoursIntegrationTest` | 6 | Deferral to quiet-hours end, `CRITICAL` bypass, expiry during quiet hours, scheduled notifications, exact boundary, no quiet hours configured. |
| `ExpiryAndRetryIntegrationTest` | 6 | Retry that would land after expiry, queued retry expiring before next attempt, expiry while worker is down, exhausted step fallback, rate-limit hint within expiry, cancelling an expired notification. |
| `CircuitBreakerIntegrationTest` | 2 | Permanent failures do not open the circuit; fifth failure opens SMS circuit, next attempt fails fast to EMAIL, half-open probe after cooldown closes the circuit. |
| `FencingAndRecoveryIntegrationTest` | 5 | Stale worker fenced with a blocking provider call and concurrent worker, orphaned `SENDING` attempt with retries remaining, exclusive lease claims and transfer at exact expiry, cancelling orphaned `SENDING` attempt after lease expiry, fresh per-item leases across sequential batch processing. |
| `ApiIntegrationTest` | 5 | Full HTTP lifecycle, validation problems, secret non-leakage (OTP, raw contacts), list filters/pagination, cancel errors, receipt endpoint idempotency/errors. |
| `ApiCatalogAndRecipientIntegrationTest` | 5 | Recipient CRUD/validation, concurrent recipient upsert convergence, catalog endpoints, provider states, Actuator health/Prometheus/metrics, OpenAPI docs. |
| Unit tests (`TemplateRendererTest`, `QuietHoursCalculatorTest` incl. DST spring-forward/fall-back, `IdempotencyHasherTest`, `ProviderCircuitBreakerTest` incl. epoch fencing, `SimulatedSendersTest`, `DestinationMaskerTest`, `PlanStepTest`) | 38 | Pure logic and edge cases. |

Test profile (`src/test/resources/application-test.yml`): in-memory H2 in PostgreSQL mode, `notifications.worker.enabled=false` (tests call `processDue()` explicitly for deterministic steps), demo data disabled, mutable clock. `@AutoConfigureObservability` is enabled in the test base so the Prometheus endpoint is available in tests.

> **Verification note:** this environment had no Docker/PostgreSQL available, so runtime verification was performed against H2 in PostgreSQL compatibility mode. The PostgreSQL profile, `compose.yaml`, and `Dockerfile` are included for deployment convenience but were not executed locally.

---

## CI and auto-merge

[`.github/workflows/auto-merge.yml`](.github/workflows/auto-merge.yml) runs on non-draft, same-repository pull requests targeting `main` (`opened`, `synchronize`, `reopened`, `ready_for_review`):

1. **`test` job**: sets up Temurin JDK 21 with Maven caching and runs `./mvnw -B test`.
2. **`auto-merge` job** (`needs: test`): squash-merges the exact tested commit (`--match-head-commit`). If branch protection blocks immediate merging (e.g., pending required reviews/checks), it falls back to enabling GitHub native auto-merge (`--auto --squash`). It does not pass `--delete-branch`, so long-lived branches such as `dev` are kept intact.

Superseding commits cancel older runs for the same PR via `concurrency`. Fork PRs and drafts are skipped. In GitHub repository settings, allow **Read and write permissions** for Actions (if restricted) and enable **Allow auto-merge** if you rely on the `--auto` fallback with branch protection.

---

## Running with PostgreSQL

The schema uses standard SQL types (`TIMESTAMP WITH TIME ZONE`, `VARCHAR(36)` ids, `TEXT`), and all queries are written to work on both H2 (PostgreSQL mode) and PostgreSQL.

**Option A — Docker Compose** (starts PostgreSQL 16 and the app container):

```bash
docker compose up --build
```

The `postgres` profile (`src/main/resources/application-postgres.yml`) points the datasource at PostgreSQL using `DB_URL`, `DB_USERNAME`, and `DB_PASSWORD`, and disables demo recipients by default (`DEMO_DATA_ENABLED=true` to enable them).

**Option B — existing PostgreSQL**:

```bash
SPRING_PROFILES_ACTIVE=postgres \
DB_URL=jdbc:postgresql://localhost:5432/notifications \
DB_USERNAME=notifications \
DB_PASSWORD=notifications \
java -jar target/notification-fallback-engine-1.0.0.jar
```

Flyway applies `db/migration/V1__init.sql` on startup.

---

## Design decisions and trade-offs

| Decision | Why | Trade-off |
|---|---|---|
| **Database as the queue** (`notifications` row + polling) instead of a broker | Workflow state and queue state commit atomically. No dual-write between DB and broker, simpler local setup, easy to inspect and test. | Added polling latency (500 ms) and DB load at very high throughput. For massive fan-out, pair this pattern with a broker or partition `notifications` by recipient/tenant. |
| **Three phases with no transaction around provider I/O** | Connection pools and row locks are never held for network calls; slow providers cannot stall the database. | Crash between prepare and complete requires orphan recovery (`WORKER_LOST`), and a timed-out worker can still deliver → at-least-once semantics. |
| **Leases with fencing tokens** | Multiple worker instances can safely poll without a coordinator. Stale workers cannot overwrite newer state. | Brief overlap is possible (old worker still talking to the provider). Providers should honor idempotency keys; true exactly-once is impossible without provider support. |
| **Plan/content snapshot in JSON at intake** | In-flight notifications are isolated from template and policy edits; the hot path needs no template reads. | Snapshot may contain sensitive rendered text (e.g. OTPs) — therefore never returned by the API or logged; needs encryption-at-rest and retention policy in production. |
| **Idempotency key + SHA-256 fingerprint** | Safe retries from clients; rejects accidental key reuse with different content. Race handled by unique constraint. | Fingerprint includes explicit-vs-omitted `policyKey`/`priority`; a retry must send the same representation of the request. Keys are global, not tenant-scoped (no multi-tenancy in this project). |
| **Priority ceiling per template** | Clients cannot escalate a low-priority template to bypass quiet hours or force SMS. | Templates must encode their true maximum urgency (e.g. `payment-failed` defaults to `HIGH`). Catalog changes are operator-managed SQL, not self-service. |
| **Quiet hours deferral instead of dropping** | Respects recipient local time without losing non-critical messages; fails fast if the deferral would outlive expiry. | A deferred notification can become stale by morning. Templates with short relevance should use short expiry. |
| **Receipts promote late deliveries** | Delivery is the ground truth; an OTP that actually arrived should not be reported as failed. | Reporting may show `SUCCEEDED` via a channel that was already avoided by a later step. `CANCELLED` stays cancelled to honor explicit user/operator intent. |
| **In-memory circuit breaker per instance** | Zero dependencies, deterministic tests, protects each node from calling a failing provider. | Breaker state is not shared across nodes: each instance learns independently. A shared failure signal or service mesh/Resilience4j setup is a production upgrade. |
| **Open circuit → immediate fallback** | When SMS is known-down, trying Email now is more useful than burning retries on SMS. | Fallback channels can receive traffic earlier than they would if SMS recovered quickly. Breaker resets after cooldown. |
| **Flyway + JDBC, no JPA** | Explicit SQL and simple mapping; easy to see locking (`FOR UPDATE`) and atomic updates. | More repository code to maintain. `plan_json` is stored as text and parsed on load. |
| **`AWAITING_RECEIPT` releases the lease** | Receipts can be applied immediately without contending with a sleeping lease, and cancellation is possible while waiting. | A receipt and a worker poll for the same notification rely on DB row locks (`FOR UPDATE`) for serialization; lock order is fixed (notification, then attempt). |

### Security and privacy notes

- **Rendered content is never returned by notification APIs.** The plan snapshot stores rendered bodies (required for sending), but `PlanStepResponse` omits content. OTP codes remain only in `plan_json` and outgoing send commands.
- **Destinations are masked** in attempt records (`destinationMasked`), so audit views do not show full phone numbers, emails, or push tokens. Raw destinations exist on `recipients` and are looked up at send time.
- **Templates are validated against policy channels** before any dispatch, and missing variables fail intake with `422`.
- The recipient API does return contact details (it is the management API for recipients) and there is **no authentication/authorization** in this project; see the roadmap.

---

## Limitations and production roadmap

**Explicitly out of scope for this repository**

- Real provider integrations, provider SDKs, and real webhook signature verification.
- Authentication, authorization, multi-tenancy, and per-tenant quota/rate limiting.
- A UI or template authoring API (catalog is seeded and operator-managed).
- Campaign orchestration, audience segmentation, digests, attachments, and localization beyond the `locale` field.
- Exactly-once delivery (impossible end-to-end without provider cooperation; the design targets at-least-once plus provider idempotency keys).

**Next steps for a production deployment**

1. **Provider adapters:** implement `ChannelSender` for real providers, make simulated senders conditional on a profile/property, configure connect/read timeouts so they stay well under `lease-duration`, and honor the provider idempotency key.
2. **Receipt ingestion:** per-provider webhook controllers with signature verification, payload normalization, and conversion to the internal receipt command.
3. **PostgreSQL verification:** run the schema and integration suite against real PostgreSQL (e.g. Testcontainers) in CI.
4. **Identity and isolation:** API authentication, tenant scoping of recipient ids, idempotency keys, and rate limits; restrict recipient PII to authorized services; encrypt `plan_json` and define retention/erasure policies.
5. **Shared resilience controls:** distributed circuit breakers/rate limiters (Resilience4j + Redis) and per-recipient frequency caps to prevent notification fatigue.
6. **Catalog management:** versioned policy/template revisions with validation, audit, and safe rollout (the `policy_version` column is already stored on each notification).
7. **Operations:** dashboards and alerts on queue age (`next_run_at` lag), due backlogs, breaker state, fallback/retry rates, timeout rates, and lease-loss counts; load-test multi-instance polling and consider partitioning the due-scan index.
8. **Tracing:** OpenTelemetry spans across intake → send → receipt, using notification/attempt ids as correlation keys (never message content).

---

## Project layout

```text
.
├── pom.xml
├── mvnw / mvnw.cmd / .mvn/wrapper/        # Maven Wrapper (Maven 3.9.11)
├── Dockerfile / .dockerignore / compose.yaml
├── .github/workflows/auto-merge.yml       # PR test + squash auto-merge workflow
├── tools/dashboard.mjs                    # Interactive zero-dependency terminal UI dashboard
├── src/main/java/io/github/notificationengine/
│   ├── NotificationEngineApplication.java
│   ├── api/            # REST controllers, DTOs, mapper, RFC 9457 error handling
│   ├── bootstrap/      # CatalogSeeder, DemoDataSeeder
│   ├── channel/        # ChannelGateway, circuit breaker, simulated senders
│   ├── config/         # EngineProperties, ClockConfig
│   ├── domain/         # Notification aggregate, attempts, events, policies, templates, enums
│   ├── repository/     # JDBC repositories (NamedParameterJdbcTemplate / JdbcTemplate)
│   ├── service/        # Intake, workflow, worker, receipts, quiet hours, rendering, metrics
│   └── util/           # DestinationMasker, TextUtils
├── src/main/resources/
│   ├── application.yml
│   ├── application-postgres.yml
│   └── db/migration/V1__init.sql
└── src/test/java/io/github/notificationengine/
    ├── *IntegrationTest.java              # End-to-end tests against H2 + MockMvc
    ├── support/                           # IntegrationTestBase, MutableClock, TestClockConfig
    ├── service/ channel/ domain/ util/    # Unit tests
```
