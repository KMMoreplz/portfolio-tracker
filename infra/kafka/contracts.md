# E4 event contracts

Kafka record header `event-id` contains exactly one canonical lowercase UUID. All messages are UTF-8. Send retries preserve the key, header and payload byte-for-byte; delivery IDs are not financial facts. Fields in v1 are never repurposed. New readers ignore additive optional fields; incompatible shape/meaning uses a different major topic and an explicit cutover. No API credentials, emails, chat credentials, positions or amounts in the wire envelopes.

| Topic | Producer → consumer | Key | Semantics |
| --- | --- | --- | --- |
| `tracked-instruments-changed.v1` | portfolio → market | namespace:epoch | Local revision watermark and snapshot metadata. Portfolio independently checks for changed membership and commits its revision with the outbox. Market reconciles against the authenticated complete snapshot; it never uses events alone to clear inventory. |
| `broker-operation-observed.v1` | broker-sync → portfolio | local account UUID | Committed page, sequence, predecessor digest, last flag, evidence IDs/digests. Includes an envelope for zero observations. Raw evidence stays in owner storage; confirmation requires locally retained matching evidence and explicit adjudication. |
| `broker-import-progress.v1` | broker-sync → portfolio | local account UUID | First immutable terminal: page count, final linked page digest (`chainTip`), and coverage flag. Every page commits its predecessor. Receipt is not reconciliation, even when the import is demonstrably empty. |
| `broker-import-conflict.v1` | broker-sync → portfolio | local account UUID | Sticky contradiction found by owner of staged pages. The original terminal remains recorded. |
| `broker-import-ack.v1` | portfolio → broker-sync | local account UUID | Delivery/apply evidence tied to exact source event ID, digest, run and generation. Outcome can advance from partial to applied, not regress. |
| `payout-candidate.v1` | portfolio → telegram | local owner ID | First locally confirmed, novel and subscribed live dividend/coupon. Technical redelivery shares deduplication with authenticated REST. A separate opt-in outbound worker verifies current chat authority. No historical or price/trade notices; uncertainty of external send is retained. |

Compact terminals set `manifest` to an empty list and use the `terminal-chain-v1` digest over the context, coverage flag, page count, and chain tip. The receiver accepts legacy list terminals as well; deploy the supporting reader before enabling the compact writer on any existing cluster. The shared envelope cap is 800,000 UTF-8 bytes, not a limit on the number of pages in the job. A compact terminal is not evidence that missing predecessor pages were delivered.

The first valid terminal is retained even if the separate conflict topic is consumed first. Its ACK confirms receipt only: it cannot clear a conflict, grant application authority, or prove reconciliation.

Consumer records explicitly rejected by the handler and known permanent record-data SQL errors publish DLQ references with no original payload. Only a DLQ ACK allows their source offsets to advance. Other handler errors and unavailable DLQ writes get five attempts per assigned partition and offset, with backoff; exhaustion pauses only that partition and logs `INTERVENTION_REQUIRED`. It does not publish an unknown failure as poison or advance the offset. After addressing the cause, restart the affected consumer with the same group, without resetting offsets. This pause is local to the consumer assignment: reassignment or restart can start a new budget from the uncommitted group position.

Each consumer periodically logs partition state, blocked offset, attempts, and lag measured from the committed group offset to the readable end (from the retained starting offset for a new group). `lag=null` means the broker measurement failed, not zero backlog. Producer exhaustion parks a row and keeps the key blocked until controlled repair. Administrative replay must retain original bytes and must not manufacture permission, coverage or economic novelty.

A newly authorized attempt is separate from previous attempts. Cursor acquisition, provider-specific identity/adjudication, and independent real account reconciliation are not inferred by the transport. The stages that a local fixture can prove are separate from connector-dependent evidence.
