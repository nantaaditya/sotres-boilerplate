# ADR-0003: One module for reading ISO 8583 fields, and the rules for DE28, DE38, amounts and selectors

| Field | Value |
|-------|-------|
| **Status** | Proposed (2026-12-05), implemented on `refactor/iso-field-module`, awaiting review of this record |
| **Deciders** | to be filled in at review |
| **Technical story** | No ticket (tracker link to be filled in at review) |
| **Service** | `sotres` (So-T-Res, ISO 8583 to REST API) |
| **Branch** | `refactor/iso-field-module` against `master` |
| **Diff scope** | 10 commits touching `src` since `d563594`, 33 files there, +1305/−403, no database migration |

---

## Context

Reading a message was spread over `IsoFieldHelper`, `RequestContextHelper`, `RequestContext` and callers that asked for data elements by number. `RequestContext` and `IsoFieldHelper` depended on each other, and the rules for a missing or unreadable field differed from place to place. Reading the code also showed defects in a few of those rules.

| Ticket | Problem before this change | Consequence |
|--------|----------------------------|-------------|
| - | An approval code of one to five characters threw while DE38 was built | A transaction that succeeded downstream was answered `96` |
| - | No validity rule was defined for DE28 | The amounts sent downstream could differ from what the message meant |
| - | Two handlers could claim the same selector | Which one ran depended on bean order, without a warning |
| - | Matching a message against the response registry built the whole `RequestContext` | Work, and a possible exception, on the event loop for every inbound message |
| - | The number of decimals of a downstream amount did not follow the currency configuration beyond two, and a 0-decimal currency was sent as zero | The amount sent downstream differed from the amount in the message |
| - | `getInvoice()` threw on a DE123 shorter than 20 characters | Code reading the invoice failed on a variable length field |
| - | `RequestContext` and `IsoFieldHelper` called each other, and amounts were parsed as `double` | Field rules had no single owner |

**Environment:** Java 25, Spring Boot 4.1.1, servlet MVC with virtual threads, jReactive-8583 on Netty with j8583. This record extends D1 of ADR-0002 and replaces its D6.

### Affected features and services

| Feature | Main classes | External service touched |
|---------|--------------|--------------------------|
| Field reading | `IsoFields`, `AdditionalData`, `IsoSelector`, `IsoFieldHelper`, `RequestContext`, `RequestContextHelper` | - |
| Inbound intake and routing | `TransactionProcessorParticipant`, `TransactionResponseParticipant` | ISO server |
| Downstream answer | `RestProtocolStrategy` through `IsoFieldHelper.setApprovalCode` | ISO server |
| Callers moved to the module | network, sign-on, correlation, tracing and outbound send classes | - |

---

## Decision

Nine decisions were made. Reasons and alternatives are in *Options Considered*.

| # | Ticket | Decision | Summary |
|---|--------|----------|---------|
| **D1** | - | One module reads a message | `IsoFields` is a view with a named accessor per data element and the rules built on them. `AdditionalData` (DE48) and `IsoSelector` hold what `RequestContext` also needs, so it no longer imports a field helper. **Breaking change**, see below |
| **D2** | - | DE38 is always six characters | A shorter approval code is padded with zeros on the left, a longer one keeps its last six, a blank one becomes `000000` with a `WARN` carrying the RRN, and no approval code leaves DE38 untouched. This applies whatever the response code, declines included |
| **D3** | - | DE28 is `C` or `D` followed by exactly eight digits | A request with any other DE28, including an empty, blank or lowercase one, is refused with DE39 `30`. A reply is never refused: when it carries DE4 it is processed without the fee and a `WARN` is logged |
| **D4** | - | One selector has one handler | The application fails to start when two handlers report the same selector, naming both |
| **D5** | - | Response registry matching derives only the selector | The MTI is checked first and no `RequestContext` is built there |
| **D6** | - | Amounts are computed in `BigDecimal`, and only digits are an amount | A reply whose DE4 is not all digits, including forms a Java number parser accepts, counts as zero. A reply without DE4 still carries no amounts |
| **D7** | - | A short DE123 is read as far as it goes | The first ten characters are the invoice number, the next ten the original invoice number, and what lies beyond the end is absent (`null`). A blank value is split the same way, where it used to be returned whole in both parts |
| **D8** | - | DE48 has one parser with two ways of failing | `AdditionalData.parse` throws, for callers that need the content. `tagsOrEmpty` reads an unparsable value as no tags, for routing. Parsing is all or nothing and nothing is cached |
| **D9** | - | An amount has as many decimals as its currency is configured with | The `currency` / `fractions` entry for DE49 places the decimal point, for 0 decimals as much as for 3, and nothing is rounded. A currency that is not configured uses 2, and a negative count gives zero. Replaces ADR-0002 D6 |

