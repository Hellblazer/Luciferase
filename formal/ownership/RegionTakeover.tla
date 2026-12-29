--------------------------- MODULE RegionTakeover ---------------------------
(* Copyright (c) 2026, Hal Hildebrand. All rights reserved.                *)
(* SPDX-License-Identifier: AGPL-3.0-or-later                              *)
(*                                                                         *)
(* The rules of RDR-025 by which regions change hands: moves, crossings,   *)
(* the takeover of a closed run, backups, tombstones. One entity, one log  *)
(* that each node applies at its own pace. README.md says what each action *)
(* stands for, and what is assumed.                                        *)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS Nodes, Regions, Home,   \* Home, the first host of all regions
          Start,                  \* the region that holds the entity at first
          MaxEntries, MaxRun, MaxTick, MaxCrashes, MaxCuts, MaxLag,
          MaxAge,                 \* how often the entity's state counts as changed; 0 leaves its age out
          Kinds,                  \* the kinds of entry that are submitted
          Broken                  \* the rule left out, or "nothing"

VARIABLES head,    \* the maps after the whole log
          todo,    \* per node the entries that it has not applied yet
          map,     \* per node its maps
          st,      \* "up"; "out", cut off and its lease over; "down"
          run,     \* the run that the node is in
          has,     \* per node and region the epoch at which it has its state, 0 for none
          ent,     \* the entity as the node holds it, or None
          sent,    \* region states that the node holds for sending
          xsent,   \* versions of the entity that it holds for sending
          shut,    \* the regions around which the node has closed the border
          safe,    \* whether a backup taken since then is confirmed
          last,    \* the node's last backup
          conf,    \* its last confirmed backup
          kept,    \* per holder, node and run the newest backup
          crashes, cuts,
          bare,    \* a takeover found no backup
          removed, \* the height at which the entity was removed, 0 if it was not
          newest,  \* the greatest age of the entity in a confirmed backup, while no move of it was open
          lostKeep \* a holder dropped a backup that a wait still names

local == <<has, ent, sent, xsent, shut, safe, last, conf>>
vars == <<head, todo, map, st, run, local, kept, crashes, cuts, bare, removed, newest, lostKeep>>

None == [none |-> TRUE]
Is(v) == v # None
Runs == 1..MaxRun
Max(a, b) == IF a > b THEN a ELSE b
Min(a, b) == IF a < b THEN a ELSE b

-----------------------------------------------------------------------------
(* The maps, and the rules that apply an entry to them. *)

InitMap ==
  [h    |-> 0,
   run  |-> [n \in Nodes |-> 1],
   open |-> [n \in Nodes |-> TRUE],
   \* per run the newest backup that it called confirmed, and the height of the maps in it
   rec  |-> [n \in Nodes |-> [k \in Runs |-> IF k = 1 THEN [tick |-> 1, ht |-> 0] ELSE [tick |-> 0, ht |-> 0]]],
   reg  |-> [r \in Regions |-> [host |-> Home, run |-> 1, ep |-> 1, wait |-> None]],
   x    |-> [is |-> "still"]]     \* not in the map: never moved, or its tombstone is dropped

Owned(m) == m.x.is = "owned"
Closed(m, n, k) == k < m.run[n] \/ (k = m.run[n] /\ ~m.open[n])
Current(m, n, k) == k = m.run[n] /\ m.open[n]
Mine(m, n, k, r) == m.reg[r].host = n /\ m.reg[r].run = k /\ Current(m, n, k)
Lost(m, d, k) == {r \in Regions : m.reg[r].host = d /\ (m.reg[r].run = k \/ (Broken = "anyRun" /\ m.reg[r].run < k))}
Owed(m, d, k) == {r \in Regions : LET w == m.reg[r].wait IN
                    Is(w) /\ w.from = d /\ ~w.held /\ (w.run = k \/ (Broken = "anyRun" /\ w.run < k))}
XOwed(m, d, k) == Owned(m) /\ Is(m.x.wait) /\ m.x.wait.from = d /\ m.x.wait.run = k
\* the maps still name the run: a backup of it can still be asked for
Named(m, d, k) == Lost(m, d, k) # {} \/ XOwed(m, d, k)
                  \/ \E r \in Regions : LET w == m.reg[r].wait IN Is(w) /\ w.from = d /\ w.run = k

