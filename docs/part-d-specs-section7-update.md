# Part D – Corrected Spec §7 (UI / Dashboard Design)

> **Note:** This file holds replacement text for §7 of the team's Google Doc spec.
> The Google Doc is **not** updated automatically — copy the section below
> (from "7. UI / Dashboard Design" to the end of the change log) into the
> Google Doc by hand, replacing the old Vaadin text.
>
> Everything below was checked against `dashboard/Dockerfile`,
> `dashboard/flows.json`, `dashboard/settings.js`, `dashboard/flows_cred.json`,
> `config/acl.conf`, `docker-compose.yml` and the git history on 2026-11-28.

---

## 7. UI / Dashboard Design

### 7.1 Technology

| Item | Value |
|---|---|
| Runtime | Node-RED, Docker base image `nodered/node-red:3.1` |
| UI package | `node-red-dashboard` (installed with `npm install node-red-dashboard` in `dashboard/Dockerfile`; version is not pinned, so the latest release at build time is used) |
| Charts | Chart.js (bundled with `node-red-dashboard`), drawn inside one `ui_template` node |
| Gauge | Custom HTML5 canvas drawing in the same template |
| Container | `nodered` service in `docker-compose.yml`, container `mhd-dashboard`, port `1880` |
| Config files | `flows.json`, `flows_cred.json`, `settings.js`, mounted read-only into `/data` |
| URL | `http://localhost:1880/ui` (dashboard), `http://localhost:1880` (flow editor) |

### 7.2 Why Node-RED instead of Vaadin

The first spec planned a Vaadin (Java) web UI. We built the dashboard in Node-RED instead because:

1. **Easier MQTT integration.** Node-RED has a built-in `mqtt in` node. The dashboard subscribes to the broker directly; we did not need to write MQTT client code, threading, or push logic in Java.
2. **No extra Java UI server.** Vaadin would have been another Spring/Java web application to build, run, and secure. Node-RED runs as one small container next to Mosquitto.
3. **Team time.** The time went to the core pipeline (simulator, detection, alerts, event store, broker security). Node-RED let us get a working live dashboard much faster.

Trade-off: the dashboard logic is JavaScript inside `flows.json`, not Java, so it is not covered by the Maven/JUnit tests. The Java side of Part D (`DashboardDataProvider`) only turns event-store data into JSON; it is tested but the live Node-RED flow does not call it.

### 7.3 Layout and widgets

The dashboard has **one tab, "Live Monitor"**, with one group. All panels are drawn by a single `ui_template` node named "Dashboard". (In the Node-RED editor the flow tab is called "Machine Overheating Detection".)

| # | Panel | What it shows |
|---|---|---|
| 1 | **Process Temp** gauge | Half-circle gauge, 0–150 °C, with a "LIVE" badge. Tick marks at 80 °C (warning) and 95 °C (critical). Needle = latest process / stator-winding temperature. |
| 2 | **Display** toggles | 9 clickable chips: Air Temp, Process Temp, RPM, Torque, +1s, +5s, +10s, +30s, +60s. Each chip hides or shows one line in the two trend charts below. |
| 3 | **Sensor Trends** chart (trend chart 1) | Line chart of 4 metrics: Air Temp, Process Temp, RPM, Torque. Values are normalized to 0–100 % (max 150 °C, 150 °C, 6500 RPM, 80 Nm) so they fit one axis; hovering shows the real values with units. 60 s window = 12 points, each point is a 5 s average. |
| 4 | **Temperature Forecast** chart (trend chart 2) | Measured process temperature (solid red line) plus 5 dashed forecast lines for +1 s, +5 s, +10 s, +30 s and +60 s ahead (GBDT model). Y axis in °C. Same 60 s / 5 s averaging as Sensor Trends. |
| 5 | **Anomaly Score** chart | Line chart of the anomaly score, 0–1, last 60 points. Point colour: purple normally, orange above 0.5, red above 0.65. |
| 6 | **Alert History** | List of alerts, newest first, up to 50. Each row shows severity (CRITICAL / WARNING / INFO), time, machine ID, and reason(s). "NORMAL" is shown as INFO. Shows "Waiting for data..." when empty. |
| – | **Toast pop-ups** | WARNING and CRITICAL alerts also pop up in the corner for about 4 s (at most 4 on screen). |

Panels 3 and 4 used to be one "Sensor Trends" chart; they were split into two charts on 2026-11-23 so the forecast lines (in °C) do not share an axis with the normalized sensor lines.

### 7.4 Data flow