### Breaking change in `IsoFieldHelper`

`IsoFieldHelper` keeps `getMTI`, `isMTIRequest`, `isMTIResponse`, `substring` and `setApprovalCode`. Code built on this project replaces the rest as follows.

| Removed | Replacement |
|---------|-------------|
| `getField(message, number)` | `IsoFields.of(message)` and the named accessor, for example `rrn()` |
| `unpackTLV(raw, 2, 2)` | `AdditionalData.parse(raw)` |
| `packTLV(tags, 2, 2)` | `AdditionalData.pack(tags)` |
| `selectorData(raw)` | `AdditionalData.tagsOrEmpty(raw)` |
| `createSelector(message)` | `IsoFields.of(message).selector()` |
| `createSelector(mti, processingCode, tags)` | `IsoSelector.of(mti, processingCode, rawAdditionalData)` |
| `getCorrelationId(message)` | `IsoFields.of(message).correlationId()` |
| `hasProductIndicator(message)` | `IsoFields.of(message).hasProductIndicator()` |
| `getIsoFeature(message)` | `IsoFields.of(message).isoFeature()` |
| `parse(text)` | `IsoFields.of(message).amountInMinorUnits()` for DE4; no general replacement |

The TLV tag and length sizes are no longer arguments: DE48 is the only user and its layout is fixed at two and two.

---

## Options Considered

| # | Option | Status | Reason |
|---|--------|--------|--------|
| **D1** | Change the interfaces directly and record a breaking change | **Chosen** | It was decided that this is acceptable for the boilerplate at this stage |
| | Keep the old methods as forwarding methods | Rejected | They forwarded only between the two steps of this change and were then removed |
| | Restructure the packages at the same time | Rejected | Left to a later phase |
| **D2** | Pad with zeros, a blank code becoming `000000` | **Chosen** | A transaction that succeeded downstream must not be answered as a failure |
| | Alternative not documented, to be filled in at review | - | - |
| **D3** | Refuse the request with DE39 `30` | **Chosen** | A fee that cannot be read must not silently change the amount |
| | Refuse replies as well | Rejected | Replies are never refused (ADR-0002, D1) |
| | Accept lowercase `c` and `d` | Rejected | Only uppercase was decided to be valid |
| **D4** | Fail the startup | **Chosen** | An ambiguous route is a configuration error that is visible before any traffic |
| | Alternative not documented, to be filled in at review | - | - |
| **D5** | Change the response registry matching only | **Chosen** | The other place that builds the context early is left to a later phase |
| **D6** | Only digits count | **Chosen** | The same rule intake already applies to requests |
| | Keep accepting whatever the Java number parser accepts | Rejected | Such values are not ISO 8583 amounts |
| **D7** | Return what is present | **Chosen** | DE123 is variable length |
| | Alternative not documented, to be filled in at review | - | - |
| **D8** | One parser, two failure treatments | **Chosen** | Routing must not drop network messages that carry something else in DE48, while a caller asking for the content must learn that it is unreadable |
| | Make both lenient or both strict | Rejected | Lenient hides corrupt data from callers; strict breaks routing |
| **D9** | Follow the configured number of decimals | **Chosen** | The configuration states where the decimal point of a currency is |
| | Keep sending zero for a 0-decimal currency | Rejected | It was decided that the configuration applies to it too |
| | Keep rounding to two decimals | Rejected | Amount, fee and total stop adding up for a 3-decimal currency |

