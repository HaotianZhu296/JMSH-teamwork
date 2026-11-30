# Sensor simulator (Part A)

Replays the Electric Motor Temperature dataset as live MQTT telemetry. Message format: [docs/sensor-message-spec.md](../docs/sensor-message-spec.md).

## Run

The full stack (broker, detection service, dashboard and this simulator) starts with `docker compose up -d --build` from the repository root; see the top-level README. To run the simulator alone against a broker that is already up:

```bash
cd simulator
mvn clean compile
MQTT_USERNAME=simulator MQTT_PASSWORD=sim_pass_2024 \
  mvn -q exec:java -Dexec.mainClass="edu.northeastern.cs5010.mhd.pipeline.SensorSimulator"
```

Without an argument the simulator uses the settings packaged in the program (they are `src/main/resources/simulator.properties`), so the command above works from the repository root as well (`mvn -q -f simulator/pom.xml exec:java ...`). Pass the path of another properties file as the first argument to override them; Docker does this with `simulator-docker.properties`. A relative `data.file` is looked up in the working directory and then in its parent, so both start directories find `data/measures_v2.csv`. The dataset (`measures_v2.csv`, about 300 MB) is not in Git. Get it with `./scripts/download-dataset.sh` from the repository root (saves it in `data/`, checks the header and row count), or download it by hand from Kaggle. Per-profile statistics: [docs/dataset.md](../docs/dataset.md).

If the broker is not up yet, the simulator keeps trying the first connection (0.5 s, 1 s, 2 s, 4 s, then every 5 s) for up to `mqtt.connect_max_wait_ms` (default 60 s), so it can be started together with the broker in one `docker compose up`. A wrong user or password is not retried: it stops at once with exit code 1. A missing dataset or settings file stops with exit code 2 and a one-line message.

