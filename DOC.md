# Machine Overheating Detection System

This document describes how to run the full project and what each service does.
The Compose stack contains the broker, simulator, detection service, forecast
service, dashboard, and event store.

## System diagram

```mermaid
flowchart LR
    CSV["Electric Motor Temperature CSV<br/>data/measures_v2.csv"] --> SIM["Simulator<br/>Part A"]
    SIM -->|"sensors/{machineId}/telemetry"| MQTT["Mosquitto MQTT broker<br/>authentication + ACL"]
    MQTT -->|"sensors/+/telemetry"| DET["detection-alert<br/>rules + AI4I classifier"]
    DET -->|"WARNING / CRITICAL<br/>alerts/{machineId}"| MQTT
    MQTT -->|"sensors/+/telemetry"| FC["Forecast service<br/>rolling GBDT models"]
    FC -->|"forecasts/{machineId}"| MQTT
    MQTT -->|"telemetry, alerts, forecasts"| DASH["Node-RED dashboard"]
    MQTT -->|"telemetry + alerts"| STORE["Event Store<br/>Part D"]
    DET -->|"JPA evaluations"| DETDB[("SQLite<br/>detection-alert.db")]
    STORE -->|"readings, scores, alerts"| STOREDB[("SQLite<br/>events.db")]
```

The MQTT broker routes messages by topic; it does not transform their payloads.
The detection service publishes only WARNING/CRITICAL alerts. `detection-alert`
persists every evaluation, including SAFE readings, in its database. The event
store is a separate consumer and database for later queries; it stores telemetry
and non-SAFE alerts, but ignores forecast messages.

## Setup and run

### Prerequisites

- Docker with Compose v2 (`docker compose`)
- The Electric Motor Temperature dataset CSV from Kaggle, saved as
  `data/measures_v2.csv`

No host Java or Mosquitto installation is needed; the application services and
password-file utility run in Docker. The CSV and generated broker password file
are local inputs and are not committed. The AI4I failure-classifier dataset and
trained model artifacts are already in `detection-alert`.

### Start the complete stack

Run from the repository root:

```bash
# Create local data directory and put measures_v2.csv there.
mkdir -p data

# Generate config/pwfile with the matching Mosquitto Docker image.
# These credentials are for local development; change them before deployment.
docker run --rm --user "$(id -u):$(id -g)" \
  --entrypoint sh \
  -v "$PWD/config:/config" \
  eclipse-mosquitto:2.1.4-alpine \
  -c 'mosquitto_passwd -c -b /config/pwfile simulator sim_pass_2024 &&
      mosquitto_passwd -b /config/pwfile detector detect_pass_2024 &&
      mosquitto_passwd -b /config/pwfile eventstore evt_pass_2024 &&
      mosquitto_passwd -b /config/pwfile dashboard dash_pass_2024 &&
      mosquitto_passwd -b /config/pwfile forecaster forecast_pass_2024'

# Build images and start all services.
docker compose up -d --build

# Check service status and logs.
docker compose ps
docker compose logs -f
```

Open the dashboard at <http://localhost:1880/ui>. The simulator replays profile
57 at 1 Hz; that profile is about two hours long and eventually reaches warning
and critical temperatures. The simulator container exits when the replay finishes
(`restart: "no"`); the other services stay running. The simulator interval can be
shortened in `simulator/src/main/resources/simulator-docker.properties` for a
faster demo, then rebuilt with `docker compose up -d --build simulator`.

To inspect stored event-store data:

```bash
docker exec mhd-event-store java -jar app.jar summary /data/events.db
docker exec mhd-event-store java -jar app.jar recent-alerts 5 /data/events.db
```

Stop the services with `docker compose down`. This preserves named volumes.
`docker compose down -v` also deletes the databases and broker persistence volumes.
Change the development passwords before using the stack outside a local demo.

## Components

### 1. Dataset and simulator (Part A)

