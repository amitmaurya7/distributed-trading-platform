# DTP-011 verification matrix

This matrix covers original section 18. Some tests exercise several scenarios. All rows are implemented. Risk is the consequence of a regression. No corrective action remains for the listed checks.

Java names refer to source classes and methods in the corresponding service. MatchBook, TradeController and MatchingSecurity are in Order. TradeWriter and MatchingWorker are in Matching Engine. V7–V9 are User Flyway migrations. Both Python verify functions run packaged services with PostgreSQL 16. MatchIntegrationTest uses PostgreSQL and a mocked identity client. WorkerTest checks decimal arithmetic directly.

The lock tests exercise representative races and check database deadlocks. They do not prove all possible schedules are deadlock-free. The restart checks kill service JVMs while PostgreSQL stays online. The outage check stops Order while the worker polls. Claims do not expire and no timeout releases them.

| ID | Original requirement | Implementation | Passing test evidence | Result | Risk |
|---:|---|---|---|---|---|
| 1 | Compatible BUY and SELL match. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 2 | BUY price below SELL price does not match. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 3 | Different instruments do not match. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 4 | Equal price matches. | `MatchBook.next/claim` | `MatchIntegrationTest.equalLimitsAndFifoOnBothSides` | PASS | Major |
| 5 | BUY price above SELL price matches. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 6 | Earlier BUY uses BUY maker price. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 7 | Earlier SELL uses SELL maker price. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 8 | Equal timestamp tie uses order ID. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 9 | Highest BUY priority. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 10 | Lowest SELL priority. | `MatchBook.next/claim` | `MatchIntegrationTest.priorityAndRestingPrice` | PASS | Major |
| 11 | FIFO within equal prices. | `MatchBook.next/claim` | `MatchIntegrationTest.equalLimitsAndFifoOnBothSides` | PASS | Major |
| 12 | Different quantities do not match in this version. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 13 | Same owner cannot self-match. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 14 | Same account cannot self-match. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 15 | MARKET orders are ineligible. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 16 | FILLED orders are ineligible. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 17 | PARTIALLY_FILLED orders are ineligible. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 18 | CANCELLING orders are ineligible. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 19 | CANCELLED orders are ineligible. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 20 | Orders without valid accepted placement are ineligible. | `MatchBook.next/claim` | `MatchIntegrationTest.staleDiscoveryFailsClosed` | PASS | Critical |
| 21 | Both orders claimed atomically. | `MatchBook.claim` | `MatchIntegrationTest.failedClaimRollsBackBothOrders` | PASS | Critical |
| 22 | One execution UUID per claimed pair. | `MatchBook.claim` | `MatchIntegrationTest.concurrentClaimsHaveOneIdentity` | PASS | Critical |
| 23 | Only one trade record per execution. | `TradeWriter.record` | `MatchingEngineServiceApplicationTests.concurrentWritersAndConflictingReplay` + `matching_recovery.py::verify` | PASS | Critical |
| 24 | Duplicate worker does not duplicate trade. | `TradeWriter.record` | `MatchingEngineServiceApplicationTests.concurrentWritersAndConflictingReplay` + `matching_recovery.py::verify` | PASS | Critical |
| 25 | Orders cannot participate in multiple active claims. | `MatchBook.claim / lockOrders` | `MatchIntegrationTest.differentPairsCompeteForOneSide` + `matching_recovery.py::verify` | PASS | Critical |
| 26 | Trade quantity is exact. | `TradeWriter.record / V7.trade_terms` | `matching_recovery.py::verify` + `MatchingEngineServiceApplicationTests.concurrentWritersAndConflictingReplay` | PASS | Critical |
| 27 | Trade price respects limits. | `MatchBook.next/claim / MatchBook.confirm` | `MatchIntegrationTest.priorityAndRestingPrice` + `matching_recovery.py::verify` | PASS | Critical |
| 28 | Trade total is exact. | `TradeWriter.record / V7.trade_terms` | `matching_recovery.py::verify` + `MatchingEngineServiceApplicationTests.concurrentWritersAndConflictingReplay` | PASS | Critical |
| 29 | Numeric overflow fails safely. | `TradeWriter.exact` | `WorkerTest.rejectsInvalidAmounts` | PASS | Critical |
| 30 | Order versions update correctly. | `MatchBook.confirm` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 31 | No premature FILLED status. | `MatchBook.confirm` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 32 | Settlement remains PENDING. | `MatchBook.confirm` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 33 | Existing reservation references remain unchanged. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 34 | BUY cancellation wins before matching claim. | `MatchBook.claim / CancellationStore.begin` | `MatchIntegrationTest.cancellationWinsAndRemainsExclusive` + `MatchIntegrationTest.cancellationAndMatchingAreMutuallyExclusive` | PASS | Critical |
| 35 | SELL cancellation wins before matching claim. | `MatchBook.claim / CancellationStore.begin` | `MatchIntegrationTest.cancellationWinsAndRemainsExclusive` + `MatchIntegrationTest.cancellationAndMatchingAreMutuallyExclusive` | PASS | Critical |
| 36 | Matching claim wins before BUY cancellation. | `MatchBook.claim / CancellationStore.begin` | `matching_recovery.py::verify` | PASS | Critical |
| 37 | Matching claim wins before SELL cancellation. | `MatchBook.claim / CancellationStore.begin` | `matching_recovery.py::verify` | PASS | Critical |
| 38 | Two workers race for same BUY order. | `MatchBook.claim / lockOrders` | `MatchIntegrationTest.differentPairsCompeteForOneSide` + `matching_recovery.py::verify` | PASS | Critical |
| 39 | Two workers race for same SELL order. | `MatchBook.claim / lockOrders` | `MatchIntegrationTest.differentPairsCompeteForOneSide` + `matching_recovery.py::verify` | PASS | Critical |
| 40 | Deadlock-safe locking order. | `MatchBook.claim / lockOrders` | `MatchIntegrationTest.differentPairsCompeteForOneSide` + `matching_recovery.py::verify` | PASS | Critical |
| 41 | No double-match. | `TradeWriter.record` | `MatchingEngineServiceApplicationTests.concurrentWritersAndConflictingReplay` + `matching_recovery.py::verify` | PASS | Critical |
| 42 | No match after cancellation commit. | `MatchBook.claim / CancellationStore.begin` | `MatchIntegrationTest.cancellationWinsAndRemainsExclusive` + `MatchIntegrationTest.cancellationAndMatchingAreMutuallyExclusive` | PASS | Critical |
| 43 | Order Service unavailable. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 44 | Matching Engine unavailable. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 45 | Crash before claim commit. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 46 | Crash after claim commit. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 47 | Lost claim response. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 48 | Crash before trade insert. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 49 | Crash after trade insert. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 50 | Lost trade confirmation response. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 51 | Failure before final order update. | `MatchBook.confirm` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 52 | Restart with pending matching claim. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 53 | Restart with persisted trade but unconfirmed orders. | `MatchingWorker.poll / MatchBook.recover / TradeWriter.record` | `matching_recovery.py::verify` | PASS | Critical |
| 54 | Idempotent confirmation replay. | `MatchBook.confirm` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 55 | Concurrent recovery workers. | `MatchingWorker.poll / MatchBook.recover` | `MatchIntegrationTest.concurrentRecoveryLeasesOneClaim` | PASS | Critical |
| 56 | Uncertain execution never causes automatic release. | `MatchingWorker.poll / MatchBook.recover / MatchBook.confirm` | `MatchIntegrationTest.inconsistentClaimPausesWithBothHolds` + `matching_recovery.py::verify` | PASS | Critical |
| 57 | Safe handling of permanently inconsistent claims. | `MatchingWorker.poll / MatchBook.recover / MatchBook.confirm` | `MatchIntegrationTest.inconsistentClaimPausesWithBothHolds` + `matching_recovery.py::verify` | PASS | Critical |
| 58 | Database rollback preserves all invariants. | `MatchBook.claim` | `MatchIntegrationTest.failedClaimRollsBackBothOrders` | PASS | Critical |
| 59 | BUY cash reservation remains intact. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 60 | SELL share reservation remains intact. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 61 | No seller cash credit. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 62 | No buyer holdings credit. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 63 | No seller shares consumed. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 64 | No wallet settlement entry. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 65 | No unauthorized release. | `V8 claimed_cash_held / claimed_inventory_held` | `MatchIntegrationTest.compensationCannotReleaseClaimedHolds` + `matching_recovery.py::verify` | PASS | Critical |
| 66 | No fabricated settlement status. | `V8 holds / V9 settlement_terms` | `matching_recovery.py::verify` | PASS | Critical |
| 67 | Unauthenticated public requests rejected. | `SecurityConfig.orderSecurity` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 68 | Invalid internal matching credential rejected. | `MatchingSecurity.internal` | `MatchIntegrationTest.serviceIdentityAndDurableProof` + `matching_recovery.py::verify` | PASS | Critical |
| 69 | User JWT cannot claim matches. | `MatchingSecurity.internal` | `MatchIntegrationTest.serviceIdentityAndDurableProof` + `matching_recovery.py::verify` | PASS | Critical |
| 70 | Forged execution confirmation rejected. | `MatchBook.confirm` | `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 71 | Foreign trade history hidden. | `TradeController.get/history` | `matching_recovery.py::verify` + `MatchIntegrationTest.serviceIdentityAndDurableProof` | PASS | Critical |
| 72 | User registration unchanged. | `UserRegistrationService.register` | `UserRegistrationIntegrationTest.concurrentRegistrationsCommitOnceAndReturnTheSameConflictAsALaterRetry` | PASS | Critical |
| 73 | JWT login unchanged. | `AuthenticationService.login` | `AuthenticationIntegrationTest.registerLoginAndRetrieveOnlyTheAuthenticatedProfile` | PASS | Critical |
| 74 | Trading accounts unchanged. | `AccountService.createCashAccount` | `AccountIntegrationTest.repeatedCreatesAreDistinctAndReadsAreOwnerScoped` | PASS | Critical |
| 75 | Wallet deposits and withdrawals unchanged. | `WalletService.apply` | `WalletIntegrationTest.retriesReturnOriginalSnapshotsAcrossTransactions` | PASS | Critical |
| 76 | Market Data APIs unchanged. | `InstrumentService.list` | `InstrumentIntegrationTest.publicCatalogDefaultsToActiveOnly` | PASS | Major |
| 77 | BUY placement unchanged. | `OrderService.place` | `OrderIntegrationTest.acceptedReplayAndConflict` + `recovery.py::verify` | PASS | Critical |
| 78 | SELL placement unchanged. | `OrderService.place` | `OrderIntegrationTest.sellCancellationAndPlacementReplayWithoutCash` + `recovery.py::verify` | PASS | Critical |
| 79 | BUY cancellation unchanged. | `CancellationService.cancel` | `OrderIntegrationTest.cancelThenReplayBothOperations` + `recovery.py::verify` | PASS | Critical |
| 80 | SELL cancellation unchanged. | `CancellationService.cancel` | `OrderIntegrationTest.sellCancellationAndPlacementReplayWithoutCash` + `recovery.py::verify` | PASS | Critical |
| 81 | Existing placement and cancellation recovery unchanged. | `PlacementRecovery / CancellationService.recover` | `recovery.py::verify` | PASS | Critical |

## Section audit

The section numbers follow the supplied story. The implementation column names the primary evidence. Section 18 above maps each original scenario to tests.

| Section | Implementation or verification | Result |
|---|---|---|
| 1 Environment | Existing checkout, Java 21, PostgreSQL 16, Maven, feature/matching-engine based on 2202ab7 | Verified |
| 2 Architecture | User Flyway, Order claim and confirmation, Matching trade writes, Account and Portfolio holds | Verified |
| 3 User story | matching_recovery.py verifies compatible LIMIT orders create a simulated execution | Passed |
| 4 Definition of done | See scenarios 1–81 and the separate migration checks | Passed |
| 5 Scope | MatchBook.BEST excludes partial quantities and incompatible identities. Settlement deferred | Passed |
| 6 Priority and price | MatchIntegrationTest.priorityAndRestingPrice, equalLimitsAndFifoOnBothSides and skipsIncompatibleHigherBid | Passed |
| 7 Ownership and service contract | MatchController, MatchingSecurity, OrderBook and TradeController | Passed |
| 8 Atomic claim | MatchBook.claim and lockOrders, CancellationStore.begin, scenarios 21–25 and 34–42 | Passed |
| 9 Durable workflow | MatchingWorker.drain and MatchBook.recover, scenarios 43–58 | Passed |
| 10 Execution | TradeWriter.record, Trade, V7 composite FK, V8 required identity, V9 immutable terms | Passed |
| 11 Reservations | V8 conditional foreign keys and V9 settlement_terms, scenarios 59–66 | Passed |
| 12 Replay | Stable execution UUID and persisted comparison on unique conflicts, scenarios 22–24 and 54–56 | Passed |
| 13 Trigger | MatchingEngineServiceApplicationTests.disabledByDefault, WorkerTest.boundedBatchStopsOnEmptyBook, MatchIntegrationTest.inconsistentClaimPausesWithBothHolds, 100-order packaged run | Passed |
| 14 Reads | TradeController.get and history. Real owner and foreign requests plus MockMvc pagination and validation | Passed |
| 15 Database | MatchingMigrationTest.preservesAcceptedOrdersHoldsAndHistoricalTrades checks V6 through V9. Empty Testcontainers databases check fresh initialization | Passed |
| 16 Security | MatchingSecurityTest, WorkerTest.rejectsRedirectAndNonPositiveReadTimeout, WorkerTest.disallowsInsecureOriginAndMissingCredential and scenarios 67–71 | Passed |
| 17 Operations | MatchBook.monitor, MatchingWorker.drain, MatchingSecurity and ApiExceptionHandler. Aggregate logging and pause tests. No external alert delivery tested | Implemented |
| 18 Test scenarios | Original requirements and test names in the table above | Passed |
| 19 Real services | matching_recovery.py and recovery.py use separate disposable databases and packaged JVMs | Passed |
| 20 Quality | Maven, Surefire and JaCoCo results below | Passed |
| 21 Sequence | Existing implementation retained, restored requirements audited, corrections applied and retested | Verified |
| 22 Git | Unstaged feature working tree, no commit or publication | Verified |
| 23 Report | Audit results, evidence and limitations provided with the handoff | Delivered |

## Evidence limits

- The first financial case seeded 10 simulated seller shares with average price 42 directly in a disposable database. No trade was seeded in the process test. A separate migration fixture intentionally contains a historical trade.
- The order server was killed while a test trigger delayed an order update inside the claim transaction. Later the worker was killed after the claim and after insertion. A proxy dropped a successful confirmation response.
- Recovery deadlines were advanced in test data for restart checks. The backoff test checked the actual deadlines written on each delivery. A paused claim needs operator reconciliation.
- The 100-order workload and the two-worker race establish tested behavior only. They do not establish production throughput or global fairness. Full-quantity matching skips incompatible sizes. Other instruments can wait behind higher-priority compatible pairs.
- Settlement, partial fills, production operations and database-server failover are outside this verification. DTP-012 must evolve the hold and pending-state constraints before settlement.
- The migration file is V7__matching.sql. Its existing name and checksum were preserved. V8 and V9 add safeguards without rewriting earlier history.

## Java 21 clean verify

| Service | Passed | Lines | Branches |
|---|---:|---:|---:|
| User | 55 | 179/181 | 33/36 |
| Account | 101 | 339/361 | 138/145 |
| Market Data | 48 | 76/89 | 28/28 |
| Order | 103 | 530/551 | 211/212 |
| Portfolio | 15 | 174/188 | 87/89 |
| Matching Engine | 12 | 96/100 | 41/44 |

334 tests, zero failures, errors or skips. Both packaged scripts run separately.
JaCoCo counts executable Java lines and branches. Changed Order code covered 113/113 lines and 24/24 branches.
Changed Matching Engine code covered 70/70 lines and 36/36 branches. These counters exclude SQL and Python.
