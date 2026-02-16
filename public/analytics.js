async function fetchJson(url) {
  const res = await fetch(url);
  if (!res.ok) throw new Error("Failed: " + url);
  return res.json();
}

function fmtYangon(ms) {
  return new Intl.DateTimeFormat("en-GB", {
    timeZone: "Asia/Yangon",
    year: "2-digit",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit"
  }).format(new Date(ms));
}

// Alerts Over Time labels
function fmtYangonTrendLabel(ms, mode) {
  const opt = (mode === "time")
    ? { timeZone: "Asia/Yangon", day: "2-digit", month: "2-digit", hour: "2-digit", minute: "2-digit" }
    : { timeZone: "Asia/Yangon", day: "2-digit", month: "2-digit", year: "numeric" };

  return new Intl.DateTimeFormat("en-GB", opt).format(new Date(ms));
}

function setText(id, value) {
  const el = document.getElementById(id);
  if (el) el.textContent = value;
}

const rangeDays = document.getElementById("rangeDays");

/* ---------------- Charts ---------------- */

const chartTrend = new Chart(document.getElementById("chartTrend"), {
  type: "bar",
  data: { labels: [], datasets: [{ label: "Alerts", data: [] }] },
  options: {
    responsive: true,
    maintainAspectRatio: false,
    animation: false,
    scales: {
      y: { beginAtZero: true },
      x: {
        ticks: {
          maxRotation: 55,
          minRotation: 30,
          autoSkip: true,
          maxTicksLimit: 12
        }
      }
    }
  }
});

const chartTypes = new Chart(document.getElementById("chartTypes"), {
  type: "bar",
  data: { labels: [], datasets: [{ label: "Count", data: [] }] },
  options: {
    responsive: true,
    maintainAspectRatio: false,
    animation: false,
    scales: { y: { beginAtZero: true } }
  }
});

const pieCanvas = document.getElementById("chartResolvedPie");
const chartResolvedPie = pieCanvas
  ? new Chart(pieCanvas, {
      type: "pie",
      data: {
        labels: ["Sev 1","Sev 2","Sev 3","Sev 4","Sev 5"],
        datasets: [{ data: [0,0,0,0,0] }]
      },
      options: {
        responsive: true,
        maintainAspectRatio: false,
        animation: false,
        plugins: { legend: { position: "bottom" } }
      }
    })
  : null;

/* ---------------- Main loader ---------------- */

async function loadAll() {
  const days = Math.max(1, Number(rangeDays?.value || 7));

  // KPIs
  const k = await fetchJson(`/api/analytics/kpis?days=${days}`);
  setText("kpiTotal", k.totalAlerts ?? 0);
  setText("kpiDays1", `range: last ${k.days} day(s)`);
  setText("kpiActive", k.activeCases ?? 0);
  setText("kpiResolved", k.resolvedCases ?? 0);

  if (document.getElementById("kpiResp")) setText("kpiResp", (k.avgResponseMinutes || 0).toFixed(1));
  if (document.getElementById("kpiRespSample")) setText("kpiRespSample", `sample: ${k.responseSample ?? 0}`);

  // Alerts Over Time
  const a = await fetchJson(`/api/analytics/alerts-per-hour?days=${days}`);
  const rows = a.rows || [];

  const labelMode = (days === 1) ? "time" : "date";
  chartTrend.data.labels = rows.map(r => fmtYangonTrendLabel(r.bucket_ms, labelMode));
  chartTrend.data.datasets[0].data = rows.map(r => r.count);
  chartTrend.update();

  // Types
  const t = await fetchJson(`/api/analytics/type-breakdown?days=${days}`);
  chartTypes.data.labels = (t.rows || []).map(r => r.type);
  chartTypes.data.datasets[0].data = (t.rows || []).map(r => r.count);
  chartTypes.update();

  // Response SLA (safe)
  try {
    const sla = await fetchJson(`/api/analytics/response-sla?days=${days}`);
    setText("slaMedian", (sla.medianMinutes ?? 0).toFixed(1));
    setText("slaP90", (sla.p90Minutes ?? 0).toFixed(1));
    setText("slaWithin10", (sla.within10Percent ?? 0).toFixed(1));
    setText("slaSample", sla.sampleSize ?? 0);
  } catch (e) {
    console.warn("SLA fetch failed:", e.message);
    setText("slaMedian", "-");
    setText("slaP90", "-");
    setText("slaWithin10", "-");
    setText("slaSample", "-");
  }

  // Pie
  if (chartResolvedPie) {
    const rp = await fetchJson(`/api/analytics/resolved-severity-pie?days=${days}`);
    const d = [0,0,0,0,0];
    (rp.rows || []).forEach(r => {
      const idx = Number(r.severity) - 1;
      if (idx >= 0 && idx < 5) d[idx] = r.count;
    });
    chartResolvedPie.data.datasets[0].data = d;
    chartResolvedPie.update();
  }

  // Recent table
  const rc = await fetchJson("/api/analytics/recent-cases?limit=15");
  const tbody = document.getElementById("recentTable");
  if (tbody) {
    tbody.innerHTML = "";
    (rc.rows || []).forEach(row => {
      const tr = document.createElement("tr");
      tr.innerHTML = `
        <td class="text-muted">${fmtYangon(row.created_at_ms)}</td>
        <td><span class="small">${row.case_id}</span></td>
        <td><b>${row.type}</b></td>
        <td>${row.status}</td>
        <td>${row.status === "RESOLVED" ? (row.severity || "-") : "-"}</td>
        <td class="text-muted small">${(row.lat ?? "-")}, ${(row.lng ?? "-")}</td>
      `;
      tbody.appendChild(tr);
    });
  }
}

/* ---------------- Events + Auto refresh ---------------- */

if (rangeDays) {
  rangeDays.addEventListener("change", () => {
    loadAll().catch(e => alert(e.message || "Failed"));
  });
}

loadAll().catch(e => {
  console.error(e);
  alert(e.message || "Failed to load analytics");
});

let __analyticsTimer = null;
(function startAutoRefresh() {
  if (__analyticsTimer) clearInterval(__analyticsTimer);
  __analyticsTimer = setInterval(() => {
    loadAll().catch(err => console.warn("Auto refresh failed:", err));
  }, 15000);
})();
