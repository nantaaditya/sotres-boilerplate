# ADR-0002: Transaction intake rules, silent downstream response codes, and behaviour on missing configuration

| Field | Value |
|-------|-------|
| **Status** | Proposed (2026-12-05), implemented and merged to `master` in pull request #4, awaiting review of this record |
| **Deciders** | to be filled in at review |
| **Technical story** | No ticket (tracker link to be filled in at review) |
| **Service** | `sotres` (So-T-Res, ISO 8583 to REST API) |
| **Branch** | `fix/message-handling-defects` against `chore/pmd-gate` |
| **Diff scope** | 3 commits, 23 files, +617/−184 (including the translation of ADR-0001), no database migration |

---

## Context

Incomplete messages were not rejected deliberately: they failed with exceptions or produced wrong values further down. There was also no way to leave a particular issuer answer unanswered so that the acquirer drives a reversal.

| Ticket | Problem before this change | Consequence |
|--------|----------------------------|-------------|
| - | A request without DE4 threw a `NullPointerException`, and a malformed DE4 became `Double.MIN_VALUE` | No defined answer, or a meaningless amount sent downstream |
| - | An outbound send without DE48 registered a `null` correlation key | The reply could not be correlated |
| - | Every downstream answer produced an ISO reply | The acquirer could not be left to reverse for selected issuer codes |
| - | The DE28 fee lost its last digit | Wrong fee and total amount |
| - | A saturated executor answered `96` to replies, and a reload kept deleted configuration rows | Unexpected messages to the host, and stale routing or masking settings |

**Environment:** Java 25, Spring Boot 4.1.1, servlet MVC with virtual threads, jReactive-8583 on Netty, PostgreSQL. Configuration groups are read from the `system_properties` table into memory. This record extends D4 of ADR-0001.

### Affected features and services

| Feature | Main classes | External service touched |
|---------|--------------|--------------------------|
| Inbound intake | `TransactionProcessorParticipant`, `IsoFieldHelper`, `RequestContextHelper` | ISO server |
| Outbound send | `EnhancedIsoClient`, `CorrelationRegistry` | ISO server |
| Downstream answer | `RestProtocolStrategy`, `ConfigGroup` | downstream REST, ISO server |
| Configuration and dead letters | `SystemPropertiesServiceImpl`, `DeadLetterProcessServiceImpl` | PostgreSQL |
| Logging context | `IsoCallbackResponseHandler`, `TracerHelper` | - |

---

## Decision

Six decisions were made. Reasons and alternatives are in *Options Considered*.

| # | Ticket | Decision | Summary |
|---|--------|----------|---------|
| **D1** | - | An incomplete inbound transaction request is refused with DE39 `30` | A request needs a numeric DE4 and a non-blank `PI` tag in a TLV DE48. A request received while not signed on is answered `91` first. Replies are never refused, and network messages are exempt |
| **D2** | - | An outbound transaction without a `PI` tag is rejected before it is sent | `EnhancedIsoClient.send` and `sendWithCallback` throw `IllegalArgumentException` before anything is registered or written |
| **D3** | - | Selected downstream response codes get no ISO reply | `system_properties` group `response`, property `silent_codes` (`SILENT_RESPONSE_CODE`), matched against the issuer's code before `RESPONSE_MAPPING`; an empty list means none. Other failures while processing an answer still reply `96` |
| **D4** | - | No built-in masking list | Field masking comes from configuration only; empty configuration means no masking |
| **D5** | - | A failure to load configuration at startup stays a log entry | The application starts without the failed configuration |
| **D6** | - | A currency with 0 decimals keeps its current conversion | `RequestContextHelper.convertAmount` returns `0` for it. *Replaced by ADR-0003 D9* |

Defect fixes without a design choice: every digit of the DE28 fee is read; a saturated executor answers `96` only to requests; a reload replaces a whole configuration group and keeps the loaded values if the query fails; a dead-letter `execute` that throws counts as a failed attempt; a response without DE48 is classified as orphan; the callback handler restores the event loop MDC after each message.

---

## Options Considered