The simulator reads the Electric Motor Temperature CSV, selects profile 57, and
publishes one JSON telemetry reading per configured interval. Temperatures in
the shared MQTT message are Celsius. The Compose config reads
`/app/data/measures_v2.csv` and publishes as machine `motor-01`.

**Input CSV example** (relevant columns):

```csv
profile_id,ambient,stator_winding,motor_speed,torque,coolant
57,25.0,35.0,1500,42.0,20.0
```

**Output:** topic `sensors/motor-01/telemetry`, with payload shaped like:

```json
{
  "timestampMs": 1730000000000,
  "machineId": "motor-01",
  "sensorType": "electric_motor",
  "airTemperature": 25.0,
  "processTemperature": 35.0,
  "rotationalSpeed": 1500.0,
  "torque": 42.0,
  "toolWear": 0.0,
  "profileId": 57,
  "sampleIndex": 0,
  "coolantC": 20.0,
  "iD": 0.0,
  "iQ": 0.0,
  "uD": 0.0,
  "uQ": 0.0
}
```

The simulator fills the additional electrical values from the CSV row; numeric
values above are illustrative. `profileId` and `sampleIndex` identify the source
row and are useful for tracing or deduplication.

### 2. MQTT broker (Mosquitto)

MQTT was chosen over general-purpose message brokers such as Kafka or AMQP brokers
because this system is a small, real-time telemetry pipeline: MQTT's lightweight
publish/subscribe protocol, topic-based routing, and QoS options fit constrained
sensor-style clients and let the simulator, detector, forecaster, dashboard, and
event store communicate without direct service-to-service connections. Mosquitto
provides a straightforward, self-hosted broker that runs alongside the project in
Docker, while authentication and topic ACLs restrict which services can publish
or subscribe. This choice favors simplicity and low overhead for this project;
it does not provide Kafka-style durable event retention or replay by itself.

Mosquitto authenticates services and applies topic ACLs. The main topics are:

| Topic | Publisher | Subscribers |
|---|---|---|
| `sensors/{machineId}/telemetry` | simulator | detection-alert, forecast, dashboard, event store |
| `alerts/{machineId}` | detection-alert | dashboard, event store |
| `forecasts/{machineId}` | forecast service | dashboard |

For example, the telemetry above is published to `sensors/motor-01/telemetry`.
The broker forwards the same topic and JSON payload to authorized subscribers;
it has no application-level JSON output of its own.

### 3. Detection and alert service (`detection-alert`, Part C)

The Spring Boot service subscribes to `sensors/+/telemetry`. For each reading, it
checks configured physical thresholds and scores the reading with the packaged
AI4I-trained Random Forest. A score at or above the model threshold (currently
0.39) contributes WARNING severity; physical critical thresholds can raise
severity to CRITICAL. Its score estimates the AI4I current-row `Machine failure`
label, not a calibrated future-failure probability or safety guarantee.

**Input:** the telemetry JSON above. The detector uses `machineId`, `sensorType`,
`airTemperature`, `processTemperature`, `rotationalSpeed`, `torque`, and
`toolWear`.

**Output:** a non-SAFE evaluation is published to `alerts/motor-01`, for example:

```json
{
  "machineId": "motor-01",
  "sensorType": "electric_motor",
  "modelScore": 0.72,
  "ruleStatus": "SAFE",
  "alertStatus": "WARNING",
  "reasons": ["Trained model detected elevated failure likelihood"]
}
```

This is an illustrative output; the actual score and reasons depend on the
reading. SAFE evaluations are not published as alerts, but all statuses are
persisted to the detection service's own SQLite database at
`/app/data/detection-alert.db` in Compose. The named volume `detection-alert-data`
preserves that database across container replacement.

#### AI4I classifier training and artifacts

The AI4I model is trained and packaged in advance; the Dockerized detection
service loads the packaged model at startup. The normal Docker run does not
retrain it.

