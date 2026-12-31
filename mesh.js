// SPDX-License-Identifier: AGPL-3.0-or-later
(() => {
  const panel = document.querySelector(".mesh-control");
  const height = panel.querySelector("input");
  const marker = document.getElementById("mesh-point");
  const views = document.querySelectorAll(".flip > div");
  function draw() {
    const n = height.valueAsNumber;
    marker.setAttribute("cy", 200 - 88*n/12);
    const status = n < -6 ? "Outside · two cells share ABC" :
                   n > -6 ? "Inside · three cells share DE" : "On the sphere · either arrangement is valid";
    const value = `z = ${n}/12 · ${status}`;
    panel.querySelector("output").textContent = value;
    height.setAttribute("aria-valuetext", value);
    views[0].classList.toggle("mesh-active", n <= -6);
    views[1].classList.toggle("mesh-active", n >= -6);
  }
  height.addEventListener("input", draw);
  panel.hidden = false;
  marker.setAttribute("visibility", "visible");
  draw();
})();
