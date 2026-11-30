# MQTT integration for rolling temperature forecasts

The published model bundle is `results/rolling_full_v1`. `integration/forecast.properties` selects it. Start with [README.md](README.md) for a model-loading example that runs locally from the repository checkout.

`MotorForecastMqttMain` subscribes to `sensors/+/telemetry` and publishes JSON on `forecasts/<machineId>`. The process loads its models at startup. `RollingForecastService` maintains a separate 61-reading history for each machine, applies continuity and input checks, and updates all five forecasts on each new record.

## Start the optional MQTT service

From the `training` module directory, configure the broker URL and existing installation's thresholds in `integration/forecast.properties`. Install the anomaly bundle and supply credentials using environment variables:

```bash
./scripts/download-anomaly-model.sh
export FORECAST_MQTT_USERNAME=forecaster
export FORECAST_MQTT_PASSWORD='your-local-password'
./scripts/run-java.sh ml.motor.MotorForecastMqttMain integration/forecast.properties
```

The repository's broker account is **`forecaster`**, matching `config/acl.conf` and the compose password setup. A user named `forecast` has no matching ACL entry. The broker must authorize the account to read `sensors/+/telemetry` and write `forecasts/+`. `integration/forecast-acl.conf` and `scripts/add-forecast-user.sh` provide configuration examples. The service defaults to `mqtt.username=forecaster`; `FORECAST_MQTT_USERNAME` overrides it. A missing password stops startup with a clear error.

The existing simulator schema is accepted, including `processTemperature`, `airTemperature`, `rotationalSpeed`, `coolantC`, `profileId`, `sampleIndex`, `timestampMs`, `torque`, `iD`, `iQ`, `uD`, `uQ` and `machineId`. Unknown fields are ignored, while required values must be finite numbers. A 1 Hz record advances the original dataset `sampleIndex` by two and its timestamp by 1000 ms. The default timestamp tolerance is ±250 ms.

The response has separate measured temperature and forecast fields. Forecasts include their horizon, target timestamp, source model and availability state. History gaps, Profile switches and invalid inputs reset the affected buffer. Before 61 valid records, the status is `WARMING_UP` and forecast temperatures are null. Exact duplicate packets are ignored. The service bounds the number of cached machines and serializes access to its buffers.

### Measurement time versus arrival time

`timestampMs` is the measurement time, not the time a replay packet is sent or received. For a dataset replay, choose a nonnegative start time and use `startTimestampMs + (sampleIndex - firstSampleIndex) * 500L` within each Profile. After 1 Hz downsampling, `sampleIndex` advances by 2 and `timestampMs` by 1000 ms, independently of the send interval. A Profile switch starts a new history. Missing samples must preserve their index/time gap; do not renumber them to conceal a gap.

For example, packets can arrive 100 ms apart while their measurement timestamps are 0, 1000, 2000, ... . The 61st packet yields forecasts targeting 61000, 65000, 70000, 90000 and 120000 ms. Live sensors normally supply actual measurement timestamps at 1 Hz. The ±250 ms tolerance allows timing jitter; it does not convert fast wall-clock playback into 1 Hz measurements.

`MotorForecastReplayMain` already separates measurement time from send delay. The team's current `simulator/` still uses wall-clock timestamps: keep `sim.interval=1000` until its timestamp generation adopts this contract. Forecast validation deliberately continues rejecting discontinuous input.

## Anomaly model installation and Dashboard

