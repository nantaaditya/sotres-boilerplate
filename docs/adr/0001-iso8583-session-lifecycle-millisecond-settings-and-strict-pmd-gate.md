# ADR-0001: ISO8583 session lifecycle (reconnect, sign-on, echo), time settings in milliseconds, and a PMD gate without a baseline

| Field | Value |
|-------|-------|
| **Status** | Proposed (2026-12-05), branch pushed, awaiting pull request review and merge |
| **Deciders** | to be filled in at review |
| **Technical story** | No ticket (tracker link to be filled in at review) |
| **Service** | `sotres` (So-T-Res, ISO 8583 to REST API) |
| **Branch** | `chore/pmd-gate` against `origin/master` |
| **Diff scope** | 26 commits, 92 files, +2648/−426 (including the earlier ADR and diagram commits), no database migration |

---

## Context

The connection to the ISO server had no defined session lifecycle: a failed first connection broke startup, a sign-on after reconnect was not guaranteed, and transactions were processed without an approved session. Time settings also used mixed units, and the build did not guard code quality.

| Ticket | Problem on `origin/master` | Consequence |
|--------|----------------------------|-------------|
| - | A failed first connection threw an exception while Netty kept reconnecting | The process was left with Tomcat and the database closed, while the host saw a live connection |
| - | Sign-on was not repeated until approved, and a sign-off did not hold back transactions | The application could work without a valid session |
| - | A message without a TLV DE48 failed during selector creation | The sign-on reply was never processed |
| - | The idle timer was never installed, and some time variables used seconds | Misleading configuration, and no keepalive when the scheduled echo was off |
| - | There was no static analysis gate | New violations did not fail the build |

**Environment:** Java 25, Spring Boot 4.1.1, servlet MVC with virtual threads, jReactive-8583 1.5.1 transport on Netty, PostgreSQL. The Netty event loop must not be blocked.

### Affected features and services

| Feature | Main classes | External service touched |
|---------|--------------|--------------------------|
| Connection and startup | `CoreConfiguration`, `ConnectionMonitor`, `EnhancedIsoClient` | ISO server |
| Network session | `SignOnManager`, `EchoTracker`, `NetworkService`, `NetworkProcessorParticipant` | ISO server |
| Inbound and outbound transactions | `TransactionProcessorParticipant`, `EnhancedIsoClient` | ISO server, downstream REST |
| Time settings | `IsoMessageNetworkConfiguration`, `AsyncTaskConfiguration`, `CaffeineCacheHelper` | - |
| Build quality | `pom.xml`, `config/pmd/ruleset-gate.xml`, `BaseClient` | - |

---

## Decision

Eleven decisions were made. Session state terms: **Signed On** means the session is approved, **Not Signed On** means it is not yet approved and is recovered automatically, **Signed Off** means it is held deliberately until a sign-on. Reasons and alternatives are in *Options Considered*.

| # | Ticket | Decision | Summary |
|---|--------|----------|---------|
| **D1** | - | The application starts while the ISO server is unreachable | The first attempt is awaited but need not succeed; reconnecting is left to the library every `RECONNECT_INTERVAL`, and `ConnectionMonitor` logs each attempt |
| **D2** | - | A sign-on is sent after every established connection and repeated until approved | `SignOnManager`, `AUTO_SIGN_ON_ENABLED`, `SIGN_ON_RETRY_INTERVAL`; a decline is logged as WARN with DE39. A sign-on requested while already Signed On is sent once, and its decline does not drop the session |
| **D3** | - | A sign-off holds back messages without closing TCP | Only a manual sign-on or a sign-on request from the host lifts it, also after a reconnect; the state is not kept across a restart |
| **D4** | - | Transactions are refused while not signed on | Inbound requests are answered with DE39 `91`, outbound sends are rejected; responses to earlier requests and `08xx` messages still pass |
| **D5** | - | Sign-on replies are matched by STAN (DE11) | Only replies to unanswered attempts count, up to the last 20 STANs |
| **D6** | - | Every echo waits for its reply | After `ECHO_MAX_FAILURE` consecutive failures the session becomes Not Signed On and the sign-on is repeated |
| **D7** | - | The application installs its own idle timer | `IdleStateHandler` in milliseconds (`NETWORK_IDLE_TIMEOUT`), sending an `0800` echo with DE70 `301` |
| **D8** | - | All time variables are in milliseconds | Five `*_SECONDS` variables are renamed; `TIME_OUT_SECOND` becomes `NETWORK_TIME_OUT` and the old name is still read |
| **D9** | - | PMD gate in `mvn verify` without a baseline | Ruleset `config/pmd/ruleset-gate.xml`; `createRestSender` becomes `final`, `IsoCallbackConstant.MTIs` becomes `MTIS` |
| **D10** | - | One instance per ISO server | Session state is held in memory; the ISO server treats the old connection as invalid when a new one arrives |
| **D11** | - | The `healthy` health detail is removed | `UP`/`DOWN` and `connected` follow the TCP connection, `signOn` follows the session |

