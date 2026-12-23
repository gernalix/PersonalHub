(() => {
  for (const button of document.querySelectorAll(".sm-copy")) {
    button.addEventListener("click", async () => {
      const link = button.parentElement.querySelector(".sm-copyable");
      try {
        await navigator.clipboard.writeText(link.href);
        button.textContent = "Link copiato";
      } catch {
        const selection = document.getSelection();
        selection.selectAllChildren(link);
        button.textContent = "Usa il menu del link per copiarlo";
      }
    });
  }
  for (const input of document.querySelectorAll(".sm-paste")) {
    input.addEventListener("input", () => {
      if (!input.value) { input.setCustomValidity(""); return; }
      try {
        const url = new URL(input.value, location.href);
        if (url.pathname !== location.pathname.replace(/\/path$/, "/record") || url.origin !== location.origin) {
          input.setCustomValidity("Scegli una scheda di questo snapshot.");
          return;
        }
        const group = input.closest("fieldset");
        group.querySelector("select").value = url.searchParams.get("table") || "";
        group.querySelector("[name$=key]").value = url.searchParams.get("key") || "";
        group.querySelector("[name$=group]").value = url.searchParams.get("group") || "";
        group.querySelector("[name$=item]").value = url.searchParams.get("item") || "";
        input.setCustomValidity("");
      } catch {
        input.setCustomValidity("Inserisci un link alla scheda.");
      }
    });
  }
  const graph = document.getElementById("sm-graph");
  if (!graph) return;
  const model = JSON.parse(graph.dataset.graph);
  const nodes = new Map(), lines = new Map(), pages = new Map();
  const svg = document.getElementById("sm-scene");
  const message = graph.querySelector(".sm-graph-info");
  let selected = model.center;
  let box = [0, 0, 960, 540];
  let busy = false;

  function element(name, attrs) {
    const el = document.createElementNS("http://www.w3.org/2000/svg", name);
    for (const [key, value] of Object.entries(attrs)) el.setAttribute(key, value);
    return el;
  }
  function updateBox() { svg.setAttribute("viewBox", box.join(" ")); }
  function fit() {
    const known = Array.from(nodes.values());
    const xs = known.map(n => n.x), ys = known.map(n => n.y);
    box = [Math.min(...xs)-90, Math.min(...ys)-55,
      Math.max(...xs)-Math.min(...xs)+180, Math.max(...ys)-Math.min(...ys)+110];
    updateBox();
  }
  function choose(id) {
    selected = id;
    const node = nodes.get(id);
    document.getElementById("sm-open").href = node.url;
    const more = pages.has(id) ? pages.get(id) : node.graph;
    graph.querySelector("[data-action=expand]").disabled = !more || busy;
    message.textContent = node.label + " · " + node.table + " · " + nodes.size + " nodi visibili";
    for (const g of svg.querySelectorAll(".sm-node")) {
      g.setAttribute("aria-pressed", String(g.dataset.id === id));
    }
  }
  function add(data) {
    const center = nodes.get(data.center) || {...data.nodes[0], x:480, y:270};
    nodes.set(data.center, center);
    const fresh = data.nodes.filter(n => !nodes.has(n.id));
    // Pack a new ring around the expanded record; push overlapping labels apart.
    fresh.forEach((n, i) => {
      const angle = 2*Math.PI*i/Math.max(1,fresh.length);
      let radius = Math.max(100, fresh.length*22);
      let x, y, collides;
      do {
        x = center.x + radius*Math.cos(angle);
        y = center.y + radius*Math.sin(angle)*.72;
        collides = Array.from(nodes.values()).some(p => Math.abs(x-p.x)<125 && Math.abs(y-p.y)<32);
        radius += 70;
      } while (collides);
      nodes.set(n.id, {...n,x,y});
    });
    pages.set(data.center, data.more);
    for (const e of data.edges) lines.set(JSON.stringify([e.source,e.target,e.label]), e);
    svg.replaceChildren();
    for (const e of lines.values()) {
      const a = nodes.get(e.source), b = nodes.get(e.target);
      const line = element("line", {x1:a.x,y1:a.y,x2:b.x,y2:b.y});
      const title = element("title", {});
      title.textContent = e.label + " · " + e.kind;
      line.append(title);
      svg.append(line);
    }
    for (const n of nodes.values()) {
      const group = element("g", {transform:"translate("+n.x+" "+n.y+")", class:"sm-node",tabindex:"0",role:"button","aria-label":n.label});
      group.dataset.id = n.id;
      const title = element("title", {});
      title.textContent = n.table + " · " + n.label;
      const label = element("text", {y:24,"text-anchor":"middle"});
      label.textContent = n.label.length > 21 ? n.label.slice(0,20)+"…" : n.label;
      group.append(title, element("circle",{r:8}), label);
      group.addEventListener("click", () => choose(n.id));
      group.addEventListener("keydown", ev => {
        if (ev.key === "Enter" || ev.key === " ") { ev.preventDefault(); choose(n.id); }
      });
      svg.append(group);
    }
    choose(selected);
    fit();
  }
  graph.addEventListener("click", async ev => {
    const action = ev.target.dataset.action;
    if (action === "in" || action === "out") {
      const factor = action === "in" ? .78 : 1.28;
      box = [box[0]+box[2]*(1-factor)/2, box[1]+box[3]*(1-factor)/2, box[2]*factor, box[3]*factor];
      updateBox();
    }
    if (action === "fit") fit();
    if (action !== "expand" || busy) return;
    const endpoint = pages.has(selected) ? pages.get(selected) : nodes.get(selected).graph;
    if (!endpoint) return;
    busy = true;
    ev.target.disabled = true;
    try {
      const response = await fetch(endpoint);
      if (!response.ok) throw Error();
      const html = new DOMParser().parseFromString(await response.text(),"text/html");
      add(JSON.parse(html.getElementById("sm-graph").dataset.graph));
    } catch {
      message.textContent = "Espansione non disponibile.";
    } finally {
      busy = false;
      ev.target.disabled = pages.has(selected) && !pages.get(selected);
    }
  });
  let drag;
  svg.addEventListener("pointerdown", ev => {
    if (ev.target.closest(".sm-node")) return;
    drag = [ev.clientX, ev.clientY, ...box];
    svg.setPointerCapture(ev.pointerId);
  });
  svg.addEventListener("pointermove", ev => {
    if (!drag) return;
    const scale = Math.min(svg.clientWidth/drag[4],svg.clientHeight/drag[5]);
    box[0] = drag[2]-(ev.clientX-drag[0])/scale;
    box[1] = drag[3]-(ev.clientY-drag[1])/scale;
    updateBox();
  });
  svg.addEventListener("pointerup", () => { drag = null; });
  svg.addEventListener("pointercancel", () => { drag = null; });
  add(model);
})();
