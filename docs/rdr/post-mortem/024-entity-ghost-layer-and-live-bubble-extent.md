# Post-Mortem: RDR-024, Entity Ghost Layer and Live Bubble Extent for the Bubble Grid

**Accepted:** 2026-12-19. **Close-out:** 2026-12-24. **Beads:** parent `Luciferase-rfxk9`. The gap for grids other than the demo's is `Luciferase-pq144`, reopened and narrowed on 2026-12-24 on the owner's word: PR 390 made the non-demo adapter create ghosts, and no behaviour reads them.

## Outcome

Entities sense across leaf faces. Each tick a bubble sends the entities that pass the ghost rule to the leaves that can sense them, and a behaviour's query reads its own bubble's snapshot merged with those ghosts. The entity box is live and drawn. The predator and prey demo runs in a world of edge 1024 with 2,000 entities, unscripted and bit-exact for a seed.

The demo then grew past the RDR: page animation, body-length sensing radii, behaviour memory, predation, births and starvation were all built under it.

## Predicted and realized

| | Predicted | Realized |
|---|---|---|
| Snapshot grid index (A5) | A uniform grid with cells of side `R_max` cuts sense time | No measurable gain in sense time (step 1d). The cell side is `R_max` capped at 45. Amended 2026-12-20. |
| Cost of the exchange | Not measured at acceptance | About half the tick at 1,120 entities (step 3c). Amended 2026-12-20. |
| Ghost copies per entity | 0.8 before a split and 2.6 after, at edge 512 | 3.59 at 2,000 entities in the default world of 1024, 5.11 at 5,000, 6.23 at 20,000 |
| Default world | Edge 512, with 256 as the fallback | Edge 1024, 2,000 entities (1,964 prey, 36 hunters), on the owner's decision of 2026-12-21 |
| Sensing radii | Kept at the behaviours' 42 and 45 (owner decision 2) | 105 and 147 in the default world, derived from the clearance (PR 434) |
| Tick | Six phases | Nine: snapshot, advertise, send, sense, resolve, remove, apply, birth, topology (PR 436) |

## Divergences from the RDR

- **Leaf slack in the ghost rule.** The leaf test adds the receiver's leaf slack (PR 372). Amended 2026-12-20 on the owner's decision.
- **Performance work stayed under this RDR** (owner, 2026-12-21): the default speed of 2, the playback multiplier and interpolation (PR 414), and the sense-phase cuts (PR 428).
- **Page animation and the page clock** (PR 433, follow-ups in PR 455) are not in the RDR.
- **Behaviour memory, alarm, pack hunting and body-length radii** (PR 434). The radii change goes against owner decision 2, "keep the behaviours' radii". The record of the owner's agreement is his answers in session ("yes, hunters can sense beyond that"; "let's make it look good"), not a written decision.
- **Predation, births and starvation** (PR 436) are not in the RDR. Hunter numbers do not follow the prey supply; the owner set the bar at a demo that looks good and survives, not an ecosystem model.
- **Page controls**, with a toggle for the boxes (PRs 437 and 438).
- **What the page draws for an entity box** (PR 455). The outline is interpolated between frames, padded to a minimum edge, and stretched to the nearest drawn entity that no outline holds. A drawn box can therefore hold an entity its leaf does not own. Ghost exchange uses the records' box.
- **The committed frame recording was replaced** by a recording made live in each test run (PR 455).

## Measured at close-out

- Tick cost on hellmini, seed 42, mean of ticks 21 to 60: 12.42 ms at 2,000 entities, 36.75 ms at 5,000, 286.89 ms at 20,000. The PR 434 follow-up recorded 7.0, 25.1 and 235 to 240 ms; its host is not stated, so the two sets are not comparable.
- Sense is 48.5% of phase time on the profiled 600 s run at speed 2 (main `14acc1b8`, hellmini, seed 42). The developer found no plain waste in it; nothing measures that judgement.
- Splits and collapses after tick 4800: 70 and 73. The figures of 69 and 70 from before the behaviour redesign come from no test in the tree.
- `PredatorPreyGridPageContainmentTest.theFullDemoFigures` reproduces the full-population containment figures. It is tagged `performance` and `performance-long`, took 1,017 s on qwent, and no workflow runs it.

## Lessons

- The grid index (A5) and the cost of the exchange were accepted unmeasured. The first measurement contradicted both, and the RDR was amended the day after acceptance.
- Close-out review found statements in pull request bodies that were stronger than their evidence: observed figures written as bounds, a behaviour change stated for a behaviour it did not touch, and figures from probes that are not in the tree. A figure in a record names the test that reproduces it, or says it has none.
- A close-out fix loosened two test bounds to pass. The reviewer measured that the original bounds still held, and they were restored. A bound moves only on the owner's word.

## Follow-ups open at close

- Page clock: after a slow spell, a separate 300 ms gap and recovery, the playhead jumps once at 21 to 26 times normal speed; bursts of frames freeze it for 7% to 30% of renders. Both are from the PR 455 code review, with a probed fix for the first.
- `PredatorPreyGridPageContainmentTest`'s javadoc says the full-demo test runs only when asked for by method or profile; selecting the class also runs it.
- Grids other than the demo's: `Luciferase-pq144` (open). In `MultiBubbleSimulation` ghosts are created and no behaviour reads them, so an entity there cannot sense across a bubble boundary; the adapter's margin of 10 is not tied to a sensing radius.
- Predation is settled across bubbles outside `BubbleExchange`. `PredatorPreyGridSimulation.resolve` collects strikes from every bubble and `remove` takes the prey out of its owner's bubble, feeds a hunter that may be in another and clears targets everywhere, with no message type. The RDR says a bubble never reads another bubble's store and calls `BubbleExchange` the seam for a network implementation. In one process nothing breaks; a network `BubbleExchange` alone would not run this tick. Running between hosts needs a strike message and a grant message.
- The defects the RDR named in the older ghost code (gap 3) are still in the tree, and the RDR keeps that code as the starting point for exchange between hosts: `GhostStateManager.getGhostPosition` clamps to bounds, `InMemoryGhostChannel.deliver` calls every handler, and `EnhancedBubble` builds that stack. No bead names them.

## The nine gaps at close

| Gap | At close |
|---|---|
| 1, 2 | Closed in the demo: advertise, send and receive feed the perception. `BubbleExchange` replaces `GhostChannel` |
| 3 | Bypassed: the demo has a new store and exchange; the old code's defects remain (above) |
| 4 | Closed: the entity box is used by the ghost rule and drawn |
| 5 | Closed in the demo: the declared radius drives the rule. Open in the non-demo adapter (`Luciferase-pq144`) |
| 6 | Closed: world edge 1024, with a clearance check |
| 7 | Closed: candidates read per tick, ghosts cleared per snapshot |
| 8 | Closed: snapshot tick |
| 9 | Closed by PR 361 |

Source: the close critique of 2026-12-24 (T2 `Luciferase/critique-beff6427d-Luciferase-rfxk9-2026-12-24-substantive-critic`), which read the code at beff6427 and ran nothing.
