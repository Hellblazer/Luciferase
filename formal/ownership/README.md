# Regions that change hands

**Last Updated**: 2026-12-29

[RegionTakeover.tla](RegionTakeover.tla) models the rules of
[RDR-025](../../docs/rdr/RDR-025-one-migration-path-on-fireflies.md) under "Moving a region", "When a machine dies" and
"Backups". The Java has them in `simulation/.../consensus/ownership`, and the nodes do not make backups yet.

There are three nodes, two regions and one entity. One log orders everything, and each node applies it at its own pace.
A node can crash and restart, or be cut off and come back.

## What has to hold

| Invariant | Meaning |
| --- | --- |
| `OneRuns` | No two nodes run the entity |
| `StaysRemoved` | No node that has applied the removal runs the entity again |
| `NotLost` | Once every region is taken up, the entity runs, unless it was removed or a takeover found no backup |
| `BackupStays` | No member drops a backup that a wait still names |
| `Fresh` | The entity never goes on from a state older than the last confirmed backup of it |

`Fresh` is checked only without cut-offs. A member that was cut off can hold a somewhat older backup, and the rules
allow it if the dead node had not yet said in the log that a newer one was confirmed.

## What each action stands for

| Action | In RDR-025 |
| --- | --- |
| `CrossByLog`, `GotX`, `TakeX` | An entity moves through the log, its state is sent, and its arrival reported |
| `Cross` | It changes region inside its node, without the log |
| `CloseBorder`, `Backup`, `MoveRegions` | The first three steps of moving a region |
| `Install`, `GotRegion` | The receiver starts the regions, and reports them once a backup has them |
| `Evict` | The second silent entry. The first is left out |
| `TakeOver` | The entry that gives a closed run's regions to others and names one backup. The leader submits it, or the node itself after a restart |
| `Beat` | A batch that says which backup is the last confirmed one |
| `Read` | A node applies one entry and brings what it holds to what its maps say |

## What the model showed

These rules were missing from RDR-025 and were added to it with this model. The random schedules of the Java
tests found the last, and a larger run than the listed ones the one before it:

| Rule | Without it |
| --- | --- |
| The border is closed around each region that moves, not only around all of them together | `SplitWithout`: `OneRuns` fails |
| A takeover may not name a backup older than the last that the dead run called confirmed | `OldBackupWithout`: `OneRuns` fails |
| A tombstone stays until every run with a region has a confirmed backup from after the removal, and no region waits for an older state | `RemovalWithout`: `StaysRemoved` fails |
| It also stays until the run that sent a region which has not arrived has such a backup | `SourceWithout`: `StaysRemoved` fails |
| An entity that comes with its region goes on from the region's state, also if the maps still await it from the node before | `PassingWithout`: `Fresh` fails |

The other controls leave out rules that RDR-025 had already, and each fails. One rule turned out not to be needed here:
with the first rule above, the states of regions that moved together may also arrive one by one (`OneByOne` holds). RDR-025
still sends them together.

## Two ways to check

- *Everything within the limits.* The configurations of `RegionTakeover` try every order of events, with few entries
  in the log (`MaxEntries`), and only the kinds of entry listed in `Kinds`.
- *One course of events.* [Paths.tla](Paths.tla) follows a given list of steps and leaves open only when each node
  applies the log and what each step chooses. That reaches faults that need more events than the first way can try. Each
  path has a run that shows that its end is reached.

On 2026-12-29 all 35 runs ended as expected.

These larger runs of `RegionTakeover` were made by hand on the same day, because they take 10 to 40 minutes each. None
found a fault in the rules as they are now. An earlier `removals` run found the last but one of the table above.

| Entries besides the end of a run | `MaxEntries` | `MaxRun` | `MaxTick` | `MaxCrashes` | `MaxAge` | States |
| --- | --- | --- | --- | --- | --- | --- |
| Removals: `beat`, `moveR`, `moveX`, `remove`, `take` | 5 | 1 | 2 | 1 | 0 | 2,005,587 |
| Restarts: `take`, `gotR` | 4 | 2 | 2 | 2 | 0 | 770,832 |
| Age: `moveX`, `moveR`, `take` | 3 | 1 | 3 | 1 | 2 | 2,639,283 |
| Arrivals: `moveR`, `gotR`, `take` | 5 | 1 | 3 | 1 | 0 | 4,662,023 |

All of them have `MaxLag` 1 and no cut-off. Besides, 25 minutes of random courses with all kinds of entry, up to 14 of
them in the log and 140 steps, visited 17 million states without a fault.

## What is assumed, or left out

- *The lease.* A node that can be evicted does not run. RDR-025 gives the argument, and `LeaseScheduleTest` checks the
  code of it. So `Evict` needs a node that is down or cut off.
- *Submission.* An entry gets its place in the log when it is submitted. A node that decides on old maps is one that has
  not applied the entries before it. Entries that are lost or repeated are not modelled.
- *Backups* go to every other member that can be reached, and may reach only some of them. RDR-025 sends them to two. A
  takeover names any one that some member has, not always the newest. No backup is still on its way when a run is closed:
  a member that has applied the end of a run must not take another backup of it.
- *One entity.* The rules treat each entity by itself. Regions move in sets, and there are two.
- *Not here:* checkpoints, sizes and cuts of batches, bubbles that cover several regions, workers, the creation of
  entities, and removals of an entity that never moved, which need no log.
