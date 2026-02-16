console.log("RUNNING SERVER FILE:", __filename);

const express = require("express");
const http = require("http");
const { Server } = require("socket.io");
const mqtt = require("mqtt");
const Database = require("better-sqlite3");
const fs = require("fs");
const path = require("path");

const app = express();
const server = http.createServer(app);
const io = new Server(server);

app.use(express.static("public"));
app.use(express.json());

// ---------------- CONFIG ----------------
const BROKER_URL = "mqtt://broker.hivemq.com:1883";
const REGION_ID = "yangon_hlaing";

// Topics
const SOS_TOPIC = `tssh_rescue/sos/${REGION_ID}`;
const ALERT_TOPIC = `tssh_rescue/alerts/${REGION_ID}`;              // retained current alert
const ALERT_HIST_TOPIC = `tssh_rescue/alerts_history/${REGION_ID}`; // history stream

const CASE_STATUS_STREAM_TOPIC = `tssh_rescue/case_status_broadcast/${REGION_ID}`;
const CASE_STATUS_SNAPSHOT_TOPIC = `tssh_rescue/case_status_snapshot/${REGION_ID}`;

const AFFECTED_STREAM_TOPIC = `tssh_rescue/affected_places/${REGION_ID}`;
const AFFECTED_SNAPSHOT_TOPIC = `tssh_rescue/affected_places_snapshot/${REGION_ID}`;

const REGION_CENTER = { name: "Yangon - Hlaing", lat: 16.8412, lng: 96.1303 };

// Yangon offset (UTC+6:30) for bucketing boundaries
const YANGON_OFFSET_MS = (6 * 60 + 30) * 60 * 1000;

// ---------------- SQLITE ----------------
const db = new Database(path.join(__dirname, "resq.db"));

db.exec(`
CREATE TABLE IF NOT EXISTS sos_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_id TEXT,
  region TEXT,
  type TEXT,
  lat REAL,
  lng REAL,
  note TEXT,
  created_at_sec INTEGER,
  created_at_ms INTEGER
);

CREATE INDEX IF NOT EXISTS idx_sos_region_time ON sos_events(region, created_at_ms);
CREATE INDEX IF NOT EXISTS idx_sos_type_time ON sos_events(type, created_at_ms);

CREATE TABLE IF NOT EXISTS case_status_events (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  case_key TEXT,         -- caseId|type (logical key)
  case_id TEXT,
  type TEXT,
  region TEXT,
  status TEXT,
  severity INTEGER,
  note TEXT,
  lat REAL,
  lng REAL,
  created_at_sec INTEGER,
  created_at_ms INTEGER
);

CREATE INDEX IF NOT EXISTS idx_casekey_time ON case_status_events(case_key, created_at_ms);
CREATE INDEX IF NOT EXISTS idx_case_region_time ON case_status_events(region, created_at_ms);
`);

// ---------------- STATE (in-memory) ----------------
let sosEvents = [];
let alertsHistory = [];
let currentAlert = null;

let caseUpdates = [];
let caseSnapshot = [];

let affectedHistory = [];

// ---------------- PERSISTENCE ----------------
const STATE_FILE = path.join(__dirname, "state.json");
const SAVE_EVERY_MS = 10 * 1000;

function nowMs() { return Date.now(); }

// Live chart: LAST 24 HOURS, 10-min buckets
const WINDOW_MS = 24 * 60 * 60 * 1000;
const BUCKET_MS = 10 * 60 * 1000;

// Keep SOS in memory for at least 24h
const RETAIN_MS = 24 * 60 * 60 * 1000;

function pushLimited(arr, item, limit) {
  arr.unshift(item);
  if (arr.length > limit) arr.length = limit;
}

function cleanupOldSos() {
  const cutoff = nowMs() - RETAIN_MS;
  sosEvents = sosEvents.filter(e => e.timeMs >= cutoff).slice(0, 20000);
}

function loadStateFromDisk() {
  try {
    if (!fs.existsSync(STATE_FILE)) return;
    const raw = fs.readFileSync(STATE_FILE, "utf8");
    const s = JSON.parse(raw);

    sosEvents = Array.isArray(s.sosEvents) ? s.sosEvents : [];
    alertsHistory = Array.isArray(s.alertsHistory) ? s.alertsHistory : [];
    currentAlert =
      (typeof s.currentAlert === "string" && s.currentAlert.trim().length)
        ? s.currentAlert
        : null;

    caseUpdates = Array.isArray(s.caseUpdates) ? s.caseUpdates : [];
    caseSnapshot = Array.isArray(s.caseSnapshot) ? s.caseSnapshot : [];

    affectedHistory = Array.isArray(s.affectedHistory) ? s.affectedHistory : [];

    cleanupOldSos();
    console.log("💾 Loaded state from", STATE_FILE);
  } catch (e) {
    console.log("⚠️ Failed to load state.json:", e.message);
  }
}