| # | Option | Status | Reason |
|---|--------|--------|--------|
| **D1** | Refuse with DE39 `30` | **Chosen** | A request without DE4 must be rejected, and DE48 is always present on transactions |
| | Require DE4 only on financial messages | Rejected | Raised while planning; the rule was applied to every transaction request |
| | Apply the same rule to network messages | Rejected | They do not carry these fields |
| **D2** | Throw to the caller before sending | **Chosen** | Without DE48 there is no usable correlation id |
| | Alternative not documented, to be filled in at review | - | - |
| **D3** | A configurable list of silent codes, plus the existing silence on timeout | **Chosen** | Silence is wanted only on a timeout or on particular issuer codes |
| | Stay silent on any failure after a successful downstream call | Rejected | It was decided that such failures keep answering `96` |
| **D4** | Configuration only | **Chosen** | It was decided that no built-in list is needed |
| | A built-in minimum list that configuration can only extend | Rejected | Decided as not needed |
| **D5** | Keep the current behaviour | **Chosen** | Decided to leave it as it is; no further reason was recorded |
| | Fail the startup | Rejected | No reason recorded |
| | Stay up, retry loading, and answer `91` until loaded | Rejected | No reason recorded |
| **D6** | Leave the conversion unchanged | **Chosen** | Decided to leave the result `0`; no further reason was recorded |
| | Alternative not documented, to be filled in at review | - | - |

---

## Consequences

### Positive

| # | Positive effect | Related decisions |
|---|-----------------|-------------------|
| P1 | Incomplete requests get a defined answer before any processing | D1 |
| P2 | An outbound message that cannot be correlated is never sent | D2 |
| P3 | Operations can change which issuer codes stay unanswered without a deployment, by reloading configuration | D3 |

### Negative

| # | Negative effect | Related decisions |
|---|-----------------|-------------------|
| N1 | Reversals and advices without DE4 or `PI` are refused | D1 |
| N2 | Handlers registered on a selector ending in `-NA` can no longer be reached by inbound transactions | D1 |
| N3 | Existing callers that send outbound transactions without `PI` now get an exception | D2 |
| N4 | A transaction answered with a silent code gets no reply, so the acquirer waits until its own timeout | D3 |
| N5 | A currency configured with 0 decimals sends amount `0` downstream | D6 |

### Knowingly accepted risks

| Risk | Reason for accepting |
|------|----------------------|
| If configuration fails to load, response mapping, silent codes and field masking are empty: downstream answers become `96`, including successful ones, and card data is logged unmasked | Decided to keep the behaviour (D4, D5) |
| A deployment without masking configuration logs card data unmasked | Masking is the responsibility of the configuration (D4) |

### Configuration and schema changes

| Item | Value | Note |
|------|-------|------|
| `system_properties`: `response` / `silent_codes` | empty | New, comma-separated issuer codes, not seeded in `dml.sql` |

### Actions before deployment

| # | Action | Owner | Reason |
|---|--------|-------|--------|
| 1 | Confirm against real host messages that `0200`, `0400` and `0420` carry a numeric DE4 and a DE48 `PI` tag | Dev | A refused reversal leaves the customer's money unreturned (D1) |
| 2 | Check outbound callers and handlers registered on `-NA` selectors | Dev | Behaviour change (D1, D2) |
| 3 | Seed the masking configuration in every environment and verify it after startup | Ops | There is no built-in list (D4) |
| 4 | Configure `silent_codes` only for codes where the acquirer is expected to reverse, then reload | PO | The transaction gets no reply (D3) |

---

## Review Date

| Item | Value |
|------|-------|
| **Review on** | 2027-03-05 (proposed) |
| **Triggers for an earlier review** | DE39 `30` answers to reversals or advices; configuration load errors in the startup log; unmasked card data found in logs; a request to configure a currency with 0 decimals |
| **Open questions** | Do all reversals and advices from the host carry DE4 and `PI`? Do HTTP error responses from downstream carry issuer codes that should also be silent? |

Known gaps outside these decisions, found by reading the code and not reproduced: a reply that is not classified as a callback reply can still be answered when the bulkhead is saturated or no handler matches; a throw from `isEligibleToBeRetried`, `onSuccess` or `onError` still leaves dead-letter rows in `RETRYING`.

---

## References

| Document | Path |
|----------|------|
| Session lifecycle decisions | `docs/adr/0001-iso8583-session-lifecycle-millisecond-settings-and-strict-pmd-gate.md` |
| Transaction rules | `README.md` |
| Developer guide | `docs/DEVELOPER_GUIDE.md` |
| API reference | `docs/API_REFERENCE.md` |

Verification: `mvn clean verify` on 2026-12-05 ran 653 tests without failures, with the coverage and PMD gates met.
