# Part D – Threat Model and NIST SP 800-82 Rev. 3 Control Mapping

Scope: the MQTT-based monitoring stack in this repository (simulator → Mosquitto → detection-alert → event store / Node-RED dashboard).
Approach: NIST SP 800-82 Rev. 3 treats an OT system as zones and conduits and selects safeguards from the SP 800-53 OT overlay. Threats are grouped with STRIDE, and likelihood and impact are rated Low/Medium/High in the style of SP 800-30.
Everything below comes from files in the repo as of branch `part-d/final-polish`. Docker is not installed on the authoring machine, so the compose stack was **not run**. The broker controls were checked live on 2026-11-28 against a native Mosquitto 2.1.2 broker using the shipped TLS config, ACL and password file; results are in §6 and in [part-d-qa-test-cases.md](part-d-qa-test-cases.md) (D-N-08, D-N-15 to D-N-22). Live MQTT ingest (`EventStoreMain ingest`, D-F-29) was verified the same day on plain 1883 and TLS 8883.

## 1. System overview and trust boundaries

```
 Host machine (developer laptop / lab PC)
 ┌──────────────────────────────────────────────────────────────────────────────┐
 │  Docker network "mhd-network"  (TB-1)                                        │
 │  ┌────────────┐ sensors/+/telemetry ┌─────────────┐ sensors/+/telemetry      │
 │  │ simulator  │────────────────────▶│  Mosquitto  │──────────────┐           │
 │  │ (Part A)   │  tcp:1883, user/pw  │  auth + ACL │              ▼           │
 │  └────────────┘                     │ 1883 plain  │       ┌──────────────┐   │
 │                                     │ 8883 TLS*   │◀──────│detection-alert│  │
 │  ┌────────────┐  sensors/#,alerts/# │             │alerts/│ (Part C)     │   │
 │  │ Node-RED   │◀────────────────────│             │ {id}  │ SQLite DB    │   │
 │  │ dashboard  │  tcp:1883, user/pw  └──────┬──────┘       └──────────────┘   │
 │  └─────┬──────┘                            │                                 │
 └────────┼───────────────────────────────────┼─────────────────────────────────┘
          │ :1880 (HTTP, no auth)  (TB-2)     │ :1883 / :8883* published  (TB-2)
          ▼                                   ▼
   Browser / operator                 Host-side MQTT clients
                                      (mosquitto_sub, local simulator)

   Offline (TB-3):  CSV files ──▶ EventStoreMain / CsvImporter ──▶ events.db (SQLite)
                                  DashboardDataProvider ──▶ JSON
   Live ingest (TB-1/TB-2): Mosquitto ──read-only user eventstore──▶ MqttEventIngestor ──▶ events.db
   * 8883 only with docker-compose.tls.yml
```

| Boundary | What crosses it | Main control |
|---|---|---|
| TB-1 Container ↔ broker (internal conduit) | Telemetry, alerts, forecasts over MQTT 1883 | Username/password plus per-user topic ACL (`config/mosquitto.conf`, `config/acl.conf`) |
| TB-2 Host/LAN ↔ containers | Published ports 1883, 1880 (8883 optional) | Broker auth; TLS on 8883; **none** on 1880 |
| TB-3 Files ↔ event store | Operator-supplied CSV files written into SQLite | Header and type checks, all-or-nothing import (`CsvImporter`, `EventStore`) |
| TB-1/2 → event store (live) | MQTT payloads from `sensors/+/telemetry` and `alerts/+` | Least-privilege `eventstore` ACL user (read-only); `MqttEventIngestor` validates JSON, skips malformed/unknown topics, ignores SAFE alerts and forecasts |

Note: the live dashboard is fed only by MQTT. It does not read the event store; `DashboardDataProvider` is an offline JSON API that the tests exercise.

### Assets

| ID | Asset | Location | Why it matters |
|---|---|---|---|
| A1 | Sensor telemetry | `sensors/+/telemetry` | Wrong data leads to missed or false overheating alarms |
| A2 | Alerts and forecasts | `alerts/#`, `forecasts/+` | Operators act on them; this is the safety-relevant output |
| A3 | Broker credentials | `config/pwfile` (git-ignored, hashed), compose env, `application.yaml`, `dashboard/flows*.json` | Whoever holds them can impersonate a service |
| A4 | TLS keys | `config/certs/` (git-ignored) | Broker identity on 8883 |
| A5 | Event databases | `events.db` (event store), `detection-alert/data/detection-alert.db` | Historical record for analysis and audit |
| A6 | Dashboard / HMI | Node-RED on :1880 (`/ui` and the editor) | The operator's view of the plant |
| A7 | Broker config and ACL | `config/*.conf` | Defines who may do what |

