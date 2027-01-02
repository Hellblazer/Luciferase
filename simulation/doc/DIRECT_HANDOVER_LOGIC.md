# Direct handover: the logic of the crossing

**Status**: 2026-12-31. It is in the test sources, and no node uses it. It follows
RDR-027, which is accepted. Where the two differ is said below.

An entity goes from region to region without an entry in the log and without a
backup before it is sent. The log decides who has a region, which backup of a node is
confirmed, and who takes the regions of a dead node over. After a takeover all other
regions report what they have accepted, and no region that was taken over runs before
that.

Code: `simulation/src/test/java/com/hellblazer/luciferase/simulation/consensus/direct/`.
`DirectNode` has the rules, `Directory` what the log says and which entries it
refuses. Both are plain state: no network, no clock, no threads, and none of the node
program's classes.

## Scope

A real-time world with fixed regions, whose nodes read the log in order, and whose
receivers keep nothing that they have not accepted.

An entity that has just come waits until a confirmed backup has its arrival, before it
may go on to another region. **Inside a node it waits as well. That is the form chosen for
the first node code, and a known cost.** The wait there is taken out later if a replay
shows that it matters.

`DirectNode.mayHandOver` is where an entity waits, but not the only place that builds on
it. To exempt crossings inside a node, these have to change together:

- `mayHandOver`: the other region has to run, not only to be on the node
- `reports`: the state or the death has to be found wherever on the node the entity went
- `kill`: the death is noted only in the region where it happens
- `start`: it takes an entity that went on unconfirmed for a contradiction, and does not
  start the region
- `take` and `mayLeave`: a closed border has to end the exemption, also for what is on the
  way

Two rules are built in although fixed regions with this wait do not need them: one
entry of the log names all regions of a dead node (`Directory`), and a region may leave
a node only after a confirmed backup from after its border was closed
(`DirectNode.mayLeave`, the check only). Without the wait inside a node both are needed.
A closed border refuses nothing here: each crossing has a number and waits anyway.

**A node that starts again keeps its number and has a new run.** It holds backups in memory,
so it comes back with nothing. The log takes its return (`ComeBack`) also while it still has
regions with the earlier run. They run nowhere until the log gives them to others or to the
node itself, which then fetches the backup and waits for reports like any other. A backup is
named by node, run and number, and each run counts from 1. A keeper's answer says its run,
and the entry that confirms a backup names each keeper with that run. The log refuses the
entry if one of these runs, or the run of the node that made the backup, is over. Then the
earlier confirmed backup stays, and the sender goes on owing. The entries that take a node's
regions over and put it out name the run that has ended, so that late ones do nothing to a
node that is back. A takeover ends the run: from that entry on nothing counts that the node
says it keeps, and it gets no region until it has come back.

**What a confirmation does not promise.** The log can refuse only what it knows. If a
keeper has failed and no entry says so yet, the confirmation is taken. With two keepers the
other one still has the whole backup. If all keepers that the backup names have failed,
before the confirmation or at any time after it, and the node fails too before a later
backup with live keepers is confirmed, nobody has the region any more. Then the whole region
is stopped, and with it is lost what came to it and what no sender owes any more.

**Where this differs from RDR-025 and RDR-027:** there the end of a run is recorded apart
from the return. Here the log learns that a run is over from a takeover, from the entry that
puts the node out, or from `ComeBack`. Here a takeover can also come before the entry that
puts the node out, while in RDR-025 that entry comes first. In between, the node counts
towards the keepers that a backup has to name, but cannot be one. So with few nodes no
backup is confirmed until it is put out. RDR-025 accepts that cost.

**A region whose backup is lost is stopped at the request of its new host.** The log knows
only that a region has a confirmed backup, not whether anybody still has it. So the takeover
is accepted, and the new host looks for the backup. If there is none, it asks for a stop
(`Stop`): the region runs nowhere, and nobody sends to it. The host needs no person and no
time limit for that, but a dead node's run has to be over first, since until then its answer
is missing. A takeover ends it, so only a node with nothing to take over has to be put out
for this. The log takes the request only from the host in its present
run, while the region has the epoch and the backup that the request names, and the host has
confirmed none of its own. It also refuses it unless