---

## Consequences

### Positive

| # | Positive effect | Related decisions |
|---|-----------------|-------------------|
| P1 | The rules for a missing or unreadable field are in one place, with named data elements | D1, D8 |
| P2 | A short approval code reaches the host instead of turning a success into `96` | D2 |
| P3 | A request whose fee cannot be read is refused instead of forwarded | D3 |
| P4 | An ambiguous selector is found at deployment | D4 |
| P5 | Less work and one failure path fewer on the event loop | D5 |
| P6 | The JSON sent downstream, the selector, the correlation id and the amounts are pinned by tests written before the module was introduced, which the module did not need to change | D1, D6, D8 |
| P7 | Amount, fee and total keep the precision of the currency | D9 |

### Negative

| # | Negative effect | Related decisions |
|---|-----------------|-------------------|
| N1 | Code built on this project that uses the removed methods no longer compiles | D1 |
| N2 | A data element without an accessor in `IsoFields` needs one added | D1 |
| N3 | Requests, including reversals and advices, with a DE28 that was tolerated before are now refused | D3 |
| N4 | A deployment with two handlers on one selector no longer starts | D4 |
| N5 | A reply whose DE4 is not all digits is treated as having no readable amount | D6 |
| N6 | Downstream receives a different number of decimals for currencies not configured with 2, and a real amount where a 0-decimal currency used to send zero | D9 |

### Known limitations

| Limitation | Note |
|------------|------|
| `TransactionProcessorParticipant` still builds the whole request context before handing off, so a faulty currency configuration still fails there | To be addressed in a later phase (D5) |
| The duplicate check covers the selectors the handlers report when the participant is constructed, not selectors composed afterwards | D4 |
| `RequestContext` still depends on `DateTimeHelper` | One-way dependency |
| `IsoFields` and `IsoFieldHelper` refer to each other inside the `helper` package | To be tidied with the package restructuring (D1) |

### Configuration and schema changes

| Item | Value | Note |
|------|-------|------|
| `system_properties`: `currency` / `fractions` | unchanged key | The values now decide the decimals of every amount sent downstream (D9) |

### Actions before deployment

| # | Action | Owner | Reason |
|---|--------|-------|--------|
| 1 | Confirm against real host messages that DE28, whenever present, is nine characters: `C` or `D` followed by eight digits, including on `0420` | Dev | A refused reversal leaves the customer's money unreturned (D3) |
| 2 | Check that no two handlers report the same selector | Dev | The application would not start (D4) |
| 3 | Update derived code that uses the removed methods | Dev | Breaking change (D1) |
| 4 | Confirm with the acquirer that `000000` in DE38 on a decline is not read as an authorization | Dev | A blank approval code used to leave DE38 as spaces (D2) |
| 5 | Check the configured decimals of every currency, and that downstream accepts amounts with that many | Dev | Behaviour change for currencies not configured with 2 (D9) |

---

## Review Date

| Item | Value |
|------|-------|
| **Review on** | 2027-03-05 (proposed) |
| **Triggers for an earlier review** | DE39 `30` answers to requests carrying DE28; the `DE28 is not C or D` warning (for a request it is logged just before the refusal); the `failed to parse` error on DE4; blank approval code warnings; a second outgoing protocol or message format |
| **Open questions** | Does the host ever send an empty or lowercase DE28? Does any reply from the host carry a DE4 that is not all digits? |

---

## References

| Document | Path |
|----------|------|
| Intake rules | `docs/adr/0002-transaction-intake-rules-silent-response-codes-and-configuration-load-behaviour.md` |
| Developer guide | `docs/DEVELOPER_GUIDE.md` |
| Transaction rules | `README.md` |

Verification: `mvn clean verify` on 2026-12-05, including D9, ran 748 tests without failures, with the coverage and PMD gates met. D9 changed two rows of the pinning tests (currencies with 3 and 0 decimals); the rest are as written before the module.
