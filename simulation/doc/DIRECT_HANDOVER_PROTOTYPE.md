# Direct handover: a prototype

**Status**: experiment of 2026-12-30, in the test sources only. The ownership log
still decides every transfer (RDR-025, D4). See RDR-027 for where this could lead.

Two workers hand an entity to each other without the log. The code is in
`simulation/src/test/java/com/hellblazer/luciferase/simulation/consensus/segment/`:
`SegmentWorker` has the rules, `Directory` is what the log decides, `SegmentWorld`
is the simulated network, and `SegmentHandoverTest` the tests.

## The rules

A *segment* is a part of the world with one owner that runs its entities and two
backups on other workers. The log holds the directory: segment, place, owner,
backups and an *epoch*, a number that is new with each change and never used
twice. A worker that starts again is a new worker and holds nothing.

**Saved** means that the owner and one backup have it.

**A crossing**

1. The source stops the entity, puts it into its outbox under the next number for
   that pair of segments, and saves that.
2. Only then does it send the entity, again and again until step 4.
3. The receiver runs it, once for each number, and saves its arrival.
4. Only then does it say so, and the source clears its outbox.

**Permission to run.** An owner runs while a backup has answered it lately. The
time counts from when the owner asked. With each question it says whether it has a
permission; an owner that has none for a while, because no answer reaches it, is as
good as silent to its backups.

**A takeover.** Both backups have to agree. Each stops answering the old owner,
waits until the permissions that it gave have run out, and gives the other what it
has more. When they have the same, one of them asks the log to become the owner.

**Other backups.** They come through the log. From the moment that an owner has
asked for them until the log has decided, *saved* and *permission* each need one of
the present backups and one of the new ones. This lets an owner that has lost both
backups get others. The one that is to become a backup keeps the copy until the
log says something else about the segment, however long that takes.

**A planned move.** The target becomes a backup in all but name. The owner then
stops, and when both have everything the log makes the target the owner. Nobody is
chosen as a backup or an owner before it has a copy.

**A split or a join.** The log marks the segment. From then on nobody begins a
transfer to or from it, and entities may stand outside it for a while. When all
other segments have said that nothing is on its way, and all three holders have the
same copy, the log puts new segments with new names in its place.

## What was tested

All of it in one thread, with clocks that run up to 1% faster or slower, and
messages and log entries that get lost, come twice, late and in another order. The
same seed gives the same run. At each step of an entity the test checks that
nobody runs it who is behind; at the end, that every entity is run.

| Test | Result |
|---|---|
| 30,000 random runs of about 20 s with crashes, pauses up to 4 s, workers that are cut off or can only send, a log that stands, splits, joins and moves | No entity run by two, none lost |
| One worker dies, stands 3 s, is cut off or can only send, before each of 892 events of a scenario with a split, a join, a move and 84 crossings: 4 times 4,460 runs | The same |
| Each of eleven rules left out | Each one is noticed |
| The log stands for 20 s | Entities go on running and crossing, and none waits more than two ticks |
| An owner dies | Run again after 1.3 s of simulated time, with the times below. Up to 19 steps, about a second, of an entity's movement lost |
| An owner loses both backups | It gets others through the log |
| An owner and one backup die together | The segment stands for good and is not run twice |

CI runs a part: 200 random runs, and a fault before each fifth event.

Times used: a backup's answer lets the owner run for 1 s, and an owner is taken for
dead after 0.7 s. A log entry took 0.1 to 0.2 s. With a longer allowance for pauses
the takeover takes longer.

The random runs and a review found four faults in the first versions. A worker that was
to become a backup forgot its copy after 2.8 s without a word, and the log made it a holder
after that. And a planned move to a worker that didn't answer kept the entities
standing for 3.5 s. A segment that was joined with another just after a takeover could
get backups that had no copy yet, and was lost with its new owner. And an owner that
could send but not receive stood for as long as that lasted.

**Traffic.** Counted, not measured, with 300 bytes for an entity's state (the size
that RDR-025 counts with): 2.2 to 2.3 KB for a crossing, with 5 and with 20
workers. The state goes to two backups, the new owner and that one's two backups.
Through the log it goes to every node, so to at least 5 or 20 in all, before what the
consensus itself sends; that is 1.5 KB and 6 KB. So with five machines there is no
saving to be had for certain, and with twenty there is.

## What it doesn't show

- **Real machines.** That a crossing between two of them stays within one tick is an
  estimate from a round trip of about 0.5 ms. It was a condition for going on, and it
  is open.
- **Two of the three holders lost before one is replaced.** The segment stands for
  good, and that spreads: entities that others have sent to it stand too, and a split
  or join of any other segment never ends, since it waits for this one's answer. A
  real version needs an operator's step that goes on from the last copy. This is
  weaker than today, where the log has each crossing. The random runs avoid it on
  purpose. It includes a worker that dies after an owner has chosen it.
- **Several workers on one machine.** They die together, so a segment's holders have
  to be on different machines. The prototype has no notion of machines.
- **Births and deaths of entities.** An entity counts once its birth is saved.
- **Going back to a world save,** and anything between two segments other than a
  crossing, such as a hunt.
- **Space.** The world is a line, and an entity goes to whichever segment covers its
  place.
- **Workers that hear the log late.** One that isn't cut off, and hasn't just stood
  still, hears of each entry about 0.2 s late at most.
- **The time after a takeover.** The new owner has one backup, and looks for a second.
  If that one takes over too before it has one, it runs with none, without anybody's
  permission, and its death loses the entities.
- **Many entities.** At most 400 entities and 20 workers, which are simulated.
- **A proof.** An earlier small TLA+ model, which isn't in the repository, has the crossing and the takeover, but not
  the rule for other backups as it is here, nor splits and joins.
- **Workers that lie.** As RDR-025 (A5), it assumes that they fail by stopping.

## Going on or not

Two conditions were set. That nothing is lost or doubled holds in the simulation,
as long as no segment loses two holders at once. That a crossing between real
machines takes less than a tick is the next thing to measure, on two machines. The
gain is a world that keeps going while its log stands, and traffic that doesn't
grow with the number of machines. The price is a second protocol to maintain beside
the log, and D2 and D4 would have to be opened again.

The pause at a crossing is no gain by itself if ownership changes are submitted before
the crossing, which is the direction taken for RDR-026. RDR-027 sets the two against
each other under "Stage 2". The prototype moves entities by ticks; with RDR-026 it
would have to hand over an entity's leg and pending events too.
