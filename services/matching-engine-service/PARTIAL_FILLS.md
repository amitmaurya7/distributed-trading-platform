# DTP-013 execution model and verification matrix

V7 restricted each side and reservation to one execution. V10 calculated settlement
against whole holds and wrote the entire fill. V11 keeps the original accepted placement,
reservation UUID, price and quantity. It replaces the single-use constraints with unique
execution IDs and a unique pair. A pair cannot recur because the smaller remainder is exhausted.
The application and the database reject products requiring rounding beyond four decimals.

Order ranks compatible distinct owners by descending bid, ascending ask within the winning
bid, then original arrival time and ID within each price level. It locks candidate orders
in ID order, takes the cash reservation lock before the account lock, and checks priority
and backing again. The older limit sets the execution price. The claim insert allocates
the smaller remainder on **both** orders in one PostgreSQL transaction. No allocation
requests cross the network. A retry reuses the execution UUID. Trade recording and
confirmation are independently recoverable. An unconfirmed claim keeps its allocation.

For each order, original = settled + claimed but unsettled + unclaimed + cancelled.
Only confirmed delivery unlocks discovery of the next slice. Settlement can continue
while another execution is pending. A fill receipt and both cumulative increments commit
together. A cancellation first fences the unclaimed amount in CANCELLING. Only a receipt
for the original reference permits partial cancellation to advance. CANCEL_PENDING_SETTLEMENT
waits for committed fills before PARTIALLY_FILLED_CANCELLED. FILLED requires the entire
quantity to settle. A timeout never returns committed units to the book.

## Reconciliation

Use a consistent PostgreSQL snapshot. Compare order_totals with the order counters,
then compare each execution with settlement_progress. Investigate missing rows, paused
leases and inconsistent evidence before allowing retries. Reconcile cash_allocation_summary
per original BUY hold. Pending capture, clearing, seller payment, buyer improvement,
unmatched hold and released cash must sum to the original. Include unpaid clearing
liabilities when totaling wallets. For a SELL, subtract transferred shares and the
released tail from the original hold. Compare inventory_backing with blocked positions
and sum holdings by instrument across accounts. Do not sum repeated original holds
across executions. Preserve receipts and reconcile by execution before resuming workers.