ApplyMoveX(m, e) ==
  LET g == m.reg[e.src]
      ver == IF Owned(m) THEN m.x.ver ELSE 0
      ok == /\ m.x.is # "gone" /\ e.ver = ver
            /\ Owned(m) => (m.x.reg = e.src /\ ~Is(m.x.wait))
            /\ \/ g.host = e.by /\ g.run = e.run /\ g.ep = e.ep
               \/ Broken = "noEpoch"
      t == m.reg[e.dst]
  IN IF ~ok THEN m
     ELSE [m EXCEPT !.x = [is |-> "owned", reg |-> e.dst, ver |-> ver + 1, age |-> e.age,
                           wait |-> IF t.host = e.by /\ t.run = e.run THEN None
                                    ELSE [from |-> e.by, run |-> e.run, ver |-> ver + 1]]]

ApplyMoveR(m, e) ==
  LET ok == /\ m.open[e.to]
            /\ \A r \in DOMAIN e.regs : LET g == m.reg[r] IN
                  g.host = e.by /\ g.run = e.run /\ g.ep = e.regs[r] /\ ~Is(g.wait)
      fix == Is(e.fix) /\ Owned(m) /\ m.x.ver = e.fix.ver /\ m.reg[m.x.reg].host = e.by
  IN IF ~ok THEN m
     ELSE [m EXCEPT !.reg = [r \in Regions |->
                               IF r \notin DOMAIN e.regs THEN @[r]
                               ELSE [host |-> e.to, run |-> m.run[e.to], ep |-> @[r].ep + 1,
                                     wait |-> [from |-> e.by, run |-> e.run, ep |-> @[r].ep, held |-> FALSE,
                                               ht |-> m.h, b |-> None]]],
                    !.x = IF fix THEN [@ EXCEPT !.reg = e.fix.reg] ELSE @]

\* The regions of a closed run go to others, and the states that it owes come from the backup named.
ApplyTake(m, e) ==
  LET d == e.d
      k == e.k
      lost == Lost(m, d, k)
      owed == Owed(m, d, k)
      b == e.b
      ok == /\ Closed(m, d, k) /\ DOMAIN e.to = lost
            /\ lost # {} \/ owed # {} \/ XOwed(m, d, k)
            /\ Is(b) => (b.tick >= m.rec[d][k].tick \/ Broken = "oldBackup")
      to(r) == IF m.open[e.to[r]] THEN e.to[r] ELSE e.by
      shows(r) == Is(b) /\ b.has[r] = m.reg[r].ep
      from(r, ep, ht) == [from |-> d, run |-> k, ep |-> ep, held |-> TRUE,
                          ht |-> IF Is(b) THEN Min(ht, b.ht) ELSE ht, b |-> b]
      wait(r) == LET w == m.reg[r].wait IN
                 IF Is(w) /\ ~shows(r) /\ Broken # "endWait"
                 THEN IF r \in owed THEN from(r, w.ep, w.ht) ELSE w
                 ELSE from(r, m.reg[r].ep, m.h)
      inB == Is(b) /\ Is(b.ent) /\ Owned(m) /\ b.ent.ver = m.x.ver /\ m.x.reg \in lost
  IN IF ~ok THEN m
     ELSE [m EXCEPT !.reg = [r \in Regions |->
                               IF r \in lost
                               THEN [host |-> to(r), run |-> m.run[to(r)], ep |-> @[r].ep + 1, wait |-> wait(r)]
                               ELSE IF r \in owed THEN [@[r] EXCEPT !.wait = from(r, @.ep, @.ht)]
                               ELSE @[r]],
                    !.x = IF ~Owned(m) THEN @
                          ELSE [@ EXCEPT !.reg = IF inB /\ b.ent.reg \in lost /\ Broken # "noFixInTakeover"
                                                 THEN b.ent.reg ELSE @,
                                         !.wait = IF inB \/ XOwed(m, d, k) THEN None ELSE @]]

