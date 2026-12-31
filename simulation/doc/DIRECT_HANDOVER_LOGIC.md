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
so it comes back with nothing. The log takes its return (`ComeBack`) once it has no
regions any more. A backup is named by node, run and number, and each run counts from 1. A
keeper's answer says its run, and the entry that confirms a backup names each keeper with
that run. The log refuses the entry if one of these runs, or the run of the node that made
the backup, is over. Then the earlier confirmed backup stays, and the sender goes on
owing. The entries that take a node's regions over and put it out name the run that has
ended, so that late ones do nothing to a node that is back. A takeover ends the run: from
that entry on nothing counts that the node says it keeps, and it gets no region until it
has come back.

**What a confirmation does not promise.** The log can refuse only what it knows. If a
keeper has failed and no entry says so yet, the confirmation is taken. With two keepers the
other one still has the whole backup. If all keepers that the backup names have failed,
before the confirmation or at any time after it, and the node fails too before a later
backup with live keepers is confirmed, nobody has the region any more. Then the whole region
is stopped, and with it is lost what came to it and what no sender owes any more.

**Where this differs from RDR-025 and RDR-027:** there the end of a run is recorded apart
from the return. Here the log learns that a run is over from a takeover, from the entry that
puts the node out, or from `ComeBack`, which is refused while the node has regions. So a
keeper that has regions of its own and starts again still counts with its old answers until
its regions are taken over. **The node code has to record the end of a run by itself, before
the return.** Here a takeover can also come before the entry that puts the node out, while
in RDR-025 that entry comes first. In between, the node counts towards the keepers that a
backup has to name, but cannot be one. So with few nodes no backup is confirmed until it is
put out. RDR-025 accepts that cost.

**A region with no backup left is stopped.** The log knows only that a region has a
confirmed backup, not whether anybody still has it. So the takeover is accepted, and the
new host looks for the backup. If there is none, an entry stops the region: it runs
nowhere, and nobody sends to it. The entry names the epoch and the backup that it gives
up, and is refused if either has changed in the meantime. The log cannot tell that a new
host runs the region already but has no confirmed backup yet. **So only the host that
did not find the backup may submit the entry for its region, or an operator who knows
that the region runs nowhere.** A later takeover of another region does without its
report only if that region's backup was made after its node had read the stop. If the
backup is older, the region waits for people to decide, because its backup may bring
back an entity that has gone on by way of the stopped region. **With a node and its only
keeper lost at once, this happens to the keeper's own regions too, and then to every
region whose node fails before its next backup is confirmed.** They wait, but they
report to others. A region that waits is in no new backup, so its old keepers are not
replaced: if they fail one after the other and then its host does, it is lost as well.

**Both rules for stopped regions here are a first form.** For the node code two others
are chosen, and they are not built in here:

- A region starts without the report of a stopped one if its node had read the
  confirmation of that one's last confirmed backup when its own backup was made. So it
  waits only if the stopped region confirmed another backup after that. This holds only
  with the wait inside a node.
- A stopped region starts again only when an operator decides it, and only from its last
  confirmed backup. From a later one an entity could run twice.

**Not here:**

- world saves, strict regions, moves of regions, and handovers inside a node without
  the wait or without a number
