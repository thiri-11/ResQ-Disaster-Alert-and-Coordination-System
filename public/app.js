// public/app.js

const socket = io();

const elCount5 = document.getElementById("count5");
const elLatestTime = document.getElementById("latestTime");
const elStatusBadge = document.getElementById("statusBadge");
const elCurrentAlert = document.getElementById("currentAlert");
const elSosFeed = document.getElementById("sosFeed");
const elAlertsList = document.getElementById("alertsList");
const elCaseUpdates = document.getElementById("caseUpdates");

const btnPublishAlert = document.getElementById("btnPublishAlert");
const btnClearAlert = document.getElementById("btnClearAlert");
const btnUpdateCase = document.getElementById("btnUpdateCase");

const alertMsg = document.getElementById("alertMsg");

const caseId = document.getElementById("caseId");
const caseStatus = document.getElementById("caseStatus");
const caseNote = document.getElementById("caseNote");
const caseSeverity = document.getElementById("caseSeverity");

// ✅ store status + time so new SOS doesn't get blocked by old RESOLVED
// caseKey -> { status: "IN_PROGRESS"/"RESOLVED", timeMs: number }
let caseStatusById = {};

// ---------------- CHART ----------------
const ctx = document.getElementById("chart");
const chart = new Chart(ctx, {
  type: "line",
  data: {
    labels: [],
    datasets: [{
      label: "Alerts (last 24 hours)",
      data: [],
      tension: 0.2
    }]
  },
  options: {
    responsive: true,
    animation: false,
    scales: { y: { beginAtZero: true } }
  }
});

function setStatusBadge(status) {
  if (!elStatusBadge) return;
  elStatusBadge.textContent = status;
  elStatusBadge.className = "badge fs-6 " + (
    status === "CRITICAL" ? "text-bg-danger" :
    status === "WARNING"  ? "text-bg-warning" :
                            "text-bg-secondary"
  );
}

function formatTime(ms) {
  return new Intl.DateTimeFormat("en-GB", {
    timeZone: "Asia/Yangon",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    second: "2-digit"
  }).format(new Date(ms));
}

function safeParse(s) {
  try { return JSON.parse(s); } catch { return null; }
}

function lockBtn(btn) {
  if (!btn) return () => {};
  const old = {
    disabled: btn.disabled,
    pointerEvents: btn.style.pointerEvents,
    opacity: btn.style.opacity
  };

  btn.disabled = true;
  btn.style.pointerEvents = "none";

  return () => {
    btn.disabled = old.disabled;
    btn.style.pointerEvents = old.pointerEvents || "";
    btn.style.opacity = old.opacity || "";
  };
}

// ---------------- MAP (Leaflet) ----------------
let map = L.map("map").setView([16.8412, 96.1303], 12);
L.tileLayer("https://{s}.tile.openstreetmap.org/{z}/{x}/{y}.png", {
  maxZoom: 19,
  attribution: "© OpenStreetMap"
}).addTo(map);

let regionMarker = null;
let sosMarkers = [];

function setRegionCenter(center) {
  if (!center || center.lat == null || center.lng == null) return;

  if (regionMarker) map.removeLayer(regionMarker);

  regionMarker = L.marker([center.lat, center.lng]).addTo(map)
    .bindPopup(`Region Center: ${center.name || "Region"}`);

  map.setView([center.lat, center.lng], 12);
}

function addSosMarker(e) {
  const lat = Number(e.lat);
  const lng = Number(e.lng);
  if (!Number.isFinite(lat) || !Number.isFinite(lng)) return;


  const m = L.circleMarker([e.lat, e.lng], { radius: 7 }).addTo(map)
    .bindPopup(`SOS: ${e.caseId}<br/>Type: ${e.type || "?"}<br/>${formatTime(e.timeMs)}`);

  sosMarkers.push(m);
  if (sosMarkers.length > 20) {
    const old = sosMarkers.shift();
    map.removeLayer(old);
  }
}

