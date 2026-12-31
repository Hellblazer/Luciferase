// SPDX-License-Identifier: AGPL-3.0-only
(() => {
  const figure = document.getElementById("morton-demo");
  if (!figure) return;

  const inputs = [...figure.querySelectorAll("input")];
  const levels = [...figure.querySelectorAll(".m-step")];
  const result = figure.querySelector(".m-result");

  function render() {
    const coordinates = inputs.map(input => input.valueAsNumber);
    const binary = coordinates.map(n => n.toString(2).padStart(3, "0"));
    inputs.forEach((input, i) => {
      input.parentElement.querySelector("b").textContent = coordinates[i];
      input.parentElement.querySelector("samp").textContent = binary[i];
    });

    const groups = levels.map((level, i) => {
      const [x, y, z] = binary.map(bits => Number(bits[i]));
      const group = `${z}${y}${x}`;
      level.querySelector("strong").textContent = group.split("").join(" ");
      level.querySelector("b").textContent = parseInt(group, 2);
      // Half of each projected axis, measured from the front bottom corner.
      const dx = 58 * (x - y);
      const dy = -28 * (x + y) - 64 * z;
      level.querySelector('[href="#m-child"]').setAttribute("transform", `translate(${dx} ${dy})`);
      return group;
    });

    result.firstChild.textContent = `Morton code for (${coordinates.join(", ")}) `;
    result.querySelector("samp").textContent = groups.join(" ");
    result.querySelector("b").textContent = parseInt(groups.join(""), 2);
  }

  const reset = figure.querySelector("button");
  reset.addEventListener("click", () => {
    for (const input of inputs) input.value = input.defaultValue;
    render();
  });
  render();
  reset.parentElement.hidden = false;
  for (const input of inputs) {
    input.addEventListener("input", render);
    input.hidden = false;
  }
})();