function saveStateToDisk() {
  try {
    const s = {
      savedAt: Date.now(),
      sosEvents,
      alertsHistory,
      currentAlert,
      caseUpdates,
      caseSnapshot,
      affectedHistory
    };
    fs.writeFileSync(STATE_FILE, JSON.stringify(s), "utf8");
  } catch (e) {
    console.log("⚠️ Failed to save state.json:", e.message);
  }
}

loadStateFromDisk();

setInterval(saveStateToDisk, SAVE_EVERY_MS);
process.on("SIGINT", () => { saveStateToDisk(); process.exit(0); });
process.on("SIGTERM", () => { saveStateToDisk(); process.exit(0); });
process.on("uncaughtException", (err) => {
  console.log("❌ UncaughtException:", err);
  saveStateToDisk();
  process.exit(1);
});

// ---------------- DEDUPE ----------------
// If you want every SOS row to count as a new alert, do NOT dedupe by caseId|type only.
// Keep it, but include createdAtSec to not kill repeated events.
const DEDUPE_TTL_MS = 10 * 60 * 1000;
const dedupeMap = new Map();

function isDuplicate(key) {
  const now = Date.now();

  if (dedupeMap.size > 3000) {
    for (const [k, exp] of dedupeMap) {
      if (exp <= now) dedupeMap.delete(k);
    }
  }

  const exp = dedupeMap.get(key);
  if (exp && exp > now) return true;

  dedupeMap.set(key, now + DEDUPE_TTL_MS);
  return false;
}

function safeJsonParse(s) {
  try { return JSON.parse(s); } catch { return null; }
}

function publishAffectedSnapshot(mqttClient) {
  const latest = affectedHistory.slice(0, 300);
  mqttClient.publish(AFFECTED_SNAPSHOT_TOPIC, JSON.stringify(latest), { retain: true, qos: 1 });
}

function publishCaseSnapshot(mqttClient) {
  const latest = caseSnapshot.slice(0, 300);
  mqttClient.publish(CASE_STATUS_SNAPSHOT_TOPIC, JSON.stringify(latest), { retain: true, qos: 1 });
}

function floorToBucket(ms, bucketMs) {
  return Math.floor(ms / bucketMs) * bucketMs;
}

// Live chart: last 24 hours only
function buildChartSeriesLast24h() {
  const now = Date.now();
  const end = floorToBucket(now, BUCKET_MS) + BUCKET_MS;
  const start = end - WINDOW_MS;

  const bucketCount = Math.ceil((end - start) / BUCKET_MS);
  const labels = new Array(bucketCount);
  const values = new Array(bucketCount).fill(0);

  for (let i = 0; i < bucketCount; i++) {
    const t = start + i * BUCKET_MS;
    labels[i] = new Intl.DateTimeFormat("en-GB", {
      timeZone: "Asia/Yangon",
      hour: "2-digit",
      minute: "2-digit"
    }).format(new Date(t));
  }

  for (const e of sosEvents) {
    if (e.timeMs < start || e.timeMs >= end) continue;
    const idx = Math.floor((e.timeMs - start) / BUCKET_MS);
    if (idx >= 0 && idx < bucketCount) values[idx]++;
  }

  const countWindow = values.reduce((a, b) => a + b, 0);
  return { labels, values, countWindow };
}

// ---------------- MQTT ----------------
const mqttClient = mqtt.connect(BROKER_URL, {
  clientId: "admin-hlaing-" + Date.now(),
  clean: true
});

mqttClient.on("connect", () => {
  console.log("✅ MQTT connected:", BROKER_URL);

  mqttClient.subscribe(
    [SOS_TOPIC, ALERT_TOPIC, ALERT_HIST_TOPIC, CASE_STATUS_STREAM_TOPIC],
    (err) => {
      if (err) console.log("❌ Subscribe error:", err);
      else console.log("📡 Subscribed to region topics.");
    }
  );

  publishAffectedSnapshot(mqttClient);
  publishCaseSnapshot(mqttClient);
});

