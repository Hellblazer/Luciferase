# Fixed-region event trial

This is the L4a–c experiment for RDR-026. The two controllers are
Prime-Mover controllers in one JVM. The trial has no transport and gives
no throughput or fault-tolerance result for a live node. It leaves the
tick path and production ownership unchanged.

## Observation contract

The comparison holds the seed, partition, coordinate frame, time origin
and external input fixed. A different partition changes what is local
and can change the trace. Time is integral with a 1 ms quantum. The controller
comparison uses a proposed partition and remote observation latency
S of 50 ms. These are trial choices. The proposed reaction delay R of
50 ms first applies in L4e.

At t, use the latest applicable source record dated through t − S.
Initial copies are visible from the start. Extrapolate to t and clamp
at the end of the leg. Resolve a contact ending at t using the prior
observation, then bind its successor against the inclusive view. A
change of executor at c changes a remote reader's source at c + S.
Local execution suppresses the entity's remote copy.

`BandPublisher` receives committed changes in source order and drains
only closed dates. An unchanged leg can enter or leave a reader's band.
The band includes sensing reach, holding slack and maximum travel in S
plus one millisecond for the prior observation, with outward rounding
at coordinate scale. Slack includes any travel beyond the margin before
the next whole millisecond. An uncertified speed sends the copy to every
reader. `DatedView` retains the whole trial history.
The epoch in this fixture orders the entity's successive owners. It is
distinct from the version of a leg and from a live directory assignment.
A live adapter must fence assignment and run separately.

| Check | Failure exposed |
|---|---|
| `BandPublisherTest` | Missing entry, obsolete forecast, late publication at a rounded face |
| `DatedViewTest` | Early turn, stale owner, duplicate, endpoint or distance-order error |
| `PartitionTrialTest` | Indexed observation differs from the complete source history |
| `PartitionControllersTest` | Unequal region progress changes either trace, loses the contact at 150 ms or misses the second at 200 ms |

## Executor transition

`BorderTrialTest` scripts one resident per controller with a fixed region
map. The maximum margin is one quarter of the clearance left after sensing.
A face crossing changes the geometric cell. A separate margin event may
change the executor. If departure is blocked, stop at the last legal
millisecond. The source filing remains searchable. A turn cancels the
old predictions even for generation zero.

For an allowed crossing the source captures the endpoint and pending
work, cancels old handles and exchanges the live filing for an obligation
before the caller can deliver the packet. A retry returns that same
packet. The strict fixture holds the destination before c, installs once
at c, then runs ordinary work due at c. A deadline ten milliseconds later
remains ten milliseconds later. New events continue the transferred
occurrence counter. A reserved child starts with its own ID in its own
cell. There is no confirmation channel in this fixture. The obligation
remains outstanding, and an arrival cannot cross again.

## Coverage limits

The controller comparison has one sensor and one beacon per region.
A turn visible at 227 ms must cancel the prediction for 243 ms. A
contact already due at the visibility boundary still resolves against
the prior view. The comparison does not transfer an entity. The
separate border fixture does not test simultaneous opposite crossings,
random decision counters, or the complete D5 steps 3 and 4. Neither
fixture sends remote effects or strikes or tests settlement after R.

## Integration boundary

L4d needs the reviewed shared node and its identity, slot, lease,
confirmation and recovery interfaces. The fixture packet cannot stand
in for the complete D7 inventory. First round-trip the inventory through
the live image, owed and report paths. Then lose a receipt, reassign the
destination and deliver a removal and delayed strike along the old route.
Check both executors and the submission log. An ordinary crossing or
retry must produce zero CHOAM transactions.

On takeover, fence observations by region and assignment epoch before
comparing leg versions. A restored leg may have a lower version than a
discarded prediction. Bound slack for waiting arrivals by the larger
of the travel limit L and the margin including rounding travel.

L4e will exercise the following trial settings on that path.

- Real time advances without waiting. Record admission and skew. Apply
  a remote effect after R from first admission. Preserve its ID and
  remaining delay on every forward. Rebase a transfer once at activation.
- Bounded mode uses a configurable wall budget, initially 5 ms in the
  fixture. Record a timeout once and continue without changing ownership.
- Replay includes mode, run, epoch, sender, sequence, event ID, payload,
  admission order, original and applied dates, delay, skew, timeout and
  overload response. Record when confirmation permits another crossing
  by entity, crossing number and application date. Preserve rebased dates
  across retries. No overdue event is silently discarded. Report the
  rollback interval after a crash and exclude that history from exact
  settlement claims.

These settings do not implement the later strict closure protocol.
The 2,000-agent target and 10,000-agent stress workload remain separate
from correctness tests.