Supporting fixes without a design choice: messages with an empty or non-TLV DE48 are no longer dropped; error handlers keep working when an exception has no message; a non-positive `SIGN_ON_RETRY_INTERVAL`, `ECHO_MAX_FAILURE` or `NETWORK_IDLE_TIMEOUT` fails startup; a failure to save a dead letter is logged with the `requestId`.

---

## Options Considered

| # | Option | Status | Reason |
|---|--------|--------|--------|
| **D1** | Stay up and let the library reconnect | **Chosen** | Matches the plan to retry the host connection automatically |
| | Fail fast: shut the client down and exit | Rejected | Retrying would depend on a restart by the orchestrator |
| | A custom retry mechanism | Rejected | The library already retries; another layer risks duplicate connections |
| **D2** | Retry until approved | **Chosen** | A temporary decline from the host does not end the sign-on effort |
| | Retry only until any reply arrives | Rejected | A single decline would leave the application never signed on without manual action |
| | A decline while Signed On drops the session | Rejected | One manual request could stop all transactions; a dead session is already detected by the echo |
| **D3** | TCP stays open, messages are not forwarded | **Chosen** | Decided behaviour for a sign-off from either direction |
| | Close the TCP connection on sign-off | Rejected | It was decided that the connection stays open |
| | Keep the sign-off state across a restart | Rejected | Decided as not needed |
| **D4** | Refuse all transaction requests, including reversals and advices | **Chosen** | The ISO server resends them |
| | Let reversals and advices through | Rejected | Not needed because the ISO server retries |
| **D5** | Keep every unanswered STAN | **Chosen** | A late reply does not undo an approved session |
| | Match only the last STAN | Rejected | A host that is always slower than the retry interval would never be approved |
| | Accept replies without matching | Rejected | A late decline would sign the application off after retries had stopped, refusing every transaction |
| **D6** | Track echo replies and sign on again after N failures | **Chosen** | An unresponsive session is detected and recovered |
| | Alternative not documented, to be filled in at review | - | - |
| **D7** | An own timer and the application's `0800` echo | **Chosen** | Same format as other network messages, and no dependency on the library's echo listener |
| | Enable the library's built-in timer | Rejected | It is only installed together with the library's echo listener, with an `0804` heartbeat without DE70 |
| | Use `network.time-out` as the idle timeout | Rejected | Waiting for a reply and a silent period differ, and the idle value must exceed `ECHO_INTERVAL` |
| **D8** | New names without a fallback for the `*_SECONDS` variables | **Chosen** | An old value in seconds can never be read as milliseconds |
| | Fall back to the old names | Rejected | A number of seconds would be read as milliseconds; a fallback is only safe for `TIME_OUT_SECOND`, which was already in milliseconds |
| **D9** | Full gate after clearing every violation | **Chosen** | Any violation of a gate rule fails the build |
| | Keep a baseline | Rejected | Used as a first stage; new violations of an already listed rule in the same class passed |
| | Add `AvoidCatchingGenericException` to the gate | Rejected | Kept as a review signal only |
| **D10** | One instance per ISO server | **Chosen** | The ISO server handles invalidating the old connection, and a sign-off precedes a rolling deployment |
| | Several instances for one ISO server | Rejected | Not allowed |
| **D11** | Remove `healthy` | **Chosen** | Its value depended on the order of events rather than on state; `connected` and `signOn` are enough |
| | Make `UP`/`DOWN` follow the sign-on | Rejected | The application is an ISO8583 client: TCP can be connected before the sign-on starts |

---

## Consequences

### Positive

| # | Positive effect | Related decisions |
|---|-----------------|-------------------|
| P1 | An ISO server that is down during a deployment no longer breaks startup | D1 |
| P2 | The session recovers by itself after a dropped connection, a temporary decline or failed echoes | D2, D6 |
| P3 | Transactions are not processed outside an approved session | D3, D4 |
| P4 | Late replies, or replies from an old connection, do not change the session state | D5 |
| P5 | A silent connection still carries traffic when the scheduled echo is disabled | D7 |
| P6 | One unit for all time variables | D8 |
| P7 | The build guards code quality automatically | D9 |

### Negative

| # | Negative effect | Related decisions |
|---|-----------------|-------------------|
| N1 | `/actuator/health` stays `UP` while Not Signed On or Signed Off because the status follows the TCP connection; the session is only visible in the `signOn` detail, which does not tell the two apart | D1, D3, D4 |
| N2 | Reversals and advices are also refused while not signed on, so completing them waits for the ISO server to retry | D4 |
| N3 | A host that does not return the same DE11 is never considered to have approved the sign-on | D5 |
| N4 | After a restart the sign-off state is lost and the automatic sign-on runs again | D3 |
| N5 | Five old variables are ignored without a warning, and the old YAML keys are no longer recognised | D8 |
| N6 | Subclasses that override `createRestSender` or use `MTIs` no longer compile | D9 |
| N7 | Monitoring that reads the `healthy` detail loses that field | D11 |
| N8 | There is no standby instance for an ISO server | D10 |
| N9 | During a rolling deployment, transactions are answered with DE39 `91` from the old pod's sign-off until the new pod is Signed On | D3, D4, D10 |