The repository contains the selected five temperature GBDT models. The existing Isolation Forest/RF bundle is distributed separately in [GitHub Release motor-anomaly-v1](https://github.com/HaotianZhu296/JMSH-teamwork/releases/tag/motor-anomaly-v1), approximately 16.7 MB compressed. It contains `anomaly_if.ser`, `forecast_rf.ser` and `model.properties`. The RF file is retained because the existing bundle loader checks both legacy models; rolling temperature predictions still use the five selected GBDTs.

`scripts/download-anomaly-model.sh` installs the bundle into `training/models/`, verifies the pinned archive SHA-256 and all three file hashes in `integration/anomaly-model.sha256`, and refuses to overwrite a different or incomplete directory. A verified existing installation is reused. To preserve another bundle, pass a new destination to the script and set `legacy.models.directory` to that directory. Models stay outside ordinary Git history.

Both shipped MQTT configurations set `legacy.models.directory=models` and `anomaly.required=true`. Startup fails with installation instructions if the bundle is unavailable. Successful startup logs `anomaly=true`; valid readings have finite `anomalyScore` and boolean `statisticalAnomaly`. The anomaly threshold comes from the saved bundle (0.5258345543130906). Current-temperature and predictive-warning thresholds still come from the MQTT configuration.

For an explicitly forecast-only deployment, set `anomaly.required=false`; an unavailable bundle then produces a startup warning and null anomaly fields. The standalone CLI and Java examples do not require anomaly models.

The Docker build downloads and verifies the same release, then copies it into the runtime image. From the repository root, rebuild an existing deployment with `docker compose build forecast` and `docker compose up -d forecast`. The build requires access to GitHub Releases; a failed download/checksum fails the build.

`integration/forecast-flow.json` is an importable Node-RED template for a matching team Dashboard setup. It subscribes to the forecast topic and displays measured values, prediction horizons, availability and statuses. This training-module publication provides the template for the integration owner to import and verify. The service's predictive warning appears in the forecast payload; the team's Spring alert persistence is a separate integration.

## Live verification tools

After installation, verify the actual anomaly weights together with the regular tests:

```bash
./scripts/mvn.sh -Dmotor.anomaly.integration=true test
```

The integration test verifies file hashes, loads Isolation Forest and all five GBDTs, and checks non-null anomaly fields for the included 61-reading fixture. Without the system property, that one artifact-dependent test is skipped. The external MQTT test below is separately opt-in.

### Verify a running service without the full dataset

With Mosquitto and the forecast process running, set `SIM_MQTT_USERNAME` / `SIM_MQTT_PASSWORD` and `DASH_MQTT_USERNAME` / `DASH_MQTT_PASSWORD` for that broker, then run from `training/`:

```bash
./scripts/mvn.sh -B -Dtest=ForecastMqttIntegrationTest \
  -Dmotor.mqtt.integration=true \
  -Dmotor.mqtt.broker=tcp://127.0.0.1:1883 test
```

This test uses unique machine IDs and the committed Profile 79 fixture. It checks 128 actual responses for warmup, per-machine isolation, five predictions matching the saved expected values, non-null anomaly results, rolling target times and invalid/gap/Profile resets. It sends packets immediately while retaining the fixture's 1 Hz measurement timestamps. The final protocol-transition messages reuse measured values solely to test buffering, not accuracy. Responses are written to `target/mqtt-integration-trace.jsonl`, including partial traces if an assertion fails.

The repository's `Forecast runtime` GitHub Actions workflow performs this check against the real Linux Docker image. It starts only Mosquitto and forecast, then checks Dashboard topic routing. It does not claim full simulator/detection/event-store or visible Dashboard acceptance.

After the broker and forecast service are running, dataset-backed tools are available:

```bash
./scripts/run-java.sh ml.motor.MotorForecastReplayMain \
  data/measures_v2.csv tcp://127.0.0.1:1883 180 1000
./scripts/run-java.sh ml.motor.MotorForecastE2EMain \
  data/measures_v2.csv tcp://127.0.0.1:1883 results/mqtt-acceptance
# Accelerated arrival, preserving the same 1 Hz measurement timestamps:
./scripts/run-java.sh ml.motor.MotorForecastE2EMain \
  data/measures_v2.csv tcp://127.0.0.1:1883 results/mqtt-accelerated 0
```

Replay uses `SIM_MQTT_USERNAME` / `SIM_MQTT_PASSWORD`. Acceptance subscriptions use `DASH_MQTT_USERNAME` / `DASH_MQTT_PASSWORD`. These tools use validation data and test machine isolation, warmup, rolling target timestamps, invalid-input handling and thermal status behavior. See [the code map](docs/CODE_MAP.md) for each class's responsibility.

## Forecast verification on 29 November 2026

Verified on macOS Apple Silicon / Java 17, starting from main `5a9a0bf`. An isolated Mosquitto 2.0.22 instance used the repository's `config/acl.conf`, with `forecaster`, `simulator` and `dashboard` role accounts. The forecast service used the models downloaded from the public release, all five committed GBDTs and a 512 MB heap.

| Check | Observed result |
|---|---|
| `./scripts/mvn.sh -o -B -Dmotor.anomaly.integration=true test` | 32 tests passed; no failures, errors or skipped tests |
| Release installer | Fresh download, archive and all three model checksums passed; repeating installation reused the verified files |
| MQTT acceptance, 1000 ms send interval | 138 responses passed; two independent machines, 60 warmup responses each, five real forecasts, non-null finite anomaly scores, rolling targets, invalid/gap/Profile resets and thermal thresholds |
| MQTT acceptance, 0 ms send interval | The same 138-response checks passed with 1 Hz measurement timestamps and no send delay |
| Docker dependency selection | Maven package and runtime dependency-copy commands passed; MQTT acceptance also passed using the Docker dependency selection and 512 MB heap on macOS |
| `node dashboard/test-routing.js` (repository root) | Passed; forecasts stay separate from alerts |

For the 1000 ms run, the ten timed READY responses had median internal inference latency 2.183042 ms and maximum 11.968875 ms. The corresponding no-delay run measured 0.609916 / 1.241167 ms. These are small-run service measurements, excluding network and Dashboard rendering time, not throughput guarantees. At Profile 79 index 120, the received anomaly score was 0.6250029122696484 and `statisticalAnomaly=true`; this verifies delivery of the saved model's decision, not anomaly-detection accuracy.

This verification covers the forecast MQTT path and Dashboard topic-routing test. Docker is unavailable on this test machine, so the changed image and full Compose stack were not rebuilt or started here; a Linux image build and visible Dashboard check remain team QA steps. The team's wall-clock simulator still needs the accelerated replay timestamp change described above. Temperature-model weights and validation metrics are unchanged.

## Linux Docker verification on 30 November 2026

The [Forecast runtime run for commit 602925a](https://github.com/HaotianZhu296/JMSH-teamwork/actions/runs/46483288897) passed on Ubuntu 24.04 / Java 17. It downloaded and verified the released anomaly bundle, passed 31 model/logic tests, built the real `training/Dockerfile`, started Mosquitto and forecast through the repository's Compose configuration, and passed the external MQTT test with 128 checked responses. All five predictions matched the committed fixture, and anomaly scores and decisions were available. Dashboard topic routing also passed. The one macOS-native GRU test was excluded on Linux and passed separately in the 32-test native suite.

This closes the forecast image-build and Linux runtime verification gap recorded above. The workflow uploads service logs, JUnit reports and the MQTT response trace as `forecast-verification`. It does not start the simulator, detection-alert, event-store or Dashboard UI; those remain part of full-system QA. The same checks run automatically for relevant pushes to main.