- each run is over in which a keeper confirmed the backup, and
- each other node whose run is open has said in that run that it has no copy. The request
  names these nodes and runs.

That is no proof that nobody has a copy. A node can get one after its answer, and one that
was put out may still have one. Nothing is lost by that except the time until the region
starts again, and no safety rests on it. Safety rests on these two:

- **A host that has asked does not start the region before it has read the answer in the
  log**, also if the backup turns up in between. Otherwise others could already do without
  its report, or an operator could have started it elsewhere, and an entity runs twice.
  A copy that comes in between is kept, for the operator or for after a refusal.
- **Each request is decided once.** A request has a number within the run of its node, and
  what was refused stays refused when it comes again. A host has at most one open request for
  a region, and submits this same one again if it may have got lost. After a refusal it
  looks for a copy again, asks all nodes again and makes a new one.

**A region starts without the report of a stopped one** if the node that made its own
backup had read by then the confirmation of the stopped one's last confirmed backup. For
that a backup names, for each region, the confirmed backup that its node had read of. So a
region waits only if the stopped region confirmed another backup after that, because its
own backup may then bring back an entity that has gone on by way of the stopped region. It
does not matter when the stop came. This holds only with the wait inside a node, and only if
a stopped region never starts from anything but its last confirmed backup.

**A stopped region starts again only when an operator decides it** (`StartAgain`), from its
last confirmed backup. The entry names region, epoch, backup and the new host, and is refused
if the region isn't stopped with just these. The region gets a new epoch and waits for
reports as after a takeover. While it is stopped, it is in no new backup, and what others owe
to it is kept. A region that waits for its report can start once the new host has the
backup and has reported from it, also before the restarted region runs.

**A region that waits is in no new backup**, so its old keepers are not replaced: if they
fail one after the other and then its host does, it is lost as well.

**A region that needs the report of a lost, stopped region waits** until an operator starts
that one again. Where nobody has the stopped one's backup, both stay as they are.

**A node's backup goes in one call of at most 4 MiB.** One that is bigger is not sent, so
that no backup of that node is confirmed until it is smaller. That stops confirmation for
every region of the node, not only for the one that grew. Splitting a backup comes later.

**A region that never reports** holds every region that waits for its report. The node code
names two causes, and they are not equally final:

- The confirmed backup that the region waits for lacks it. This is for good: with a copy of
  the backup no stop is asked for the region, and every new host of it is given the same
  backup.
- Its report cannot be sent: one item of it is too big for a message, or it would take more
  than 4,096 parts. Neither can happen without a fault in the code. A report of real messages
  stays far below that many parts. A new entity's identifier is at most 256 bytes and its
  content at most 4,096, and the largest entity fits in a hand-over, a summary, a report and a
  backup (`DirectEntitySizeTest`). If it does happen, a takeover of either region makes the
  report anew, from a newer state or from the last confirmed backup. Until then both wait.

The node code names both causes only on the node that hosts the reporter. Every other node
reads that no report has come (`NOT_HEARD`), as it does while one is on its way.

**Nothing lives in a region before its first backup is confirmed.** Nothing runs, is born or
is accepted there, and it is empty in that first backup. If its host fails before, the new
host starts it empty, without reports, and under the same rule. A region that had no
confirmed backup when another one was taken over, or was started again by an operator, owes
that one no report.

The rules for stops, for the start by an operator and for the first backup were checked in
TLA+ models with one entity and one keeper, in complete runs within their bounds
(`stopped-regions.md`, sha256 `7015e5cb31a509fad9cdf28ef6eb782b97da94fc9c42c09a2a1fecae6bf5f563`;
`stop-and-first-backup.md`, sha256 `ecf8642b8f0f5eea45791de6d387dcb4d4deab81c09359f5b2bae81c100a803c`).

**Not here:**

- loads of a world. A region that is being filled from a save has no confirmed backup yet and
  still has entities. If its host fails then, the new host has to fill it from the save again,
  and may not start it empty as here
- world saves, strict regions, moves of regions, and handovers inside a node without
  the wait or without a number