Effect(m, e) ==
  CASE e.is = "evict"  -> IF Current(m, e.d, e.k) THEN [m EXCEPT !.open[e.d] = FALSE] ELSE m
    [] e.is = "moveX"  -> ApplyMoveX(m, e)
    [] e.is = "gotX"   -> IF Owned(m) /\ Is(m.x.wait) /\ m.x.wait.ver = e.ver /\ Mine(m, e.by, e.run, m.x.reg)
                          THEN [m EXCEPT !.x.wait = None] ELSE m
    [] e.is = "remove" -> IF Owned(m) /\ m.x.ver = e.ver /\ Mine(m, e.by, e.run, m.x.reg)
                          THEN [m EXCEPT !.x = [is |-> "gone", ht |-> m.h]] ELSE m
    [] e.is = "moveR"  -> ApplyMoveR(m, e)
    [] e.is = "gotR"   -> IF Mine(m, e.by, e.run, e.r) /\ m.reg[e.r].ep = e.ep
                          THEN [m EXCEPT !.reg[e.r].wait = None] ELSE m
    [] e.is = "take"   -> ApplyTake(m, e)
    [] OTHER           -> m

\* No state that anyone can still start from is older than the removal.
Droppable(m) ==
  LET past(n, k) == m.rec[n][k].ht >= m.x.ht IN
  \A r \in Regions : LET g == m.reg[r] IN
    /\ past(g.host, g.run)
    \* the state comes from its source, or from the source's backup if that dies
    /\ \/ ~Is(g.wait)
       \/ Broken = "dropDuringWait"
       \/ /\ g.wait.ht >= m.x.ht
          /\ Is(g.wait.b) \/ past(g.wait.from, g.wait.run) \/ Broken = "forgetSource"

Apply(m0, e) ==
  LET m == [m0 EXCEPT !.h = @ + 1]
      opened == IF e.is = "open"
                THEN IF e.run > m.run[e.by] THEN [m EXCEPT !.run[e.by] = e.run, !.open[e.by] = TRUE] ELSE m
                ELSE IF ~Current(m, e.by, e.run) THEN m
                ELSE Effect([m EXCEPT !.rec[e.by][e.run] =
                               [tick |-> Max(@.tick, e.tick), ht |-> Max(@.ht, e.ht)]], e)
  IN IF opened.x.is = "gone" /\ (Droppable(opened) \/ Broken = "noTombstone")
     THEN [opened EXCEPT !.x = [is |-> "still"]] ELSE opened

-----------------------------------------------------------------------------
(* What a node may run. *)

Pending(n, kinds) == \E i \in 1..Len(todo[n]) : todo[n][i].by = n /\ todo[n][i].is \in kinds
IsOpen(n) == Current(map[n], n, run[n])
Own(n, r) == Mine(map[n], n, run[n], r)
Installed(n, r) == Own(n, r) /\ has[n][r] = map[n].reg[r].ep

RunsX(n) ==
  /\ st[n] = "up" /\ IsOpen(n) /\ Is(ent[n]) /\ Installed(n, ent[n].reg)
  /\ ~Pending(n, {"remove"})
  /\ LET x == map[n].x IN
     CASE x.is = "still" -> ent[n].ver = 0
       [] x.is = "owned" -> x.ver = ent[n].ver /\ Own(n, x.reg)
       [] OTHER -> FALSE

-----------------------------------------------------------------------------
(* The log. An entry is decided when it is submitted: a node that has not applied the entries before it is one that *)
(* submitted it earlier.                                                                                            *)

