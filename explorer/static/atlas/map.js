(() => {
  "use strict";
  const el = id => document.getElementById(id);
  const {markers, route} = JSON.parse(el("at-map-data").textContent);
  const map = L.map("at-map", {minZoom: 2, maxZoom: 19, preferCanvas: true, attributionControl: false});
  L.control.scale({imperial: false}).addTo(map);
  const points = markers.map(m => [m.lat, m.lon]);
  if (points.length) map.fitBounds(L.latLngBounds(points), {padding: [28, 28], maxZoom: 14});
  else map.setView([20, 0], 2);
  const status = el("at-map-status");
  fetch("/static/atlas/world-atlas/countries-50m.json").then(r => {
    if (!r.ok) throw Error();
    return r.json();
  }).then(world => {
    const projection = topojson.feature(world, world.objects.countries);
    L.geoJSON(projection, {interactive: false, style: {color: "#839183", weight: 1,
      fillColor: "#d8dfcf", fillOpacity: 1}}).addTo(map).bringToBack();
  }).catch(() => {status.textContent = "Base cartografica locale non disponibile.";});

  let group, heat, byIndex = [], ordered = [], sequence, interval;
  const category = el("at-category");
  const matches = m => !category.value || m.tags.includes(category.value);
  const color = tag => {
    let hash = 0;
    for (const c of tag) hash = (hash * 31 + c.codePointAt(0)) | 0;
    return "hsl(" + Math.abs(hash) % 360 + " 58% 36%)";
  };
  function addText(parent, tag, text) {
    const node = document.createElement(tag);
    node.textContent = text;
    parent.append(node);
    return node;
  }
  function popup(m) {
    const card = document.createElement("section");
    card.className = "at-popup";
    addText(card, "strong", m.name + (m.archived ? " · archiviato" : ""));
    addText(card, "p", m.tags.join(" · "));
    if (m.address) addText(card, "p", m.address);
    addText(card, "p", m.count + " visite · " + m.status);
    addText(card, "p", "Ultima visita nel periodo (UTC): " + m.last);
    if (m.previous !== null) addText(card, "p", "Visite nel periodo di confronto: " + m.previous);
    if (m.incomplete) addText(card, "p", m.incomplete + " sessioni con dati incompleti o incoerenti");
    for (const [url, label] of [[m.url,"Scheda e relazioni"], [m.row,"Riga originale"], [m.visits,"Visite"],
                                 [m.transactions,"Transazioni"], [m.gallery,"Immagini"]]) {
      if (url) addText(card, "a", label).href = url;
    }
    return card;
  }
  function pause() {
    clearInterval(interval);
    interval = null;
    if (el("at-play")) el("at-play").textContent = "Riproduci";
  }
  function render() {
    pause();
    for (const layer of [group, heat, sequence]) if (layer) map.removeLayer(layer);
    byIndex = [];
    group = el("at-cluster").checked ? L.markerClusterGroup({
      showCoverageOnHover: false, maxClusterRadius: 42,
      iconCreateFunction: cluster => L.divIcon({className: "at-cluster",
        html: String(cluster.getChildCount()), iconSize: [38, 38]})
    }) : L.layerGroup();
    const intensities = [];
    markers.forEach((m, i) => {
      if (!matches(m)) return;
      const size = (m.count ? 12 * Math.sqrt(m.count) : 8) * Number(el("at-scale").value);
      const node = document.createElement("span");
      node.className = "at-point" + (m.count ? "" : " at-empty");
      node.style.setProperty("--at-color", color(category.value || m.tags[0]));
      const icon = L.divIcon({html: node, className: "at-marker", iconSize: [size, size], iconAnchor: [size/2,size/2]});
      const marker = L.marker(points[i], {icon, title: m.name, alt: m.name,
        // Larger circles sit behind the less frequent places.
        zIndexOffset: -Math.round(size)}).bindPopup(() => popup(m));
      byIndex[i] = marker;
      group.addLayer(marker);
      if (m.count) intensities.push([m.lat, m.lon, m.count]);
    });
    if (el("at-heat").checked && intensities.length) {
      const max = intensities.reduce((acc, p) => Math.max(acc,p[2]),1);
      heat = L.heatLayer(intensities, {radius: 32, blur: 18, max, maxZoom: map.getZoom(), minOpacity: 0.25}).addTo(map);
    }
    group.addTo(map);
    ordered = route.filter(item => byIndex[item[1]]);
    if (el("at-step")) {
      el("at-step").max = Math.max(0, ordered.length-1);
      el("at-step").value = 0;
      el("at-step").disabled = ordered.length < 2;
      el("at-play").disabled = ordered.length < 2;
      el("at-time").textContent = "";
    }
    for (const tr of document.querySelectorAll("tr[data-idx]")) tr.hidden = !matches(markers[Number(tr.dataset.idx)]);
  }
  for (const id of ["at-scale","at-category","at-cluster","at-heat"]) el(id).addEventListener("change", render);
  function center(i) {
    const marker = byIndex[i];
    if (!marker) return;
    const latlng = marker.getLatLng();
    map.setView(latlng, Math.max(14, map.getZoom()), {animate:false});
    const show = () => marker.openPopup();
    if (group.zoomToShowLayer) group.zoomToShowLayer(marker, show);
    else show();
    status.textContent = markers[i].name;
  }
  for (const button of document.querySelectorAll("[data-center]")) button.addEventListener("click", () => {
    center(Number(button.dataset.center));
    el("at-map").scrollIntoView({block:"center"});
  });
  function findPlace() {
    const q = el("at-find").value.trim().toLocaleLowerCase();
    if (!q) return;
    const results = markers.map((m,i) => [m,i]).filter(([m]) => matches(m) &&
      (m.name.toLocaleLowerCase().includes(q) || m.address.toLocaleLowerCase().includes(q)));
    if (!results.length) {status.textContent = "Nessun luogo trovato con i filtri attivi."; return;}
    const exact = results.find(([m]) => m.name.toLocaleLowerCase() === q);
    center((exact || results[0])[1]);
    if (results.length > 1) status.textContent += " · " + results.length + " corrispondenze";
  }
  el("at-go").addEventListener("click", findPlace);
  el("at-find").addEventListener("keydown", e => {if (e.key === "Enter") findPlace();});
  function drawStep() {
    if (sequence) map.removeLayer(sequence);
    if (!ordered.length) return;
    const step = Number(el("at-step").value);
    const [at, idx] = ordered[step];
    const line = ordered.slice(0,step+1).map(item => points[item[1]]);
    sequence = L.layerGroup([
      L.polyline(line,{color:"#75402c",weight:2,dashArray:"5 5",interactive:false}),
      L.circleMarker(points[idx],{color:"#e87929",radius:10,fillOpacity:0.6,interactive:false})
    ]).addTo(map);
    map.panTo(points[idx], {animate:false});
    el("at-time").textContent = new Date(at).toLocaleString("it-IT",{timeZone:"UTC"}) + " UTC · " + markers[idx].name;
  }
  if (el("at-play")) {
    el("at-step").addEventListener("input", () => {pause(); drawStep();});
    el("at-play").addEventListener("click", () => {
      if (interval) {pause(); return;}
      if (Number(el("at-step").value) >= ordered.length-1) el("at-step").value = 0;
      drawStep();
      el("at-play").textContent = "Pausa";
      interval = setInterval(() => {
        if (Number(el("at-step").value) >= ordered.length-1) {pause(); return;}
        el("at-step").value = Number(el("at-step").value)+1;
        drawStep();
      }, 900);
    });
    el("at-sequence").addEventListener("toggle", () => {
      if (!el("at-sequence").open) {pause(); if (sequence) map.removeLayer(sequence);}
    });
  }
  render();
})();