- a later backup than the confirmed one at a takeover
- what people can do about a region that waits for the report of a stopped one whose backup
  nobody has. It waits, and `DirectNode` does not say so by itself
- how a node asks the others for their copies, how often, and what it does with one that says
  nothing. Its run has to end first
- nodes that come in later under a new number
- the end of a run as an entry of its own, see above
- what becomes of a confirmed backup whose keepers have started again. The log knows
  their new runs, but nothing here makes the node send a new backup at once
- that a node which comes back is named as a keeper only once it has answered again
- seals of old streams and maps from old slots to new ones, a record of outcomes for
  each handover beside the closed slots, reports of buffered messages and of retired
  birth numbers, and the epoch in an entity's crossing number
- forgetting tied to the run of a dead node. In the model only handovers without
  numbers inside a node needed it
- reports that name the epoch and the backup of the reporter, keepers on separate
  machines, and a limit on what is owed
- when a keeper that says nothing is replaced: the caller names other keepers. Nor does
  this logic check that all named keepers have a backup before the entry that confirms
  it is submitted. The caller has to keep count, as `DirectWorld.confirm` does
- when a node is taken to be dead, when backups are made and messages repeated, and
  what the messages look like on the wire

**To change before a node can use it:** names of entities count births within a region
here, while the node draws random ones, so that who gives them has to come from outside.
`DirectNode` should read an interface with what the log says, since the node has that in
its own maps. `Rule` and `received` are there for the tests only. For a node that starts
again:

- It has to have applied the log up to its own `ComeBack` before it builds a `DirectNode`.
  The constructor takes every region that the log gives the node, and that has no confirmed
  backup, to be empty and to have been given to this run.
- It has to know that this `ComeBack` is its own. A process that starts again and lags
  behind the log can take the entry of an earlier process for its own. So the run has to be
  unique to the process, or the process has to read past its own start first. It also has to
  be ordered, since the log takes only the run after the last one.

And for a node that was taken over:

- A `DirectNode` cannot see that a takeover has ended its run. One that lives has to learn
  of it and start again, and something has to know that the entry that puts it out is still
  owed.
- A takeover that is refused has to be submitted again, also for a node that is out already
  and still has regions. `DirectWorld` does that only for nodes that are not out. Until then
  these regions have no new host, and nobody can ask for their stop.

For the requests for a stop:

- Here each entry stands alone. A node submits batches, and the log takes a batch once. An
  undecided request goes out again only in the same batch, never in a new one: there is no
  number in the maps by which the log would know a second copy. When this logic and the node's
  code are compared, the number of a request has to be the identity of its batch.
- A stop that is refused skips only itself and not the rest of its batch. The first batch of a
  run is refused as a whole if it has a stop, because it can open a run that is over by then.
- There must never be two live processes with one identity. The log ends the run of the first,
  which may not have read that yet, and gives its regions away without waiting for its lease.

**One difference from the model:** a region that starts looks at all crossings in all
reports for entities that have gone on and births that have happened. The model needs
only some of them. No test tells the two apart.

## The rules, and the tests for them

`DirectNodeTest` and `DirectoryTest` have one course of events for each. For the rules
with a name in capitals, `DirectWorldTest` also shows that random worlds go wrong
without it.

