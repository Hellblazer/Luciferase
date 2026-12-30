# Animal nodes: the predator/prey world on several machines

**Last Updated**: 2026-12-30
**Status**: Current

`AnimalNodeMain` is one node of a predator/prey world that is spread over at least five processes, one to a machine.
Each node runs the animals of its own stretch of the world. An ownership log (RDR-025) decides which node runs an animal
that crosses a border, and when a node dies the others go on with its animals. See
[OWNERSHIP_NODES.md](OWNERSHIP_NODES.md) for the log and its settings.

## Pack it

```bash
simulation/scripts/bundle-ownership-nodes.sh
```

A machine needs only Java 25 to run what is in `simulation/target/ownership-nodes.tar.gz`. The commands below are given
in the unpacked directory.

## Prepare a world

```bash
./animal-node prepare world nodes=10.0.0.1:7000,10.0.0.2:7000,10.0.0.3:7000,10.0.0.4:7000,10.0.0.5:7000
```

`world/plan.properties` is the same for every node and holds no secret. `world/node-<i>` holds the keys of node `i` with
their password: whoever can read it can be that node. Copy to machine `i` the plan and `node-<i>` only, in the same
places.

Settings are given to `prepare` as `name=value`; times are in ms:

| Name | Default | Meaning |
| --- | --- | --- |
| `seed` | 42 | of the animals |
| `prey` | 120 | prey in each of the 12 groups |
| `scattered` | 524 | prey in no group |
| `hunters` | 36 | |
| `lag` | 2 | ticks of 50 ms that a message between two nodes is expected to take at most |
| `patience` | 20 | ticks after which a node that says nothing is left out of account |
| `lease` | 20000 | how long a node runs its animals without the log having heard from it |
| `viewGossip` | 50 | between two gossip rounds of Fireflies; lower costs processor time |
| `gossip` | 250 | between two gossip rounds of a CHOAM producer |
| `broadcast` | 100 | between two rounds in which blocks are passed on |
| `batch` | 60 | between two batches of a producer; lower costs processor time |
| `slowestPace` | 0 | how long a producer with nothing to order rests before its next unit; 0 for one that does not rest |
| `timeout` | 5000 | after which a submission to the log is made again |
| `saves` | 300000 | between two saves of the running world |

## Run it

On machine `i`, for the first start of a world:

```bash
./animal-node run world 0 mode=form
```

Each start has to say which it is; a node does not work it out from its directory. A command or a service file that
runs `run` without `mode=` fails at once. Once a node has joined the others, `mode=form` is refused: what starts it again,
a service file for one, needs `mode=resume`.

| Option | The start |
| --- | --- |
| `mode=form` | the first of a new world, and again of a node whose first start ended before it had joined the others |
| `mode=resume` | of a node that kept its directory |
| `mode=join` | of a node whose block store has been set aside; it gets the log from the others |
| `others-stopped=N` | with `resume` or `join`, after all the nodes have stopped: node `N` starts the view again |

`bind=HOST:PORT` is for a machine that listens at another address than the plan names. `starts=SECONDS` (default 120) is
how long a node waits for each step of the start, such as for the others to be there. `camera=FILE` opens a camera feed.

A node writes its births, deaths and a line a second to `world/node-<i>/records-<start>.txt`. A TERM stops it.

- **A node that dies:** the others take over its animals once its lease has run out, some 24 seconds after with the
  default. What it did in its last second or two is undone.
- **A node that comes back** is started with `mode=resume`, once the others have left it out (their records' last `view`
  line no longer names it). It joins the group again and asks the others for its share of the animals. The same goes for
  a node that has none for another reason, such as one that was taken over because it was too slow. It needs its
  `blocks`, `blocks.consensus` and `view.votes`. Never start a node from an older copy of its directory, or one that has
  lost `view.votes`.
- **A node whose store has to go**, because its records say `behindTheStores` or `blocks` or `blocks.consensus` is lost
  or damaged: stop it, wait until the others have left it out, move both aside (the two belong together) and start it
  with `mode=join`. Do this for one node at a time. Nothing in the node removes its store.

  ```bash
  mkdir world/node-2/set-aside && mv world/node-2/blocks world/node-2/blocks.consensus world/node-2/set-aside/
  ./animal-node run world 2 mode=join
  ```
- **To take a machine out** without a stop, make the file `empty` in its node's directory (`touch world/node-0/empty`).
  The node gives all its animals to the others and writes `phase emptied` to its records when it has none left; then stop
  it. Without the file it asks for animals again.
- **All nodes stopped:** see "All nodes stopped" below. The group and its log come back, the animals do not.
- **A first start that fails** (another node was not there in time, say) is made again with `mode=form`. Node 0 is the
  exception once the others have got past that step (their records say `phase view`): start it with `mode=join`. With
  `mode=form` it asks nobody, and would start a view of its own. A node that was stopped after it had joined the others
  and before it had made its animals cannot be run again: prepare a new world.
- **A node that cannot keep up** leaves ticks out, so its animals go slower. After a long step it also waits a third of the
  time the step took, for its log to keep up. Otherwise its lease would run out and all its animals would stand still.

## All nodes stopped

A stop of all nodes loses what their processes held in memory: the animals, and the backups that each node held of the
animals of others, from which a node that dies is taken over. The group and its log come back, the world does not. In one
run of the process test, a world of 82 animals held 4 of them after such a restart.

