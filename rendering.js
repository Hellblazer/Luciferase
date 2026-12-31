// SPDX-License-Identifier: AGPL-3.0-only
"use strict";

function traceRays(figure) {
  const slider = figure.querySelector("input");
  const button = figure.querySelector("button");
  const panels = figure.querySelectorAll("[data-limit]");
  let animation;

  function draw() {
    for (const panel of panels) {
      const stop = Number(panel.dataset.limit);
      const x = Math.min(slider.valueAsNumber, stop);
      // Along y = 3/4 and z = 1/4 the projected x axis is (168,72).
      const points = [[100, 178, 168, 72], [48, 110, 280, 0]];
      panel.querySelectorAll("svg").forEach((view, i) => {
        const [left, top, dx, dy] = points[i];
        const u = left + x * dx;
        const v = top + x * dy;
        view.querySelector(".flown").setAttribute("d", `M${left} ${top}L${u} ${v}`);
        const dot = view.querySelector(".hit");
        dot.setAttribute("cx", u);
        dot.setAttribute("cy", v);
      });
      const status = panel.querySelector("output");
      status.textContent = (x === stop ? "Hit at x = " : "Empty at x = ") + x.toFixed(2);
    }
  }

  function stop() {
    cancelAnimationFrame(animation);
    animation = undefined;
    button.textContent = "Trace both rays";
  }
  button.addEventListener("click", () => {
    if (animation !== undefined) return stop();
    if (matchMedia("(prefers-reduced-motion: reduce)").matches) {
      slider.value = slider.valueAsNumber < .25 ? .25 : slider.valueAsNumber < .5 ? .5 : 0;
      draw();
      return;
    }
    const start = performance.now();
    button.textContent = "Stop";
    function step(time) {
      slider.value = Math.min(.5, Math.max(0, time - start) / 6000).toFixed(2);
      draw();
      if (slider.valueAsNumber < .5) animation = requestAnimationFrame(step);
      else stop();
    }
    animation = requestAnimationFrame(step);
  });
  slider.addEventListener("pointerdown", stop);
  slider.addEventListener("input", () => { stop(); draw(); });
  figure.querySelector(".flight-controls").hidden = false;
  draw();
}

function windowView(figure) {
  const slider = figure.querySelector("input");
  function draw() {
    // One half-width of the far plane projects to (120,60). At half
    // the distance the same sight lines trace half the displacement.
    const dx = slider.valueAsNumber * 1.2;
    const dy = dx / 2;
    figure.querySelector(".target").setAttribute("transform", `translate(${dx} ${dy})`);
    figure.querySelector(".footprint").setAttribute("transform", `translate(${dx / 2} ${dy / 2})`);
    const corners = [[425,131], [455,146], [455,183], [425,168]];
    figure.querySelector(".corners").setAttribute("d",
      corners.map(([x,y]) => `M30 189L${x + dx} ${y + dy}`).join(" "));
    figure.querySelector(".camera-target").setAttribute("x", 135 + dx);
    // The opening extends 45 units either side of center. The square extends 15.
    const distance = Math.abs(dx);
    const state = distance <= 30 ? "Fully visible through the window" :
                  distance < 60 ? "Partly visible through the window" : "Hidden by the wall";
    figure.querySelector("output").textContent = state;
    slider.setAttribute("aria-valuetext", slider.value + "% · " + state);
  }
  // Measure the drag in each SVG's own coordinates, even at tablet zoom.
  for (const target of figure.querySelectorAll('.target, .camera-target')) {
    const x = e => new DOMPoint(e.clientX, e.clientY)
      .matrixTransform(target.ownerSVGElement.getScreenCTM().inverse()).x;
    let start;
    // In iPad Safari a diagonal drag along the projected axis can scroll
    // the page. Reserve one-finger drags only when they start on a square.
    target.addEventListener('touchmove', e => {
      if (e.touches.length === 1 && e.cancelable) e.preventDefault();
    }, {passive:false});
    target.onpointerdown = e => {
      if (!e.isPrimary || e.button !== 0) return;
      start = x(e) - slider.valueAsNumber * 1.2;
      target.setPointerCapture(e.pointerId);
    };
    target.onpointermove = e => {
      if (!e.isPrimary || !target.hasPointerCapture(e.pointerId)) return;
      slider.value = Math.round((x(e) - start) / 1.2);
      draw();
    };
  }
  slider.addEventListener("input", draw);
  figure.querySelector("button").addEventListener("click", () => { slider.value = 0; draw(); });
  figure.querySelector(".sight-controls").hidden = false;
  draw();
}

const trace = document.querySelector("#trace");
if (trace) traceRays(trace);
const opening = document.querySelector("#window");
if (opening) windowView(opening);
