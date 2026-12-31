// SPDX-License-Identifier: AGPL-3.0-or-later
// Horizontal sections in plan and oblique projection. The bird stays at (6.5, 2.5, z).
(() => {
  const figure = document.querySelector("#slice");
  const height = figure.querySelector("input");
  const button = figure.querySelector("button");
  const tet = figure.querySelector(".tet-section");
  const types = { 0: "x ≥ z ≥ y", 1: "x ≥ y ≥ z", 5: "z ≥ x ≥ y" };
  const all = selector => [...figure.querySelectorAll(selector)];
  const planes = all(".lift"), birds = all(".bird"), paths = all(".flown");

  function draw() {
    const z = height.valueAsNumber;
    // At a shared face Lucien takes the lowest matching type.
    const type = z < 2.5 ? 1 : z > 6.5 ? 5 : 0;
    const section = {
      0: [[z, 0], [8, 0], [8, z], [z, z]],
      1: [[z, z], [8, z], [8, 8]],
      5: [[0, 0], [z, z], [z, 0]]
    }[type];
    const x = z * 25, y = 200 - x;
    tet.querySelector(".cuts").setAttribute("d", `M0 200L200 0M${x} 0V200M0 ${y}H200`);
    tet.querySelector("svg:last-child polygon").setAttribute("points",
      section.map(([a,b]) => [25*a, 200-25*b]).join(" "));
    tet.querySelector(".active-plane").setAttribute("points",
      section.map(([a,b]) => [28+21*a+12*b, 300+9*a-13*b]).join(" "));
    planes.forEach(plane => plane.setAttribute("transform", `translate(0 ${-22*z})`));
    birds.forEach(bird => bird.setAttribute("transform", `translate(194.5 ${326-22*z})`));
    paths.forEach(path => path.setAttribute("d", `M194.5 326V${326-22*z}`));
    figure.querySelector("output").textContent = `z = ${z} · type ${type} · ${types[type]}`;
  }

  let flight;
  function stop() {
    clearInterval(flight);
    flight = undefined;
    button.textContent = "Fly up";
  }
  button.addEventListener("click", () => {
    if (flight !== undefined) return stop();
    height.value = 0;
    draw();
    button.textContent = "Stop";
    flight = setInterval(() => {
      height.stepUp();
      draw();
      if (height.valueAsNumber >= Number(height.max)) stop();
    }, 75);
  });
  height.addEventListener("pointerdown", stop);
  height.addEventListener("input", () => { stop(); draw(); });
  draw();
  height.hidden = button.hidden = false;
})();