mqttClient.on("error", (err) => {
  console.log("❌ MQTT error:", err.message);
});

mqttClient.on("message", (topic, payloadBuf) => {
  const msg = payloadBuf.toString();

  // ---------------- SOS incoming ----------------
  if (topic === SOS_TOPIC) {
    const obj = safeJsonParse(msg);
    if (!obj) return;

    const createdAtSec = Number(obj.createdAt) || Math.floor(Date.now() / 1000);

    const event = {
      caseId: obj.caseId || "UNK00",
      region: REGION_ID,
      lat: (typeof obj.lat === "number") ? obj.lat : null,
      lng: (typeof obj.lng === "number") ? obj.lng : null,
      type: obj.type || "UNKNOWN",
      note: obj.note || "",
      timeMs: createdAtSec * 1000
    };

    // ✅ include time to allow multiple SOS for same caseId|type
    const dedupeKey = `${event.caseId}|${event.type}|${createdAtSec}`;
    if (isDuplicate(dedupeKey)) return;

    db.prepare(`
      INSERT INTO sos_events (case_id, region, type, lat, lng, note, created_at_sec, created_at_ms)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?)
    `).run(
      event.caseId,
      event.region,
      event.type,
      event.lat,
      event.lng,
      event.note,
      createdAtSec,
      event.timeMs
    );

    pushLimited(sosEvents, event, 20000);
    cleanupOldSos();
    saveStateToDisk();

    const chart = buildChartSeriesLast24h();

    const status =
      chart.countWindow >= 10 ? "CRITICAL" :
      chart.countWindow >= 5 ? "WARNING" : "NORMAL";

    io.emit("sos_update", {
      event,
      chart,
      status,
      regionCenter: REGION_CENTER
    });
    return;
  }

  // ---------------- Retained current alert ----------------
  if (topic === ALERT_TOPIC) {
    currentAlert = msg && msg.trim().length ? msg : null;
    io.emit("current_alert", { alert: currentAlert });
    return;
  }

  // ---------------- Alert history stream ----------------
  if (topic === ALERT_HIST_TOPIC) {
    pushLimited(alertsHistory, { timeMs: nowMs(), payload: msg }, 50);
    saveStateToDisk();
    io.emit("alerts_update", { alerts: alertsHistory });
    return;
  }

  // ---------------- Case status stream ----------------
  if (topic === CASE_STATUS_STREAM_TOPIC) {
    pushLimited(caseUpdates, { timeMs: nowMs(), payload: msg }, 80);
    saveStateToDisk();
    io.emit("case_status_update", { caseStatuses: caseUpdates });
    return;
  }
});

// ---------------- HTTP APIs ----------------

app.post("/api/publish-alert", (req, res) => {
  const message = (req.body?.message || "").trim() || `⚠ Alert in ${REGION_ID}`;
  const sev = (req.body?.severity || "HIGH").trim();

  const alertObj = {
    id: "a-" + Date.now(),
    region: REGION_ID,
    regionName: REGION_CENTER.name,
    severity: sev,
    message,
    createdAt: Math.floor(Date.now() / 1000)
  };

  const payload = JSON.stringify(alertObj);

  mqttClient.publish(ALERT_TOPIC, payload, { retain: true, qos: 1 });
  mqttClient.publish(ALERT_HIST_TOPIC, payload, { retain: false, qos: 1 });

  res.json({ ok: true, payload });
});

app.post("/api/clear-alert", (_req, res) => {
  mqttClient.publish(ALERT_TOPIC, "", { retain: true, qos: 1 });
  currentAlert = null;
  saveStateToDisk();
  res.json({ ok: true });
});

