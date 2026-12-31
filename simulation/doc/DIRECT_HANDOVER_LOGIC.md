# Direct handover: the logic of the crossing

**Status**: proposed, 2026-12-31. It is in the test sources, and no node uses it. It
follows design B of the RDR-027 draft, which is not accepted.

An entity goes from region to region without an entry in the log and without a
backup before it is sent. The log decides who has a region, which backup of a node is
confirmed, and who takes the regions of a dead node over. After a takeover all other
regions report what they have accepted, and nothing runs before that.

Code: `simulation/src/test/java/com/hellblazer/luciferase/simulation/consensus/direct/`.
`DirectNode` has the rules, `Directory` what the log says and which entries it
refuses. Both are plain state: no network, no clock, no threads, and none of the node
program's classes.

## Scope

A real-time world with fixed regions, whose nodes read the log in order, and whose
receivers keep nothing that they have not accepted.

An entity that has just come waits until a confirmed backup has its arrival, before it
may go on to another region. **Inside a node it waits as well. That is the form that
was checked first, and a known cost. It is not the decided behaviour**, and it has to be
decided before a node ships with it. `DirectNode.mayHandOver` is the only place that
knows of the wait.

Two rules are built in although fixed regions with this wait do not need them: one
entry of the log names all regions of a dead node (`Directory`), and a region may leave
a node only after a confirmed backup from after its border was closed
(`DirectNode.mayLeave`, the check only). Without the wait inside a node both are needed.

**Not here:**

- world saves, strict regions, moves of regions, and handovers inside a node without
  the wait or without a number
- a later backup than the confirmed one at a takeover
- a region with no backup left: it is not taken over, and nothing goes on without it
- nodes that come in later. One that starts again counts as another node
- seals of old streams and maps from old slots to new ones, a record of outcomes for
  each handover beside the closed slots, reports of buffered messages and of retired
  birth numbers, and the epoch in an entity's crossing number
- forgetting tied to the run of a dead node. In the model only handovers without
  numbers inside a node needed it
- when a node is taken to be dead, when backups are made and messages repeated, and
  what the messages look like on the wire

## The rules, and the tests for them

`DirectNodeTest` and `DirectoryTest` have one course of events for each. For the rules
with a name in capitals, `DirectWorldTest` also shows that random worlds go wrong
without it.

| Rule | Test |
|---|---|
| An entity goes on only once a confirmed backup has its arrival (`WAITS_UNTIL_CONFIRMED`) | `anEntityWaitsForAConfirmedBackupBeforeItGoesOn`, `itWaitsBetweenRegionsOfOneNodeToo` |
| What is owed is kept until a confirmed backup of the receiver has it (`OWES_UNTIL_CONFIRMED`) | `whatIsOwedIsKeptUntilTheReceiverHasAConfirmedBackup` |
| What was accepted is kept after the entity has left or died (`REMEMBERS_WHAT_LEFT`), until a confirmed backup of the sender from after the departure owes it no more | `whatWasAcceptedIsReportedAfterTheEntityHasLeftAndDied`, `whatWasAcceptedIsForgottenOnceTheSenderCannotBringItBack` |
| Before that, all slots that this backup had given and does not owe are closed (`CLOSES_SLOTS`) | `aLateRetryIsKnownAfterItsCrossingIsForgotten`, `theReceiverFailsBeforeAClosedSlotIsSaved`, `aSlotThatIsOwedStaysOpen` |
| A summary counts only with its entry in the log, and an outdated one not at all | `aSummaryWaitsForItsEntryInTheLog`, `anOutdatedSummaryChangesNothing` |
| From a takeover on, messages from before it are refused (`REFUSES_OLD_EPOCHS`), for all regions of the dead node at once | `oneEntryRefusesAllLateMessagesOfADeadNode`, `aNumberThatIsUsedAgainAfterATakeoverIsNoOther` |
| Slots begin at one after a takeover, and a crossing that comes again is known by entity and number (`KNOWS_CROSSINGS_AGAIN`) | `aNumberThatIsUsedAgainAfterATakeoverIsNoOther`, and the random worlds |
| A region runs only once all others have reported (`WAITS_FOR_ALL_REPORTS`). An entity that any region has got under a higher number is taken out | `aRegionRunsOnlyOnceAllOthersHaveReported`, `theSameBackupUsedTwiceBringsNothingBack` |
| What a receiver has, but no confirmed backup of it, is owed again with its state (`OWES_WHAT_IS_REPORTED`) | `theNewHostOwesWhatAReporterLosesLater` |
| A birth that others know of has happened, and its number is not given again (`COUNTS_REPORTED_BIRTHS`) | `aBirthThatOthersKnowOfDoesNotHappenAgain` |
| A keeper has the confirmed backup until the next is confirmed | `aKeeperHasTheConfirmedBackupUntilTheNextIsConfirmed` |
| A backup names two other nodes that the log has not put out, or all of them if there are fewer | `fewerKeepersOnlyOnceTheLogHasPutNodesOut`, `aBackupNamesTwoOtherNodes` |
| An older backup never replaces a later one, nor one from before a takeover | `anOlderBackupDoesNotReplaceALaterOne`, `aBackupFromBeforeATakeoverIsRefused` |
| One entry takes all regions of a dead node over | `aTakeoverNamesAllRegionsOfTheNode` |
| Messages of another load of the world are refused | `messagesOfAnotherLoadAreRefused` |

## What the random worlds show

`DirectWorldTest` runs 400 worlds with four nodes, eight regions and two keepers. Up to
two nodes fail, messages get lost, come twice, late and in another order, and each node
reads the log at its own pace. After each step no entity runs twice. In the end all
regions run, no first entity is lost that was not killed, nothing is owed and nothing is
remembered. Once, outside the build, 21,924 more worlds with three to six nodes ran for 3.4 million
crossings and 37,597 takeovers without a fault.

They do not show anything about time, load or real machines. If a node and all its keepers fail
before another backup is confirmed, its regions do not come back.
