// SPDX-License-Identifier: AGPL-3.0-or-later
(() => {
  const data = window.guideData?.prey;
  const root = document.getElementById("prey-view");
  if (!root || !data) return;
  const get = selector => root.querySelector(selector);
  const mode = get("select"), turn = get("[data-turn]");
  const range = get(".transport input"), play = get("[data-play]");
  const back = get("[data-back]"), next = get("[data-next]");
  const reduced = matchMedia("(prefers-reduced-motion: reduce)");
  let step = 0, timer, frame, gap;
  const sample = () => data[mode.value][step];

  // Local x is the face normal, with origin at the midpoint of the two positions.
  // Project the face and three great circles per sphere with the same camera.
  function draw(distance) {
    gap = distance;
    const angle = turn.valueAsNumber * Math.PI / 180;
    const sin = Math.sin(angle), cos = Math.cos(angle);
    const project = (x,y,z) => [
      288 + 2.85*(cos*x + sin*z),
      151 + 2.85*(.96*y + .28*(cos*z - sin*x))
    ];
    const line = (a,b) => 'M'+a+'L'+b;
    const side = (y,z) => project(0,y,z);
    const plane = [side(-40,-36),side(-40,36),side(40,36),side(40,-36)];
    let scene = `<polygon points="${plane.join(" ")}" fill="#718c8c" fill-opacity=".13" stroke="#587575"/>
      <text x="288" y="-12" text-anchor="middle">Shared face</text>`;
    for (let i=-3; i<=3; i++) {
      scene += `<path class="fine" opacity=".48" d="${line(side(i*10,-36),side(i*10,36))}${line(side(-40,i*9),side(40,i*9))}"/>`;
    }
    const positions = [-distance/2,distance/2];
    const centers = positions.map(x => project(x,0,0));
    const {radius} = sample();
    positions.forEach((x,i) => {
      const [cx,cy] = centers[i];
      const r = radius[i];
      let hoops = "";
      for (let axis=0; axis<3; axis++) {
        for (let k=0; k<72; k++) {
          const t = k*Math.PI/36;
          const v = [r*Math.cos(t),r*Math.sin(t)];
          v.splice(axis,0,0);
          hoops += (k ? "L" : "M") + project(x+v[0],v[1],v[2]);
        }
        hoops += "Z";
      }
      scene += `<g class="${i ? 'b' : 'a'}">
        <circle class="skin" cx="${cx}" cy="${cy}" r="${2.85*r}" fill="url(#${i ? 'hunter' : 'prey'}-light)"/>
        <path class="hoops" d="${hoops}"/></g>`;
    });
    scene += `<path class="axis" d="${line(...centers)}"/>`;
    // Each bar starts at the observer. A single vertical marker shows the other's distance.
    const target = 98 + 6.5*distance;
    scene += `<path class="dash" d="M${target} 318V382"/>
      <text x="${target}" y="310" text-anchor="middle">Gap ${Math.round(distance)}</text>`;
    centers.forEach(([x,y],i) => {
      const name = i ? (mode.value === "hunt" ? "B · Hunter" : "B · Prey") : "A · Prey";
      const edge = i ? 561 : 15;
      const row = 335 + 38*i;
      const tip = 98 + 6.5*radius[i];
      scene += `<g class="${i ? 'b' : 'a'}">
        <path class="dash" d="${line([x,y],[edge,y])}"/>
        <text class="tag" x="${edge}" y="${y-9}" text-anchor="${i ? 'end' : 'start'}">${name}</text>
        <circle class="spot" cx="${x}" cy="${y}" r="5.5"/>
        <text class="tag" x="15" y="${row+6}">${i ? "B" : "A"} · ${radius[i]}</text>
        <path class="fine" d="M98 ${row}H488"/>
        <path class="route" d="M98 ${row}H${tip}"/>
        <path stroke="currentColor" stroke-width="2" d="M${tip} ${row-8}v16"/>
        <circle class="spot" cx="${target}" cy="${row}" r="6"/></g>`;
    });
    get("[data-scene]").innerHTML = scene;
  }

  function pause() {
    clearInterval(timer);
    timer = undefined;
    play.textContent = step === +range.max ? "Replay" : "Play";
  }
  function show(index, animate = false) {
    step = index;
    range.value = step;
    back.disabled = !step;
    next.disabled = step === +range.max;
    if (!timer || next.disabled) pause();
    const row = sample();
    const [ab,ba] = row.seen;
    range.setAttribute("aria-valuetext", row.gap+" units");
    get(".phase").textContent = `Pair ${step+1} of ${+range.max+1} · ${row.gap} units apart`;
    get("h3").textContent = ab && ba ? "Both see each other" : ba ? "Only the hunter sees" : "Neither sees the other";
    get(".note").textContent = ab && ba ? "Each bubble receives a copy of the animal across the face. Both queries find the other animal."
      : ba ? "B receives a copy of A. The prey’s search stops two units short of the hunter, so A receives no copy."
      : "The distance exceeds both radii. Each bubble holds only its own animal.";
    get("[data-ab]").textContent = ab ? "Yes" : "No";
    get("[data-ba]").textContent = ba ? "Yes" : "No";
    get("[data-ga]").textContent = row.held[0];
    get("[data-gb]").textContent = row.held[1];
    cancelAnimationFrame(frame);
    const start = gap;
    const end = Math.hypot(...row.a.map((x,i) => x-row.b[i]));
    if (!animate || reduced.matches) return draw(end);
    const then = performance.now();
    function move(now) {
      const t = Math.min(1,Math.max(0,(now-then)/650));
      draw(start + (end-start)*t*t*(3-2*t));
      if (t < 1) frame = requestAnimationFrame(move);
    }
    frame = requestAnimationFrame(move);
  }
  function seek(index) { pause(); show(index); }
  range.oninput = () => seek(range.valueAsNumber);
  turn.oninput = () => draw(gap);
  mode.onchange = () => seek(step);
  back.onclick = () => seek(step-1);
  next.onclick = () => seek(step+1);
  get("[data-reset]").onclick = () => {
    mode.selectedIndex = 0;
    turn.value = turn.defaultValue;
    seek(0);
  };
  play.onclick = () => {
    if (timer) return seek(step);
    const first = next.disabled ? 0 : step+1;
    play.textContent = "Pause";
    timer = setInterval(() => show(step+1,true),3000);
    show(first,true);
  };
  document.addEventListener("visibilitychange", () => { if (document.hidden) seek(step); });
  show(0);
  get("[data-static]").hidden = true;
  get(".stage").hidden = get(".transport").hidden = false;
})();