These checks rely on shared PostgreSQL proof views and coordinated upgrades. A separate
database per service would need a durable allocation protocol. Repeated aggregate reads
and book ranking need load testing at production volumes. Do not enable mixed writers.
See [rollout and recovery](../user-service/README.md#v11-rollout).

## Verification index

Run Java 21 Maven clean verify in each service, then run each Python script below with
`python3 -B` from order-service/src/test against the packaged jars. Docker and disposable
PostgreSQL 16 are required. Numbers follow the DTP-013 brief. Each range shares a fixture.
P denotes PartialMatchingTest, M MatchIntegrationTest, and A, I and O the Account,
Portfolio and Order SettlementIntegrationTest classes. E denotes partial_recovery.py,
B matching_recovery.py, S settlement_recovery.py and R recovery.py.

### Functional scenarios

| IDs | Evidence and expected result |
| --- | --- |
| 1–6 | P.threeExecutionsKeepPriorityAndCapacity in both directions, 4 + 3 + 3 exhausts 10 |
| 7–9 | M.staleDiscoveryFailsClosed and skipsIncompatibleHigherBid reject incompatible price, instrument or owner |
| 10–13 | M.priorityAndRestingPrice, equalLimitsAndFifoOnBothSides and P.threeExecutionsKeepPriorityAndCapacity check ranking, retained time and maker price |
| 14 | B and S exercise equal sizes end to end |
| 15–16 | OrderIntegrationTest input validation and P.inexactPartialAllocationCannotClaim reject excess precision |
| 17–20 | P.threeExecutionsKeepPriorityAndCapacity checks three UUIDs, capacity and replay. B counts trades under duplicate delivery |
| 21–23 | M.serviceIdentityAndDurableProof and inconsistentClaimPausesWithBothHolds check pair evidence and immutability. E compares trades across replay |
| 24–26 | E checks original holds, pending and settled quantities via order reads and settlement receipts. P checks cumulative claims |
| 27 | MatchingMigrationTest and SettlementWorkerTest.upgradeAndRecover preserve historical rows and completed work |
| 28 | M.serviceIdentityAndDurableProof and failedClaimRollsBackBothOrders check committed and rolled-back versions |
| 29–33 | E checks 1000 reserved, 700 allocated across two claims and 300 blocked. A.cancelResidualBeforeOrAfterCapture checks a single slice |
| 34–39 | E checks exact balances, improvement entries, nonnegative balances and unchanged replay. A.reconcileAndReplay checks journal effects |
| 40–42 | S checks unrelated holds. E sums wallets and clearing at each barrier and reconciles cancelled tails |
| 43–46 | I.cancelResidualBeforeOrAfterTransfer checks both orderings. E protects seven shares. S checks unrelated holds |
| 47–54 | I.weightedAverageAndLastShare, createAndReplay and overflowRollsBackSeller plus E check transferred units, blocked inventory, cost, replay and per-instrument totals |
| 55–56 | R and OrderIntegrationTest cover full cash and share releases |
| 57–62 | E cancels BUY after settlement and SELL before settlement, checks retained trades, residual receipts and repeated cancellation |
| 63–66 | P.matchAndCancelContendForSameResidual and cancellationFreezesResidualBeforeConfirmation plus E check exclusive ownership of the remainder and terminal states |
| 67–72 | E settles one fill before the next match, settles concurrent executions, reads cumulative quantities and terminal cancellations. S checks FILLED |
| 73–75 | O.skippedWriteRollsBackEntireStep, M.inconsistentClaimPausesWithBothHolds and S cover premature completion, duplicate commands and full settlement |
| 76–78 | M.serviceIdentityAndDurableProof and A/I/O.onlyTrustedBodylessCommands exercise JWT and service credential boundaries |
| 79 | OrderIntegrationTest and E check foreign orders and trade visibility |
| 80–81 | M.staleDiscoveryFailsClosed, A/I.rejectsInvalidProof and both cancelResidual tests reject mismatched proof and release commands |
| 82–84 | User, Account and Market Data Maven suites exercise registration/login, accounts/wallets and instruments/quotes |
| 85–87 | OrderIntegrationTest and R cover both placement sides, idempotency and cancellation |
| 88–89 | B and S run the original matching and settlement recovery flows |
| 90 | Fresh Testcontainers databases, MatchingMigrationTest.populatedPendingUpgrade and SettlementWorkerTest.upgradeAndRecover exercise V11 |

### Recovery scenarios

| IDs | Evidence and expected result |
| --- | --- |
| 1–3 | E kills Order inside a claim, checks zero allocations, loses a committed response and restarts before trade creation |
| 4–6 | B kills the worker with zero and one durable trades and drops confirmation. E checks recovery before partial trade insertion |
| 7–9 | E interrupts the shared allocation transaction and loses its acknowledgement. Both holds use this same claim, with no separate cash or share RPC |
| 10–13 | E drops capture, transfer and payout replies and kills coordinators. Buyer improvement and seller payment share one payout transaction |
| 14–15 | E drops fill replies, restarts workers and checks final state. S and SettlementWorkerTest cover finalization replay |
| 16–17 | P.competingWorkersAllocateOnce runs both sides. B races two live workers |
| 18 | P.matchAndCancelContendForSameResidual serializes on one order |
| 19–20 | E synchronizes first settlement requests for four executions sharing a BUY or SELL with scheduled delivery |
| 21–23 | E repeats settlement and races cancellation while claims await settlement |
| 24–25 | E cancels after one and after two settled executions |
| 26 | E replays earlier steps after later consumption. A and I exercise release before and after consumption |
| 27–28 | E restarts after a durable claim and during a SELL release with pending trades |
| 29 | P.retryAfterSerializationFailureAndIgnoreDuplicateInsert injects SQLSTATE 40001, verifies rollback and retries |
| 30 | B, S and E discard committed HTTP acknowledgements |
| 31 | M.inconsistentClaimPausesWithBothHolds and O.mismatchedPriceBlocksBothFills reject conflicting evidence |
| 32–33 | A/I.rejectsInvalidProof, A.rollbackOnCapacityOrLedgerConflict and I.overflowRollsBackSeller fail closed |
| 34 | E compares terminal snapshots after Order and Matching restart and replay |
| 35 | P.cancellationFreezesResidualBeforeConfirmation rejects a stale partial claim. B checks HTTP 409 on stale discovery |

## Verification result against e7f9297

VERIFIED for functional 1–90 and recovery 1–35 at the scenario level using the grouped
evidence above. These are shared scenarios, not separate method counts. All four
packaged suites passed on disposable PostgreSQL 16. E preserved all six settled trades
and economic snapshots on restart and replay, then settled one further execution and
released 200 for the last two unclaimed units. B also matched 100 orders into 50 trades.
S retained unrelated holds and R restored 10000 available and zero blocked.

Java 21 clean verify passed 390 tests with zero failures, errors or skips. JaCoCo
0.8.13 covered 1670/1745 lines and 686/704 branches across six services. Intersecting
the zero-context Git diff with executable Java lines yielded 60/60 lines and 25/26
branches. SQL and standalone process tests are outside these counters. This validates
the tested fault windows, not arbitrary crash schedules or production throughput.