// update case status
app.post("/api/update-case", (req, res) => {
  const caseId = (req.body?.caseId || "").trim();
  const status = (req.body?.status || "").trim();
  const reqType = (req.body?.type || "").trim();
  const note = (req.body?.note || "").trim();
  const finalSeverity = Number(req.body?.severity);

  if (!caseId || !status) {
    return res.status(400).json({ ok: false, error: "caseId and status are required" });
  }

  if (status === "RESOLVED" && (!Number.isFinite(finalSeverity) || finalSeverity < 1 || finalSeverity > 5)) {
    return res.status(400).json({ ok: false, error: "severity (1-5) is required when RESOLVED" });
  }

  // Find SOS (lat/lng/type) best effort
  const sos = sosEvents.find(x => x.caseId === caseId && (!reqType || x.type === reqType)) || null;
  const lat = (typeof sos?.lat === "number") ? sos.lat : REGION_CENTER.lat;
  const lng = (typeof sos?.lng === "number") ? sos.lng : REGION_CENTER.lng;
  const type = reqType || sos?.type || "UNKNOWN";

  const caseKey = `${caseId}|${type}`;

  const obj = {
    id: "cs-" + Date.now(),
    region: REGION_ID,
    caseId,
    caseKey,
    status,
    note,
    type,
    lat,
    lng,
    severity: status === "RESOLVED" ? finalSeverity : 0,
    createdAt: Math.floor(Date.now() / 1000)
  };

  db.prepare(`
    INSERT INTO case_status_events (case_key, case_id, type, region, status, severity, note, lat, lng, created_at_sec, created_at_ms)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
  `).run(
    caseKey,
    obj.caseId,
    obj.type,
    obj.region,
    obj.status,
    obj.severity || 0,
    obj.note || "",
    obj.lat,
    obj.lng,
    obj.createdAt,
    obj.createdAt * 1000
  );

  const payload = JSON.stringify(obj);

  mqttClient.publish(CASE_STATUS_STREAM_TOPIC, payload, { retain: false, qos: 1 });

  // retained snapshot: keep latest per caseKey
  caseSnapshot = caseSnapshot.filter(x => x.caseKey !== caseKey);
  caseSnapshot.unshift(obj);
  caseSnapshot = caseSnapshot.slice(0, 300);
  publishCaseSnapshot(mqttClient);

  // broadcast alert + affected places
  if (status === "IN_PROGRESS") {
    const alertObj = {
      id: "a-" + Date.now(),
      region: REGION_ID,
      severity: "ACTIVE",
      message: `⚠ ${type} incident reported. Please take necessary precautions and follow official safety guidelines. Stay tuned for further updates.`,
      caseId,
      lat,
      lng,
      createdAt: Math.floor(Date.now() / 1000)
    };

    const ap = JSON.stringify(alertObj);
    mqttClient.publish(ALERT_TOPIC, ap, { retain: true, qos: 1 });
    mqttClient.publish(ALERT_HIST_TOPIC, ap, { retain: false, qos: 1 });

    currentAlert = ap;

    const affected = {
      id: "p-" + Date.now(),
      region: REGION_ID,
      caseId,
      title: `${type} incident`,
      type,
      severity: 0,
      status: "IN_PROGRESS",
      lat,
      lng,
      createdAt: Math.floor(Date.now() / 1000)
    };

    affectedHistory.unshift(affected);
    affectedHistory = affectedHistory.slice(0, 500);
    mqttClient.publish(AFFECTED_STREAM_TOPIC, JSON.stringify(affected), { retain: false, qos: 1 });
    publishAffectedSnapshot(mqttClient);
  }

  if (status === "RESOLVED") {
    const affected = {
      id: "p-" + Date.now(),
      region: REGION_ID,
      caseId,
      title: `${type} resolved`,
      type,
      severity: finalSeverity,
      status: "RESOLVED",
      lat,
      lng,
      createdAt: Math.floor(Date.now() / 1000)
    };

    affectedHistory.unshift(affected);
    affectedHistory = affectedHistory.slice(0, 500);
    mqttClient.publish(AFFECTED_STREAM_TOPIC, JSON.stringify(affected), { retain: false, qos: 1 });
    publishAffectedSnapshot(mqttClient);

    // ✅ IMPORTANT: auto-clear retained alert so Android can show "No alert"
    mqttClient.publish(ALERT_TOPIC, "", { retain: true, qos: 1 });
    currentAlert = null;
  }

  saveStateToDisk();
  res.json({ ok: true, payload });
});

// Initial state for dashboard
app.get("/api/state", (_req, res) => {
  cleanupOldSos();
  const latest = sosEvents.length ? sosEvents[0].timeMs : null;

  res.json({
    region: REGION_ID,
    regionCenter: REGION_CENTER,
    chart: buildChartSeriesLast24h(),
    latestSosTimeMs: latest,
    currentAlert,
    alerts: alertsHistory,
    caseStatuses: caseUpdates,
    caseSnapshot: caseSnapshot.slice(0, 300),
    sosEvents: sosEvents.slice(0, 30),
    affectedSnapshotCount: Math.min(affectedHistory.length, 300),
    caseSnapshotCount: Math.min(caseSnapshot.length, 300)
  });
});