| Rule | Test |
|---|---|
| An entity goes on only once a confirmed backup has its arrival (`WAITS_UNTIL_CONFIRMED`) | `anEntityWaitsForAConfirmedBackupBeforeItGoesOn`, `itWaitsBetweenRegionsOfOneNodeToo` |
| What is owed is kept until a confirmed backup of the receiver has it (`OWES_UNTIL_CONFIRMED`) | `whatIsOwedIsKeptUntilTheReceiverHasAConfirmedBackup` |
| An arrival never takes the place of an entity. One whose entity is there already, and a crossing that was accepted and comes again other than from the same region under a later epoch, are a conflict: refused, the slot open, the source keeping the entity. Identifiers that are used once give none | `anArrivalNeverReplacesAnotherEntity` |
| What was accepted is kept after the entity has left or died (`REMEMBERS_WHAT_LEFT`), until a confirmed backup of the sender from after the departure owes it no more | `whatWasAcceptedIsReportedAfterTheEntityHasLeftAndDied`, `whatWasAcceptedIsForgottenOnceTheSenderCannotBringItBack` |
| Before that, all slots that this backup had given and does not owe are closed (`CLOSES_SLOTS`) | `aLateRetryIsKnownAfterItsCrossingIsForgotten`, `theReceiverFailsBeforeAClosedSlotIsSaved`, `aSlotThatIsOwedStaysOpen` |
| A summary counts once the receiver has come to the entry that confirms its backup, and also when a later backup of the same node, run and epoch is confirmed by then. Of those that wait the first is kept for each pair of regions and sending node, or a node that stays behind the log settles nothing, and a node could keep the summaries of another out | `aSummaryWaitsForItsEntryInTheLog`, `aSummaryOfAnEarlierBackupCounts`, `aSummaryFromBeforeATakeoverChangesNothing`, `aNodeThatStaysBehindTheLogSettles`, `aNodeTakesOnlyItsOwnPlaceAmongTheSummariesThatWait` |
| A waiting summary goes once the epoch or the run of its sender is over | `aWaitingSummaryGoesWithTheEpochAndTheRunOfItsSender`, `aWaitingSummaryIsDroppedWithItsRun` |
| A summary lists an arrival only if it came under an earlier epoch of its source than the present one. The slots say the others | `aSummaryListsOnlyArrivalsFromBeforeTheLastTakeover` |
| From a takeover on, messages from before it are refused (`REFUSES_OLD_EPOCHS`), for all regions of the dead node at once, and so are reports for an earlier takeover | `oneEntryRefusesAllLateMessagesOfADeadNode`, `aNumberThatIsUsedAgainAfterATakeoverIsNoOther`, `aReportForAnEarlierTakeoverDoesNotCount` |
| Slots begin at one after a takeover, and a crossing that comes again is known by entity and number (`KNOWS_CROSSINGS_AGAIN`) | `slotsBeginAtOneAfterATakeover`, `aNumberThatIsUsedAgainAfterATakeoverIsNoOther`, and the random worlds |
| A region runs only once all others have reported (`WAITS_FOR_ALL_REPORTS`). An entity that any region has got under a higher number is taken out | `aRegionRunsOnlyOnceAllOthersHaveReported`, `theSameBackupUsedTwiceBringsNothingBack` |
| What a receiver has, but no confirmed backup of it, is owed again with its state, or with its death (`OWES_WHAT_IS_REPORTED`) | `theNewHostOwesWhatAReporterLosesLater`, `aDeathThatIsOwedAgainStaysADeath` |
| A region does not start if a report says that an entity went on unconfirmed. The result names the crossing and the reporter, and nothing has changed | `aRegionDoesNotStartOnAContradiction` |
| Only the confirmed backup is used, never a later one | `onlyTheConfirmedBackupIsUsed` |
| A region is stopped only for its present host, and only if its backup counts as lost. It runs nowhere, and nobody sends to it | `aRegionIsStoppedOnlyIfItsBackupCountsAsLost`, `aStopComesTooLate`, `aNewRunAsksForNoStopOfWhatTheEarlierOneHad`, `aTakeoverLeavesAStoppedRegionOut`, `nobodySendsToAStoppedRegion` |
| A host that has asked for a stop does not start the region before it has read the answer (`WAITS_FOR_THE_ANSWER_TO_A_STOP`) | `aHostThatHasAskedForAStopDoesNotStartTheRegion`, `aCopyThatComesAfterTheAnswerServesTheOperator`, `aCopyThatCameBeforeTheRefusalStartsTheRegion`, `aCopyThatCameBeforeTheStopServesTheOperator` |
| A request for a stop is decided once, and after a refusal there can be a new one | `aRequestIsDecidedOnce`, `aRefusedStopDoesNotCountLater`, `aRefusedStopIsAskedForAgain` |
| The report of a stopped region is done without only if its last confirmed backup was known when the own backup was made (`EXCUSES_ONLY_WHOSE_LAST_BACKUP_WAS_KNOWN`) | `aRegionDoesWithoutTheReportOfAStoppedOneWhoseLastBackupWasKnown`, `aBackupFromAfterTheStopDoesWithoutTheReport`, `aLaterBackupOfTheStoppedRegionMakesTheOtherWait`, `aBackupThatNamesNoneOfTheStoppedRegionIsNotEnough`, `aBackupThatWasOnlyConfirmedAfterwardsIsNotEnough`, `eachRegionLooksAtItsOwnBackup`, `aBackupOfAnEarlierHostCountsAsItWasMade` |
| An operator starts a stopped region from its last confirmed backup, and an entry counts once | `aStoppedRegionStartsAgainFromItsLastBackup`, `stoppedRegionsDoNotWaitForEachOther`, `anOperatorStartsAStoppedRegionOnce`, `aRestartLooksAnewAtWhoHasABackup` |
| Nothing runs, is born or is accepted in a region before it has a confirmed backup (`RUNS_ONLY_WITH_A_BACKUP`) | `nothingRunsInARegionWithoutABackup` |
| No entity starts for a region whose host the log has put out or ended, as the source's own directory has it. What is owed to it stays owed | `nothingGoesToARegionWhoseHostTheLogHasPutOut`, `nothingGoesToARegionWhoseHostIsPutOut` |
| One that is taken over before that begins empty, and owes no report | `aRegionThatNeverHadABackupBeginsEmptyWithItsNewHost`, `aRegionWithoutABackupOwesNoReport`, `aRegionWithoutABackupIsTakenOver` |
| A birth that others know of has happened, and its number is not given again (`COUNTS_REPORTED_BIRTHS`) | `aBirthThatOthersKnowOfDoesNotHappenAgain` |
| A keeper has the confirmed backup until the next is confirmed | `aKeeperHasTheConfirmedBackupUntilTheNextIsConfirmed` |
| It keeps every later one too, as long as the log may yet confirm it | `aKeeperKeepsEveryBackupThatMayStillBeConfirmed` |
| A confirmation names each keeper with the run in which it answered (`NAMES_THE_RUN_THAT_ANSWERED`), and is refused if the log knows of a later one | `aConfirmationNamesTheRunsOfItsKeepers`, `aBackupIsNotConfirmedOnceItsKeepersHaveStartedAgain`, `aConfirmationIsTakenAsLongAsTheLogKnowsNothingOfItsKeepersFailure`, `theOtherKeeperHasTheWholeBackup` |
| One that was confirmed before its keepers started again stays the one to start from until a newer one is confirmed | `aBackupThatWasConfirmedBeforeItsKeepersStartAgainStaysTheBase`, `aNewerBackupTakesThePlaceOfOneWhoseKeepersHaveStartedAgain` |
| A new run counts its backups from 1, and a late confirmation from an earlier run of the node is refused | `aNewRunCountsItsBackupsFromOne`, `aLateConfirmationOfAnOwnersEarlierRunIsRefused`, `theLogConfirmsOnlyBackupsOfTheRunThatItKnows`. In a real node the epoch of the region refuses such a late one already, as in the second of these. In the first the entry has the present epochs and good keepers, so that only the run refuses it |
| A backup names two other nodes that the log has not put out, or all of them if there are fewer | `fewerKeepersOnlyOnceTheLogHasPutNodesOut`, `aBackupNamesTwoOtherNodes` |
| An older backup never replaces a later one, nor one from before a takeover | `anOlderBackupDoesNotReplaceALaterOne`, `aBackupFromBeforeATakeoverIsRefused` |
| One entry takes all regions of a dead node over | `aTakeoverNamesAllRegionsOfTheNode` |
| It names the run that has ended, and so does the entry that puts the node out. A takeover takes only what the named run has, also after the return, and the node itself can get it then | `lateEntriesAgainstAnEarlierRunAreRefused`, `aNodeMayTakeOverItsOwnEarlierRun`, `aNodeTakesOverItsOwnEarlierRun` |
| A region makes its report for a takeover once and repeats it as it is. It counts only under the present epoch of the region that reports | `aReportIsRepeatedAsItWasFirstMade`, `aReportCountsOnlyUnderThePresentEpochOfItsRegion` |
| A takeover ends the run: the node is no keeper and gets no region, also before it is put out. Until then it still counts towards how many keepers a backup has to name | `aTakeoverEndsTheRun`, `aNodeThatWasTakenOverCountsUntilItIsPutOut` |
| `ComeBack` is refused for a node that there is not, and for any run but the next | `aConfirmationNamesTheRunsOfItsKeepers` |
| A takeover picks the backup by node, run and number | `aTakeoverTakesNoBackupOfAnotherRun` |
| A region may leave only with a confirmed backup from this run and from after its border closed | `aRegionMayLeaveOnlyWithABackupFromAfterItsBorderClosed`, `aRegionDoesNotLeaveWithABackupOfAnEarlierRun` |
| Messages and backups of another load of the world are refused | `messagesOfAnotherLoadAreRefused`, `summariesReportsAndBackupsOfAnotherLoadAreRefusedToo` |

