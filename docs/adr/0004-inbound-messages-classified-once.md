# ADR-0004: Inbound ISO 8583 messages are classified once, on the thread that handles them

| Field | Value |
|-------|-------|
| **Status** | Proposed (2026-12-06), implemented on `refactor/inbound-classification`, awaiting review of this record |
| **Deciders** | to be filled in at review |
| **Technical story** | No ticket (tracker link to be filled in at review) |
| **Service** | `sotres` (So-T-Res, ISO 8583 to REST API) |
| **Branch** | `refactor/inbound-classification` against `master` |
| **Diff scope** | all commits of the branch, no database migration |
| **Superseded in part** | D5 and N6 name `SenderProtocolStrategy.handleError`, which ADR-0005 removed: the failure now reaches `TransactionReplyPolicy` |

---

## Context

Whether a message was a new request, a callback reply or a response registry reply was decided in several places: a pipeline handler, which passed its result on through the channel, and two participants that each checked the response registry again. The routing rules had no single owner and could not be tested on their own.

| Ticket | Need | Why |
|--------|------|-----|
| - | The classification has to belong to one message | Handling must not depend on what else is on the connection |
| - | A correlation has to be completed once, by one owner | Its outcome is reported and used downstream |
| - | What may count as a reply has to be defined, and what happens to one nothing claims | Requests and replies are handled differently |
| - | Building the request context has to happen where failures are handled | It reads configuration |
| - | Recording an error must not change the outcome of a call | Callers rely on the documented response codes |

**Environment:** Java 25, Spring Boot 4.1.1, servlet MVC with virtual threads, jReactive-8583 on Netty with j8583. This record changes how ADR-0002 D1 and ADR-0003 D5 are carried out.

### Affected features and services

| Feature | Main classes | External service touched |
|---------|--------------|--------------------------|
| Inbound classification | `InboundDispatcher`, `InboundClassifier`, `InboundMessage`, `InboundKind` | ISO server |
| Handling | `TransactionProcessorParticipant`, `TransactionResponseParticipant`, `NetworkProcessorParticipant` | downstream REST, ISO server |
| Outbound correlation | `EnhancedIsoClient`, `CorrelationRegistry`, `ObservationHelper` | ISO server |

---

## Decision

| # | Ticket | Decision | Summary |
|---|--------|----------|---------|
| **D1** | - | One listener classifies and routes | `InboundDispatcher` asks `InboundClassifier` once and passes the message and the result, as a value, to one participant on the same thread. **Breaking change**, see below |
| **D2** | - | Only a response MTI can be a reply | A request is processed as a request even when its selector is listed |
| **D3** | - | Each registry type reads only its own selector list | `callback_selector` in `CALLBACK` mode, `response_selector` in `RESPONSE` mode |
| **D4** | - | A reply that the active list does not hold is only recorded | Logged at `ERROR` and observed with `92`; no handler, no downstream call. A message with a response MTI is never written back, whatever decides to answer it |
| **D5** | - | The request context is built on the worker | A failure reaches `handleError` and the observation is stopped. Intake refusals need only the message fields |
| **D6** | - | An error without a message is recorded under its class name | So that recording it cannot replace the result with another exception |
| **D7** | - | Configuration is loaded while the application context is built | The ISO client cannot connect before the routing lists are there. A failed load stays a log entry (ADR-0002 D5) |

### Breaking changes

| Removed or changed | Replacement |
|--------------------|-------------|
| `IsoCallbackResponseHandler`, `IsoCallbackConstant` | `InboundClassifier`; network message types are in `IsoFieldHelper` |
| Participants implement `IsoMessageListener` | They are called by `InboundDispatcher` |
| `IsoClientConfigurationRequest.systemPropertiesService` | Not needed any more |

---

## Options Considered

