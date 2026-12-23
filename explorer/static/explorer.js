"use strict";
const one = selector => document.querySelector(selector);
const preferences = window.localStorage;
function button(label, action) {
  const node = document.createElement("button");
  node.type = "button";
  node.textContent = label;
  node.addEventListener("click", action);
  return node;
}
const theme = preferences.getItem("ph.theme");
if (theme) document.documentElement.dataset.theme = theme;
one("#theme").onclick = () => {
  const dark = getComputedStyle(document.documentElement).colorScheme === "dark";
  document.documentElement.dataset.theme = dark ? "light" : "dark";
  preferences.setItem("ph.theme", document.documentElement.dataset.theme);
};
one("#back").onclick = () => {
  if (window.history.length > 1) window.history.back();
  else location.assign(one(".brand").href);
};
if (matchMedia("(max-width:760px)").matches)
  document.querySelectorAll(".rail details").forEach(el => { el.open = false; });
one("#hit")?.scrollIntoView({block:"center",inline:"center"});
one("[data-filter]")?.addEventListener("input", e => {
  document.querySelectorAll("#table-list li").forEach(li => {
    li.hidden = !li.textContent.toLowerCase().includes(e.target.value.toLowerCase());
  });
});
document.querySelectorAll("td[data-inspector]").forEach(cell => {
  cell.addEventListener("contextmenu", e => {
    e.preventDefault();
    const link = cell.querySelector(".cellfind");
    const menu = document.createElement("dialog");
    const inspect = document.createElement("a");
    inspect.href = cell.dataset.inspector;
    inspect.textContent = "Ispeziona la cella";
    menu.append(inspect, " ");
    if (link) {
      const go = link.cloneNode(true);
      go.textContent = "Trova questo valore ovunque";
      menu.append(go, " ");
    }
    menu.append(button("Chiudi", () => menu.close()));
    menu.addEventListener("close", () => menu.remove());
    document.body.append(menu);
    menu.showModal();
  });
});
function saved() {
  try { return JSON.parse(preferences.getItem("ph.views") || "[]"); }
  catch { return []; }
}
one("#save-search")?.addEventListener("click", () => {
  const data = new URLSearchParams(new FormData(one("#searchform")));
  if (!data.get("q") && !data.get("expr")) { one("#searchform input[name=q]").focus(); return; }
  const views = [...new Set([...saved(), data.toString()])];
  preferences.setItem("ph.views", JSON.stringify(views));
  one("#save-search").textContent = "Ricerca salvata";
});
const list = one("#saved");
if (list) {
  for (const query of saved()) {
    const li = document.createElement("li");
    const a = document.createElement("a");
    const params = new URLSearchParams(query);
    a.href = list.dataset.url + "?" + params;
    a.textContent = [params.get("expr") || params.get("q"),params.get("extra"),params.get("table")].filter(Boolean).join(" · ");
    li.append(a, " ", button("Rimuovi", () => {
      preferences.setItem("ph.views", JSON.stringify(saved().filter(s => s !== query)));
      li.remove();
    }));
    list.append(li);
  }
  if (!list.children.length) list.textContent = "Nessuna ricerca salvata.";
}
async function extendResults() {
  const section = one("#results");
  if (!section) return;
  // Automatic continuation through empty pages; stop once enough results are available.
  let batch = 0;
  while (one("#more") && batch < 200 && section.querySelectorAll(".result").length < 45) {
    const link = one("#more");
    const url = new URL(link.href);
    url.searchParams.set("fragment","1");
    try {
      const response = await fetch(url);
      if (!response.ok) break;
      const fragment = document.createElement("template");
      fragment.innerHTML = await response.text();
      link.parentElement.replaceWith(fragment.content);
    } catch { break; }
    batch++;
  }
}
extendResults();