// ---------------- UI RENDER ----------------
function renderSosFeedItem(e) {
  const div = document.createElement("div");
  div.className = "border-bottom py-2";

  div.innerHTML = `
    <div><b>${e.region}</b> — ${formatTime(e.timeMs)}</div>
    <div class="text-muted small">
      caseId: <span class="mono">${e.caseId}</span>
      | type: <b>${e.type || "?"}</b>
      | lat: ${e.lat ?? "-"} lng: ${e.lng ?? "-"}
    </div>
    <div class="small d-flex gap-2 flex-wrap">
      <button class="btn btn-sm btn-outline-secondary mt-1" data-focus="1">Focus</button>
      <button class="btn btn-sm btn-outline-success mt-1" data-progress="1">Mark IN_PROGRESS</button>
      <button class="btn btn-sm btn-outline-danger mt-1" data-resolve="1">Mark RESOLVED</button>
    </div>
  `;

  const focusBtn = div.querySelector('button[data-focus]');
  const progressBtn = div.querySelector('button[data-progress]');
  const resolveBtn = div.querySelector('button[data-resolve]');

  const caseKey = `${e.caseId}|${e.type}`;
  const stObj = caseStatusById[caseKey]; // {status,timeMs} or undefined

  // ✅ only disable if status is for THIS or LATER than this SOS time
  if (stObj && typeof stObj.timeMs === "number" && stObj.timeMs >= e.timeMs) {
    if (stObj.status === "IN_PROGRESS" || stObj.status === "RESOLVED") {
      progressBtn.disabled = true;
      progressBtn.style.pointerEvents = "none";
    }
    if (stObj.status === "RESOLVED") {
      resolveBtn.disabled = true;
      resolveBtn.style.pointerEvents = "none";
    }
  }

  focusBtn.onclick = () => {
  const lat = Number(e.lat);
  const lng = Number(e.lng);
  if (Number.isFinite(lat) && Number.isFinite(lng)) {
    map.setView([lat, lng], 14);
  } else {
    console.warn("Focus skipped: invalid lat/lng", e.lat, e.lng, e);
  }
};


  progressBtn.onclick = async () => {
    if (progressBtn.disabled) return;
    const unlock = lockBtn(progressBtn);
    try {
      caseId.value = e.caseId;
      caseStatus.value = "IN_PROGRESS";
      refreshCaseSeverityUi();
      window.__selectedType = e.type;
      await updateCase();

      // ✅ save status time as NOW (server uses createdAt seconds)
      caseStatusById[caseKey] = { status: "IN_PROGRESS", timeMs: Date.now() };
    } catch (err) {
      unlock();
      alert(err?.message || "Failed");
    }
  };

  resolveBtn.onclick = async () => {
    if (resolveBtn.disabled) return;
    const unlock = lockBtn(resolveBtn);
    try {
      const input = prompt("Final severity (1-5):", "3");
      if (input === null) { unlock(); return; }
      const sev = Number(String(input).trim());
      if (!Number.isFinite(sev) || sev < 1 || sev > 5) {
        unlock();
        return alert("Please enter a severity number from 1 to 5.");
      }

      caseId.value = e.caseId;
      caseStatus.value = "RESOLVED";
      refreshCaseSeverityUi();
      if (caseSeverity) caseSeverity.value = String(sev);

      window.__selectedType = e.type;
      await updateCase();

      caseStatusById[caseKey] = { status: "RESOLVED", timeMs: Date.now() };
    } catch (err) {
      unlock();
      alert(err?.message || "Failed");
    }
  };

  elSosFeed.prepend(div);

  while (elSosFeed.children.length > 25) {
    elSosFeed.removeChild(elSosFeed.lastChild);
  }
}

function renderAlertsList(alerts) {
  elAlertsList.innerHTML = "";
  alerts.forEach(a => {
    const div = document.createElement("div");
    div.className = "border-bottom py-2";
    div.innerHTML = `
      <div class="small text-muted">${formatTime(a.timeMs)}</div>
      <pre class="mono mb-0">${a.payload}</pre>
    `;
    elAlertsList.appendChild(div);
  });
}

function renderCaseUpdates(list) {
  elCaseUpdates.innerHTML = "";

  list.forEach(x => {
    const obj = safeParse(x.payload) || {};
    const type = obj.type || "UNKNOWN";
    const cid = obj.caseId || "-";
    const status = obj.status || "-";
    const sev = (obj.severity && Number(obj.severity) > 0) ? ` • Sev ${obj.severity}` : "";
    const note = (obj.note && obj.note.trim()) ? ` • ${obj.note}` : "";

    const badgeClass =
      status === "RESOLVED" ? "bg-danger" :
      status === "IN_PROGRESS" ? "bg-success" :
      "bg-secondary";

    const div = document.createElement("div");
    div.className = "border-bottom py-2";

    div.innerHTML = `
      <div class="d-flex justify-content-between align-items-center">
        <div>
          <div><b>${type}</b> <span class="text-muted">• ${cid}</span></div>
          <div class="text-muted small">${formatTime(x.timeMs)}${sev}${note}</div>
        </div>
        <span class="badge ${badgeClass}">${status}</span>
      </div>
    `;

    elCaseUpdates.appendChild(div);
  });
}