Part of the work for D9 (splitting one `catch` into two, and one suppression) only satisfies PMD rules without changing behaviour.

For N1, both a `DOWN` status while not signed on (the instance risks removal by the load balancer or a restart by the liveness probe) and a separate health group for the ISO session were considered. It was decided to keep the current behaviour.

### Knowingly accepted risks

| Risk | Reason for accepting |
|------|----------------------|
| `GET /internal-api/network/sign-off` has no authentication and can stop all transactions | Governed by an SOP for now |
| During a rolling deployment the Signed Off pod still holds TCP and reconnects if dropped | The server is assumed to move the connection only when the new pod is Signed On, and a Signed Off pod sends no sign-on |
| Replies to idle echoes are not tracked, so without the scheduled echo a failed session is not detected | Failure tracking is handled by the scheduled echo, which is enabled by default |
| Idle echoes are still sent during a manual sign-off | `08xx` messages are deliberately not held back by a sign-off |

### Configuration and schema changes

| Item | Value | Note |
|------|-------|------|
| `AUTO_SIGN_ON_ENABLED` | `true` | New |
| `SIGN_ON_RETRY_INTERVAL` | `15000` | New, must be above 0 |
| `ECHO_MAX_FAILURE` | `3` | New, must be above 0 |
| `NETWORK_IDLE_TIMEOUT` | `60000` | New, must be above 0 |
| `NETWORK_TIME_OUT` | `15000` | Replaces `TIME_OUT_SECOND`, the old name is still read |
| `ASYNC_KEEP_ALIVE` | `30000` | Replaces `ASYNC_KEEP_ALIVE_SECONDS` |
| `TRANSACTION_KEEP_ALIVE` | `60000` | Replaces `TRANSACTION_KEEP_ALIVE_SECONDS` |
| `TRANSACTION_RESPONSE_KEEP_ALIVE` | `60000` | Replaces `TRANSACTION_RESPONSE_KEEP_ALIVE_SECONDS` |
| `CONTEXT_CACHE_TTL` | `60000` | Replaces `CONTEXT_CACHE_TTL_SECONDS` |
| `ADDITIONAL_CONTEXT_CACHE_TTL` | `60000` | Replaces `ADDITIONAL_CONTEXT_CACHE_TTL_SECONDS` |
| `keep-alive-millis`, `expire-after-write-millis` | - | YAML keys replacing the `-seconds` versions |

### Rolling deployment flow

| Step | Event | Old pod state | New pod state |
|------|-------|---------------|---------------|
| 1 | The server sends a sign-off to the old pod | Signed Off, still holding TCP | not started |
| 2 | The new pod is started until its sign-on is approved; the server moves the connection to it | Signed Off | Signed On |
| 3 | The old pod is stopped | stopped | Signed On |

If the new pod fails to become Signed On, the old pod stays Signed Off until a manual sign-on or one from the server.

### Actions before deployment

| # | Action | Owner | Reason |
|---|--------|-------|--------|
| 1 | Rename the five `*_SECONDS` variables and convert their values in every environment | Ops | Old values are ignored and defaults apply |
| 2 | Update any own YAML keys to the `-millis` versions | Dev | Old keys leave caches without a TTL and a keep-alive of 0 |
| 3 | Check derived projects that override `createRestSender` or use `MTIs` | Dev | Compile-time breaking change |
| 4 | Alert on the `signOn` detail of `/actuator/health` | Ops | An `UP` status does not mean transactions are accepted |
| 5 | Define an SOP for the use of `/internal-api/network/**` | Ops | The sign-off endpoint is not authenticated yet |
| 6 | Follow the rolling deployment flow above, with one active pod outside the switch window | Ops | D10 |
| 7 | Remove any use of the `healthy` detail from monitoring | Ops | D11 |

---

## Review Date

| Item | Value |
|------|-------|
| **Review on** | 2027-03-05 (proposed) |
| **Triggers for an earlier review** | A spike of DE39 `91`; repeated `sign on declined` or `ignoring sign on response` logs; failing transactions while health is `UP`; the host complaining about echoes during a sign-off |
| **Open questions** | Does the host really move the connection only when the new pod is Signed On, rather than when its TCP connection opens? May idle echoes be sent during a sign-off? When will the internal endpoints get authentication? |

Still open outside these decisions: a failure to load configuration at startup is only logged (`SystemPropertiesServiceImpl`), and a malformed `retryable-exceptions` entry is skipped without a warning (`RetryConfiguration`).

---

## References

| Document | Path |
|----------|------|
| Developer guide | `docs/DEVELOPER_GUIDE.md` |
| Environment variables | `docs/ENVIRONMENT_VARIABLES.md` |
| API reference | `docs/API_REFERENCE.md` |
| Network session diagram | `.diagram/sotres_network.puml` |
| PMD gate ruleset | `config/pmd/ruleset-gate.xml` |
| PMD report ruleset | `config/pmd/ruleset-report.xml` |

Verification: `mvn clean verify` on 2026-12-05 ran 621 tests without failures, with the coverage and PMD gates met.
