// SPDX-License-Identifier: AGPL-3.0-or-later
// A step is an observable event in the example. Playback time is illustrative.
(() => {
  const one = (root, selector) => root.querySelector(selector);
  const text = (root, selector, value) => { one(root, selector).textContent = value; };

  function sequence(root, frames, render) {
    const controls = one(root, ".transport");
    const slider = one(controls, "input");
    const play = one(controls, "[data-play]");
    const back = one(controls, "[data-back]");
    const next = one(controls, "[data-next]");
    const end = frames.length - 1;
    let step = 0, timer;

    function pause() {
      clearInterval(timer);
      timer = undefined;
      play.textContent = step === end ? "Replay" : "Play";
    }
    function show(index) {
      step = Math.max(0, Math.min(end, index));
      const [title, note] = frames[step];
      slider.value = step;
      slider.setAttribute("aria-valuetext", title);
      back.disabled = step === 0;
      next.disabled = step === end;
      text(root, ".phase", `Step ${step+1} of ${end+1}`);
      text(root, "h3", title);
      text(root, ".note", note);
      root.classList.toggle("manual", !timer);
      render(step);
      if (!timer || step === end) pause();
    }
    function seek(index) { pause(); show(index); }
    back.onclick = () => seek(step-1);
    next.onclick = () => seek(step+1);
    one(controls, "[data-reset]").onclick = () => {
      root.querySelectorAll("input[type=range]").forEach(el => { el.value = el.defaultValue; });
      seek(0);
    };
    slider.oninput = () => seek(slider.valueAsNumber);
    play.onclick = () => {
      if (timer) return pause();
      const first = step === end ? 0 : step + 1;
      play.textContent = "Pause";
      timer = setInterval(() => show(step+1), 3000);
      show(first);
    };
    document.addEventListener("visibilitychange", () => { if (document.hidden) pause(); });
    show(0);
    controls.hidden = false;
    if (root.nextElementSibling?.matches(".reference")) root.nextElementSibling.open = false;
    return (index = step) => seek(index);
  }

  window.guideSequence = sequence;
  const data = window.guideData;
  const opening = document.getElementById("first-search");
  if (opening && data?.exchange) {
    const button = one(opening, "button");
    // Same radius-two Java queries as the first two frames below.
    function showSearch(fetched) {
      const found = data.exchange[Number(fetched)][1];
      opening.classList.toggle("fetched", found.includes("B"));
      button.textContent = fetched ? "Reset search" : "Get a copy";
      text(opening, "[role=status]", "West finds " + [...found].join(" and ") +
        (fetched ? ". The hollow ring marks B’s ghost." : ". East can send a copy of B."));
    }
    button.onclick = () => showSearch(!opening.classList.contains("fetched"));
    showSearch(false);
    button.hidden = false;
  }
  const exchange = document.getElementById("exchange");
  if (exchange) {
    const frames = [
      ["Before the first fetch", "The diamond marks the sensor at 103. West has A. It has no eastern copies yet."],
      ["B and C arrive", "West takes both records from the orange cell. Try radius 10. The search reaches D, but West has no copy of D."],
      ["B moves to 115", "B leaves the boundary cell. East publishes C alone. The dashed ring at 105 marks West’s old copy."],
      ["The fetch times out", "No replacement arrived. West reports an incomplete exchange and keeps both copies. The old copy of B is still at 105."],
      ["A retry succeeds", "West replaces the entire layer from East with C. B disappears even though there was no individual removal message."],
      ["C moves to 117", "All three eastern particles now lie beyond the boundary cell. East publishes an empty snapshot. West still holds C."],
      ["An empty reply arrives", "This fetch succeeded. Replacing the previous layer with an empty one clears C. Only A remains in the local index."]
    ];
    const radius = one(exchange, ".radius input");
    const list = records => Object.keys(records).filter(id =>
      Math.abs(records[id] - 103) <= radius.valueAsNumber).join(", ") || "None";
    const refresh = sequence(exchange, frames, step => {
      const world = { A:101, B:step < 2 ? 105 : 115, C:step < 5 ? 111 : 117, D:113 };
      const copies = data.exchange[step][9];
      const local = { A:101 };
      if (copies.includes("B")) local.B = 105;
      if (copies.includes("C")) local.C = 111;
      for (const id of ["B", "C"]) {
        const x = 60 + 18*(world[id]-96);
        one(exchange, `[data-particle="${id}"]`).style.transform = `translateX(${x}px)`;
        const copy = one(exchange, `[data-copy="${id}"]`);
        copy.classList.toggle("present", id in local);
        copy.classList.toggle("stale", id in local && local[id] !== world[id]);
      }
      const r = 18*radius.valueAsNumber;
      exchange.querySelectorAll(".beam").forEach((beam, i) => {
        beam.setAttribute("d", `M${186-r} ${i ? 278 : 126}H${186+r}`);
      });
      text(exchange, "output", radius.value);
      text(exchange, "[data-truth]", list(world));
      const layers = ["None", "v1 · B, C", "v2 · C", "v3 · Empty"];
      text(exchange, "[data-offer]", layers[step < 2 ? 1 : step < 5 ? 2 : 3]);
      text(exchange, "[data-held]", layers[[0,1,1,1,2,2,3][step]]);
      text(exchange, "[data-found]", [...data.exchange[step][radius.valueAsNumber-1]].join(", ") || "None");
      if (step === 0 || step === 3) {
        const note = radius.valueAsNumber < 2 ? "At radius 1 even A is out of range." :
          step === 0 ? "The sensor reaches B, but West hasn’t fetched it." :
          radius.valueAsNumber === 10 ? "Both lists have three names. The old B masks the missing D." :
          "The sensor still reports B at its old position.";
        text(exchange, ".note", (step === 0 ? "West owns A. " : "West keeps its previous copies. ") + note);
      }
    });
    radius.oninput = () => refresh();
    one(exchange, ".radius").hidden = false;
  }

  const migration = document.getElementById("migration");
  if (migration) {
    const frames = [
      ["Before the crossing", "A warm-up tick brought the bird to 99.68 and sent a copy east. Only the west advances the bird."],
      ["Across the edge", "At 100.32 the bird is inside the eastern square. It has crossed the green plane, but the west still owns it."],
      ["One more update", "The west advances the bird another 0.64 units. The east refreshes its copy without advancing the bird."],
      ["Still short of 102", "At 101.60 the bird is 0.40 units short of the orange plane. The west will run the fourth update."],
      ["Motion ends", "At 102.24 the bird qualifies for migration. Both bubbles have finished moving their birds. The live record is still in the west."],
      ["The record moves east", "The grid transfers the live record under lock. The bird stays at 102.24. A grid snapshot waits for the copies to refresh."],
      ["The copies refresh", "The east clears its old copy. The west gets a ghost. The east will move the bird on tick 5."]
    ];
    sequence(migration, frames, step => {
      const tick = Math.min(step, 4);
      const [position, owner] = data.grid[tick];
      const east = owner === 1 && step !== 4;
      one(migration, ".flier").style.transform = `translateX(${64+112*(position-99)}px)`;
      one(migration, ".token").classList.toggle("east", east);
      text(migration, "[data-west]", step < 5 ? "Owner" : step === 5 ? "Released" : "Copy");
      text(migration, "[data-east]", east ? "Owner" : "Copy");
      text(migration, "[data-tick]", tick);
      text(migration, "[data-pos]", position.toFixed(2));
      text(migration, "[data-owner]", east ? "East" : "West");
    });
  }

  const reply = document.getElementById("reply");
  if (reply) {
    const choice = one(reply, "select");
    const frames = [
      ["The west owns the bird", "The coordinator takes an untimed snapshot. Removal and addition each get 100 ms. Neither call is interrupted when its time runs out."],
      ["Removal succeeds", "The west releases the record. The coordinator now has the data it needs to attempt the add."],
      ["A late acceptance", "The east takes the record. It replies after 150 ms. Restoring the bird in the west would duplicate it."],
      ["Commit", "The east owns the bird. A repeated request with the original ID can learn this result without moving it again."]
    ];
    const accepted = frames.slice();
    const refresh = sequence(reply, frames, step => {
      const result = data.reply[choice.value];
      const removed = !result.attempted;
      const committed = result.east && !result.orphan;
      const unknown = result.orphan;
      const uncertain = unknown && step >= 2;
      const attempt = one(reply, ".attempt");
      attempt.setAttribute("d", step < 2 || removed || committed ? "" :
        unknown ? "M288 150L484 216" : "M288 150L484 184L288 216");
      attempt.setAttribute("stroke-dasharray", unknown ? "4 3" : "none");
      one(reply, ".record").style.visibility = uncertain ? "hidden" : "visible";
      one(reply, "[data-status]").textContent = step === 3 ? result.result : "In progress";
      const locations = [92, 288, committed ? 484 : 288, unknown ? 288 : result.west ? 92 : 484];
      const points = locations.map((x,i) => x + " " + (84+66*i));
      const line = one(reply, ".handoff-path");
      line.setAttribute("d", "M" + points.slice(step).join("L"));
      one(reply, ".completed").setAttribute("d", "M" + points.slice(0, step + 1).join("L"));
      one(reply, ".record").style.transform = `translate(${locations[step]-92}px,${66*step}px)`;
      const labels = reply.querySelectorAll(".transfer text");
      labels[1].textContent = removed ? "Add skipped" : committed ? "Add" : unknown ? "Add threw" : "Add refused";
      labels[2].textContent = committed ? "Commit" : unknown ? "Orphan" : "Restore";
      labels[2].setAttribute("x", committed ? 386 : 239);
    });
    choice.onchange = () => {
      const removed = choice.value === "removed";
      frames[1] = removed ? ["Removal ran late", "The west releases the record. The call returns after 150 ms, exceeding the 100 ms budget."] : accepted[1];
      frames[2] = choice.value === "accepted" ? accepted[2] : removed ?
        ["Skip the add", "The coordinator has the record. It has not asked the east to accept it, so it can try to put it back."] :
        ["A late refusal", "The east replies after 150 ms and declines the record. The coordinator still holds it."];
      frames[3] = choice.value === "accepted" ? accepted[3] :
        ["Restore in the west", "Here the restore succeeds. If it failed, the coordinator would have to report the failure. A timeout alone cannot restore a record."];
      if (choice.value === "unknown") {
        frames[2] = ["Did the add take effect?", "The add throws an exception. A second call to check whether the east holds the bird also fails. The dot disappears because the coordinator cannot place the record."];
        frames[3] = ["Record an orphan", "The coordinator flags the ID for investigation and leaves the west empty. In this test the east did store the bird before throwing. Only the test harness can see that."];
      }
      refresh();
    };
    one(reply, ".scenario").hidden = false;
  }
})();
