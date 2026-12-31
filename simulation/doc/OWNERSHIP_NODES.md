# Ownership nodes, one to a machine

**Last Updated**: 2026-12-30
**Status**: Current

`OwnershipNodeMain` runs the world of `OwnershipSimulation` with each node in a process of its own. The nodes find
each other with Fireflies, keep one CHOAM log, and hand entities to each other as RDR-025 describes: the log decides,
and then the old owner sends the entity's state to the new one. All of it goes over Delos's mutual TLS server. The
node itself (`OwnershipNode`, `NetworkNode`) is main code. This program is test code around it, with points for
entities: it shows how the ownership protocol behaves on a network, and is no server for a game. [ANIMAL_NODES.md](ANIMAL_NODES.md)
has the predator/prey world on the same node.

## Pack it

```bash
simulation/scripts/bundle-ownership-nodes.sh
```

This writes `simulation/target/ownership-nodes.tar.gz`. A machine needs only Java 25 to run what is in it. The commands
below are given in the unpacked directory.

## Prepare a world

```bash
./ownership-node prepare world nodes=10.0.0.1:7000,10.0.0.2:7000,10.0.0.3:7000,10.0.0.4:7000,10.0.0.5:7000
```

There have to be at least four nodes. `world/plan.json` holds the addresses, the public part of each node's identity and
the settings. `world/node-<i>` holds the keys of node `i`. The key store's password is a constant in the test source, so
whoever has the directory has the keys: they are for a test, and each belongs only on its own machine. Copy to machine
`i` the plan and `node-<i>`, in the same places.

Settings are given to `prepare` as `name=value`:

| Name | Default | Meaning |
| --- | --- | --- |
| `entities` | 40 for each node | entities in the world |
| `speed` | 0.1 | the most an entity moves in a second, as a part of the world's edge |
| `tick` | 50 | ms between two ticks of a node |
| `timeout` | 5000 | ms after which a submission to the log is made again |
| `viewGossip` | 10 | ms between two gossip rounds of Fireflies |
| `gossip` | 5 | ms between two gossip rounds of a CHOAM producer |
| `broadcast` | as `gossip` | ms between two rounds in which CHOAM passes on blocks and asks for those it misses |
| `batch` | 15 | ms between two batches of a CHOAM producer |
| `epochLength`, `epochs` | 33, 12 | Ethereal's epochs |
| `unitTimeout` | 5000 | ms Ethereal waits for a unit |
| `checkpointDelta` | 1000 | views of the log between two checkpoints |
| `flocks` | 0 | how many flocks the entities move in; 0 lets each go by itself, in straight lines |
| `flockRadius` | 0.05 | the most a member is away from the centre of its flock, as a part of the world's edge |
| `lease` | 0 | ms a node runs its entities without the log having heard from it; 0: nobody takes over from a node that dies |
| `slowestPace` | 0 | ms a node with nothing to order rests between two units of Ethereal; 0 is no rest |

With `slowestPace` 0 a node with nothing to order goes through its epochs as fast as it can, as Delos 0.5.3 did. What
that costs in processor time while idle is not measured. With 0, a group of four with one node gone and back may decide
nothing for some seconds until that node has caught up (not measured here). With Delos's own default,
`slowestPace=1000`, it rests, and an idle epoch of these settings was seen to take some 16 s, so that a view change in
a quiet log waits for minutes. The hellmini measurements were made without rest.

Some settings of Delos cannot be given to `prepare`, and are the same on every node: a node holds the units of 50
Ethereal epochs for one that is behind, and it keeps Delos's default of 5 cached checkpoints.

With `flocks` the entities start all over the world and need up to about 20 s to gather. A flock's centre then goes in
a straight line at `speed` until it turns back at a face of the world, so many entities cross a border within a second
or so. The nodes work out where a flock is from the time of day, so their clocks have to agree.

With `lease=20000`, the time that RDR-025 sets, a node says something in the log at least every 2 s and sends the state
of all its entities to two others once a second. If the log has not heard from it for 22 s, the others take over its
entities from there, those that never changed nodes included. It has stopped them by then, if it still runs. Another
lease changes the 2 and the 22 s in proportion. A shorter one than the longest pause of the log makes nodes stand still
or be given up without need. A node that comes back after that has no region, and runs entities again only when it gets
some: ask for them ("Move regions" below), or it gets some in the takeover from another node. `settle` has to be longer
than half the lease.