| # | Option | Status | Reason |
|---|--------|--------|--------|
| **D1** | One listener that classifies and routes | **Chosen** | Removes the shared state and the repeated checks |
| | Run the pipeline handler on the same executor as the listeners | Rejected | Keeps the shared attribute and depends on pipeline order |
| **D2** | Response MTI only | **Chosen** | Decided that a request is never a reply |
| | Alternative not documented, to be filled in at review | - | - |
| **D3** | Only the active list | **Chosen** | The other mode has no business with the message |
| | Require the two lists to be disjoint | Rejected | The shipped seed fills both alike |
| **D4** | Record only | **Chosen** | A response is not something to answer |
| | Answer it with a response code | Rejected | For the same reason |
| | Forward it downstream without answering | Rejected | Decided that it must not reach downstream |
| **D5** | Build on the worker | **Chosen** | Failures there are already handled |
| | Leave it before the hand off | Rejected | A failure there is handled by nobody |
| **D6** | Use the class name | **Chosen** | It is the only information such an error carries |
| **D7** | Load while the context is built | **Chosen** | Orders loading before connecting without new coordination |
| | Hold or forward replies until loaded | Rejected | Adds state for a gap that ordering removes |

---

## Consequences

### Positive

| # | Positive effect | Related decisions |
|---|-----------------|-------------------|
| P1 | A message can only be handled according to its own classification | D1 |
| P2 | One place holds the routing rules and can be tested without Netty | D1, D2, D3 |
| P3 | Nothing is written to the host for a message that did not ask for an answer | D2, D4 |
| P4 | A caller in response mode gets `68` on a timeout | D6 |
| P5 | No reply is judged against an empty configuration during startup | D7 |

### Negative

| # | Negative effect | Related decisions |
|---|-----------------|-------------------|
| N1 | A reply missing from the active selector list no longer reaches a handler | D3, D4 |
| N2 | Code built on this project that uses the removed types no longer compiles | D1 |
| N3 | Trace structure differs: classification and handling of a message now share a trace, network messages included | D1 |
| N5 | Startup waits for the configuration query | D7 |
| N6 | `handleError` can be called with no request context when building it failed; custom strategies must allow for that | D5 |
| N4 | The message thread hands work over faster, so under a burst the transaction executor can reach its limit sooner and shed | D5 |

### Known limitations

| Limitation | Note |
|------------|------|
| A callback reply that is shed because the executor is full is not retried | Size `apps.async.configurations.isoTransaction` for the expected bursts |
| A failure to build the request context is not answered to the host | The acquirer's own timeout applies |
| If the initial load fails, every reply counts as unlisted until a reload succeeds | Follows from ADR-0002 D5 and D4 |

### Configuration and schema changes

| Item | Value | Note |
|------|-------|------|
| `system_properties`: `registry` / `callback_selector`, `response_selector` | unchanged keys | Only the list of the active mode counts, and it must hold every expected reply (D3, D4) |

### Actions before deployment

| # | Action | Owner | Reason |
|---|--------|-------|--------|
| 1 | Check that the selector list of the active mode holds every reply the host sends | Dev | An unlisted reply stops at the gateway (D4) |
| 2 | Confirm that the host never answers with a request MTI | Dev | It would be processed as a new transaction (D2) |
| 3 | Check dashboards and alerts that depend on trace structure | Ops | (D1) |
| 4 | Check executor and queue sizes against expected bursts | Ops | (D5) |

---

## Review Date

| Item | Value |
|------|-------|
| **Review on** | 2027-03-06 (proposed) |
| **Triggers for an earlier review** | the `unregistered reply` error; `executor saturated` on replies; a second outgoing protocol |
| **Open questions** | Does the host ever send a reply on a selector that should be handled although it is not listed? |

---

## References

| Document | Path |
|----------|------|
| Intake rules | `docs/adr/0002-transaction-intake-rules-silent-response-codes-and-configuration-load-behaviour.md` |
| Field reading | `docs/adr/0003-iso-field-module-and-field-validity-rules.md` |
| Developer guide | `docs/DEVELOPER_GUIDE.md` |

Verification: `mvn clean verify` on 2026-12-06, including the review follow-ups, ran 763 tests without failures, with the coverage and PMD gates met.