`COUNTS_REPORTED_BIRTHS` has no counterpart in the node code. Here a birth is named by its
region and a number that the region counts, so a restored region has to learn which numbers
are taken. The node code counts nothing: the caller gives an entity its identifier when it
is born and does not use one twice.

## What the random worlds show

`DirectWorldTest` runs 400 worlds with four nodes, eight regions and two keepers. Up to
two nodes crash. Others are put out and still act for a while, because they read the log
late. Messages get lost, come twice, late and in another order. After each step no
entity runs twice, counting for each region the node that has it by the log. In the end
all regions run. No entity that a confirmed backup had is lost, unless it was killed, and
a death that a confirmed backup had stays one. Nothing is owed and nothing is remembered.
An entity that is born and lost before any backup has it is not counted as a loss.

400 more worlds have six nodes and one keeper, and up to four nodes crash, also a node
together with its keeper. Regions that stop, or wait for a stopped one, may lose what was
ever in them or on the way to them. Nothing else is lost, and nothing runs twice.

400 more have five nodes and one or two keepers. Up to six times a node crashes, and up to
six times one that crashed or was put out comes back with nothing, some without having been
put out, and some before their regions were taken over. Entries are submitted again, also
late. No node fails that has the last copy of a confirmed backup. The same holds as in the
first ones, and a keeper that is in the run that the log names always has the confirmed
backup.