The defaults are those of the simulation in one process, and suit nodes on one machine or a fast network. The gossip
intervals also set how soon a silent node is taken for gone, so machines that are busy or far apart need longer ones.

## Run it

On machine `i`, for the first start of a world:

```bash
JAVA_OPTS=-Xmx2g ./ownership-node run world 0 mode=form
```

Each start has to say which it is; a node does not work it out from its directory. A command or a service file that
runs `run` without `mode=` fails at once. Once a node has joined the others, `mode=form` is refused: what starts it again,
a service file for one, needs `mode=resume`.

| Option | The start |
| --- | --- |
| `mode=form` | the first of a new world, and again of a node whose first start ended before it had joined the others |
| `mode=resume` | of a node that kept its directory: `blocks`, `blocks.consensus`, `view.votes` and `identity` |
| `mode=join` | of a node whose block store has been set aside; it gets the log from the others |
| `others-stopped=N` | with `resume` or `join`, after all the nodes have stopped: node `N` starts the view again |

The order does not matter: the nodes ask the first one until it answers. A node gives up if one of the steps to a
running world takes longer than `starts=SECONDS` (120). For a run of days, start it as a service, or with `nohup`, so
that it does not end with the login. `bind=HOST:PORT` listens on another address than the one in the plan.

To end a run so that it can be checked in full, put one and the same instant, a little ahead, into the file `until` in
every node's directory:

```bash
echo 2027-01-05T18:00:00Z > world/node-0/until
```

At that instant the entities stop. After `settle=SECONDS` (30) more, each node writes what it holds and ends.

Take out one node at a time. Take out the next only when the last `committee` line of the records began after the
former node was back (it's a new line since then) and names nobody as `vacant`. A node that was away while a committee
was chosen has no say in it, also when it is back, and if one more goes in that time, the log can stand still until that
one is back. The next committee is chosen while the present one is in office, so a line that was there before the node
came back says nothing about the committee that follows.

To take a node out, send it TERM, or KILL for a crash. Wait until the others have left it out: the last `view` line of
their records no longer names it. Then start it again with `mode=resume`:

```bash
./ownership-node run world 3 mode=resume
```

It is the same member with the blocks, consensus keys and view votes it had. It refuses to start if one of them is not
there, and `mode=form` or `mode=join` is refused while a block store is there. `mode=form` is also refused for a node that
has been in this world (the file `joined` in its directory): it would make its entities a second time. An ownership node
makes its entities with `mode=form` only, so if node 0's first start fails after the others have got past their view step,
prepare a new world. Never start a node from an older copy of
its directory, and never one that has lost `view.votes`: it can vote against what it voted before. A second process on
the same directory does not start, since the first holds a lock on `identity/lock`. A node that is left out again soon
after it came back joins again by itself if they tell it, as below, and otherwise has to be started once more. Without a
`lease`, entities that had never changed nodes are lost when the node that created them stops, since the log does not
know of them. An entity whose state a stopped node still has to send then stands still until that node comes back. A
world that ran with Delos 0.5.3 or earlier cannot be run again, since its block stores are refused. Delos has no rolling
upgrade: all nodes change version together.

**A node whose store has to go.** A node whose records say `behindTheStores` cannot get the blocks it lacks from the
others any more, and nothing in it removes its store: that is for a person to do, one node at a time. The same holds for
a node that has lost or damaged `blocks` or `blocks.consensus` (the two belong together). Stop it, wait until the others
have left it out, move both aside and join it:

```bash
mkdir world/node-3/set-aside && mv world/node-3/blocks world/node-3/blocks.consensus world/node-3/set-aside/
./ownership-node run world 3 mode=join
```

Keep `identity` and `view.votes`. Delos's recovery guide (`DISASTER_RECOVERY.md`, S-01) has the rules. A node whose
records say `halted` is one for the same guide.

**When all nodes have stopped**, run each with `others-stopped=N`, the same `N` on all of them, a node that kept its
store. Node `N` starts the view and the others join it. A node that lost its store is run with `mode=join`, the others
with `mode=resume`:

```bash
./ownership-node run world 0 mode=join others-stopped=1
./ownership-node run world 1 mode=resume others-stopped=1
```

A node goes on once its view holds more than half of the nodes of the plan; one that was told another `N` than most can
be left in a smaller view, and then gives up and says why. Give `others-stopped` for that start only. A node started with
it while the others run asks only node `N`, and node `N` started with it then starts a view of its own, and gives up.
This brings back the group and its log. The entities were in the memory of the processes, and so were the backups that
each node held of the entities of others, so the world does not come back as it was; to measure, prepare a new one. The
full stop has been run with `animal-node` and not with these nodes.

The others may also vote out a node that runs but has not answered them for a while. If it asks them, they tell it, and
it joins them with a new view while its log goes on; its records get a `votedOut` line. It has three attempts of 60
seconds each, and if none of them succeeds it ends as failed, with the cause in its records. It is not told in two
cases. They tell it only until their
view has changed once more. And a node that has itself shunned all the others (given up on them) does not ask them
(Delos ADR-0023), so it is never told, even in time; a network partition is where that happens. A node that is not told
stays out and has to be stopped and started again. The process test covers one node of five that is suspended until the
others have left it out. It does not cover a node behind a network partition, nor one that was away for more than the 50
epochs.

The nodes leave a stopped one out by a vote on the view, which with four nodes needs three of them. Once the others
have voted on a view without the stopped ones and are too few to install it, they say `The view cannot change` in
their logs and take nobody back, not even the stopped nodes when they are started again. Stop all nodes; then either
resume them as above or prepare a new world. How many of five or more nodes may stop together is not established here. Delos's recovery guide (S-03a,
"A Group That Has Lost Too Many Voters") has the steps for keeping the log, which have not been tried with these nodes.

