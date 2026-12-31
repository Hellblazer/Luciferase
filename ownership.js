// SPDX-License-Identifier: AGPL-3.0-or-later
(() => {
  const root = document.getElementById("ownership");
  const frames = window.guideData?.ownership;
  if (!root || !frames || !window.guideSequence) return;

  const find = selector => root.querySelector(selector);
  const target = frames.find(frame => frame.event === "target");
  const notes = {
    created: ["A has run three updates", "The first move is still ahead. Only the creator can run this entity. Neither node has an ownership entry for it yet."],
    submitted: ["A waits for the decision", `A sent a snapshot at update ${target.b.steps}. While the log decides the move, A continues to update the entity. Its own record has now reached update ${frames[1].a.steps}.`],
    target: ["B waits for A’s final state", `B read the decision first. Its map names B as owner. Its snapshot is already ${target.a.steps - target.b.steps} updates behind A. B must wait while A still runs.`],
    source: ["A reads the same decision", `A stops after update ${target.a.steps} and sends its last state to B. While that message travels, neither node can run the entity.`],
    received: ["B resumes", "B replaces the snapshot with A’s final state. It can run now, even though the log still lists the state as outstanding."],
    settled: ["The log records receipt", "Both maps clear the wait. A drops its saved state. B has continued from A’s last update."]
  };
  const runners = frames.map(({a, b}, i) => {
    const runner = a.rule === "RUN" ? "A" : b.rule === "RUN" ? "B" : "Neither";
    if (runner !== "Neither") {
      const dot = document.createElementNS("http://www.w3.org/2000/svg", "circle");
      dot.setAttribute("cx", runner === "A" ? 24 : 506);
      dot.setAttribute("cy", 66 + 44 * i);
      dot.setAttribute("r", 8);
      find("[data-runners]").append(dot);
    }
    return runner;
  });
  window.guideSequence(root, frames.map(frame => notes[frame.event]), i => {
    const {a, b, mail, saved} = frames[i];
    const row = find("[data-row]");
    row.setAttribute("visibility", "visible");
    row.setAttribute("y", 46 + 44 * i);
    row.classList.toggle("waiting", mail > 0);
    find("[data-runner]").textContent = runners[i];
    find("[data-a]").textContent = a.steps ?? "—";
    find("[data-b]").textContent = b.steps ?? "—";
    find("[data-saved]").textContent = saved ? "Yes" : "No";
    find("[data-versions]").textContent = `${a.version} / ${b.version}`;
  });
  find(".facts").hidden = false;
  find("[data-key]").hidden = false;
})();