// ---------------- ANALYTICS APIs ----------------

// Alerts over time (bucketed) with Yangon bucket boundaries
app.get("/api/analytics/alerts-per-hour", (req, res) => {
  const days = Math.max(1, Number(req.query.days || 1));
  const now = Date.now();
  const start = now - days * 24 * 60 * 60 * 1000;

  // 1 day => 10-min, 2 days => 1h, 7/30 => daily
  const bucketMs =
    (days === 1) ? (10 * 60 * 1000) :
    (days <= 2) ? (60 * 60 * 1000) :
    (24 * 60 * 60 * 1000);

  const rows = db.prepare(`
    SELECT
      (CAST((created_at_ms + ?) / ? AS INTEGER) * ? - ?) AS bucket_ms,
      COUNT(*) AS count
    FROM sos_events
    WHERE region = ? AND created_at_ms BETWEEN ? AND ?
    GROUP BY bucket_ms
    ORDER BY bucket_ms ASC
  `).all(YANGON_OFFSET_MS, bucketMs, bucketMs, YANGON_OFFSET_MS, REGION_ID, start, now);

  res.json({ ok: true, days, bucketMs, rows });
});

// Type breakdown
app.get("/api/analytics/type-breakdown", (req, res) => {
  const days = Math.max(1, Number(req.query.days || 7));
  const now = Date.now();
  const start = now - days * 24 * 60 * 60 * 1000;

  const rows = db.prepare(`
    SELECT type, COUNT(*) as count
    FROM sos_events
    WHERE region = ? AND created_at_ms BETWEEN ? AND ?
    GROUP BY type
    ORDER BY count DESC
  `).all(REGION_ID, start, now);

  res.json({ ok: true, days, rows });
});

// KPIs (✅ make "Resolved Cases" count RESOLVED EVENTS in range)
app.get("/api/analytics/kpis", (req, res) => {
  const days = Math.max(1, Number(req.query.days || 7));
  const now = Date.now();
  const start = now - days * 24 * 60 * 60 * 1000;

  const totalAlerts = db.prepare(`
    SELECT COUNT(*) AS c
    FROM sos_events
    WHERE region = ? AND created_at_ms BETWEEN ? AND ?
  `).get(REGION_ID, start, now)?.c || 0;

  // ✅ Resolved alerts (per SOS row):
  // count SOS rows that have any RESOLVED for same case_id+type at/after SOS time
  const resolvedCases = db.prepare(`
    SELECT COUNT(*) AS c
    FROM sos_events s
    WHERE s.region = ?
      AND s.created_at_ms BETWEEN ? AND ?
      AND EXISTS (
        SELECT 1
        FROM case_status_events c
        WHERE c.region = s.region
          AND c.case_id = s.case_id
          AND c.type = s.type
          AND c.status = 'RESOLVED'
          AND c.created_at_ms >= s.created_at_ms
      )
  `).get(REGION_ID, start, now)?.c || 0;

  // ✅ Active alerts (per SOS row):
  // SOS row is "active" if it has an IN_PROGRESS after it
  // BUT no RESOLVED after it (so it is still not resolved)
  const activeCases = db.prepare(`
    SELECT COUNT(*) AS c
    FROM sos_events s
    WHERE s.region = ?
      AND s.created_at_ms BETWEEN ? AND ?
      AND EXISTS (
        SELECT 1
        FROM case_status_events c
        WHERE c.region = s.region
          AND c.case_id = s.case_id
          AND c.type = s.type
          AND c.status = 'IN_PROGRESS'
          AND c.created_at_ms >= s.created_at_ms
      )
      AND NOT EXISTS (
        SELECT 1
        FROM case_status_events c
        WHERE c.region = s.region
          AND c.case_id = s.case_id
          AND c.type = s.type
          AND c.status = 'RESOLVED'
          AND c.created_at_ms >= s.created_at_ms
      )
  `).get(REGION_ID, start, now)?.c || 0;

  // ✅ Avg response time per SOS row: SOS -> first IN_PROGRESS after it
  const respRows = db.prepare(`
    SELECT
      s.created_at_ms AS sosMs,
      (
        SELECT MIN(c.created_at_ms)
        FROM case_status_events c
        WHERE c.region = s.region
          AND c.case_id = s.case_id
          AND c.type = s.type
          AND c.status = 'IN_PROGRESS'
          AND c.created_at_ms >= s.created_at_ms
      ) AS inProgressMs
    FROM sos_events s
    WHERE s.region = ?
      AND s.created_at_ms BETWEEN ? AND ?
  `).all(REGION_ID, start, now);

  const times = respRows
    .filter(r => r.inProgressMs && r.inProgressMs >= r.sosMs)
    .map(r => (r.inProgressMs - r.sosMs) / 60000);

  const avgResp = times.length ? times.reduce((a, b) => a + b, 0) / times.length : 0;

  res.json({
    ok: true,
    days,
    totalAlerts,
    activeCases,
    resolvedCases,
    avgResponseMinutes: avgResp,
    responseSample: times.length
  });
});