```
simulator ──sensors/<machineId>/telemetry──▶ Mosquitto ──▶ Node-RED "Telemetry"  (sensors/+/telemetry)
detection ──alerts/...─────────────────────▶ Mosquitto ──▶ Node-RED "Alerts"     (alerts/#)
forecaster ─forecasts/<machineId>──────────▶ Mosquitto ──▶ Node-RED "Forecasts"  (forecasts/+)
                                                              │
                                                              ▼
                                                   ui_template "Dashboard"
```

- Three `mqtt in` nodes, all QoS 1, payload parsed as JSON, all wired to the template:
  - `sensors/+/telemetry` → gauge + Sensor Trends + measured line of Temperature Forecast
  - `alerts/#` → Anomaly Score, Alert History, toasts; the `forecasts` object inside an alert (keys `"1"`, `"5"`, `"10"`, `"30"`, `"60"`, each with `temperatureC`) feeds the dashed forecast lines
  - `forecasts/+` → subscribed (see open issue 2 in 7.6)
- The template decides the message type by its fields: telemetry has `airTemperature` / `processTemperature` (or `ambient` / `statorWinding` / `motorSpeed` / `torque` from the motor dataset); alerts have `anomalyScore` or `modelScore`.
- Broker connection: host `mosquitto`, port `1883` (inside the Docker network), no TLS.
- Data is kept only in browser memory. History is not reloaded after a page refresh; long-term data lives in the Part D event store (SQLite).

### 7.5 Security

- **MQTT login:** the dashboard connects as user `dashboard`. Anonymous access is off on the broker (`allow_anonymous false`).
- **ACL (read-only):** `config/acl.conf` gives `dashboard` only:
  ```
  user dashboard
  topic read sensors/#
  topic read alerts/#
  topic read forecasts/#
  ```
  It has no `write` rules, so the dashboard cannot publish fake telemetry or alerts. This is checked by `BrokerAclValidatorTest`.
- **Credentials file:** the MQTT username/password are in `dashboard/flows_cred.json`. `settings.js` sets `credentialSecret: false`, so this file is plain text (a default demo password, committed to the repo).
- **Dashboard / editor login:** `settings.js` has **no `adminAuth`** (and no `httpNodeAuth`). Anyone who can reach port 1880 can open the dashboard and the flow editor. This is acceptable for a local course demo only.
- **Transport:** the dashboard uses plain MQTT on 1883 inside the Docker network. An optional TLS listener (8883) exists via `docker-compose.tls.yml`, but the dashboard does not use it.
- These gaps are listed in `docs/part-d-threat-model.md` (NIST SP 800-82 mapping).

### 7.6 Known limitations / open issues

1. **Demo data generators are off by default.** `flows.json` has two inject + function pairs ("Sim telemetry 2Hz" → "Gen telemetry", "Sim alert 5s" → "Gen alert") that create random data for `motor-01` / `motor-02` and feed the template directly. The two inject nodes are disabled (`"d": true`), so the dashboard shows only real MQTT data. They can be re-enabled for a demo without the broker (see the README); when enabled, their data is mixed with real MQTT data.
2. **`forecasts/+` messages are not drawn yet.** The template only reads forecasts that come inside an alert message (`forecasts` field). A message on `forecasts/+` that has no `anomalyScore` / `modelScore` is ignored. Also, no service in the repo currently publishes to `forecasts/+`, and the current detection service does not add a `forecasts` field — so right now the forecast lines appear only when the (disabled by default) demo alert generator is turned on.
3. No `adminAuth`, no TLS, plain-text demo credentials (see 7.5).
4. The `node-red-dashboard` version is not pinned in the Dockerfile.
5. The template loads the Inter font from Google Fonts, so the look depends on internet access (it falls back to system fonts offline).

### 7.7 Change log

| Date | Change |
|---|---|
| 2026-11-02 | Dashboard built with **Node-RED + node-red-dashboard instead of Vaadin** (commit `5d6bb5b`, "Add Part D: broker security, event store, and dashboard"). No Vaadin code was ever committed. |
| 2026-11-05 | Dashboard MQTT broker config and alert fields fixed (commit `17393c5`); MQTT auth fixed with `flows_cred.json` and `credentialSecret: false` (commit `8703fe1`). |
| 2026-11-23 | Forecast visualization added and ACL extended with `forecasts/#` (commit `177f9b1`); Sensor Trends split into two charts (commit `fd67ca2`). |
| 2026-11-28 | Spec §7 text rewritten to match the Node-RED implementation (this document). |
