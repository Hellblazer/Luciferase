------------------------------- MODULE Paths -------------------------------
(* Copyright (c) 2026, Hal Hildebrand. All rights reserved.                *)
(* SPDX-License-Identifier: AGPL-3.0-or-later                              *)
(*                                                                         *)
(* RegionTakeover along one given course of events, for faults that lie    *)
(* too deep to be found by trying everything. The nodes apply the log      *)
(* whenever they like, and each step is tried with every choice it leaves. *)
EXTENDS RegionTakeover

CONSTANTS n1, n2, n3, Path

VARIABLE step

\* The entity runs for a while where it is.
Grow(n) ==
  /\ RunsX(n) /\ ent[n].age < MaxAge
  /\ ent' = [ent EXCEPT ![n].age = @ + 1]
  /\ UNCHANGED <<head, todo, map, st, run, has, sent, xsent, shut, safe, last, conf, kept, crashes, cuts, bare,
                 removed, newest, lostKeep>>

Do(s) ==
  LET n == s[2] IN
  CASE s[1] = "close"   -> CloseBorder(n)
    [] s[1] = "backup"  -> Backup(n)
    [] s[1] = "cross"   -> \E q \in Regions : Cross(n, q)
    [] s[1] = "cross?"  -> \/ \E q \in Regions : Cross(n, q) \/ CrossByLog(n, q)
    [] s[1] = "crossByLog" -> \E q \in Regions : CrossByLog(n, q)
    [] s[1] = "move"    -> MoveRegions(n, s[3])
    [] s[1] = "install" -> Install(n)
    [] s[1] = "gotR"    -> \E r \in Regions : GotRegion(n, r)
    [] s[1] = "crash"   -> Crash(n)
    [] s[1] = "newRun"  -> NewRun(n)
    [] s[1] = "evict"   -> Evict(n, s[3])
    [] s[1] = "take"    -> TakeOver(n, s[3], s[4])
    [] s[1] = "gotX"    -> GotX(n)
    [] s[1] = "takeX"   -> TakeX(n)
    [] s[1] = "remove"  -> Remove(n)
    [] s[1] = "beat"    -> Beat(n)
    [] s[1] = "open"    -> OpenBorder(n)
    [] s[1] = "cut"     -> CutOff(n)
    [] s[1] = "back"    -> Back(n)
    [] s[1] = "grow"    -> Grow(n)

PathInit == Init /\ step = 1

\* A step whose name ends in a question mark may be left out.
Optional(s) == s[1] \in {"cross?", "take?", "install?", "backup?", "gotR?", "beat?", "takeX?"}
Required(s) == CASE s[1] = "take?" -> [s EXCEPT ![1] = "take"] [] s[1] = "install?" -> [s EXCEPT ![1] = "install"]
                 [] s[1] = "backup?" -> [s EXCEPT ![1] = "backup"] [] s[1] = "gotR?" -> [s EXCEPT ![1] = "gotR"]
                 [] s[1] = "beat?" -> [s EXCEPT ![1] = "beat"]
                 [] s[1] = "takeX?" -> [s EXCEPT ![1] = "takeX"]
                 [] OTHER -> s

PathNext ==
  \/ (\E n \in Nodes : Read(n)) /\ UNCHANGED step
  \/ step <= Len(Path) /\ (Do(Required(Path[step])) \/ (Optional(Path[step]) /\ UNCHANGED vars)) /\ step' = step + 1

PathSpec == PathInit /\ [][PathNext]_<<vars, step>>

\* The end is reached. Checked as an invariant that has to fail.
NotDone == step <= Len(Path)

\* A receiver of two regions is replaced by two, and one of them gets the state from the backup, not from the source.
SplitPath == <<
  <<"close", n1>>, <<"backup", n1>>, <<"cross?", n1>>, <<"move", n1, n2>>,
  <<"crash", n2>>, <<"newRun", n2>>, <<"take", n3, n2, 1>>, <<"install", n3>>,
  <<"crash", n1>>, <<"evict", n3, n1>>, <<"take", n3, n1, 1>>, <<"install", n2>> >>

\* A node restarts and dies again before it has its regions back: its second run leaves an empty backup.
RestartPath == <<
  <<"crash", n1>>, <<"newRun", n1>>, <<"backup", n1>>, <<"crash", n1>>, <<"evict", n2, n1>>,
  <<"take?", n2, n1, 2>>, <<"take?", n2, n1, 1>>, <<"install", n2>>, <<"install?", n3>>,
  <<"backup", n2>>, <<"backup?", n3>>, <<"gotR?", n2>>, <<"gotR?", n2>>, <<"gotR?", n3>>, <<"gotR?", n3>> >>

\* The entity is removed, and its node dies with a backup from before it had ever moved.
RemovalPath == <<
  <<"close", n1>>, <<"crossByLog", n1>>, <<"remove", n1>>, <<"crash", n1>>,
  <<"backup", n2>>, <<"backup", n3>>, <<"beat?", n2>>, <<"beat?", n3>>,
  <<"evict", n2, n1>>, <<"take", n2, n1, 1>>, <<"install", n2>>, <<"install?", n3>> >>

\* The entity is removed, then the regions move, and their old node dies with a backup from before both.
SourcePath == <<
  <<"close", n1>>, <<"backup", n1>>, <<"crossByLog", n1>>, <<"remove", n1>>, <<"backup", n2>>, <<"move", n1, n2>>,
  <<"crash", n1>>, <<"evict", n2, n1>>, <<"take", n2, n1, 1>>, <<"install", n2>> >>

\* The map has the entity in one region, and it is in another when its node dies.
AstrayPath == <<
  <<"close", n1>>, <<"crossByLog", n1>>, <<"open", n1>>, <<"cross", n1>>, <<"backup", n1>>,
  <<"crash", n1>>, <<"evict", n2, n1>>, <<"take", n2, n1, 1>>, <<"install", n2>>, <<"install", n3>> >>

\* A member that was cut off has a backup from before a region was given away.
OldBackupPath == <<
  <<"cut", n3>>, <<"cross", n1>>, <<"close", n1>>, <<"backup", n1>>, <<"move", n1, n2>>, <<"install", n2>>,
  <<"back", n3>>, <<"crash", n1>>, <<"evict", n3, n1>>, <<"take", n3, n1, 1>>, <<"install", n3>> >>

\* An entity comes to a region that its host is giving away, and runs there until the region goes.
PassingPath == <<
  <<"close", n1>>, <<"backup", n1>>, <<"move", n1, n2>>, <<"install", n2>>, <<"backup", n2>>, <<"gotR", n2>>,
  <<"close", n2>>, <<"backup", n2>>, <<"crossByLog", n1>>, <<"move", n2, n3>>, <<"takeX", n2>>, <<"grow", n2>>,
  <<"backup", n2>>, <<"install", n3>>, <<"takeX?", n3>>, <<"gotX", n3>> >>
=============================================================================