Append1(n, e) ==
  LET full == [by |-> n, run |-> run[n], tick |-> conf[n].tick, ht |-> conf[n].ht] @@ e
  IN /\ head.h < MaxEntries
     /\ head' = Apply(head, full)
     /\ todo' = [q \in Nodes |-> IF st[q] = "down" THEN <<>> ELSE Append(todo[q], full)]
     /\ \A q \in Nodes : Len(todo'[q]) <= MaxLag
     /\ removed' = IF head.x.is = "owned" /\ e.is = "remove" /\ head'.x.is # "owned" THEN head'.h ELSE removed

Submit(n, e) ==
  /\ e.is \in Kinds
  /\ Append1(n, e)
  /\ UNCHANGED <<map, st, run, local, kept, crashes, cuts, newest, lostKeep>>

Ready(n) == st[n] = "up" /\ IsOpen(n)

Beat(n) == /\ Ready(n) /\ head.rec[n][run[n]] # [tick |-> conf[n].tick, ht |-> conf[n].ht]
           /\ Submit(n, [is |-> "beat"]) /\ UNCHANGED bare

Evict(n, d) ==
  /\ Ready(n) /\ d # n /\ st[d] # "up" /\ run[d] = map[n].run[d] /\ map[n].open[d]
  /\ Submit(n, [is |-> "evict", d |-> d, k |-> run[d]]) /\ UNCHANGED bare

\* A crossing needs no entry: neither region is one that the node is about to give away. With the rule "borderAround" the
\* two may both be.
Free(n, p, q) == \/ p \notin shut[n] /\ q \notin shut[n]
                 \/ p \in shut[n] /\ q \in shut[n] /\ Broken = "borderAround"
                 \/ Broken = "openBorder"

CrossByLog(n, q) ==
  /\ Ready(n) /\ RunsX(n) /\ ~Pending(n, {"moveX", "remove"}) /\ q # ent[n].reg
  /\ LET x == map[n].x
         src == IF x.is = "owned" THEN x.reg ELSE ent[n].reg
         border == ~Free(n, ent[n].reg, q)
     IN /\ x.is = "owned" => ~Is(x.wait)
        /\ ~Installed(n, q) \/ border
        /\ src # q
        /\ Submit(n, [is |-> "moveX", ver |-> ent[n].ver, src |-> src, ep |-> map[n].reg[src].ep, dst |-> q,
                        age |-> ent[n].age])
        /\ UNCHANGED bare

GotX(n) ==
  /\ Ready(n) /\ RunsX(n) /\ Owned(map[n]) /\ Is(map[n].x.wait) /\ ~Pending(n, {"gotX", "remove"})
  /\ Submit(n, [is |-> "gotX", ver |-> map[n].x.wait.ver]) /\ UNCHANGED bare

Remove(n) ==
  /\ Ready(n) /\ RunsX(n) /\ Owned(map[n]) /\ ~Pending(n, {"moveX"})
  /\ Submit(n, [is |-> "remove", ver |-> ent[n].ver]) /\ UNCHANGED bare

MoveRegions(n, to) ==
  /\ Ready(n) /\ shut[n] # {} /\ to # n /\ map[n].open[to]
  /\ safe[n] \/ Broken = "openBorder"
  /\ ~Pending(n, {"moveX", "remove", "moveR"})
  /\ \A r \in shut[n] : Installed(n, r) /\ ~Is(map[n].reg[r].wait)
  /\ Owned(map[n]) /\ map[n].x.reg \in shut[n] => ~Is(map[n].x.wait)
  /\ LET x == map[n].x
         across == /\ Is(ent[n]) /\ x.is = "owned" /\ x.ver = ent[n].ver /\ ~Is(x.wait)
                   /\ x.reg # ent[n].reg /\ (x.reg \in shut[n] \/ ent[n].reg \in shut[n])
     IN Submit(n, [is |-> "moveR", regs |-> [r \in shut[n] |-> map[n].reg[r].ep], to |-> to,
                   fix |-> IF across /\ Broken # "noFix" THEN [ver |-> ent[n].ver, reg |-> ent[n].reg] ELSE None])
  /\ UNCHANGED bare

GotRegion(n, r) ==
  /\ Ready(n) /\ Installed(n, r) /\ Is(map[n].reg[r].wait) /\ ~Pending(n, {"gotR"})
  /\ conf[n].has[r] = map[n].reg[r].ep \/ Broken = "earlyArrival"
  /\ Submit(n, [is |-> "gotR", r |-> r, ep |-> map[n].reg[r].ep]) /\ UNCHANGED bare

\* Any member leads, also the node itself in its next run.
TakeOver(n, d, k) ==
  LET m == map[n]
      lost == Lost(m, d, k)
      found == {kept[h][d][k] : h \in {h \in Nodes : st[h] = "up"}} \ {None}
      good == {b \in found : b.tick >= m.rec[d][k].tick \/ Broken = "oldBackup"}
  IN /\ Ready(n) /\ Closed(m, d, k) /\ ~Pending(n, {"take"})
     /\ lost # {} \/ Owed(m, d, k) # {} \/ XOwed(m, d, k)
     /\ \E to \in [lost -> {q \in Nodes : m.open[q]}], b \in IF good = {} THEN {None} ELSE good :
          /\ Submit(n, [is |-> "take", d |-> d, k |-> k, to |-> to, b |-> b])
          /\ bare' = (bare \/ b = None)

-----------------------------------------------------------------------------
(* The node applies one entry, and brings what it holds to what the maps now say. *)

Read(n) ==
  /\ st[n] # "down" /\ todo[n] # <<>>
  /\ LET e == Head(todo[n])
         old == map[n]
         m == Apply(old, e)
         mine == e.by = n /\ e.run = run[n]
         ends == Closed(m, n, run[n])
         movedX == mine /\ e.is = "moveX" /\ m.x # old.x
         gone == IF mine /\ e.is = "moveR" /\ m.reg # old.reg THEN DOMAIN e.regs ELSE {}
         x1 == IF ~Is(ent[n]) THEN None
               ELSE IF movedX THEN IF Is(m.x.wait) THEN None ELSE [reg |-> m.x.reg, ver |-> m.x.ver, age |-> ent[n].age]
               ELSE IF ent[n].reg \in gone THEN None
               ELSE IF Owned(m) /\ (m.x.ver # ent[n].ver \/ ~Mine(m, n, run[n], m.x.reg)) THEN None
               ELSE IF m.x.is = "gone" \/ (old.x.is = "owned" /\ m.x.is = "still") THEN None
               ELSE ent[n]
         has1 == [r \in Regions |-> IF r \in gone \/ ~Mine(m, n, run[n], r) THEN 0 ELSE has[n][r]]
         \* nothing is awaited any more, so the snapshot in the map serves
         x2 == IF ~Is(x1) /\ Owned(m) /\ ~Is(m.x.wait) /\ Mine(m, n, run[n], m.x.reg)
                  /\ has1[m.x.reg] = m.reg[m.x.reg].ep
               THEN [reg |-> m.x.reg, ver |-> m.x.ver, age |-> m.x.age] ELSE x1
         out == {[r |-> r, ep |-> old.reg[r].ep, x |-> IF Is(ent[n]) /\ ent[n].reg = r THEN ent[n] ELSE None]
                   : r \in gone}
         wanted(s) == LET w == m.reg[s.r].wait IN Is(w) /\ w.from = n /\ w.run = run[n] /\ w.ep = s.ep
         keep(d, k) == \/ k = m.run[d] /\ m.open[d]
                       \/ IF Broken = "lastRunOnly" THEN k = m.run[d] ELSE Named(m, d, k)
         kept1 == [d \in Nodes |-> [k \in Runs |-> IF k > m.run[d] \/ keep(d, k) THEN kept[n][d][k] ELSE None]]
     IN /\ map' = [map EXCEPT ![n] = m]
        /\ todo' = [todo EXCEPT ![n] = Tail(@)]
        /\ has' = [has EXCEPT ![n] = IF ends THEN [r \in Regions |-> 0] ELSE has1]
        /\ ent' = [ent EXCEPT ![n] = IF ends THEN None ELSE x2]
        /\ sent' = [sent EXCEPT ![n] = IF ends THEN {} ELSE {s \in @ \cup out : wanted(s)}]
        /\ xsent' = [xsent EXCEPT ![n] =
                       IF ends THEN {}
                       ELSE LET all == IF movedX /\ Is(m.x.wait) THEN @ \cup {<<m.x.ver, IF Is(ent[n]) THEN ent[n].age ELSE m.x.age>>} ELSE @
                            IN {v \in all : Owned(m) /\ Is(m.x.wait) /\ m.x.wait.ver = v[1]}]
        /\ shut' = [shut EXCEPT ![n] = IF ends \/ (mine /\ e.is = "moveR") THEN {} ELSE @]
        /\ safe' = [safe EXCEPT ![n] = IF ends \/ (mine /\ e.is = "moveR") THEN FALSE ELSE @]
        /\ kept' = [kept EXCEPT ![n] = kept1]
        /\ lostKeep' = (lostKeep \/ \E r \in Regions : LET w == head.reg[r].wait IN
                          Is(w) /\ w.held /\ Is(w.b) /\ kept[n][w.from][w.run] = w.b /\ kept1[w.from][w.run] # w.b)
  /\ UNCHANGED <<head, st, run, last, conf, crashes, cuts, bare, removed, newest>>

-----------------------------------------------------------------------------
(* What a node does without the log. *)

Cross(n, q) ==
  /\ RunsX(n) /\ q # ent[n].reg /\ Installed(n, q)
  /\ Free(n, ent[n].reg, q)
  /\ ent' = [ent EXCEPT ![n].reg = q, ![n].age = Min(@ + 1, MaxAge)]
  /\ UNCHANGED <<head, todo, map, st, run, has, sent, xsent, shut, safe, last, conf, kept, crashes, cuts, bare,
                 removed, newest, lostKeep>>

CloseBorder(n) ==
  /\ "moveR" \in Kinds /\ Ready(n) /\ shut[n] = {}
  /\ \E S \in SUBSET {r \in Regions : Installed(n, r) /\ ~Is(map[n].reg[r].wait)} :
       S # {} /\ shut' = [shut EXCEPT ![n] = S]
  /\ safe' = [safe EXCEPT ![n] = FALSE]
  /\ UNCHANGED <<head, todo, map, st, run, has, ent, sent, xsent, last, conf, kept, crashes, cuts, bare, removed,
                 newest, lostKeep>>

\* It gives the move up, and opens the border again.
OpenBorder(n) ==
  /\ Ready(n) /\ shut[n] # {} /\ ~Pending(n, {"moveR"})
  /\ shut' = [shut EXCEPT ![n] = {}] /\ safe' = [safe EXCEPT ![n] = FALSE]
  /\ UNCHANGED <<head, todo, map, st, run, has, ent, sent, xsent, last, conf, kept, crashes, cuts, bare, removed,
                 newest, lostKeep>>

\* Taken at one moment. It is confirmed when every other member that can be reached has it.
Backup(n) ==
  /\ Ready(n)
  /\ LET b == [tick |-> last[n].tick + 1, ht |-> map[n].h, has |-> has[n], ent |-> ent[n], sent |-> sent[n]]
         others == {h \in Nodes \ {n} : st[h] = "up"}
         same == [b EXCEPT !.tick = 0, !.ht = 0] = [last[n] EXCEPT !.tick = 0, !.ht = 0]
     IN /\ b.tick <= MaxTick
        /\ \/ ~same \/ last[n].tick = 0
           \/ conf[n] # last[n]
           \/ shut[n] # {} /\ ~safe[n]
           \/ head.x.is = "gone" /\ b.ht >= head.x.ht /\ last[n].ht < head.x.ht
        /\ \E H \in SUBSET others :
             /\ H # {}
             /\ \A h \in H : ~Closed(map[h], n, run[n])
             /\ kept' = [h \in Nodes |-> IF h \in H THEN [kept[h] EXCEPT ![n][run[n]] = b] ELSE kept[h]]
             /\ conf' = IF H = others THEN [conf EXCEPT ![n] = b] ELSE conf
             /\ safe' = IF H = others THEN [safe EXCEPT ![n] = (shut[n] # {})] ELSE safe
             /\ newest' = IF H = others /\ RunsX(n) /\ ~Pending(n, {"moveX"}) THEN Max(newest, ent[n].age) ELSE newest
        /\ last' = [last EXCEPT ![n] = b]
  /\ UNCHANGED <<head, todo, map, st, run, has, ent, sent, xsent, shut, crashes, cuts, bare, removed, lostKeep>>

\* The state of the regions that n awaits from one source: from the node, all in one message, or from the backup named.
Install(n) ==
  /\ Ready(n)
  /\ \E r0 \in Regions :
       /\ Own(n, r0) /\ ~Installed(n, r0) /\ Is(map[n].reg[r0].wait)
       /\ LET m == map[n]
              w0 == m.reg[r0].wait
              src(w) == <<w.from, w.run, w.held, w.b>>
              S == {r \in Regions : /\ Own(n, r) /\ ~Installed(n, r)
                                    /\ LET w == m.reg[r].wait IN Is(w) /\ src(w) = src(w0)}
              has1 == [has[n] EXCEPT ![r0] = m.reg[r0].ep]
              hasS == [r \in Regions |-> IF r \in S THEN m.reg[r].ep ELSE has[n][r]]
              from == w0.from
              states == IF ~w0.held THEN sent[from] ELSE IF Is(w0.b) THEN w0.b.sent ELSE {}
              \* the entity in the state of region r, or None
              in(r) == LET w == m.reg[r].wait
                           s == {t \in states : t.r = r /\ t.ep = w.ep}
                       IN IF s # {} THEN (CHOOSE t \in s : TRUE).x
                          ELSE IF w.held /\ Is(w.b) /\ w.b.has[r] = w.ep /\ Is(w.b.ent) /\ w.b.ent.reg = r
                          THEN w.b.ent ELSE None
              now == IF m.x.is = "owned" THEN m.x.ver ELSE 0
              T == IF Broken = "oneByOne" THEN {r0} ELSE S
              here == {r \in T : Is(in(r)) /\ in(r).ver = now}
              found == in(CHOOSE r \in here : TRUE)
              h2 == IF Broken = "oneByOne" THEN has1 ELSE hasS
          IN /\ IF w0.held
                THEN ~Is(w0.b) \/ \E h \in Nodes : st[h] = "up" /\ kept[h][from][w0.run] = w0.b
                ELSE /\ st[from] = "up" /\ run[from] = w0.run
                     /\ \A r \in T : \E s \in sent[from] : s.r = r /\ s.ep = m.reg[r].wait.ep
             /\ has' = [has EXCEPT ![n] = h2]
             /\ ent' = [ent EXCEPT ![n] =
                  IF Is(@) THEN @
                  ELSE IF m.x.is = "still"
                       THEN IF here # {} THEN found ELSE None
                  \* the last host's state is newer than the one that the map may still await
                  ELSE IF /\ Owned(m) /\ Own(n, m.x.reg) /\ h2[m.x.reg] = m.reg[m.x.reg].ep
                          /\ ~Is(m.x.wait) \/ (here # {} /\ Broken # "awaitedOnly")
                       THEN IF here # {} THEN found ELSE [reg |-> m.x.reg, ver |-> now, age |-> m.x.age]
                  ELSE None]
  /\ UNCHANGED <<head, todo, map, st, run, sent, xsent, shut, safe, last, conf, kept, crashes, cuts, bare, removed,
                 newest, lostKeep>>

\* The state of the entity comes from the node that gave it away.
TakeX(n) ==
  /\ Ready(n) /\ Owned(map[n]) /\ Is(map[n].x.wait) /\ Installed(n, map[n].x.reg) /\ ~Is(ent[n])
  /\ LET w == map[n].x.wait IN
       /\ st[w.from] = "up" /\ run[w.from] = w.run /\ \E s \in xsent[w.from] :
            s[1] = w.ver /\ ent' = [ent EXCEPT ![n] = [reg |-> map[n].x.reg, ver |-> map[n].x.ver, age |-> s[2]]]
  /\ UNCHANGED <<head, todo, map, st, run, has, sent, xsent, shut, safe, last, conf, kept, crashes, cuts, bare,
                 removed, newest, lostKeep>>

-----------------------------------------------------------------------------
(* Faults. *)

Empty == [tick |-> 0, ht |-> 0, has |-> [r \in Regions |-> 0], ent |-> None, sent |-> {}]

Forget(n) ==
  /\ has' = [has EXCEPT ![n] = [r \in Regions |-> 0]]
  /\ ent' = [ent EXCEPT ![n] = None]
  /\ sent' = [sent EXCEPT ![n] = {}]
  /\ xsent' = [xsent EXCEPT ![n] = {}]
  /\ shut' = [shut EXCEPT ![n] = {}]
  /\ safe' = [safe EXCEPT ![n] = FALSE]
  /\ last' = [last EXCEPT ![n] = Empty]
  /\ conf' = [conf EXCEPT ![n] = Empty]

Crash(n) ==
  /\ st[n] # "down" /\ crashes < MaxCrashes
  /\ crashes' = crashes + 1
  /\ st' = [st EXCEPT ![n] = "down"]
  /\ todo' = [todo EXCEPT ![n] = <<>>]
  /\ map' = [map EXCEPT ![n] = InitMap]
  /\ kept' = [kept EXCEPT ![n] = [d \in Nodes |-> [k \in Runs |-> None]]]
  /\ Forget(n)
  /\ UNCHANGED <<head, run, cuts, bare, removed, newest, lostKeep>>

\* Until its new run is open it acts on nothing, so it may as well have the whole log at once.
NewRun(n) ==
  /\ run[n] < MaxRun
  /\ \/ st[n] = "down"
     \/ st[n] = "up" /\ Closed(map[n], n, run[n])
  /\ todo[n] = <<>>
  /\ run' = [run EXCEPT ![n] = @ + 1]
  /\ st' = [st EXCEPT ![n] = "up"]
  /\ head.h < MaxEntries
  /\ LET e == [by |-> n, run |-> run[n] + 1, tick |-> 0, ht |-> 0, is |-> "open"] IN
       /\ head' = Apply(head, e)
       /\ todo' = [q \in Nodes |-> IF q = n THEN <<>> ELSE IF st[q] = "down" THEN <<>> ELSE Append(todo[q], e)]
       /\ \A q \in Nodes : Len(todo'[q]) <= MaxLag
       /\ map' = [map EXCEPT ![n] = Apply(head, e)]
  /\ Forget(n)
  /\ UNCHANGED <<kept, crashes, cuts, bare, removed, newest, lostKeep>>

CutOff(n) ==
  /\ st[n] = "up" /\ cuts < MaxCuts
  /\ cuts' = cuts + 1
  /\ st' = [st EXCEPT ![n] = "out"]
  /\ UNCHANGED <<head, todo, map, run, local, kept, crashes, bare, removed, newest, lostKeep>>

\* Its lease counts again once a batch of its own is applied: it has the log up to there.
Back(n) ==
  /\ st[n] = "out" /\ todo[n] = <<>>
  /\ st' = [st EXCEPT ![n] = "up"]
  /\ UNCHANGED <<head, todo, map, run, local, kept, crashes, cuts, bare, removed, newest, lostKeep>>

-----------------------------------------------------------------------------
First == [tick |-> 1, ht |-> 0, ent |-> None, sent |-> {}, has |-> [r \in Regions |-> 0]]
FirstHome == [First EXCEPT !.ent = [reg |-> Start, ver |-> 0, age |-> 0], !.has = [r \in Regions |-> 1]]
FirstOf(n) == IF n = Home THEN FirstHome ELSE First

Init ==
  /\ head = InitMap /\ map = [n \in Nodes |-> InitMap] /\ todo = [n \in Nodes |-> <<>>]
  /\ st = [n \in Nodes |-> "up"] /\ run = [n \in Nodes |-> 1]
  /\ has = [n \in Nodes |-> FirstOf(n).has] /\ ent = [n \in Nodes |-> FirstOf(n).ent]
  /\ sent = [n \in Nodes |-> {}] /\ xsent = [n \in Nodes |-> {}]
  /\ shut = [n \in Nodes |-> {}] /\ safe = [n \in Nodes |-> FALSE]
  /\ last = [n \in Nodes |-> FirstOf(n)] /\ conf = [n \in Nodes |-> FirstOf(n)]
  /\ kept = [h \in Nodes |-> [d \in Nodes |-> [k \in Runs |-> IF k = 1 /\ h # d THEN FirstOf(d) ELSE None]]]
  /\ crashes = 0 /\ cuts = 0 /\ bare = FALSE /\ removed = 0 /\ newest = 0 /\ lostKeep = FALSE

Next ==
  \E n \in Nodes :
    \/ Read(n) \/ Beat(n) \/ GotX(n) \/ Remove(n)
    \/ CloseBorder(n) \/ OpenBorder(n) \/ Backup(n) \/ Install(n) \/ TakeX(n)
    \/ Crash(n) \/ NewRun(n) \/ CutOff(n) \/ Back(n)
    \/ \E q \in Regions : Cross(n, q) \/ CrossByLog(n, q) \/ GotRegion(n, q)
    \/ \E d \in Nodes : MoveRegions(n, d) \/ Evict(n, d) \/ \E k \in Runs : TakeOver(n, d, k)

Spec == Init /\ [][Next]_vars

-----------------------------------------------------------------------------
(* What has to hold. *)

OneRuns == Cardinality({n \in Nodes : RunsX(n)}) <= 1

\* A node that has applied the removal does not run the entity again.
StaysRemoved == removed > 0 => \A n \in Nodes : map[n].h >= removed => ~RunsX(n)

\* The backup that a wait names is not dropped.
BackupStays == ~lostKeep

Settled ==
  /\ \A n \in Nodes : st[n] # "down" => todo[n] = <<>>
  /\ \A r \in Regions : LET g == head.reg[r] IN
        st[g.host] = "up" /\ Installed(g.host, r) /\ ~Is(g.wait)
  /\ Owned(head) => ~Is(head.x.wait)

\* When every region is taken up, the entity runs, unless it was removed or a takeover found no backup.
NotLost == Settled /\ removed = 0 /\ ~bare => \E n \in Nodes : RunsX(n)

\* It never goes on from a state older than the last one that every reachable member had a backup of. A member that was cut
\* off meanwhile can have an older one, so this holds without cuts only.
Fresh == \A n \in Nodes : RunsX(n) => bare \/ ent[n].age >= newest

\* Reached by a model that does something. Checked as an invariant that has to fail.
NoTakeover == ~(Settled /\ \E n \in Nodes : n # Home /\ RunsX(n) /\ ~Owned(head) /\ crashes = 1)

Symmetry == Permutations(Nodes \ {Home})
=============================================================================
