(() => {
  "use strict";
  const data = JSON.parse(document.getElementById("at-space-data").textContent);
  const tree = document.getElementById("at-tree");
  const measure = document.getElementById("at-measure");
  const group = document.getElementById("at-group");
  const selection = document.getElementById("at-selection");
  function draw() {
    const items = data[measure.value].filter(v => !group.value || v.group === group.value);
    const hierarchy = d3.hierarchy({children: items}).sum(d => d.size || 0).sort((a,b) => b.value - a.value);
    const width = tree.clientWidth, height = tree.clientHeight;
    d3.treemap().size([width,height]).round(true)(hierarchy);
    tree.replaceChildren();
    for (const d of hierarchy.leaves()) {
      if (!d.data.size) continue;
      const b = document.createElement("button");
      b.type = "button";
      b.style.left = d.x0 + "px";
      b.style.top = d.y0 + "px";
      b.style.width = (d.x1-d.x0) + "px";
      b.style.height = (d.y1-d.y0) + "px";
      b.dataset.group = d.data.group;
      const bytes = d.data.size.toLocaleString("it-IT") + " byte";
      const label = d.data.name + " · " + bytes + " · " + (100*d.value/hierarchy.value).toFixed(2) + "% della vista";
      b.title = b.ariaLabel = label;
      if (d.x1-d.x0>70 && d.y1-d.y0>28) b.textContent = d.data.name;
      b.addEventListener("click", () => {selection.textContent = label;});
      tree.append(b);
    }
  }
  function setGroups() {
    group.replaceChildren(new Option("Tutti",""));
    for (const name of new Set(data[measure.value].map(v => v.group))) group.add(new Option(name,name));
    selection.textContent = "Seleziona un rettangolo per il dettaglio.";
    draw();
  }
  measure.addEventListener("change", setGroups);
  group.addEventListener("change", draw);
  new ResizeObserver(draw).observe(tree);
  setGroups();
})();
