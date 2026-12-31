// SPDX-License-Identifier: AGPL-3.0-or-later
// Worked examples of the branches in SimulationBubble and BucketScheduler.
// Times are relative to the first call. No wall-clock measurements.
(() => {
  const ticks = document.querySelector("#ticks");
  const stop = ticks.querySelector(".interrupt input");
  const bird = ticks.querySelector(".bird");
  const due = ticks.querySelector(".due");
  const stepMs = 16;
  const distance = 25 * stepMs / 1000;
  const flight = [
    ["Post the first tick", "The bird starts at 10.00. The first call is due now. Nothing has moved yet.", 0, 0],
    ["Move at 0 ms", "The controller delivers the call. The bird flies 0.40 units in one physics step.", 1, null],
    ["Post for 16 ms", "Kronos.sleep advances the posting time. The call to physicsTick queues the next update. The bird stays at 10.40.", 1, 16],
    ["Move at 16 ms", "The next event takes the bird to 10.80. This is the second update.", 2, null],
    ["Post for 32 ms", "The tick sees a running chain. It schedules its successor and returns.", 2, 32],
    ["Between calls", "The next appointment is still in the queue. Try stopping here.", 2, 32],
    ["Move at 32 ms", "The chain admits the third tick. The bird moves and the tick posts its successor.", 3, 48],
    ["Move at 48 ms", "Four moves cover 1.60 units. The next appointment lies beyond this plot.", 4, 64]
  ];
  const halted = [
    ["Stop the chain", "The stop marks this run. Its 32 ms appointment is still in the queue.", 2, 32],
    ["Return at 32 ms", "The event runs, but enter() returns false. No physics runs and no successor is posted.", 2, null],
    ["No call at 48 ms", "The controller has no tick to deliver. The last position is still 10.80.", 2, null]
  ];
  const seek = window.guideSequence(ticks, flight, index => {
    const [title, note, count, next] = stop.checked && index >= 5 ? halted[index-5] : flight[index];
    ticks.querySelector("h3").textContent = title;
    ticks.querySelector(".note").textContent = note;
    ticks.querySelector(".transport input").setAttribute("aria-valuetext", title);
    ticks.querySelector("[data-count]").textContent = count;
    ticks.querySelector("[data-x]").textContent = (10 + count * distance).toFixed(2);
    ticks.querySelector("[data-due]").textContent = next === null ? "None" : next + " ms";
    let path = "M86 228";
    for (let n = 0; n < count; n++) path += "H" + (86 + 136*n) + "V" + (182 - 46*n);
    const x = stop.checked && index >= 6 ? 86 + 136*(index-4) : 86 + 136*Math.max(0,count-1);
    ticks.querySelector(".travel").setAttribute("d", path + "H" + x);
    bird.setAttribute("transform", "translate(" + x + " " + (228 - 46*count) + ")");
    ticks.querySelectorAll(".marks circle").forEach((mark,n) => mark.style.display = n < count ? "inline" : "none");
    due.style.display = next === null || next > 48 ? "none" : "";
    if (next !== null) due.setAttribute("transform", "translate(" + (86 + 136*next/stepMs) + " 250)");
  });
  stop.onchange = () => seek(Math.max(5, +ticks.querySelector(".transport input").value));
  const barrier = document.querySelector("#barrier-trace");
  const ready = barrier.querySelector(".interrupt input");
  const observations = [
    ["Save bucket 0", "North has reported 0. East has yet to report. The worker saves a checkpoint and starts its wait."],
    ["Still waiting at 200 ms", "The timeout test uses a strict greater-than sign. The worker keeps the same checkpoint and posts another poll."],
    ["One millisecond later", "The wait clock now reads 201 ms. East is still silent. Step once to evaluate the poll."],
    ["Advance after timeout", "The poll logs East as missing and calls physics for bucket 1. The next poll will save bucket 1."]
  ];
  const poll = window.guideSequence(barrier, observations, index => {
    const reported = ready.checked;
    const column = Math.min(2, index);
    barrier.querySelector(".highlight").setAttribute("x", 82 + column*134);
    barrier.querySelector("[data-east]").textContent = reported ? "0" : "—";
    barrier.querySelector("[data-decision]").textContent = index === 2 ? "Pending" : reported ? "Ready" : "Timeout";
    const columns = barrier.querySelectorAll(".reading-col");
    columns.forEach((el,n) => el.style.visibility = n <= column ? "visible" : "hidden");
    columns[2].lastElementChild.textContent = index === 2 ? "—" : "Run 1";
    if (reported && index >= 2) {
      const title = index === 2 ? "East reports 0" : "Advance with both neighbors";
      barrier.querySelector("h3").textContent = title;
      barrier.querySelector(".note").textContent = index === 2 ?
        "The report updates the barrier. Physics has yet to run. Step once to let the worker poll." :
        "Readiness wins even after 200 ms. The worker calls physics for bucket 1 without logging a timeout.";
      barrier.querySelector(".transport input").setAttribute("aria-valuetext", title);
    }
    barrier.querySelector("svg").setAttribute("aria-label", barrier.querySelector(".note").textContent);
  });
  ready.onchange = () => poll(Math.max(2, +barrier.querySelector(".transport input").value));
  for (const root of [ticks, barrier]) {
    root.querySelector(".interrupt").hidden = false;
    root.querySelector("[data-reset]").addEventListener("click", () => {
      root.querySelector(".interrupt input").checked = false;
    });
  }
  // An isolated worker with one missing report. Resolve ties at the read.
  const arrival = document.querySelector("#arrival");
  const clock = arrival.querySelector("input[type=range]");
  const late = arrival.querySelector("input[type=checkbox]");
  function report() {
    const tenths = clock.valueAsNumber;
    const accepted = tenths < 10 || (tenths === 10 && !late.checked) ? 1 : 2;
    const x = 100 + tenths*20, pollX = 100 + accepted*200;
    const stamp = (tenths/10).toFixed(1) + " ms";
    const delay = ((accepted*10-tenths)/10).toFixed(1);
    const message = arrival.querySelector("[data-message]");
    message.setAttribute("transform", "translate(" + x + " 66)");
    message.querySelector("text").textContent = stamp;
    arrival.querySelector("[data-accept]").setAttribute("transform", "translate(" + pollX + " 127)");
    arrival.querySelector(".travel").setAttribute("d", "M" + x + " 66V94H" + pollX + "V187");
    const note = "A report at " + stamp + " waits " + delay + " ms. The poll at " + accepted + " ms calls physics for bucket 1.";
    arrival.querySelector("[role=status]").textContent = note;
    arrival.querySelector("svg").setAttribute("aria-label", note);
    clock.setAttribute("aria-valuetext", stamp);
    late.disabled = tenths !== 10;
  }
  clock.oninput = late.onchange = report;
  arrival.querySelectorAll("label").forEach(el => el.hidden = false);
  report();
})();