In 400 more like these the last copy may be lost too, so nodes also come back while a region
is stopped, and confirmations may reach the log late, also after their node has come back.
What holds is the same as where regions stop.

In 400 more, with six nodes and one or two keepers, the last copy may be lost, and an
operator starts stopped regions again as soon as somebody has the backup. That is a node
that was put out and answers only now and then, or one that got a copy late. Requests for a
stop come at once, late or twice. In 400 others, with five nodes, some regions have no
backup at the start, and nodes fail before the first one is confirmed. A last 400 have all
of this and nodes that come back. The same holds in all of them, and here an entity counts
as running also on a node that has not read yet that its region is stopped. The random worlds
do not show that a request has to be decided once, nor that a restart has to name epoch and
backup. For these there are the single courses, and the model. They also miss a missing entry
that lets the region start, and a late copy that is thrown away. Single courses cover both.

Once, outside the build, 117,631 worlds with three to seven nodes and one to three keepers ran
with the present rules without a fault, two thirds of them with an operator and one third
from a start without backups. There were 3,012,064 crossings, 426,515 takeovers and 143,554
returns of nodes. 58,450 regions were stopped, 16,264 of them although some node had a copy,
and 16,108 started again. 89,064 regions were taken over before they had a backup.

The figures of the next two paragraphs are from before the present rules for stops.

Outside the build, 38,926 worlds in which nodes come back, with three to seven nodes
and one to three keepers, ran without a fault. Nodes came back 130,852 times. In 19,461 of
them the last copy could be lost, 42,791 regions were stopped, and 1,246 confirmations came
from an earlier run of a node that was back.

Before nodes could come back, 39,291 more worlds with three to seven nodes ran for 4.7 million
crossings and 124,019 takeovers without a fault. In 15,713 of them a node and its keepers
could crash together, and 11,979 regions were stopped.

They do not show anything about time, load or real machines. That a node which is cut off
stops its entities before another one starts them is the task of its lease, which is not
here.