- a later backup than the confirmed one at a takeover
- what people can decide about a region that waits for the report of a stopped one, and
  the start of a stopped region by an operator. Here it stays stopped. What others owe
  to it is kept, but nobody sends it or takes it back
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
  The constructor takes every region that the log gives the node to run already, and to be
  empty.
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
  the log would take a stop of these regions.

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
| What was accepted is kept after the entity has left or died (`REMEMBERS_WHAT_LEFT`), until a confirmed backup of the sender from after the departure owes it no more | `whatWasAcceptedIsReportedAfterTheEntityHasLeftAndDied`, `whatWasAcceptedIsForgottenOnceTheSenderCannotBringItBack` |
| Before that, all slots that this backup had given and does not owe are closed (`CLOSES_SLOTS`) | `aLateRetryIsKnownAfterItsCrossingIsForgotten`, `theReceiverFailsBeforeAClosedSlotIsSaved`, `aSlotThatIsOwedStaysOpen` |
| A summary counts only with its entry in the log, and an outdated one not at all | `aSummaryWaitsForItsEntryInTheLog`, `anOutdatedSummaryChangesNothing` |
| From a takeover on, messages from before it are refused (`REFUSES_OLD_EPOCHS`), for all regions of the dead node at once, and so are reports for an earlier takeover | `oneEntryRefusesAllLateMessagesOfADeadNode`, `aNumberThatIsUsedAgainAfterATakeoverIsNoOther`, `aReportForAnEarlierTakeoverDoesNotCount` |
| Slots begin at one after a takeover, and a crossing that comes again is known by entity and number (`KNOWS_CROSSINGS_AGAIN`) | `slotsBeginAtOneAfterATakeover`, `aNumberThatIsUsedAgainAfterATakeoverIsNoOther`, and the random worlds |
| A region runs only once all others have reported (`WAITS_FOR_ALL_REPORTS`). An entity that any region has got under a higher number is taken out | `aRegionRunsOnlyOnceAllOthersHaveReported`, `theSameBackupUsedTwiceBringsNothingBack` |
| What a receiver has, but no confirmed backup of it, is owed again with its state, or with its death (`OWES_WHAT_IS_REPORTED`) | `theNewHostOwesWhatAReporterLosesLater`, `aDeathThatIsOwedAgainStaysADeath` |
| A region does not start if a report says that an entity went on unconfirmed. The result names the crossing and the reporter, and nothing has changed | `aRegionDoesNotStartOnAContradiction` |
| Only the confirmed backup is used, never a later one | `onlyTheConfirmedBackupIsUsed` |
| A region without a backup can be stopped if its host is out or has not confirmed one of its own. It runs nowhere, and nobody sends to it | `onlyARegionWithoutAWorkingHostIsStopped`, `aStopCountsOnlyForWhatItGivesUp`, `aStoppedRegionRunsNowhere`, `nobodySendsToAStoppedRegion` |
| The report of a stopped region is done without only if the backup was made after its node had read the stop (`EXCUSES_ONLY_THE_STOPPED_BEFORE_THE_BACKUP`) | `aBackupFromAfterTheStopDoesWithoutTheReport`, `aBackupFromBeforeTheStopNeedsTheReportOfTheStoppedRegion`, `aBackupThatWasOnlyConfirmedAfterTheStopIsNotEnough` |
| A birth that others know of has happened, and its number is not given again (`COUNTS_REPORTED_BIRTHS`) | `aBirthThatOthersKnowOfDoesNotHappenAgain` |
| A keeper has the confirmed backup until the next is confirmed | `aKeeperHasTheConfirmedBackupUntilTheNextIsConfirmed` |
| It keeps every later one too, as long as the log may yet confirm it | `aKeeperKeepsEveryBackupThatMayStillBeConfirmed` |
| A confirmation names each keeper with the run in which it answered (`NAMES_THE_RUN_THAT_ANSWERED`), and is refused if the log knows of a later one | `aConfirmationNamesTheRunsOfItsKeepers`, `aBackupIsNotConfirmedOnceItsKeepersHaveStartedAgain`, `aConfirmationIsTakenAsLongAsTheLogKnowsNothingOfItsKeepersFailure`, `theOtherKeeperHasTheWholeBackup` |
| One that was confirmed before its keepers started again stays the one to start from until a newer one is confirmed | `aBackupThatWasConfirmedBeforeItsKeepersStartAgainStaysTheBase`, `aNewerBackupTakesThePlaceOfOneWhoseKeepersHaveStartedAgain` |
| A new run counts its backups from 1, and a late confirmation from an earlier run of the node is refused | `aNewRunCountsItsBackupsFromOne`, `aLateConfirmationOfAnOwnersEarlierRunIsRefused`, `theLogConfirmsOnlyBackupsOfTheRunThatItKnows`. In a real node the epoch of the region refuses such a late one already, as in the second of these. In the first the entry has the present epochs and good keepers, so that only the run refuses it |
| A backup names two other nodes that the log has not put out, or all of them if there are fewer | `fewerKeepersOnlyOnceTheLogHasPutNodesOut`, `aBackupNamesTwoOtherNodes` |
| An older backup never replaces a later one, nor one from before a takeover | `anOlderBackupDoesNotReplaceALaterOne`, `aBackupFromBeforeATakeoverIsRefused` |
| One entry takes all regions of a dead node over | `aTakeoverNamesAllRegionsOfTheNode` |
| It names the run that has ended, and so does the entry that puts the node out. Both are refused once the node has a later run. For the takeover that holds only here, because here a node comes back only when it has no regions. **The rule for a node is that a takeover takes nothing that the named run does not have.** One that arrives after the return can still take what the earlier run has | `lateEntriesAgainstAnEarlierRunAreRefused` |
| A takeover ends the run: the node is no keeper and gets no region, also before it is put out. Until then it still counts towards how many keepers a backup has to name | `aTakeoverEndsTheRun`, `aNodeThatWasTakenOverCountsUntilItIsPutOut` |
| `ComeBack` is refused for a node that there is not, for one that has a region, and for any run but the next | `aConfirmationNamesTheRunsOfItsKeepers` |
| A takeover picks the backup by node, run and number | `aTakeoverTakesNoBackupOfAnotherRun` |
| A region may leave only with a confirmed backup from this run and from after its border closed | `aRegionMayLeaveOnlyWithABackupFromAfterItsBorderClosed`, `aRegionDoesNotLeaveWithABackupOfAnEarlierRun` |
| Messages and backups of another load of the world are refused | `messagesOfAnotherLoadAreRefused`, `summariesReportsAndBackupsOfAnotherLoadAreRefusedToo` |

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
put out. Entries are submitted again, also late. No node fails that has the last copy of a
confirmed backup. The same holds as in the first ones, and a keeper that is in the run that
the log names always has the confirmed backup.

In 400 more like these the last copy may be lost too, so nodes also come back while a region
is stopped, and confirmations may reach the log late, also after their node has come back.
What holds is the same as where regions stop.

Once, outside the build, 38,926 worlds in which nodes come back, with three to seven nodes
and one to three keepers, ran without a fault. Nodes came back 130,852 times. In 19,461 of
them the last copy could be lost, 42,791 regions were stopped, and 1,246 confirmations came
from an earlier run of a node that was back.

Before nodes could come back, 39,291 more worlds with three to seven nodes ran for 4.7 million
crossings and 124,019 takeovers without a fault. In 15,713 of them a node and its keepers
could crash together, and 11,979 regions were stopped.

They do not show anything about time, load or real machines. That a node which is cut off
stops its entities before another one starts them is the task of its lease, which is not
here.