### Move regions

With a `lease`, regions can go from one running node to another. To get regions for node 3, which has come back after a
takeover, put its index into the file `fill` in the directory of any node that runs:

```bash
echo 3 > fill.tmp && mv fill.tmp world/node-0/fill
```

It gets as many as the others have, taken from those that have the most. To empty a machine before it is taken out, so
that not even its last second is lost, make a file `empty` in the directory of its node:

```bash
touch world/node-3/empty
```

The node deletes the file and writes a line `fill` or `empty` with the number of regions that are to go; 0 means that
there was nothing to do, or that it does not know the other node as up yet. The regions go within seconds, once a backup
of them is confirmed. The records do not say when the last has gone; a node that is empty begins no entities any more. It
can get regions again if another node dies.

## Check it

Every start of a node writes `records-<start>.jsonl` into its directory. Copy the records of all nodes to one place, each
node's into a directory of its own, and run:

```bash
./ownership-node check world                      # with the records in world/node-<i>
./ownership-node check world some/where other/place ...
./ownership-node check world absent=3             # node 3 was taken out before the end
```

Each node writes down every handover in the world, about 1 GB in three days at 10 handovers a second, and a node that
starts again writes those of its log once more. The records of days need memory: a few GB, as in `JAVA_OPTS=-Xmx8g`.

It reports whether an entity was lost, run by two nodes or changed on the way, and then the times. It ends with 0 if
nothing was wrong. Every node has to have written what it held at the end, but for those named as `absent`; without
that the check fails, since nobody knows where the entities are. `clocks=MS` (100) is by how much the machines' clocks
may differ. Times on two machines are compared, so keep the clocks together with NTP; a pause is no more exact than
they are.

What the figures are:

- **decision**: from the submission of a batch to its being applied on the node that made it.
- **pause**: from an entity's last step on one node to its first on the next. An entity goes on moving while its move
  waits for the log, up to a distance limit, so a pause is shorter than a decision, and less so the faster it moves.
- **ticks late**: ticks that began more than 50 ms after they were due, from the moment the entities began to move.
- **cpu, heap, network**: sampled every 5 s; the processor time as a share of all cores, the heap in use whether or not
  it is garbage, and the bytes on all interfaces but the loopback. Only Linux tells the last.
- **rewound**: how often an entity went on from an earlier place, because a node had stopped and lost what it had of it.
  After a takeover the check does not know the place in the backup, so it does not check the one where the entity goes on.

A node that is killed leaves the last steps of its entities unwritten. The check counts those as `unchecked`.