- `failure_rf.ser`: serialized model loaded by detection-alert at startup.
- `model.properties`: feature schema, warning cutoff, and held-out metrics.
- `threshold-report.csv`: held-out precision/recall/F1 at candidate cutoffs.

The model uses air temperature, process temperature, rotational speed, and torque;
the training code converts AI4I temperatures from Kelvin to Celsius. At the
selected threshold, held-out recall is about 0.56, so it misses a substantial
portion of labeled failures. It is a prototype, not a safety-rated predictor.

### 4. Forecast service (Part B, `training/`)

The forecast service consumes telemetry and maintains a rolling history per
machine. After sufficient history (61 readings), it predicts process/winding
temperature at 1, 5, 10, 30, and 60 seconds ahead using the packaged GBDT models.
It publishes to `forecasts/{machineId}`. Forecasts are not alerts and are not
stored by the event store. The optional legacy anomaly model is not packaged, so
forecast anomaly fields can be null.

**Input:** telemetry including timestamp, machine/profile/sample IDs, and motor
measurements, such as the simulator message above.

**Output shape** (forecast values are illustrative):

```json
{
  "schemaVersion": 1,
  "machineId": "motor-01",
  "profileId": 57,
  "sampleIndex": 120,
  "originTimestampMs": 1730000060000,
  "currentTemperatureC": 71.2,
  "currentStatus": "SAFE",
  "status": "SAFE",
  "anomalyScore": null,
  "statisticalAnomaly": null,
  "predictiveWarning": false,
  "forecastStatus": "READY",
  "historyCount": 61,
  "forecasts": {
    "1": {"horizonSeconds": 1, "targetTimestampMs": 1730000061000, "temperatureC": 71.3, "model": "GBDT", "status": "READY"},
    "5": {"horizonSeconds": 5, "targetTimestampMs": 1730000065000, "temperatureC": 71.5, "model": "GBDT", "status": "READY"}
  },
  "reasons": [],
  "inferenceLatencyMs": 2.1
}
```

The actual envelope includes forecast entries for all five horizons. During startup
or after a history gap, `forecastStatus` can be `WARMING_UP` and predictions may
not yet be available. The model requires readings approximately one second apart.

### 5. Dashboard (Node-RED)

The dashboard subscribes to the broker and displays live process temperature,
sensor trends, forecast lines, alert history, and model/anomaly scores.

- `sensors/+/telemetry` updates measured sensor charts and the process-temperature
  gauge.
- `forecasts/+` updates forecast lines; it does not create alert history entries.
- `alerts/#` updates alert history and score charts and shows WARNING/CRITICAL
  notifications.

**Input example:** the telemetry message and forecast/alert messages shown above.
**Output:** a live browser UI at <http://localhost:1880/ui>; it does not publish
application messages or persist the system's history to SQLite.

### 6. Event store and SQLite (Part D)

The event store is a separate Java service that subscribes as `eventstore`. It
stores incoming telemetry in Kelvin, stores WARNING/CRITICAL alert records, and
stores a score row when an alert contains `modelScore`. It ignores SAFE alerts and
forecast topics. Telemetry QoS redeliveries are deduplicated in memory by
`machineId`, `profileId`, and `sampleIndex`.

**Input:** telemetry and alert messages from MQTT. For example, the alert example
above becomes an alert row with severity `WARNING` and its reasons joined as text,
plus a score row with value `0.72`.

**Output:** the separate SQLite database `/data/events.db` in Compose, mounted
through the named volume `event-store-data`, and query results from the CLI:

```text
=== Event Store Summary ===
Readings: 7201
Scores:   300
Alerts:   300
Machines: [motor-01]
```

Counts depend on how much of the simulator profile has run. The event-store
database (`events.db`) and detection-alert database (`detection-alert.db`) are
independent; the event store is not a replica of the detector's evaluation table.