Credentials are read from the environment (`MQTT_USERNAME`, `MQTT_PASSWORD`) and never from a file. For TLS see [Connecting over TLS](#connecting-over-tls).

## Settings

| Key | Default | Meaning |
|---|---|---|
| `mqtt.broker` | `tcp://localhost:1883` | Broker URL. |
| `mqtt.connect_max_wait_ms` | `60000` | How long to keep trying the first connection while the broker is not up. |
| `data.file` | `data/measures_v2.csv` | Dataset CSV. |
| `data.limit` | `0` | Maximum readings to publish in total; 0 = all. |
| `data.stride` | `2` | Keep every Nth row of a profile. The file is 2 Hz, so 2 gives 1 Hz. |
| `sim.profiles` | `57` | Profile ids to replay, comma separated, in order. Empty = first profile in the file. |
| `sim.interval` | `1000` | Milliseconds between messages. 1000 = real time at 1 Hz. |
| `sim.timestamp_mode` | `simulated` | What `timestampMs` holds, see below. |
| `sim.machine_id` | `motor-01` | Machine id used in the topic and message. |
| `sim.topic_template` | `sensors/{machine_id}/telemetry` | Topic. |
| `sim.reconnect_max_wait_ms` | `60000` | How long to retry one message while the broker is down. |
| `scenario.*` | off | Scripted overheating, see below. |
| `scenario.log_file` | empty | If set (and the scenario is on), a JSON log of the injection is written there at the end of the run. |
| `scenario.warning_c`, `scenario.critical_c` | `80`, `95` | Reference thresholds used only in the log. Keep them equal to `processTemperature` in `detection-alert/application.yaml`. |

### Timestamps and replay speed

Each message carries two times:

- `timestampMs` is the time of the reading. In the default mode `simulated` it follows the dataset's own clock: it starts at the real time of the first message and then grows by exactly `data.stride x 500` ms per message (1000 ms with the default stride 2), however fast the replay runs.
- `publishedAtMs` is the real time at which the simulator published the message. Use it to measure latency.

The forecast service (`training/`) needs readings 1000 ms apart (+- 250 ms) and clears its history otherwise. With `simulated` it keeps working at any `sim.interval`, so a 10x demo (`sim.interval=100`) still gives forecasts; keep `data.stride=2` for it. `sim.timestamp_mode=wallclock` restores the old behaviour, where `timestampMs` is the publish time: below about 750 ms between messages the forecast history is reset on every message. At real speed the two times agree to within a few milliseconds, but `timestampMs` is not corrected for the small delay of each pause, so over hours it drifts away from the wall clock; `publishedAtMs` does not.

### Choosing a profile

The default profile 57 (validation set) lasts 7,202 s at 1 Hz. Its winding temperature first passes 80 °C at about second 1,247 and 95 °C at about second 1,313, and the maximum is 131.6 °C, so a normal run shows WARNING and then CRITICAL without any injection. At the real rate that is a wait of about 21 minutes for the first warning; use `sim.interval=100` for a faster demo. Profiles 3 and 8 never exceed 46 °C and are not useful for demonstrating alerts. Profiles in the test set are reserved for the final evaluation.

### Scripted overheating

For integration tests, set `scenario.enabled=true`. Starting at the `scenario.start`-th published reading (0-based), `stator_winding` (sent as `processTemperature`) rises linearly to `scenario.target_c` over `scenario.ramp` readings, stays there for `scenario.hold` readings, then the dataset values resume. If `scenario.base_c` is empty the ramp starts from the dataset's own value, so there is no jump. Other fields are unchanged and the result is deterministic. Set `scenario.log_file` to record what was injected. The file lists the first and last injected reading, the peak, and the first reading at or above the warning and critical reference temperatures, each with `profileId`, `sampleIndex` and the publish `timestampMs` that was put in the message. An evaluation can use it to tell injected events from real ones and to know when an alert is expected. Dataset values outside the injected window can exceed the thresholds as well; they are not in the log.

## Connecting over TLS

The broker's TLS listener on port 8883 is optional (see "Enabling TLS" in the top-level README). The simulator needs the project CA in a Java trust store, and the host name in `mqtt.broker` must be one of the names in the broker certificate (`config/generate-certs.sh` adds `localhost`, `mosquitto` and `127.0.0.1`).

```bash
# 1. certificates and the broker with the TLS listener (from the repository root)
./config/generate-certs.sh
docker compose -f docker-compose.yml -f docker-compose.tls.yml up -d mosquitto

# 2. a trust store that contains the project CA
keytool -importcert -alias mhd-ca -file config/certs/ca.crt \
  -keystore config/certs/truststore.p12 -storetype PKCS12 -storepass changeit -noprompt

# 3. run the simulator with ssl:// in mqtt.broker (here from the host, so the host name is localhost)
printf 'mqtt.broker=ssl://localhost:8883\ndata.limit=10\nsim.interval=100\n' > /tmp/tls.properties
MQTT_USERNAME=simulator MQTT_PASSWORD=sim_pass_2024 \
JAVA_TOOL_OPTIONS="-Djavax.net.ssl.trustStore=$PWD/config/certs/truststore.p12 -Djavax.net.ssl.trustStorePassword=changeit" \
  mvn -q -f simulator/pom.xml compile exec:java \
  -Dexec.mainClass="edu.northeastern.cs5010.mhd.pipeline.SensorSimulator" -Dexec.args=/tmp/tls.properties
```

Inside the Docker network use `ssl://mosquitto:8883`, mount `config/certs` into the container and pass the same two `-D` options with `JAVA_TOOL_OPTIONS`.

Checked on 2026-11-30 against the project's TLS broker (Mosquitto 2.1.4, certificates from `generate-certs.sh`): from the simulator container on the compose network with `ssl://mosquitto:8883` (30 readings published, 30 received by a TLS subscriber) and from the host with the commands above (`ssl://localhost:8883`, Java 27, 10 of 10 received). The broker logged `negotiated TLSv1.3 cipher TLS_AES_256_GCM_SHA384`. Not run: other certificates than the ones `generate-certs.sh` makes, and a Linux or Windows host.

What happens when something is wrong (each stops with exit code 1 and one line):

| Problem | Message starts with | Time to fail |
|---|---|---|
| CA not in the trust store | `TLS error: unable to find valid certification path` | 2 s |
| Host name or IP not in the certificate | `TLS error: No subject alternative names matching IP address ...` | 1 s |
| Wrong user or password | `MQTT error: Not authorized to connect (reason code 5)` | 2 s |
| Broker not up (no TLS error) | retries, see above | up to `mqtt.connect_max_wait_ms` |

A TLS error is never retried: the broker answered, so waiting does not help.

## Tests

```bash
cd simulator
mvn test
```

Covers the CSV reader, both message formats, the scenario, the retry behaviour and the shared split file. One test needs the real dataset in `data/` and is skipped without it.

## Known limits

- TLS to port 8883 works with a trust store (see [Connecting over TLS](#connecting-over-tls)) and was checked against the project's broker; client certificates are not supported (the broker does not ask for them). Broker ACLs were checked only through the Docker setup.
- One machine at a time. Several machines in parallel is not implemented.
- `toolWear` is always 0 because the dataset has no such column.