// ---------------- INIT STATE ----------------
async function loadInitialState() {
  const res = await fetch("/api/state");
  const data = await res.json();

  setRegionCenter(data.regionCenter);

  chart.data.labels = data.chart.labels;
  chart.data.datasets[0].data = data.chart.values;
  chart.update();

  elCount5.textContent = data.chart.countWindow ?? 0;

  if (data.latestSosTimeMs) {
    elLatestTime.textContent = formatTime(data.latestSosTimeMs);
  } else {
    elLatestTime.textContent = "-";
  }

  elCurrentAlert.textContent = data.currentAlert || "None";

  // ✅ build status map with timeMs too
  caseStatusById = {};
  (data.caseSnapshot || []).forEach(cs => {
    const key = cs.caseKey || (cs.caseId && cs.type ? `${cs.caseId}|${cs.type}` : null);
    const timeMs = (cs.createdAt ? cs.createdAt * 1000 : (cs.created_at_ms || null));
    if (key && cs?.status && typeof timeMs === "number") {
      caseStatusById[key] = { status: cs.status, timeMs };
    }
  });

  elSosFeed.innerHTML = "";
  (data.sosEvents || []).reverse().forEach(renderSosFeedItem);

  renderAlertsList(data.alerts || []);
  renderCaseUpdates(data.caseStatuses || []);
}

loadInitialState();

// ---------------- SOCKET EVENTS ----------------
socket.on("sos_update", ({ event, chart: c, status, regionCenter }) => {
  chart.data.labels = c.labels;
  chart.data.datasets[0].data = c.values;
  chart.update();

  elCount5.textContent = c.countWindow ?? 0;
  elLatestTime.textContent = formatTime(event.timeMs);
  setStatusBadge(status);

  renderSosFeedItem(event);
  if (regionCenter) setRegionCenter(regionCenter);
  addSosMarker(event);
});

socket.on("current_alert", ({ alert }) => {
  elCurrentAlert.textContent = alert || "None";
});

socket.on("alerts_update", ({ alerts }) => {
  renderAlertsList(alerts || []);
});

socket.on("case_status_update", ({ caseStatuses }) => {
  (caseStatuses || []).forEach(x => {
    const obj = safeParse(x.payload);
    if (obj?.caseId && obj?.type && obj?.status) {
      const key = obj.caseKey || `${obj.caseId}|${obj.type}`;
      const timeMs = obj.createdAt ? obj.createdAt * 1000 : Date.now();
      caseStatusById[key] = { status: obj.status, timeMs };
    }
  });

  renderCaseUpdates(caseStatuses || []);
});

// ✅ severity dropdown only when RESOLVED
function refreshCaseSeverityUi() {
  if (!caseSeverity) return;
  const st = caseStatus.value;
  caseSeverity.disabled = (st !== "RESOLVED");
}
if (caseStatus) caseStatus.addEventListener("change", refreshCaseSeverityUi);
refreshCaseSeverityUi();

// ---------------- BUTTON ACTIONS ----------------
if (btnPublishAlert) {
  btnPublishAlert.onclick = async () => {
    const msg = (alertMsg.value || "").trim();
    const unlock = lockBtn(btnPublishAlert);
    try {
      const res = await fetch("/api/publish-alert", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ message: msg })
      });
      if (!res.ok) throw new Error("Publish failed");
      alert("✅ Alert published");
    } catch (e) {
      unlock();
      alert(e.message || "Publish failed");
    }
  };
}

if (btnClearAlert) {
  btnClearAlert.onclick = async () => {
    const unlock = lockBtn(btnClearAlert);
    try {
      const res = await fetch("/api/clear-alert", { method: "POST" });
      if (!res.ok) throw new Error("Clear failed");
      alert("✅ Cleared alert");
    } catch (e) {
      unlock();
      alert(e.message || "Clear failed");
    }
  };
}

async function updateCase() {
  const cid = (caseId?.value || "").trim();
  const st = (caseStatus?.value || "").trim();
  const note = (caseNote?.value || "").trim();

  if (!cid) throw new Error("Please select or type a caseId first.");
  if (!st) throw new Error("Please choose a status.");

  const body = { caseId: cid, status: st, note };
  if (window.__selectedType) body.type = window.__selectedType;

  if (st === "RESOLVED") {
    const sev = Number((caseSeverity?.value || "").trim());
    if (!Number.isFinite(sev) || sev < 1 || sev > 5) {
      throw new Error("For RESOLVED, select final severity 1-5.");
    }
    body.severity = sev;
  }

  const res = await fetch("/api/update-case", {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(body)
  });

  if (!res.ok) {
    const err = await res.json().catch(() => ({}));
    throw new Error("Update failed: " + (err.error || "unknown"));
  }

  alert("✅ Case status updated");
}

if (btnUpdateCase) {
  btnUpdateCase.onclick = async () => {
    const unlock = lockBtn(btnUpdateCase);
    try {
      await updateCase();
      setTimeout(() => unlock(), 1200);
    } catch (e) {
      unlock();
      alert(e.message || "Update failed");
    }
  };
}