**If you plan the stop**, stop the world with the file `stop` first, follow the steps under "Save it, stop it and start
it again" until that save is whole, and start a new world from it. No rule here deletes the parts of such a save.

**If the stop was not planned**, copy every node's `saves` directory to a place of its own before you start the nodes
again:

```bash
for i in 0 1 2 3 4; do rsync -a machine-$i:world/node-$i/saves/ before-the-restart/; done
```

A node keeps its newest 12 parts and those of a world that was stopped with `stop`. After each part that it writes, it
deletes every other part of its own that is more than 24 hours older than that one. So the parts from before the stop go
once they are 24 hours older than what the restarted world has written: after a stop of more than a day, all but the
newest 11 go with the first part written after the restart, and those 11 one by one with the parts that follow.

To start the nodes again, run each with `others-stopped=N`, the same `N` on all of them, a node that kept its store, and
with `mode=resume`, or `mode=join` for one that lost its store:

```bash
./animal-node run world 0 mode=join others-stopped=1     # lost its store
./animal-node run world 1 mode=resume others-stopped=1   # and 2, 3, 4
```

A node goes on once its view holds more than half of the nodes of the plan. Nodes that were told different `N` can end
up in different views, and one in a view of half or fewer gives up after `starts` seconds and says why. Give
`others-stopped` for that start only: a node `N` started with it while the others run starts a view of its own, and gives
up in the same way.

## Save it, stop it and start it again

While the world runs, each node writes its part of a save every five minutes (`saves`), into a directory for each save:
`world/node-<i>/saves/<mark>/node-<digest>.pb`. A part has another name until it is whole, and holds no keys. Copy the parts
to another machine soon: a disk that is lost takes its part of each save with it.

A node deletes its own parts once they are 24 hours older than its newest, apart from the newest 12 and those of a world that
was stopped. Where the parts of all nodes come together, make saves of them first, and then clear the old ones:

```bash
./animal-node complete saves
./animal-node clear saves
```

`clear` keeps all of the 24 hours before the newest save, the first of each day (UTC) for 30 days, the newest 12, and each
that the world was stopped with. Delete those last ones by hand. Parts that never became a save go after 24 hours, once there
is a newer save. Use one such directory for each world that you `prepare`.

**To stop the world** without losing anything:

1. Make the file `stop` in the directory of one node (`touch world/node-0/stop`). All animals stand still, and stay so if a
   node starts again.
2. When a node has written its part of this last save, the file `stopped` in its directory has the name of the mark. The
   records of node 0 say `notStopped` if the log doesn't take the stop in within 30 seconds, as when most nodes are down;
   then only an earlier save is left.
3. Bring the parts together and make a save of them. The parts of a mark have different names, so the directories can be
   copied over one another:

   ```bash
   for i in 0 1 2 3 4; do rsync -a machine-$i:world/node-$i/saves/ saves/; done
   ./animal-node complete saves mark=<mark>
   ```

   It ends with 0 if that mark is a whole save now, and otherwise says which nodes' parts are missing or what is damaged.
   Without `mark` it looks at the newest. Use the build that wrote the parts.
4. Stop the processes once the save is whole, and not before.

To go on instead, delete the file `stop`. Stopping a process with a TERM never stops the world.

If a node is dead, the others take over its animals also while the world stands still. The nodes that get them then save once
more, so their `stopped` names a newer mark: do step 3 again with that one. The mark that sorts last is the newest.

**To start a new world from a save**, with the same or another number of nodes and the same or a newer build:

```bash
./animal-node prepare next nodes=10.0.0.1:7000,... from=saves/<mark>
```

Copy `next/save` to every machine beside the plan. The animals, their ids, the seed and the numbers of animals are those of
the save; the other settings can be given. Never run the old world and the new one as if they were one: before the new one
goes on, the old one has to stand still or be gone. To go back, stop the new one and delete `stop` in the old.

A build that doesn't know the format of a save refuses it.

## Watch it

Each machine can have a camera server beside its node, a process of its own, so viewers don't slow down or crash the node.
Together they show the whole world: a browser goes from one server to the next as its camera does. On machine 0:

```bash
./animal-node run world 0 mode=form camera=/tmp/animals.sock
JAVA_OPTS="-Dcamera.feed=/tmp/animals.sock -Dcamera.areaPort=7100 -Dcamera.areaHost=10.0.0.1 \
  -Dcamera.peers=10.0.0.1:7100,10.0.0.2:7100,10.0.0.3:7100,10.0.0.4:7100,10.0.0.5:7100 \
  -Dcamera.address=wss://zero.example.org" ./camera-server 7082
```

`camera.peers` is the same on every machine, and `camera.address` is where browsers reach this one. Whoever reaches the
area port sees the whole world without being asked who it is, so keep it on a private network. The node and the camera
server have to be of the same build. A node that has no region, as after others have taken over its animals, is not shown.

## Check that no animal is lost

1. Make the file `rest` in each node's directory (`touch world/node-0/rest`). The animals then stand still.
2. After some seconds each node has listed the animals it holds in `held.txt`.
3. Collect the `node-<i>` directories in one place and run `./animal-node check world`, with `absent=2` if node 2 died
   for good. Its records are needed too.

After a `stop` the same can be checked without `rest`. A world that began from a save is checked against that save.

The check counts all births and deaths against what is held. It ends with 0 if no animal is missing, back from the dead
or on two nodes. It leaves out what a dead node did in its last 3 seconds.