## 2. STRIDE threat table

L/I = likelihood / impact (L, M, H). "Impl." = whether the control is implemented: Yes, Partial, or No.

| ID | STRIDE | Threat | Component | L/I | Control(s) | Impl. | Evidence |
|---|---|---|---|---|---|---|---|
| T1 | S | Anonymous client connects and publishes fake telemetry | Broker | M/H | `allow_anonymous false`, password file | Yes | `config/mosquitto.conf`, `config/mosquitto-tls.conf`; test `shippedAclGivesEachServiceOnlyWhatItNeeds` (anonymous denied) |
| T2 | S | Authenticated but wrong service publishes fake alerts or telemetry (e.g. a compromised dashboard) | Broker ACL | M/H | Least-privilege ACL: only `simulator` writes telemetry, only `detector` writes alerts | Yes | `config/acl.conf`; `BrokerAclValidatorTest` (e.g. `simulatorCannotPublishAlerts`, `detectorCannotPublishTelemetry`, `dashboardReadOnlyAccess`); `PartDPipelineIntegrationTest` |
| T3 | S | Stolen default password reused (passwords are in the repo) | All MQTT clients | H/H | Hashed pwfile kept out of Git; per-service accounts | Partial | `.gitignore` (`config/pwfile`); but defaults appear in `config/generate-passwords.sh`, `docker-compose.yml`, `detection-alert/.../application.yaml`, `dashboard/flows_cred.json`, `dashboard/flows.json` |
| T4 | T | Telemetry or alerts modified in transit (MITM on LAN) | Conduits TB-1/TB-2 | M/H | TLS 1.2+ listener on 8883 with server cert | Partial | `config/mosquitto-tls.conf`, `docker-compose.tls.yml`, `config/generate-certs.sh`; no service uses 8883 yet, 1883 stays plaintext |
| T5 | T | Malformed or hostile CSV corrupts the event store | CsvImporter / EventStore | M/M | Required headers, typed parsing, whole-file reject, batch rollback | Yes | `CsvImporter.java`, `EventStore.java`; `CsvImporterEdgeCaseTest` (`nonNumericValueRejectsWholeFile`, `unknownSeverityRejectsWholeAlertFile`, …), `EventStoreEdgeCaseTest` (`failedReadingBatchIsRolledBack`) |
| T6 | T | SQL injection through `machine_id` or `reason` strings | EventStore | L/H | Parameterized `PreparedStatement` for every value | Yes | `EventStore.java` (no string-built SQL with user data); no dedicated injection test |
| T7 | T | XSS via alert text: alert `machineId`/`reason` rendered with `innerHTML` in the toast | Dashboard `ui_template` | L/M | Only `detector` can write `alerts/#` (ACL limits who can inject) | Partial | `dashboard/flows.json` (`toast()` uses `innerHTML`); `config/acl.conf` |
| T8 | T | Synthetic data shown as "LIVE": the dashboard's built-in generators (`Sim telemetry 2Hz`, `Sim alert 5s`) feed the same view as real MQTT data when enabled | Dashboard | L/M | Generators disabled by default (`"d": true` on both inject nodes) | Yes | `dashboard/flows.json` (inject nodes `sim-inject`, `sim-alert-inject`); anyone with editor access could still re-enable them in memory (T15); not yet checked on a live UI |
| T9 | R | A service denies it sent an alert; there's no per-message origin record | Broker / detection-alert | M/M | Connection logging with timestamps; separate account per service | Partial | `config/mosquitto.conf` (`connection_messages true`, `log_timestamp`); denied publishes are logged only at debug level, which isn't enabled |
| T10 | I | Eavesdropping on telemetry or credentials on 1883 | Conduit TB-2 | M/M | TLS on 8883 | Partial | Same as T4; 1883 is published on the host (`docker-compose.yml`) |
| T11 | I | Dashboard user reads all telemetry or alerts | Node-RED :1880 | M/L | None (no `httpNodeAuth`) | No | `dashboard/settings.js` |
| T12 | I | Event DB copied or read from disk | SQLite files | L/M | None (no encryption at rest; `*.db` not git-ignored) | No | `EventStore.java`, `.gitignore`; `detection-alert/data/` is currently untracked and not ignored |
| T13 | D | Message flood or oversized payloads exhaust broker or detector | Broker | M/H | None (no `max_connections`, `message_size_limit`/`max_packet_size`, or rate limit) | No | `config/mosquitto.conf` |
| T14 | D | Client-ID takeover: any authenticated user connects as `dashboard` and kicks off the real dashboard | Broker | L/M | None (`use_username_as_clientid` not set) | No | `dashboard/flows.json` (fixed `clientid: dashboard`), `config/mosquitto.conf` |
| T15 | E | Unauthenticated Node-RED editor or admin API lets anyone on :1880 change flows (e.g. publish as the dashboard user) | Node-RED | M/H | Read-only mounts of `flows.json`, `flows_cred.json`, `settings.js` (changes don't persist to disk) | Partial | `docker-compose.yml` (`:ro`); `dashboard/settings.js` has no `adminAuth` |
| T16 | E | Detector accepts incomplete JSON (missing numbers default to 0.0 and look "safe") | detection-alert | L/M | Typed Jackson mapping; parse errors dropped | Partial | `detection-alert/.../mqtt/MqttConfig.java`, `dto/SensorReading.java` (team code, not Part D) |

## 3. Control mapping (SP 800-82 Rev. 3 / SP 800-53 Rev. 5)

| Family / control | What we do | Threats | Status |
|---|---|---|---|
| **AC-3** Access Enforcement | Mosquitto `acl_file` enforced on every listener (`per_listener_settings false` in the TLS config) | T2 | Yes |
| **AC-6** Least Privilege | One account per role; write rights only where needed (`acl.conf`) | T2, T15 | Yes (broker), No (Node-RED editor) |
| **AC-4** Information Flow Enforcement | Topic separation: `sensors/` → `alerts/` / `forecasts/`; read-only dashboard | T2 | Yes |
| **IA-2 / IA-3** Identification & Authentication (users / devices) | `allow_anonymous false`; services log in with their own username | T1 | Yes (MQTT), No (dashboard HTTP) |
| **IA-5** Authenticator Management | `mosquitto_passwd` hashes; `pwfile` and `certs/` git-ignored; script warns to change defaults | T3 | Partial (defaults committed, no rotation) |
| **SC-7** Boundary Protection | Dedicated Docker network `mhd-network`; only 1883/1880 (+8883) published | T10, T11 | Partial (ports bound on all host interfaces) |
| **SC-8 / SC-8(1)** Transmission Confidentiality & Integrity | TLS listener 8883, `tls_version tlsv1.2`, SAN-checked server cert | T4, T10 | Partial (optional, internal 1883 plaintext) |
| **SC-12 / SC-17** Key & PKI Certificate Management | `generate-certs.sh`: private CA, 365-day certs, keys `chmod 600` | T4 | Partial (self-signed, no CRL or rotation) |
| **SC-24** Fail in Known State | Batch insert rollback; CSV parsed fully before insert | T5 | Yes |
| **SC-5** Denial-of-Service Protection | — | T13, T14 | No |
| **SC-28** Protection of Information at Rest | — | T12 | No |
| **AU-2 / AU-3 / AU-8 / AU-12** Audit events, content, timestamps, generation | Mosquitto logs connections, auth failures, warnings with ISO timestamps to stdout (`docker logs`); EventStoreMain prints import counts | T9 | Partial (no ACL-denial logging, no central log retention) |
| **SI-10** Information Input Validation | `CsvImporter`: required columns, numeric/enum parsing, unknown severity rejected, BOM handled, whole-file reject. `MqttEventIngestor`: UTF-8/JSON/field checks; SAFE and unknown topics skipped | T5, T6 | Yes for CSV and Part D MQTT ingest (no range/NaN checks); Partial for detection-alert MQTT (T16) |
| **SI-7** Software, Firmware & Information Integrity | Parameterized SQL; transactions | T5, T6 | Yes |
| **CM-2 / CM-6** Baseline & Configuration Settings | Broker and ACL configs version-controlled and mounted `:ro`; secure defaults (no anonymous) | T1, T2 | Yes |
| **CM-7** Least Functionality | Demo generators disabled by default in `flows.json`; Node-RED editor still enabled | T8, T15 | Partial |
| **SA-11** Developer Testing | 132 JUnit tests + JaCoCo (`docs/part-d-testing.md`); ACL tests run against the shipped `config/acl.conf`; MQTT ingest handler unit-tested | T2, T5 | Yes |
| **RA-3** Risk Assessment | This document | all | Yes |

## 4. Known gaps and residual risks

Each item was checked against the file named.

1. **Plaintext 1883 still open.** It's published to the host in `docker-compose.yml`. The TLS override adds 8883 but keeps 1883 (`docker-compose.tls.yml`). The simulator, detection-alert and Node-RED (`usetls: false` in `flows.json`) all use `tcp://mosquitto:1883`.
2. **Default passwords in Git.** `sim_pass_2024`, `detect_pass_2024`, `evt_pass_2024`, `dash_pass_2024` and `forecast_pass_2024` appear in `config/generate-passwords.sh`. They're repeated in `docker-compose.yml` (simulator env), `detection-alert/src/main/resources/application.yaml`, and `dashboard/flows_cred.json`. The duplicate inline `credentials` block was removed from `dashboard/flows.json` so Node-RED reads credentials only from `flows_cred.json` (keyed by `mhd-broker-cfg`). `credentialSecret: false` in `dashboard/settings.js` keeps that file unencrypted. Only the hashed `config/pwfile` is ignored.
3. **Self-signed CA, server-side TLS only.** `require_certificate false` means no client certificates. There's no CRL/OCSP and no pinning beyond trusting `ca.crt`. The CA private key is generated next to the server key in `config/certs/`, and certs expire after 365 days with no rotation process.
4. **Dashboard has no authentication.** `dashboard/settings.js` sets neither `adminAuth` nor `httpNodeAuth`, and there's no HTTPS. The flow editor, admin API and `/ui` are all open on :1880. The `:ro` mounts stop edits from persisting to disk but not from running in memory; this hasn't been verified at runtime.
5. **Synthetic data in the HMI (mitigated).** Two inject/function pairs in `dashboard/flows.json` can generate random telemetry and alerts every 0.5 s / 5 s, shown under the "LIVE" badge next to real data (T8). The inject nodes are now disabled by default (`"d": true`); they can still be re-enabled for a demo (see README) or by anyone with editor access (gap 4).
6. **`innerHTML` in the alert toast** (T7). It's only exploitable by whoever can publish to `alerts/#`, which the ACL limits to `detector`.
7. **No rate limiting or DoS limits.** There's no connection, message-size or inflight limit in `config/mosquitto.conf`, and fixed client IDs allow session takeover (T14).
8. **SQLite not encrypted.** Neither `events.db` nor `detection-alert.db` is encrypted, and `*.db` isn't in `.gitignore`. `detection-alert/data/detection-alert.db` currently shows up as untracked.
9. **Limited audit trail.** Broker logs go only to stdout. The `mosquitto-log` volume is mounted but unused because there's no `log_dest file`. Denied publishes or subscribes aren't logged at the enabled levels, and the event store keeps no import audit table.
10. **CSV validation is syntactic only.** `Double.parseDouble` accepts `NaN`/`Infinity`, and there are no physical-range checks or file-size limits.
11. **Config drift.** `acl.conf` defines a `forecaster` user. `generate-passwords.sh` and `pwfile-example` now include it (DEFECT-6, fixed), but no forecast service is in `docker-compose.yml` yet. Also, `config/mosquitto-tls.conf` uses `per_listener_settings`, which Mosquitto 2.1 marks as deprecated (removed in 3.0); the compose image is pinned to `eclipse-mosquitto:2.1.4-alpine` so Homebrew 2.1 password hashes work (2.0 could not decode them). The `eventstore` MQTT account is now used by `EventStoreMain ingest` / `MqttEventIngestor` (read-only ACL); it still is not wired into `docker-compose.yml` as a long-running service.

### Live MQTT ingest and untrusted payloads

The subscriber authenticates as `eventstore` (read-only on `alerts/#`, `sensors/#`, `forecasts/#` in `config/acl.conf`) — it cannot publish. Payloads are treated as untrusted: `MqttEventIngestor.handle` requires UTF-8 JSON with expected fields, converts telemetry °C→K at the boundary, uses receive time for alerts (no timestamp in the payload), stores only WARNING/CRITICAL, and logs/skips malformed, empty, non-UTF-8, or unknown-topic messages without crashing the callback. Verified live (D-F-29, 2026-11-28 ~17:00 PT): 1500 readings / 270 alerts (203 CRITICAL, 67 WARNING) matching detection-alert; malformed payloads skipped; ACL blocked a `simulator` alert publish; TLS 8883 stored a CRITICAL alert over TLSv1.3.

Gaps 1, 2, 11 and T16 involve code owned by other parts (`simulator/`, `detection-alert/`). They're recorded here rather than changed.

## 5. Recommended next steps (priority order)

1. Move internal clients to 8883 (or a TLS-only internal listener), then stop publishing 1883 on the host.
2. Replace the committed defaults with env vars or Docker secrets, and set a `credentialSecret`.
3. Add Node-RED `adminAuth` and `httpNodeAuth`, and disable the editor (`disableEditor: true`) or bind :1880 to `127.0.0.1`.
4. Switch `toast()` to `textContent`. (The dashboard demo generators are now disabled by default.)
5. Add `max_connections`, `message_size_limit`/`max_packet_size` and `use_username_as_clientid true` to the broker config.
6. Add `*.db` to `.gitignore`, and range checks to `CsvImporter`.

## 6. How to verify the implemented controls

Run these from the repo root. The unit tests run anywhere. The broker checks need a running broker and the Mosquitto clients: either the compose stack, or a native Mosquitto started as in the README section "Testing the broker without Docker".

The last column is the result on 2026-11-28. Broker rows were run against a native Mosquitto 2.1.2 broker with `config/mosquitto-tls.conf` (QA IDs in brackets); the Docker-only rows were not run.

| Control | Command | Expected result | Result (2026-11-28) |
|---|---|---|---|
| ACL least privilege (AC-3/6) | `./mvnw -q test -Dtest='BrokerAclValidator*Test,PartDPipelineIntegrationTest'` | All pass; the ACL tests load the real `config/acl.conf` | Pass |
| Input validation, rollback (SI-10, SC-24) | `./mvnw -q test -Dtest='CsvImporter*Test,EventStoreEdgeCaseTest'` | All pass | Pass |
| Full suite and coverage (SA-11) | `./mvnw clean verify` | 132 tests pass; report in `target/site/jacoco/index.html` | Pass |
| No anonymous access (IA-2) | `grep -n allow_anonymous config/*.conf` | `allow_anonymous false` in both configs | Pass |
| | `mosquitto_sub -h localhost -p 1883 -t '#'` | Connection refused: not authorised | Pass on 1883 and on 8883 over TLS (D-N-08); wrong password also refused (D-N-15) |
| ACL at runtime (AC-3) | `mosquitto_sub -h localhost -u simulator -P <pw> -t 'sensors/#'` | Subscription denied (simulator is write-only) | Not run |
| | `mosquitto_pub -h localhost -u dashboard -P <pw> -t alerts/m1 -m x` while a `detector`/`eventstore` subscriber watches `alerts/#` | Message never arrives | Pass for the same rule shape: `simulator` → `alerts/m1` and `dashboard` → `sensors/m1/telemetry` were not delivered, while an allowed publish was (D-N-16 to D-N-18) |
| Secrets kept out of Git (IA-5) | `git check-ignore -v config/pwfile config/certs/server.key` | Both matched by `.gitignore` | Pass (inspection of `.gitignore`) |
| TLS (SC-8) | `./config/generate-certs.sh && docker compose -f docker-compose.yml -f docker-compose.tls.yml up -d` | Broker listening on 8883 | Docker not run; the native broker listened on 8883 with the same config |
| | `mosquitto_sub --cafile config/certs/ca.crt -h localhost -p 8883 -u dashboard -P <pw> -t '#' -v` | Connects and receives telemetry | Pass: received over TLSv1.3, also via `127.0.0.1` (D-N-19); `openssl s_client` verify 0 (D-N-20); clients without the project CA rejected with "unknown ca" (D-N-21) |
| | `openssl s_client -connect localhost:8883 -CAfile config/certs/ca.crt -tls1_1 </dev/null` | Handshake fails (TLS 1.2 minimum) | Inconclusive: the client used refused TLS 1.1 itself (D-N-22) |
| | `openssl x509 -in config/certs/server.crt -noout -text \| grep -A1 'Subject Alternative'` | `localhost, mosquitto, 127.0.0.1` | Pass (D-N-05) |
| Audit logging (AU-2/12) | `docker logs mhd-mosquitto \| grep -E "New client\|not authorised"` | Timestamped connect and auth-failure lines | Docker not run; the native broker log showed the TLS handshake failures and cipher details |
| Live MQTT ingest (SI-10) | `EventStoreMain ingest` against native Mosquitto (plain 1883 + TLS 8883); simulator + detection-alert producers | Readings/WARNING/CRITICAL stored; SAFE ignored; malformed skipped; ACL-denied publishes not stored | Pass (live, D-F-29): 1500 readings, 270 alerts (203 CRITICAL / 67 WARNING) match detection-alert; TLS CRITICAL stored; 3 malformed skipped; `simulator`→`alerts/` dropped by ACL |
