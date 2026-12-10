# ADR-0005: A transaction message gets one reply decision, made in one place

| Field | Value |
|-------|-------|
| **Status** | Proposed (2026-12-10), implemented on `refactor/transaction-lifecycle`, awaiting review of this record |
| **Deciders** | to be filled in at review |
| **Technical story** | No ticket (tracker link to be filled in at review) |
| **Service** | `sotres` (So-T-Res, ISO 8583 to REST API) |
| **Branch** | `refactor/transaction-lifecycle` against `master` |
| **Diff scope** | all commits of the branch, no database migration |

---

## Context

What the acquirer was told about a transaction was decided in the participant, in the REST sender strategy and in the response sender. Nothing guaranteed one outcome per message, and each path ended the observation and the span on its own. The reply rules sat inside the REST strategy, so a second protocol would have had to copy them.

| Ticket | Need | Why |
|--------|------|-----|
| - | At most one reply per message | Two answers to one request leave the acquirer with contradicting outcomes |
| - | The reply rules must not depend on the outbound protocol | A second protocol must behave the same |
| - | Observation and span must end exactly once on every path | A path that forgets leaks them |

**Environment:** Java 25, Spring Boot 4.1.1, servlet MVC with virtual threads, jReactive-8583 on Netty with j8583. This record changes how ADR-0004 D5 is carried out: a failure now reaches the reply policy.

### Affected features and services

| Feature | Main classes | External service touched |
|---------|--------------|--------------------------|
| Reply decision | `TransactionReplyPolicy`, `ReplyDecision`, `HostResult`, `IsoResponseSender` | ISO server |
| Message lifecycle | `TransactionLifecycle`, `TransactionProcessorParticipant` | downstream REST, ISO server |
| Outbound protocol | `SenderProtocolStrategy`, `RestProtocolStrategy` | downstream REST |

---

## Decision

| # | Ticket | Decision | Summary |
|---|--------|----------|---------|
| **D1** | - | A reply is a value | `Answer` or `Silent`, carried out by `IsoResponseSender.execute`, which writes at most once per message |
| **D2** | - | One module decides | `TransactionReplyPolicy` holds every rule, from refusal to the host's answer |
| **D3** | - | A sender strategy only sends | `handleResponse` and `handleError` are removed from the interface. **Breaking change** |
| **D4** | - | The policy reads a neutral host result | `ResponseContext` keeps its shape and implements `HostResult`. Handler hooks are unchanged |
| **D5** | - | One lifecycle owns tracing and cleanup | Observation and span end in one place; the bulkhead permit is released there |
| **D6** | - | The sender keeps its guard against answering a reply | A handler may write a reply itself, so the guard stays at the point of writing |

### Reply rules

The rules are unchanged except the last row.

| Condition | Result |
|-----------|--------|
| A response message, callback replies included | never answered |
| Request while not signed on | `91` |
| Request with a malformed amount, product indicator or fee | `30` |
| No handler for the selector | `92` |
| No bulkhead permit, or the executor rejects a request | `96` |
| Handler failure, unreadable configuration or host timeout | silent |
| Other failure to reach the host, empty host answer, or a failure while processing it | `96` |
| Host code listed as silent | silent |
| Any other host code | mapped, passed through if unmapped, `96` if blank |
| A failure after a reply was written | **changed:** only logged. Before, a host answer could be followed by a `96` |

### Breaking changes

| Removed or changed | Replacement |
|--------------------|-------------|
| `SenderProtocolStrategy.handleResponse`, `handleError` | `TransactionReplyPolicy`; a strategy reports through its return value and its exception |
| A second reply from a handler or strategy | Dropped and logged at `WARN` |

---

## Options Considered

| # | Option | Status | Reason |
|---|--------|--------|--------|
| **D1** | A decision value carried out once | **Chosen** | The write has one place that can refuse a second one |
| | Keep direct sends and guard each caller | Rejected | The guard has to be remembered at every new call |
| **D2** | One policy for all protocols | **Chosen** | Rules are written and tested once |
| | A policy per strategy | Rejected | Copies the rules for every protocol |
| **D4** | A small interface on `ResponseContext` | **Chosen** | Handlers keep working, and `populateResponse` changes are still seen |
| | A protocol neutral response model | Rejected | Breaks the handler hooks without a second protocol to shape it |
| **D5** | A separate lifecycle class | **Chosen** | How a message runs and what it is answered change for different reasons |
| | Put tracing and bulkhead into the policy | Rejected | Mixes both concerns |
| **D6** | Keep the guard in the sender | **Chosen** | Protects callers that write directly |
| | Move it into the policy only | Rejected | A handler writing in a callback flow would answer a reply |

---

## Consequences

### Positive

| # | Positive effect | Related decisions |
|---|-----------------|-------------------|
| P1 | The reply rules are read and tested in one place | D2 |
| P2 | A new protocol needs only `send` | D3 |
| P3 | Cleanup cannot be forgotten on a new path | D5 |

### Negative

| # | Negative effect | Related decisions |
|---|-----------------|-------------------|
| N1 | Custom strategies no longer compile and cannot change the reply rules | D2, D3 |
| N2 | Two log messages moved to the logger of `TransactionLifecycle` | D5 |
| N3 | `HostResult` has a single implementation until a second protocol exists | D4 |

### Known limitations

| Limitation | Note |
|------------|------|
| A handler that declines and returns instead of throwing still lets the request reach the host, whose answer is then not written | Always throw after declining; see the developer guide, section 9 |
| A handler failure or a host timeout is logged but not recorded as an error on the observation | Unchanged behaviour |
| A transport that reports a timeout with its own exception type is answered `96` | Add the type to the policy |

### Configuration and schema changes

| Item | Value | Note |
|------|-------|------|
| None | - | - |

### Actions before deployment

| # | Action | Owner | Reason |
|---|--------|-------|--------|
| 1 | Move custom reply handling out of any `SenderProtocolStrategy` | Dev | The methods are gone (D3) |
| 2 | Check handlers that write a decline and then return | Dev | The host's answer is now dropped |
| 3 | Check alerts that filter on the logger name of the participant | Ops | (D5) |

---

## Review Date

| Item | Value |
|------|-------|
| **Review on** | 2027-03-10 (proposed) |
| **Triggers for an earlier review** | the `already answered` warning; a second outgoing protocol |
| **Open questions** | Should a declined transaction stop before it reaches the host? |

---

## References

| Document | Path |
|----------|------|
| Intake rules and silent codes | `docs/adr/0002-transaction-intake-rules-silent-response-codes-and-configuration-load-behaviour.md` |
| Inbound classification | `docs/adr/0004-inbound-messages-classified-once.md` |
| Developer guide | `docs/DEVELOPER_GUIDE.md` |

Verification: `mvn clean verify` on 2026-12-10 ran 823 tests without failures, with the coverage and PMD gates met.
