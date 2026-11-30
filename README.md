# Machine Overheating Detection

A real-time thermal anomaly detection system for industrial machines. The system streams simulated sensor data (temperature, rotational speed, torque, tool wear) through an MQTT broker to a detection service that applies rule-based thresholds and machine-learning anomaly scoring, raises severity-graded alerts, and persists events for review. Designed for maintenance technicians and reliability engineers who need continuous monitoring rather than manual spot-checks. Security controls follow NIST SP 800-82 Rev. 3.

**[Project Specs & Task Assignments (Google Docs)](https://docs.google.com/document/d/1hcGYfW0bl1EBTFzPu4H_aEc1DeIBGTN7JPLeuaUcVMo/edit?usp=sharing)**

## Team

| Member | GitHub Username | Role                                                   |
|---|---|--------------------------------------------------------|
| Juntao Li | @Juntao-Li | Dataset survey and data pipeline                       |
| Mitchell Jindra | @mitchjindra413 | MQTT broker setup, Docker and detection-alert service  |
| Shuo Yang | @ShuoYang-cs | dataset, sensor simulator, train/validation/test split |
| Haotian Zhu | @HaotianZhu296 | Anomaly detection, evaluation, and real-time pipeline  |

## System Architecture

**Figure 1: End-to-End Pipeline**

```
┌─────────────┐  sensors/+/telemetry  ┌──────────────┐  sensors/+/telemetry  ┌──────────────┐
│  Simulator  │──────────────────────▶│  Mosquitto   │──────────────────────▶│  Detection   │
│  (Part A)   │                       │    Broker    │◀──────────────────────│   Service    │
└─────────────┘                       │  (auth+ACL)  │  alerts/{machineId}   │   (Part C)   │
                                      │              │                       └──────────────┘
                                      │              │  sensors/+/telemetry  ┌──────────────┐
                                      │              │──────────────────────▶│   Forecast   │
                                      │              │◀──────────────────────│   Service    │
                                      └───┬──────┬───┘ forecasts/{machineId} │   (Part B)   │
                                          │      │                           └──────────────┘
                  telemetry, alerts,      │      │      telemetry, alerts
                  forecasts               ▼      ▼
                               ┌──────────────┐ ┌──────────────┐
                               │  Dashboard   │ │ Event Store  │
                               │  (Node-RED)  │ │   (Part D)   │
                               │charts+alerts │ │    SQLite    │
                               └──────────────┘ └──────────────┘
```

Sensor readings flow left-to-right through the MQTT broker. The detection service evaluates each reading against rule-based thresholds and a predictive model, then publishes alerts back to the broker. The forecast service (Part B, `training/`) keeps a rolling 61-reading history per machine and publishes 1/5/10/30/60 s temperature forecasts to `forecasts/{machineId}`. The dashboard subscribes to telemetry, alert and forecast topics for live visualization. The event store (`EventStoreMain ingest`) subscribes as `eventstore` and persists readings, scores and alerts in SQLite for offline analysis. All six run as services in `docker-compose.yml`.

## Performance and Detection Targets

| Metric | Target | Notes |
|---|---|---|
| Precision | ≥ 0.85 | Minimize false alarms for maintenance technicians |
| Recall | ≥ 0.90 | Catch at least 90% of real overheating events |
| F1 Score | ≥ 0.87 | Balanced harmonic mean |
| Detection latency | ≤ 2 s | From sensor reading to alert decision |
| End-to-end latency | ≤ 5 s | From simulator publish to dashboard display |
| False positive rate | ≤ 10% | Acceptable operational noise floor |

These targets are project goals documented here. They are not configured in `application.yaml` and not enforced by any code in the live path (the earlier `performance-targets` config, `PerformanceTargets` and `MetricsCollector` were removed). Offline evidence so far: `detection-alert/src/main/resources/anomaly/threshold-report.csv` is a held-out threshold sweep (TP/FP/FN/TN, precision, recall, F1) for the AI4I failure-risk model; live detection and end-to-end latency were measured separately by sampling MQTT traffic (FR-9).

## Alert Modes

The dashboard's Process Temp card has a mode switch for the process-temperature warning threshold:

| Mode | Threshold | Intent |
|---|---|---|
| Normal (default on every page load) | 80°C | Fewer false alarms |
| Sensitive (high recall) | 75°C | Catch more real events |

Reported validation-set figures: Normal 80°C gives precision 86.85 / recall 52.02; Sensitive 75°C gives precision 55.68 / recall 86.37.

To switch, click **Normal 80°C** or **Sensitive 75°C** next to the LIVE badge on the Process Temp card. The gauge's warning tick and the caption follow the selected mode. In Sensitive mode, any reading above 75°C (up to 95°C) adds a dashboard-side WARNING to Alert History, once per temperature rise.

The switch only changes what the dashboard displays. The backend threshold (`thresholds.processTemperature.warning: 80.0` in `detection-alert/src/main/resources/application.yaml`) and the alerts it publishes are unchanged, and dashboard-side alerts are not published to MQTT or stored in the event store.

## Repository Structure

```
JMSH-teamwork/
  config/              Mosquitto broker configuration (ACL, passwords)
  dashboard/           Node-RED live dashboard (Dockerfile, flows, settings)
  detection-alert/     Spring Boot detection & alerting service (Part C)
  simulator/           Sensor data simulator over MQTT (Part A)
  training/            ML model training & evaluation (Part B)
  data/                Electric Motor Temperature dataset (download separately)
  src/                 Event store, security, dashboard data provider (Part D)
  docs/                Part D threat model and testing notes
  .github/workflows/   CI (root Maven build + JaCoCo report)
  docker-compose.yml   Full-stack orchestration (docker-compose.tls.yml adds TLS)
```

## Quickstart

From a fresh clone, one command prepares credentials and data, starts the stack, and checks that the dashboard is up:

```bash
git clone https://github.com/HaotianZhu296/JMSH-teamwork.git
cd JMSH-teamwork
./scripts/setup.sh
# Dashboard: http://localhost:1880/ui  (or http://localhost:18800/ui if 1880 is taken)
docker compose down
```

`./scripts/setup.sh --check` verifies tools only; `--no-up` prepares config/data without starting Compose. For manual steps, see [Setup and Run](#setup-and-run).

## Setup and Run

**Prerequisites**

- **JDK 17 or newer** (CI builds with Temurin 17)
- **Maven 3.9+** for `simulator/`. The root project and `detection-alert/` include the Maven wrapper (`./mvnw`), which downloads Maven on first use.
- **Docker** with Compose v2 (`docker compose`) for the full stack
- **Mosquitto tools** for `mosquitto_passwd` (macOS: `brew install mosquitto`; Ubuntu/Debian: `sudo apt install mosquitto`)
- **OpenSSL**, only for the optional TLS listener

Run every command from the repository root unless a `cd` is shown. The scripts use paths relative to the root (for example `config/pwfile`).

```bash
# 1. Clone
git clone https://github.com/HaotianZhu296/JMSH-teamwork.git
cd JMSH-teamwork

# Or one-click: ./scripts/setup.sh  (prereqs, passwords, dataset, compose up + health check)
# Flags: --check (prereqs only), --no-up (prepare only). See Quickstart above.

# 2. Create the broker password file config/pwfile (git-ignored, needs mosquitto_passwd).
#    docker-compose.yml mounts this file, so create it before `docker compose up`.
./config/generate-passwords.sh

# 3. Download the Electric Motor Temperature dataset from Kaggle
#    and put measures_v2.csv in data/ (data/*.csv is git-ignored)
mkdir -p data

# 4. Start all services (broker, dashboard, simulator, detection, forecast, event store)
docker compose up -d --build

# Stop all services
docker compose down
```

The broker requires authentication. Run `generate-passwords.sh` before `docker compose up`.

**Compose services**

| Service | Container | Image / build | MQTT user | Notes |
|---|---|---|---|---|
| `mosquitto` | `mhd-mosquitto` | `eclipse-mosquitto:2.1.4-alpine` | – | Publishes 1883 |
| `nodered` | `mhd-dashboard` | `./dashboard` | `dashboard` | Dashboard on http://localhost:1880/ui |
| `simulator` | `mhd-simulator` | `./simulator` | `simulator` | Replays profile 57 at 1 Hz, then exits (`restart: "no"`) |
| `detection-alert` | `detection-alert` | `./detection-alert` | `detector` | Publishes `alerts/{machineId}` |
| `forecast` | `mhd-forecast` | `./training` (`training/Dockerfile`) | `forecaster` | `MotorForecastMqttMain` with `training/integration/forecast-docker.properties` (broker `tcp://mosquitto:1883`, models `results/rolling_full_v1`). Publishes `forecasts/{machineId}` |
| `event-store` | `mhd-event-store` | `.` (root `Dockerfile`) | `eventstore` | `EventStoreMain ingest /data/events.db tcp://mosquitto:1883 eventstore`; SQLite on the `event-store-data` volume |

The forecast service logs in as **`forecaster`** / `forecast_pass_2024` (set with `FORECAST_MQTT_USERNAME` / `FORECAST_MQTT_PASSWORD` in compose). Native configuration and examples use the same account as `config/acl.conf` and `generate-passwords.sh`. The Docker build downloads and verifies the trained Isolation Forest/RF bundle from [GitHub Release motor-anomaly-v1](https://github.com/HaotianZhu296/JMSH-teamwork/releases/tag/motor-anomaly-v1). For native execution, run `./scripts/download-anomaly-model.sh` from `training/` first. Both MQTT configurations require this bundle at startup so missing models do not silently leave anomaly fields null. See [forecast setup](training/README_ROLLING.md) for an explicit forecast-only option.

The forecast model needs measurement timestamps 1 s apart (±250 ms, `timestamp.tolerance.ms`), independently of packet arrival times (see the [forecast time contract](training/README_ROLLING.md#measurement-time-versus-arrival-time)). The simulator follows this contract: it puts the dataset's own clock in `timestampMs` (exactly 1000 ms per message with the default stride, at any `sim.interval`) and the real publish time in `publishedAtMs`, so forecasts also work with a faster `sim.interval` (checked at `sim.interval=100`: the history reaches 61 readings and the status becomes `READY`). With `sim.timestamp_mode=wallclock` the old behaviour returns: below about 750 ms between messages the forecast history is reset on every message and forecasts stay `WARMING_UP`. Alerts and stored rows work at any interval.

Check what the event store has written:

```bash
docker exec mhd-event-store java -jar app.jar summary /data/events.db
docker exec mhd-event-store java -jar app.jar recent-alerts 5 /data/events.db
```

### Docker / Colima (no Docker Desktop)

On macOS without Docker Desktop, use Colima. The compose broker image is `eclipse-mosquitto:2.1.4-alpine` so password hashes from Homebrew Mosquitto 2.1 (`$7$1000$…`) work; an `eclipse-mosquitto:2.0` broker cannot decode those hashes (generate inside the 2.0 image if you pin to 2.0 — see `config/generate-passwords.sh`).

**One-time install**

```bash
brew install colima docker docker-compose
# Let the Docker CLI find the compose plugin (Apple Silicon Homebrew path):
# put "cliPluginsExtraDirs": ["/opt/homebrew/lib/docker/cli-plugins"] in ~/.docker/config.json
colima start --cpus 2 --memory 4 --vm-type vz
```

**Every run** — clone and work under your home directory (Colima/Lima does not mount `/tmp`; bind-mounting compose files from `/tmp/...` fails with “not a directory”). Put `data/measures_v2.csv` in place, then:

```bash
colima start
./config/generate-passwords.sh
docker compose up --build
# Dashboard: http://localhost:1880/ui
# If host 1880 is already taken: cp docker-compose.override.yml.example docker-compose.override.yml
# (git-ignored; maps 18800:1880, dashboard at http://localhost:18800/ui)
docker compose down
colima stop
```

**Run parts locally (without Docker)**

```bash
# Simulator (needs a broker on localhost:1883 and data/measures_v2.csv).
# Without a file argument it uses the settings packaged in the program (simulator.properties); to use
# your own file add -Dexec.args="path/to/your.properties". If the broker is not up yet it keeps
# retrying the first connection for up to 60 s. Details: simulator/README.md
MQTT_USERNAME=simulator MQTT_PASSWORD=sim_pass_2024 \
  mvn -q -f simulator/pom.xml compile exec:java \
  -Dexec.mainClass="edu.northeastern.cs5010.mhd.pipeline.SensorSimulator"

# Event store CLI (Part D). `compile` is needed on a fresh clone, otherwise exec:java
# cannot find the class. Default db path is events.db (git-ignored).
./mvnw -q compile exec:java -Dexec.mainClass="edu.northeastern.cs5010.mhd.store.EventStoreMain" \
  -Dexec.args="summary"
```

Other event store commands: `import-readings <csv> [machine_id] [db]`, `import-scores <csv> [db]`, `import-alerts <csv> [machine_id] [db]`, `recent-scores <machine_id> [limit] [db]`, `recent-alerts [limit] [db]`, `ingest <db> [brokerUrl] [user] [password]` (see [Live ingestion](#live-ingestion-mqtt--eventstore)). `summary` and `recent-alerts` work with no extra args (db defaults to `events.db`; alert limit defaults to 10).

`import-readings` accepts AI4I Kelvin headers (`Air temperature [K]`, …), snake_case Kelvin (`air_temp_k`, …), or detection-alert °C export columns (`air_temperature` / `airTemperature`, `process_temperature` / `processTemperature`, `rotational_speed` / `rotationalSpeed`, `torque`, `tool_wear` / `toolWear`, optional `created_at` as epoch ms). °C values are converted to K (+273.15) at import. `import-alerts` accepts the classic Part D CSV or a detection-alert `evaluations` export (`alert_status`, `reasons` joined by `;;`, `created_at`); SAFE rows are skipped; missing `machine_id` defaults to `motor-01` (override with the optional argument).

### Live ingestion (MQTT → EventStore)

Part D can subscribe to the broker as the least-privilege `eventstore` user (read-only on `sensors/#`, `alerts/#`, `forecasts/#`) and write into SQLite. Forecasts are ignored. Telemetry temperatures arrive in °C and are stored as Kelvin. Alert payloads have no timestamp — the receive time (`System.currentTimeMillis()`) is used. Only WARNING/CRITICAL alerts become rows (`detector_name=detection-alert`); SAFE is ignored. `modelScore` is stored as an anomaly score with model name `detection-alert`. Duplicate telemetry redeliveries (same `machineId`+`profileId`+`sampleIndex`) are dropped in memory.

```bash
# 1. Password file (creates eventstore / evt_pass_2024 among others)
./config/generate-passwords.sh

# 2. Start a broker (native Mosquitto as in "Testing the broker without Docker",
#    or: docker compose up -d mosquitto)

# 3. Live ingest into events.db (runs until Ctrl+C)
mvn -q compile exec:java \
  -Dexec.mainClass=edu.northeastern.cs5010.mhd.store.EventStoreMain \
  -Dexec.args="ingest events.db"

# Optional args: ingest <db> [brokerUrl] [username] [password]
# Defaults: tcp://localhost:1883, user eventstore,
# password from MQTT_PASSWORD (fallback evt_pass_2024 for local dev only).

# TLS example (trust the project CA; build a PKCS12 truststore from config/certs/ca.crt):
# keytool -importcert -alias mhd-ca -file config/certs/ca.crt \
#   -keystore config/certs/truststore.p12 -storetype PKCS12 -storepass changeit -noprompt
mvn -q compile exec:java \
  -Djavax.net.ssl.trustStore=config/certs/truststore.p12 \
  -Djavax.net.ssl.trustStorePassword=changeit \
  -Dexec.mainClass=edu.northeastern.cs5010.mhd.store.EventStoreMain \
  -Dexec.args="ingest events.db ssl://localhost:8883 eventstore"
```

In Docker Compose the `event-store` service runs this same command (see [Compose services](#setup-and-run)). Limitations: one SQLite connection (callbacks are synchronized); in-memory dedup only (no schema change). Verified live 2026-11-28 (~17:00 PT, Mosquitto 2.1.2 native): plain 1883 stored 1500 readings / 270 alerts matching detection-alert; TLS 8883 stored a CRITICAL alert (TLSv1.3); malformed payloads skipped; ACL dropped a `simulator`→`alerts/` publish. On Ctrl+C / SIGTERM the shutdown hook waits up to 3 s for the MQTT client and the store to close; the disconnect uses short timeouts, so a broker that is already down cannot stall shutdown (DEFECT-8 in `docs/part-d-qa-test-cases.md`).

### Dashboard (Node-RED)

The live UI at http://localhost:1880/ui routes MQTT by **topic** (not by guessing payload fields):

- `sensors/+/telemetry` → process-temp gauge and sensor-trend chart
- `forecasts/+` → forecast lines only (never Alert History, anomaly-score points, or toasts)
- `alerts/#` → Alert History + anomaly-score chart; toasts only for `WARNING` / `CRITICAL` (not `SAFE`)

Broker username/password live only in `dashboard/flows_cred.json` (node id `mhd-broker-cfg`). `settings.js` sets `credentialSecret: false` so that plaintext file is accepted. The broker client id is left empty so Node-RED auto-generates one (avoids clashing with a fixed `dashboard` id). Topic-routing checks: `node dashboard/test-routing.js`.

### Dashboard demo data

The dashboard shows only real MQTT data by default. `dashboard/flows.json` still contains two demo-data generators, "Sim telemetry 2Hz" and "Sim alert 5s", but they are disabled (`"d": true`). To turn them back on for a demo without the broker:

- In the Node-RED editor (http://localhost:1880): double-click each node, switch the **Enabled** toggle on (bottom left of the edit dialog), click **Done**, then **Deploy**. Note: `docker-compose.yml` mounts `flows.json` read-only, so Node-RED cannot save this change to the file (Deploy may report a save error, and the change is lost on restart). Use the next option for a lasting change.
- Or remove the `"d": true` line from both nodes in `dashboard/flows.json` and restart the dashboard container.

When enabled, the generators send random `motor-01`/`motor-02` data that is mixed with real broker data in the same view.

### Enabling TLS

The default `docker compose up` runs plain MQTT on 1883 and needs no certificates. To add the TLS listener on 8883:

```bash
# 1. Generate a self-signed CA + server cert into config/certs/ (git-ignored)
#    SAN covers localhost, mosquitto and 127.0.0.1; FORCE=1 regenerates
./config/generate-certs.sh

# 2. Start with the TLS override (uses config/mosquitto-tls.conf)
docker compose -f docker-compose.yml -f docker-compose.tls.yml up -d --build

# 3. Test a TLS connection from the host (same username/password and ACLs as 1883)
mosquitto_sub --cafile config/certs/ca.crt -h localhost -p 8883 \
  -u dashboard -P <dashboard-password> -t '#' -v
```

- 8883 uses TLS 1.2+, server-side certificates only (`require_certificate false`); clients still log in with username/password.
- 1883 stays open (with auth and ACLs) as the internal/dev fallback, so the simulator and detection-alert services keep using `tcp://mosquitto:1883` on the docker network without code changes.
- Never commit anything in `config/certs/` (keys are ignored via `.gitignore`).

#### Testing the broker without Docker

With a native Mosquitto (e.g. `brew install mosquitto`), run the TLS config from a temp folder. `sed` rewrites the container paths to that folder:

```bash
./config/generate-passwords.sh && ./config/generate-certs.sh
T=$(mktemp -d); mkdir "$T/data"
cp config/acl.conf config/pwfile "$T/" && cp -r config/certs "$T/certs"
chmod 600 "$T/acl.conf" "$T/pwfile"   # avoids Mosquitto 2.1 permission warnings
sed -e "s#/mosquitto/config#$T#" -e "s#/mosquitto/certs#$T/certs#" -e "s#/mosquitto/data#$T/data#" \
  config/mosquitto-tls.conf > "$T/mosquitto.conf"
mosquitto -c "$T/mosquitto.conf"      # Ctrl+C to stop; on Homebrew: /opt/homebrew/sbin/mosquitto
```

In a second terminal (passwords are the dev defaults from `generate-passwords.sh`):

```bash
# Anonymous client -> "Connection Refused: not authorised"
mosquitto_sub -h localhost -p 1883 -t '#' -C 1
# ACL: simulator may not publish alerts -> the dashboard subscriber times out with nothing
mosquitto_sub -h localhost -u dashboard -P <dashboard-pw> -t 'alerts/#' -C 1 -W 5 &
mosquitto_pub -h localhost -u simulator -P <simulator-pw> -t alerts/m1 -m test
# TLS with the project CA -> the message is received
mosquitto_sub --cafile config/certs/ca.crt -h localhost -p 8883 -u dashboard -P <dashboard-pw> -t 'alerts/#' -C 1 -W 5 &
mosquitto_pub --cafile config/certs/ca.crt -h localhost -p 8883 -u detector -P <detector-pw> -t alerts/m1 -m test
# Certificate check -> "Verify return code: 0 (ok)"
openssl s_client -connect localhost:8883 -CAfile config/certs/ca.crt </dev/null
```

Mosquitto 2.1+ also logs that `per_listener_settings` is deprecated; it is already commented in `config/mosquitto-tls.conf`. The compose image (`eclipse-mosquitto:2.1.4-alpine`) matches host Homebrew 2.1 password hashes.

## Progress So Far

| Functional Requirement (from Phase 1) | Status | Notes |
|---|---|---|
| FR-1: Sensor simulator publishes dataset records as JSON over MQTT | Done | |
| FR-2: Broker authenticates clients with topic ACLs | Done | Password auth and per-topic ACLs enforced; TLS available on 8883 via `docker-compose.tls.yml` (see [Enabling TLS](#enabling-tls)); threat model and NIST control mapping in [docs/part-d-threat-model.md](docs/part-d-threat-model.md) |
| FR-3: Detection service subscribes and validates messages | Done | |
| FR-4: Rule-based checks (absolute limit, rate of rise, persistence) | Partial | Absolute thresholds only in `detection-alert/.../DetectionService.evaluateThresholds`; no rate-of-rise or persistence rules |
| FR-5: ML anomaly score (Isolation Forest / EWMA) | Partial | Detection-alert still uses deterministic placeholder (`DetectionService.calculateModelScore`); real Isolation Forest scores on forecast path (`training/.../RollingForecastService`, motor-anomaly-v1 bundle). No EWMA in repo |
| FR-6: Alert manager with severity and dedup | Partial | Severity SAFE/WARNING/CRITICAL and MQTT publish of non-SAFE (`MqttConfig`); no alert dedup/cooldown in detection-alert |
| FR-7: Event store persists readings, scores, alerts | Done | CSV import + live MQTT ingest (`EventStoreMain ingest`) |
| FR-8: Live dashboard with alert history (core) | Done | Node-RED with chart, gauge, alert feed; moved from stretch to core |
| FR-9: Offline evaluation (confusion matrix, precision, recall, F1) | Partial | Held-out threshold sweep with TP/FP/FN/TN, precision, recall and F1 for the AI4I failure-risk model in `detection-alert/.../anomaly/threshold-report.csv` (`Ai4iFailureModelTrainingMain`); forecast MAE/RMSE via `ForecastEvaluation`; legacy early-warning P/R/F1 in `training/.../legacy/EarlyWarningEvaluator`. No automated end-to-end confusion-matrix run of live detection alerts against the README targets |
| FR-10: Config-driven thresholds and alert settings | Done | |

**Working end to end (Docker Compose):** Simulator → MQTT broker → detection service → alerts, and → forecast service → forecasts; dashboard and event store consume both.

## Testing

![CI](https://github.com/HaotianZhu296/JMSH-teamwork/actions/workflows/ci.yml/badge.svg)

```bash
# Root module (Part D): compile, run all tests, write the JaCoCo report
./mvnw clean verify            # or: mvn clean verify
# Coverage report: open target/site/jacoco/index.html in a browser (also jacoco.xml / jacoco.csv)

# Simulator (Part A)
mvn -f simulator/pom.xml clean test

# Detection-alert (Part C). Create data/ first: its SQLite database lives in
# detection-alert/data/ and the context-load test fails if the folder is missing.
mkdir -p detection-alert/data
cd detection-alert && ./mvnw clean test && cd ..

# Training / forecast (Part B)
cd training && ./scripts/mvn.sh clean test && cd ..
```

**Continuous integration:** [`.github/workflows/ci.yml`](.github/workflows/ci.yml) runs `mvn -B clean verify` for the root module on every push and pull request (Ubuntu, Temurin JDK 17) and uploads `target/site/jacoco` as the `jacoco-report` artifact. Simulator and detection-alert are not in that job; training/forecast has a separate [Forecast runtime CI](.github/workflows/forecast.yml).

**Current results:**

- **Framework:** JUnit 5 with JaCoCo coverage
- **Root module (Part D):** 133 tests, all passing — EventStore, CsvImporter, MqttEventIngestor, BrokerAclValidator, DashboardDataProvider, EventStoreMain, plus an end-to-end CSV → SQLite → dashboard JSON integration test. JaCoCo: 94.3% line (593/629), 84.1% branch (212/252); `MqttIngestClient` excluded (needs a live broker). See [docs/part-d-testing.md](docs/part-d-testing.md) for per-class numbers and defects found.
- **Simulator (Part A):** 59 tests (1 skipped) — MotorDataReader, OverheatScenario, ScenarioRecorder, SensorSimulator, TelemetryCsv, TelemetryJson, ConnectRetry, TimestampMode, settings and paths, shared split file
- **Detection-alert (Part C):** 4 tests — DetectionService threshold/model evaluation, Spring context load
- **Training / forecast (Part B):** 33 cases — 32 native/artifact tests plus an opt-in external MQTT test. With `-Dmotor.anomaly.integration=true`, 32 run and the external MQTT case is skipped. Without either opt-in property, 31 run. The separate [Forecast runtime CI](.github/workflows/forecast.yml) builds and starts the real Docker image, verifies 128 MQTT responses, and checks Dashboard topic routing; it excludes only the macOS-native GRU test on Linux.
- **Total: 229 tests, 0 failures, 3 skipped** (133 + 59 + 4 + 33)

## Current Status / Remaining Work

- **Detection gaps (FR-4 / FR-5 / FR-6):** absolute thresholds + severity publish exist; still missing rate-of-rise/persistence rules, a real model in detection-alert (placeholder score remains), and alert dedup.
- **Offline evaluation (FR-9):** run a confusion-matrix evaluation of live detection alerts against held-out labels and compare it with the README targets (the AI4I threshold sweep, forecast MAE/RMSE and legacy early-warning helpers are not that harness).
- **TLS deployment:** keep optional 8883 working for native clients; still need Compose/Dockerfile truststore mounts so Java services can use `ssl://mosquitto:8883` by default (they use plaintext 1883 today).
- **Known security gaps** (see [docs/part-d-threat-model.md](docs/part-d-threat-model.md)): plaintext 1883 published, committed default passwords, no Node-RED HTTP auth.
- **Latency:** ≤ 2 s detection / ≤ 5 s end-to-end targets are configured but not validated under load.

## Team Contributions

| Member | Contributions This Phase |
|---|---|
| Juntao Li | Dataset survey and selection; Java-based ML development (Isolation Forest, Random Forest, GBDT, GRU); temperature forecasting and early-warning detection; feature engineering, model training, optimization, evaluation (MAE/RMSE, Precision/Recall); model serialization, loss visualization, and real-time inference integration |
| Mitchell Jindra | Detection-Alert Service; Mosquitto broker setup; Docker Compose configuration |
| Shuo Yang | NIST SP 800-82 Rev. 3 review; security requirements analysis; Part A sensor simulator (Java, 1 Hz MQTT replay), message format, train/validation/test split, Docker integration testing |
| Haotian Zhu | Anomaly detection library survey; project scaffolding (Maven, .gitignore, README); integrated all four parts into unified pipeline; bug fixes across MQTT auth, Spring Integration, dashboard, model calibration; directory restructuring (simulator/, detection-alert/, dashboard/, training/); added architecture diagram, performance targets, and MetricsCollector; Part D: MQTT broker security (password auth, per-client ACLs per NIST SP 800-82, optional TLS listener, threat model); event store (SQLite EventStore, MQTT→EventStore live ingest, detection-alert CSV import, bounded shutdown fix DEFECT-8); dashboard (Node-RED topic-based routing, auth); tests/coverage + CI + Phase 4 QA docs; Docker Compose full stack (forecast + event-store services, Mosquitto 2.1); one-click setup script + Quickstart (PRs #4, #5, #6, #7, and this PR) |

## Contributing

- Pull before you start working: `git pull`
- Keep commit messages short and descriptive
- Don't commit `.DS_Store`, build output, IDE settings, or secrets (see `.gitignore`)
