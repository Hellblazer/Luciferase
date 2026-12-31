// SPDX-License-Identifier: AGPL-3.0-only
(() => {
  const model = document.querySelector("#tet-model");
  const svg = model.querySelector("svg");
  const gap = model.querySelector("#tet-gap");
  const options = model.querySelector(".tet-options");
  const readout = model.querySelector(".tet-readout");

  // Tet.child order for the type 0 parent. The anchor is the midpoint
  // between A and one of A, B, C, D. Each child has edge steps of length 4.
  const anchors = [[0,0,0], [4,0,0], [4,0,4], [4,4,4]];
  const walks = ["xzy", "xyz", "yxz", "yzx", "zyx", "zxy"];
  const types = [0,0,4,5,0,1,2,0];
  const pieces = types.map((type, i) => {
    const vertices = [anchors[[0,1,1,1,2,2,2,3][i]]];
    const axes = [...walks[type]].map(axis => "xyz".indexOf(axis));
    for (const axis of axes) {
      const point = vertices.at(-1).slice();
      point[axis] += 4;
      vertices.push(point);
    }

    const label = document.createElement("label");
    const radio = document.createElement("input");
    radio.type = "radio";
    radio.name = "tet-child";
    radio.value = i;
    radio.setAttribute("aria-label", "Child " + i);
    radio.checked = i === 2;
    radio.addEventListener("change", select);
    const number = document.createElement("span");
    number.textContent = i;
    label.append(radio, number);
    options.append(label);
    return { vertices, type, axes, radio };
  });

  // Orthographic view. The vector toward the eye is perpendicular to
  // both screen axes. A face is visible when its outward normal points
  // toward the eye. For a Kuhn simplex the inner normals are differences
  // of successive coordinate directions.
  const eye = [.64, .84, (.64 * .32 + .84 * .22) / .96];
  function project([x, y, z]) {
    return [.84*x - .64*y, .32*x + .22*y - .96*z];
  }
  const origin = project([6,2,4]); // parent centroid
  const spread = [[-5.8,3.8],[5.8,3.8],[-1.5,2.2],[1.5,2.2],
                  [5.8,-3.8],[1.5,-2.2],[-1.5,-2.2],[-5.8,-3.8]];
  const teal = ["#589b96", "#c5e1da", "#94c5be"];
  const amber = ["#d56534", "#ffd5ac", "#f7a364"];
  let active;

  function element(tag, attributes, parent) {
    const node = document.createElementNS("http://www.w3.org/2000/svg", tag);
    for (const [key, value] of Object.entries(attributes)) node.setAttribute(key, value);
    parent.append(node);
    return node;
  }

  function draw() {
    const distance = gap.valueAsNumber / 100;
    const scale = 405 / (8.4 + 4 * distance);
    svg.replaceChildren();
    // Draw back to front. At small separations show the selected piece
    // through its neighbors so the starting point never disappears.
    const order = [0,3,2,1,4,5,6,7].filter(i => i !== active);
    for (const i of [...order, active]) {
      const { vertices, axes, radio } = pieces[i];
      const selected = i === active;
      const ink = selected ? "#843411" : "#245658";
      const group = element("g", {
        stroke: ink, opacity: selected ? 1 : Math.min(1, .38 + distance)
      }, svg);
      group.addEventListener("click", () => radio.click());
      const points = vertices.map(project);
      const center = [0,1].map(k => points.reduce((sum, p) => sum + p[k], 0) / 4);
      const screen = points.map(p => p.map((v, k) => {
        const offset = spread[i][k] - (center[k] - origin[k]);
        return (k ? 210 : 260) + scale * (v - origin[k] + distance * offset);
      }));
      const palette = selected ? amber : teal;
      for (let face = 0; face < 3; face++) {
        if (face && eye[axes[face]] <= eye[axes[face - 1]]) continue;
        const triangle = screen.filter((_, j) => j !== face);
        element("polygon", { points: triangle.join(" "), fill: palette[face] }, group);
      }
      if (selected) {
        element("polyline", { points: screen.join(" "), stroke: "#762c0c",
          "stroke-width": 3, "stroke-linejoin": "round", fill: "none" }, group);
        element("circle", { cx: screen[0][0], cy: screen[0][1], r: 6,
          fill: "#182e34", stroke: "#faf9f5", "stroke-width": 2 }, group);
      }
    }
  }

  function select() {
    active = pieces.findIndex(p => p.radio.checked);
    const { type, vertices } = pieces[active];
    const title = "Child " + active + " · type " + type;
    const location = type === 0 ? "Corner" : "Middle";
    const path = [...walks[type]].join(" → ");
    readout.querySelector("b").textContent = title;
    readout.querySelector("p").textContent = location + " piece starting at (" + vertices[0].join(", ") + ")";
    readout.querySelector("code").textContent = path;
    svg.setAttribute("aria-label", "Eight pieces of a tetrahedron. " + title + " highlighted.");
    draw();
  }

  gap.addEventListener("input", draw);
  select();
  model.hidden = false;
})();