// Response SLA (per SOS event)
app.get("/api/analytics/response-sla", (req, res) => {
  const days = Math.max(1, Number(req.query.days || 7));
  const now = Date.now();
  const start = now - days * 24 * 60 * 60 * 1000;

  const rows = db.prepare(`
    SELECT
      s.created_at_ms AS sosMs,
      (
        SELECT MIN(c.created_at_ms)
        FROM case_status_events c
        WHERE c.region = s.region
          AND c.case_id = s.case_id
          AND c.type = s.type
          AND c.status = 'IN_PROGRESS'
          AND c.created_at_ms >= s.created_at_ms
      ) AS inProgressMs
    FROM sos_events s
    WHERE s.region = ?
      AND s.created_at_ms BETWEEN ? AND ?
  `).all(REGION_ID, start, now);

  const times = rows
    .filter(r => r.inProgressMs && r.inProgressMs >= r.sosMs)
    .map(r => (r.inProgressMs - r.sosMs) / 60000)
    .sort((a, b) => a - b);

  function percentile(sorted, p) {
    if (!sorted.length) return 0;
    const idx = (sorted.length - 1) * p;
    const lo = Math.floor(idx);
    const hi = Math.ceil(idx);
    if (lo === hi) return sorted[lo];
    const w = idx - lo;
    return sorted[lo] * (1 - w) + sorted[hi] * w;
  }

  const sampleSize = times.length;
  const median = percentile(times, 0.5);
  const p90 = percentile(times, 0.9);
  const within10 = sampleSize ? (times.filter(x => x <= 10).length / sampleSize) * 100 : 0;

  res.json({
    ok: true,
    days,
    medianMinutes: median,
    p90Minutes: p90,
    within10Percent: within10,
    sampleSize
  });
});

// ✅ Resolved severity distribution = ALL RESOLVED EVENTS in range (not latest per case)
app.get("/api/analytics/resolved-severity-pie", (req, res) => {
  const days = Math.max(1, Number(req.query.days || 7));
  const now = Date.now();
  const start = now - days * 24 * 60 * 60 * 1000;

  // For each SOS row, find the FIRST RESOLVED after it (same case_id+type)
  // and count its severity.
  const rows = db.prepare(`
    SELECT severity, COUNT(*) AS count
    FROM (
      SELECT
        (
          SELECT c.severity
          FROM case_status_events c
          WHERE c.region = s.region
            AND c.case_id = s.case_id
            AND c.type = s.type
            AND c.status = 'RESOLVED'
            AND c.created_at_ms >= s.created_at_ms
          ORDER BY c.created_at_ms ASC
          LIMIT 1
        ) AS severity
      FROM sos_events s
      WHERE s.region = ?
        AND s.created_at_ms BETWEEN ? AND ?
    ) x
    WHERE severity IS NOT NULL AND severity BETWEEN 1 AND 5
    GROUP BY severity
    ORDER BY severity ASC
  `).all(REGION_ID, start, now);

  res.json({ ok: true, days, rows });
});

// ✅ Recent cases = recent STATUS EVENTS (not latest per case_key)
app.get("/api/analytics/recent-cases", (req, res) => {
  const limit = Math.max(1, Math.min(200, Number(req.query.limit || 30)));

  const rows = db.prepare(`
    SELECT
      case_id as case_id,
      type as type,
      status as status,
      severity as severity,
      lat as lat,
      lng as lng,
      created_at_ms as created_at_ms
    FROM case_status_events
    WHERE region = ?
    ORDER BY created_at_ms DESC
    LIMIT ?
  `).all(REGION_ID, limit);

  res.json({ ok: true, rows });
});

server.listen(3000, () => {
  console.log("🌐 Admin dashboard running: http://localhost:3000");
});
