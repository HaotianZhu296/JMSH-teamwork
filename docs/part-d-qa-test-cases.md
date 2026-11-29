# Part D – Phase 4 Testing / QA (draft)

Part D covers the secure MQTT broker setup (Mosquitto authentication, ACLs, TLS), the SQLite event store with CSV import, the dashboard data layer and the Node-RED dashboard. This is Part D's section of the team's Phase 4 Testing/QA document.

Requirement IDs come from the README, under "Progress So Far" (FR-1 … FR-10). Part D owns **FR-2**, **FR-7** and **FR-8**, plus the broker side of **FR-10**. Security non-functional requirements are labelled **NFR-SEC** here. They come from the NIST SP 800-82 mapping in [part-d-threat-model.md](part-d-threat-model.md).

All automated results below come from one `mvn clean verify` run on 2026-11-28 at 15:26 PST (BUILD SUCCESS). They were read from `target/surefire-reports/` and `target/site/jacoco/jacoco.csv`.

Live broker results (D-N-08, D-N-15 to D-N-22) come from one manual run on 2026-11-28 at 15:36 PT against a native Mosquitto 2.1.2 broker (Homebrew, macOS), not the Docker image. The broker used `config/mosquitto-tls.conf` (container paths rewritten to a temp folder, as in the README section "Testing the broker without Docker"), the shipped `config/acl.conf`, a `pwfile` made by `config/generate-passwords.sh` and certificates made by `config/generate-certs.sh`. The broker log was kept locally and isn't committed. The run's steps are labelled L1–L12 in the rows (not to be confused with threat IDs T1–T16 in the threat model). The non-TLS `config/mosquitto.conf` wasn't loaded live; it has the same auth and ACL lines.

Live MQTT ingest (D-F-29) was run later the same day (~17:00 PT) against the same native Mosquitto 2.1.2 setup (`config/mosquitto-tls.conf` + `config/acl.conf`, passwords from `config/generate-passwords.sh`). Results are in the D-F-29 row; the slow SIGTERM shutdown when the broker is already down is DEFECT-8.

---

## 1. Testing strategy

| Level | What we test | Tool | Why this level |
|---|---|---|---|
| **Unit** | Each Part D class on its own: `BrokerAclValidator`, `EventStore`, `CsvImporter`, `MqttEventIngestor`, `DashboardDataProvider`, `EventStoreMain`, model classes | JUnit 5, `@TempDir` for SQLite files | Most Part D logic is pure Java (ACL matching, SQL queries, CSV parsing, MQTT JSON handling, JSON building), so it can be tested quickly and repeatably without Docker. Edge-case classes (`*EdgeCaseTest`, `*RulesTest`) cover boundaries and bad input. Thin Paho wiring (`MqttIngestClient`) is excluded from JaCoCo (needs a live broker). |
| **Integration** | CSV file → `CsvImporter` → on-disk SQLite → close and reopen → `DashboardDataProvider` JSON. Also the real `config/acl.conf` loaded by the validator | JUnit 5 (`PartDPipelineIntegrationTest`) | This checks that the parts fit together on real files, not just in memory. It also catches config drift in the shipped ACL file. |
| **Config-level** | Mosquitto configs (`allow_anonymous`, `password_file`, `acl_file`, TLS listener settings), `.gitignore` for secrets, the hash format in `pwfile`, the TLS certificates made by `generate-certs.sh`, and the MQTT topics Node-RED subscribes to | Inspection, `openssl verify` / `openssl x509` | Fast checks that the shipped configuration says the right thing and that the certificates are valid. The live broker tests below then confirm the broker actually behaves that way. |
| **Manual – live broker** | A real Mosquitto broker running the shipped TLS config, ACL and password file: anonymous and wrong-password clients are refused, ACLs block out-of-role publishes, TLS on 8883 works only with the project CA; live `EventStoreMain ingest` stores telemetry/alerts | Native Mosquitto 2.1.2, `mosquitto_sub/pub`, `openssl s_client`, `EventStoreMain ingest` | Checks real broker enforcement, not just our reading of the config. Runs without Docker (D-N-08, D-N-15 to D-N-22, D-F-29). |
| **Manual system** | Full `docker compose` stack: simulator → broker → detection-alert → dashboard; the dashboard renders live data | `docker compose`, browser | Only these tests exercise the real deployment. Docker isn't installed on the test machine, so they are **written down but not run** (D-F-20, D-F-22; see §6). |
| **CI (regression)** | Same `mvn -B clean verify` on every push and pull request | GitHub Actions, Ubuntu, Temurin JDK 17 (`.github/workflows/ci.yml`) | Repeats the unit and integration suite on the target Java version (17) and keeps the JaCoCo report as a build artifact. |

Coverage goal: at least 90% line coverage on Part D classes (measured by JaCoCo). Every requirement in scope should have at least one test that maps to it.

## 2. Scope

**In scope (Part D):**

- **FR-2**: Broker authentication, topic ACLs and the optional TLS listener (`config/mosquitto.conf`, `config/mosquitto-tls.conf`, `config/acl.conf`, `config/generate-certs.sh`, `docker-compose.tls.yml`). ACL behaviour is tested through `BrokerAclValidator`, which reads the same `acl.conf` file that Mosquitto uses.
- **FR-7**: The event store (`EventStore`), CSV import (`CsvImporter`) and the CLI (`EventStoreMain`).
- **FR-8**: The dashboard data layer (`DashboardDataProvider` JSON contract) and the Node-RED dashboard (`dashboard/`).
- **FR-10 (broker side)**: Broker security is controlled only by config files (ACL file, password file, TLS override), with no code changes needed.
- **NFR-SEC**: Least privilege, deny by default, no anonymous access, hashed passwords, secrets kept out of Git, TLS certificate validity, rejection of malformed input, safe JSON output.
- **Performance**: Only what the unit suite can measure (time for a large batch insert).

**Out of scope (owned by teammates, tested in their sections):**

- FR-1: Sensor simulator (`simulator/`).
- FR-3 to FR-6: Detection service, rule checks, ML score and alert manager (`detection-alert/`).
- FR-5 / FR-9: Model training and offline evaluation (`training/`).
- FR-10 detection thresholds and alert settings (`detection-alert/` config).
- End-to-end latency targets (≤ 2 s detection, ≤ 5 s end to end). These need the full running stack (see the README roadmap).

## 3. Test environment

| Item | Value |
|---|---|
| Hardware / OS | Apple Silicon (aarch64) Mac. Darwin 27.2.0; Maven's JVM reports `mac os x` version 27.2.1 (`sw_vers` couldn't be run in this session) |
| JDK | OpenJDK 27 (Homebrew), compiling with `maven.compiler.release=17` |
| Build tool | Apache Maven 3.10.0 |
| Test framework | JUnit Jupiter 5.11.3, maven-surefire-plugin 3.5.2 |
| Coverage | JaCoCo 0.8.15 (`prepare-agent` + `report` in the `verify` phase) |
| Libraries under test | sqlite-jdbc 3.46.1.3, commons-csv 1.12.0, Gson 2.11.0 |
| TLS tooling | OpenSSL 4.1.0 (23 Oct 2026) |
| Broker | Compose image `eclipse-mosquitto:2.1.4-alpine` (matches Homebrew 2.1 pwfile hashes; Colima live check 2026-11-28). Earlier unit/QA live broker tests used **Mosquitto 2.1.2 (Homebrew) native broker; `mosquitto_pub`/`mosquitto_sub` clients; OpenSSL** (`s_client`), on `localhost` ports 1883 and 8883 |
| Containers | **Docker isn't installed**, so `docker compose` (broker + Node-RED + simulator + detection-alert) can't be run locally |
| CI | GitHub Actions `ubuntu-latest`, Temurin JDK 17, `mvn -B clean verify`. This branch hasn't been pushed, so there is no CI run for it yet |
| Test data | Small CSV fixtures written by each test into a JUnit `@TempDir` (simple and AI4I headers, a UTF-8 BOM, malformed rows). Generated objects such as the 5,000-reading batch. The real `config/acl.conf`. A throw-away CA and server certificate made by `config/generate-certs.sh /tmp/partd-qa/certs` |

## 4. Test cases

Status values: **Pass** = run and passed. **Pass (live)** = passed against a real native Mosquitto broker. **Pass (inspection)** = checked by reading the config, not by running a broker. **Inconclusive** = run, but the tool couldn't produce the situation being tested. **Not run** = written but not executed, with the reason. **Fail** = run and failed. **Fixed** = failed on the first run, then fixed and re-checked by inspection. The problem found in D-F-21 is listed as DEFECT-7 in §5; the ingest shutdown hang is DEFECT-8.

### 4.1 Functional test cases

| ID | Description | Req. | Test (class#method) | Expected | Observed | Status |
|---|---|---|---|---|---|---|
| D-F-01 | Shipped ACL gives each service the access its role needs | FR-2 | `BrokerAclValidatorTest#simulatorCanPublishTelemetry`, `#detectorCanReadTelemetry`, `#detectorCanPublishAlerts`, `#forecasterCanReadSensorsAndWriteForecasts`, `#eventstoreCanReadAlertsAndSensors`, `#dashboardReadOnlyAccess` | Each allowed publish/subscribe returns `true` | 6/6 passed | Pass |
| D-F-02 | ACL file parsing: all keywords, comments, whitespace, reload, empty or missing file, `topic` before any `user` | FR-2, FR-10 | `BrokerAclValidatorRulesTest#parsesAllPermissionKeywords`, `#ignoresCommentsBlankLinesAndExtraWhitespace`, `#reloadingReplacesOldRules`, `#entriesListIsReadOnly`, `#emptyFileGivesNoEntriesAndDeniesEverything`, `#missingAclFileThrowsIOException`, `#topicBeforeAnyUserLineIsIgnored` | Rules match the file. Reloading replaces the old rules. A missing file throws `IOException` | 7/7 passed | Pass |
| D-F-03 | Permission meaning: read vs write vs readwrite, rules scoped per user, user names case-sensitive | FR-2 | `BrokerAclValidatorRulesTest#readDoesNotImplyWriteAndWriteDoesNotImplyRead`, `#readwriteAllowsBoth`, `#rulesOfOneUserDoNotLeakToAnother`, `#userNamesAreCaseSensitive` | `read` doesn't allow publishing, `write` doesn't allow subscribing, and one user's rules never apply to another user | 4/4 passed | Pass |
| D-F-04 | MQTT topic wildcard matching (`+`, `#`, both combined, exact match) | FR-2 | `BrokerAclValidatorTest#topicMatchesExact`, `#topicMatchesSingleLevelPlus`, `#topicMatchesWildcardHash`; `BrokerAclValidatorRulesTest#plusMatchesExactlyOneLevel`, `#bareHashMatchesEverything`, `#plusAndHashCanBeCombined`, `#hashDoesNotMatchSimilarPrefix`, `#exactPatternDoesNotMatchLongerOrShorterTopic` | Matches the MQTT spec: `+` = exactly one level, `#` = zero or more trailing levels, `sensors/#` doesn't match `sensorsX/...` | 8/8 passed (regression test for DEFECT-2) | Pass |
| D-F-05 | Insert and count readings, scores and alerts. A reading keeps every field after a round trip | FR-7 | `EventStoreTest#insertAndCountReadings`, `#insertAndCountScores`, `#insertAndCountAlerts`, `#emptyStoreHasZeroCounts`; `EventStoreEdgeCaseTest#readingRoundTripKeepsAllFields` | Counts go up by one per insert, and all fields come back unchanged | 5/5 passed | Pass |
| D-F-06 | Batch inserts (empty, normal and 5,000 rows) | FR-7 | `EventStoreTest#batchInsert`, `#batchInsertScores`; `EventStoreEdgeCaseTest#emptyBatchesInsertNothing`, `#largeBatchIsFullyInserted` | Every row in the batch is stored. An empty batch is a no-op | 4/4 passed | Pass |
| D-F-07 | A failed batch is rolled back completely | FR-7 | `EventStoreEdgeCaseTest#failedReadingBatchIsRolledBack`, `#failedScoreBatchIsRolledBack` | No rows from a failed batch are stored | 2/2 passed (regression test for DEFECT-3) | Pass |
| D-F-08 | Queries: filter by machine, newest first, limit (0 / normal / larger than row count / negative), unknown machine, empty store, distinct machine IDs | FR-7, FR-8 | `EventStoreTest#getRecentReadingsFiltersByMachine`, `#getRecentScoresFiltersByMachine`, `#getRecentAlertsOrdersByTimestampDesc`, `#recentReadingsLimitWorks`, `#getMachineIdsReturnsSorted`; `EventStoreEdgeCaseTest#readingsAreNewestFirstRegardlessOfInsertOrder`, `#alertsFromAllMachinesAreReturnedNewestFirst`, `#limitReturnsTheNewestRows`, `#limitLargerThanRowCountReturnsAllRows`, `#zeroLimitReturnsNothing`, `#negativeLimitMeansNoLimitInSqlite`, `#unknownMachineReturnsEmptyList`, `#queriesOnEmptyStoreReturnEmptyLists`, `#machineIdsAreDistinctAndOnlyComeFromReadings` | The newest N rows for the right machine, sorted newest first. Empty lists, not errors, when nothing matches | 14/14 passed | Pass |
| D-F-09 | Data is still there after closing and reopening. `close` is safe to call twice. A bad DB path fails | FR-7 | `EventStoreEdgeCaseTest#dataSurvivesReopen`, `#closeTwiceIsSafeAndUseAfterCloseFails`, `#openingStoreInMissingDirectoryFails` | Rows are still there after reopening. Using the store after `close` throws `SQLException` | 3/3 passed | Pass |
| D-F-10 | CSV import of readings: simple headers, AI4I headers, timestamp/machine columns, UTF-8 BOM, lenient headers | FR-7 | `CsvImporterTest#importReadingsWithSimpleHeaders`, `#importReadingsWithAi4iHeaders`, `#importReadingsWithTimestampAndMachineId`, `#importReadingsWithBom`; `CsvImporterEdgeCaseTest#headerCaseWhitespaceAndExtraColumnsAreTolerated`, `#machineIdColumnOverridesDefault`, `#generatedTimestampsAreOneSecondApartInFileOrder`, `#bomReaderHandlesEmptyFile`, `#bomReaderKeepsFirstCharWhenNoBom` | All rows imported with the correct values. Without a timestamp column, timestamps are 1 s apart in file order | 9/9 passed | Pass |
| D-F-11 | CSV import of alerts and scores | FR-7 | `CsvImporterTest#importAlerts`, `#importScores`; `CsvImporterEdgeCaseTest#scoreValuesAreStoredExactly`, `#alertSeverityIsCaseInsensitive` | Alerts and scores are stored exactly. Severity is parsed case-insensitively | 4/4 passed | Pass |
| D-F-12 | Empty or header-only CSV | FR-7 | `CsvImporterEdgeCaseTest#emptyFileImportsNothing`, `#headerOnlyFileImportsNothing` | 0 rows imported, no exception | 2/2 passed | Pass |
| D-F-13 | Event store CLI: `import-*`, `summary`, `recent-alerts` / `recent-*` on full and empty databases | FR-7 | `EventStoreMainTest#importCommandsThenSummaryAndRecentQueries`, `#recentQueriesOnEmptyDatabasePrintPlaceholders` | Correct counts and rows printed. Placeholder text when the database is empty | 2/2 passed | Pass |
| D-F-14 | Dashboard summary JSON (counts, sorted machine list, empty store) | FR-8 | `DashboardDataProviderTest#summaryJsonHasExpectedFields`, `#summaryJsonIncludesScoreCount`; `DashboardDataProviderEdgeCaseTest#summaryListsMachinesSorted`, `#emptyStoreSummaryHasZerosAndEmptyMachineList` | `readingCount`, `scoreCount`, `alertCount`, `machineIds` are correct | 4/4 passed | Pass |
| D-F-15 | Dashboard JSON for recent readings, scores and alerts (limits, ordering, unknown machine, empty store) | FR-8 | `DashboardDataProviderTest#recentReadingsJsonReturnsCorrectData`, `#recentScoresJsonReturnsCorrectData`, `#recentAlertsJsonReturnsCorrectData`, `#emptyStoreReturnsEmptyArrays`; `DashboardDataProviderEdgeCaseTest#unknownMachineGivesEmptyArray`, `#limitAndNewestFirstOrderArePassedThrough` | JSON arrays with the right rows, newest first. `[]` when nothing matches | 6/6 passed | Pass |
| D-F-16 | JSON field contract that the dashboard relies on | FR-8 | `DashboardDataProviderEdgeCaseTest#readingJsonHasExactlyTheDocumentedFields`, `#alertJsonHasExactlyTheDocumentedFields` | Reading JSON keys are exactly `timestamp, machineId, airTempK, processTempK, rpm, torqueNm, toolWearMin, tempDiffK`. Alert JSON keys are exactly `timestamp, machineId, severity, reason, detector` | 2/2 passed | Pass |
| D-F-17 | Model: temperature difference and `toString` | FR-7, FR-8 | `SensorReadingTest#tempDiffIsProcessMinusAir`, `#toStringShowsKeyValues` | `tempDiff = process − air` | 2/2 passed | Pass |
| D-F-18 | End-to-end Part D pipeline: CSV files → importer → on-disk SQLite → reopen → dashboard JSON | FR-7, FR-8 | `PartDPipelineIntegrationTest#csvToStoreToDashboardEndToEnd` | Data imported from CSV shows up in the dashboard JSON after the database is reopened | 1/1 passed | Pass |
| D-F-19 | TLS is turned on through config only: the override replaces `mosquitto.conf` with `mosquitto-tls.conf` at the same path and mounts `config/certs` | FR-10, FR-2 | Inspection of `docker-compose.tls.yml`, `config/mosquitto-tls.conf` | No code or image change is needed. Port 8883 is published | Override mounts `./config/mosquitto-tls.conf:/mosquitto/config/mosquitto.conf:ro` and `./config/certs:/mosquitto/certs:ro`, and publishes `8883:8883` | Pass (inspection) |
| D-F-20 | Live dashboard: open `http://localhost:1880/ui` with the stack running. The telemetry chart, gauge and alert feed update from MQTT | FR-8 | Manual: `docker compose up -d`, then check in a browser | Charts update from `sensors/+/telemetry`, and alerts from `alerts/#` appear in the feed | – | Not run (requires Docker) |
| D-F-21 | Dashboard shows only real data from the broker | FR-8 | Inspection of `dashboard/flows.json` | Only `mqtt in` nodes feed the dashboard template | First run: two **enabled** demo generators (`Sim telemetry 2Hz` → `Gen telemetry`, `Sim alert 5s` → `Gen alert`) also fed `dashboard-tpl` with random `motor-01`/`motor-02` data (DEFECT-7). Re-check: both inject nodes now have `"d": true`, so only the `mqtt in` nodes send data. The two `Gen …` function nodes are still wired but get no input | Fixed – generators disabled; re-verify visually with Docker |
| D-F-22 | Full stack works end to end: simulator → broker → detection-alert → dashboard | FR-2, FR-7, FR-8 (with FR-1, FR-3–FR-6) | Manual: `docker compose up -d`, then follow `docker compose logs` | Services connect with their own accounts, and alerts reach the dashboard | – | Not run (requires Docker) |
| D-F-23 | Dashboard routes MQTT by topic: forecasts never create alerts/toasts/score points; alerts WARNING creates a row; telemetry updates gauge | FR-8 | `node dashboard/test-routing.js` (extracts `decideRoute` from `flows.json`) | Forecast topic → forecast lines only; alerts WARNING → row + toast; telemetry → gauge; SAFE → no toast; inject nodes still `"d": true`; no inline broker credentials in `flows.json` | Run after Step 10: script printed `OK: topic routing, SAFE no-toast, telemetry, credentials, generators disabled` | Pass |
| D-F-24 | Broker credentials are not duplicated in `flows.json` | NFR-SEC, FR-8 | Inspection of `dashboard/flows.json` + `flows_cred.json`; also asserted by `test-routing.js` | Credentials only under `mhd-broker-cfg` in `flows_cred.json`; broker `clientid` empty (Node-RED auto-generates) | Inline `credentials` block removed; `flows_cred.json` still has the same node id key | Pass (inspection) |
| D-F-25 | MQTT ingest: valid telemetry → reading stored with °C→K | FR-7 | `MqttEventIngestorTest#validTelemetryIsStoredWithCelsiusToKelvin` | Air/process temps stored as K (= °C + 273.15); rpm/torque/toolWear unchanged | Observed from unit run | Pass |
| D-F-26 | MQTT ingest: WARNING/CRITICAL alerts stored; SAFE ignored; reasons joined | FR-7 | `MqttEventIngestorTest#warningAndCriticalAlertsAreStoredWithReceiveTime`, `#safeAlertIsNotStored`, `#reasonJoiningUsesSemicolonSpace` | Alert rows use receive time; `detector_name=detection-alert`; `modelScore` → scores table; SAFE not stored; reasons joined with `"; "` | Observed from unit run | Pass |
| D-F-27 | MQTT ingest: malformed / missing fields / unknown topic / bad payload / duplicate redelivery | FR-7 | `MqttEventIngestorTest#malformedJsonIsSkipped`, `#missingMachineIdIsSkipped`, `#unknownTopicIsIgnored`, `#emptyAndNonUtf8PayloadAreSkipped`, `#duplicateRedeliveryIsDropped`, `#topicHelpersRecognizeShapes` | Skip or ignore without crashing; QoS-1 duplicate (same machineId/profileId/sampleIndex) dropped | Observed from unit run | Pass |
| D-F-28 | CSV import accepts detection-alert `evaluations` export (°C + alert_status) | FR-7 | `CsvImporterTest#importReadingsFromDetectionAlertCelsiusExport`, `#importAlertsFromDetectionAlertExportSkipsSafe`; `CsvImporterEdgeCaseTest#camelCaseCelsiusHeadersConvertToKelvin`, `#detectionAlertExportWithoutMachineIdUsesDefault` | Readings converted °C→K; SAFE alerts skipped; reasons `;;` → `"; "`; default machine id when column missing | Observed from unit run | Pass |
| D-F-29 | Live broker: `EventStoreMain ingest` stores telemetry and alerts from Mosquitto | FR-7 | Manual (~17:00 PT, 2026-11-28): native Mosquitto 2.1.2 with `config/mosquitto-tls.conf` + `config/acl.conf`, passwords from `config/generate-passwords.sh`. (1) Plain 1883: simulator (real dataset, profile 57, 1500 readings @ 20 ms) + detection-alert (main jar, user `detector`) + `EventStoreMain ingest` as `eventstore`. (2) TLS 8883: `ingest` with `ssl://localhost:8883` and a PKCS12 truststore from `config/certs/ca.crt` (`-Djavax.net.ssl.trustStore` via `MAVEN_OPTS`); `detector` publishes over TLS. (3) Malformed alert payloads from `detector` to `alerts/motor-09`. (4) Alert publish by user `simulator` to `alerts/motor-09` | Readings and WARNING/CRITICAL alerts stored; SAFE ignored; malformed skipped without crash; ACL-denied publish not stored | (1) `events.db`: readings=1500, alerts=270 (203 CRITICAL, 67 WARNING), scores=270; detection-alert SQLite: 1500 evaluations (203 CRITICAL / 67 WARNING / 1230 SAFE) — alert counts match; skipped=0; no `not authorised` in broker log. (2) Connected over TLSv1.3; stored one CRITICAL alert from `detector`. (3) `[1,2]`, `not json`, `{"machineId":{"a":1},…}` logged and skipped (skipped=3); subscriber kept running. (4) Broker ACL dropped the `simulator` publish; nothing stored. Known limitation: SIGTERM hang when broker already down (DEFECT-8) | Pass (live) |

### 4.2 Non-functional and security test cases

| ID | Description | Req. | Test / method | Expected | Observed | Status |
|---|---|---|---|---|---|---|
| D-N-01 | ACL denies out-of-role access in the shipped `acl.conf` (least privilege) | NFR-SEC, FR-2 | `BrokerAclValidatorTest#simulatorCannotPublishAlerts`, `#simulatorCannotReadAnything`, `#detectorCannotPublishTelemetry`, `#dashboardReadOnlyAccess`; `PartDPipelineIntegrationTest#shippedAclGivesEachServiceOnlyWhatItNeeds` | Only the simulator may publish telemetry, only the detector may publish alerts, and the dashboard can't publish | 5/5 passed | Pass |
| D-N-02 | Deny by default: unknown, `null` and `anonymous` users get nothing. An explicit `deny` beats a broader grant | NFR-SEC, FR-2 | `BrokerAclValidatorRulesTest#unknownUserIsDenied`, `#nullUserOrTopicIsDenied`, `#denyRuleOverridesBroaderGrant`, `#emptyFileGivesNoEntriesAndDeniesEverything`; anonymous checks in `PartDPipelineIntegrationTest#shippedAclGivesEachServiceOnlyWhatItNeeds` | All denied, no exception | 4/4 passed, plus the anonymous checks in the integration test. The empty-file test is also listed in D-F-02. Regression test for DEFECT-1 and DEFECT-2 | Pass |
| D-N-03 | Anonymous clients rejected on every listener | NFR-SEC, FR-2 | Inspection of `config/mosquitto.conf`, `config/mosquitto-tls.conf` | `allow_anonymous false` and `password_file` set. With TLS, the settings also apply to 8883 | Both files have `allow_anonymous false` and `password_file /mosquitto/config/pwfile`. The TLS config has `per_listener_settings false`, so the global settings cover 1883 and 8883. Confirmed live for the TLS config in D-N-08 | Pass (inspection; live for `mosquitto-tls.conf`) |
| D-N-04 | Passwords stored hashed and kept out of Git | NFR-SEC, FR-2 | Inspection: hash prefix of each `config/pwfile` entry; `.gitignore`; `git ls-files config` | PBKDF2 (`$7$`) hashes. `pwfile`, `config/certs/` and `*.key` are ignored | 4 entries (`simulator`, `detector`, `eventstore`, `dashboard`), all `$7$`. `.gitignore` lists `config/pwfile`, `config/certs/`, `*.key`. Only `pwfile-example` is tracked. First run: **no `forecaster` entry** even though `acl.conf` defines one (DEFECT-6; also seen in the live broker run). Re-check: `generate-passwords.sh` now creates `forecaster` and `pwfile-example` lists it (script syntax-checked with `bash -n`; the local `pwfile` wasn't regenerated) | Pass (DEFECT-6 fixed) |
| D-N-05 | TLS server certificate made by `generate-certs.sh` is valid for the broker hostnames | NFR-SEC, FR-2 | `bash config/generate-certs.sh /tmp/partd-qa/certs`; `openssl verify -CAfile ca.crt server.crt`; `openssl x509 -noout -subject -issuer -ext subjectAltName,extendedKeyUsage -dates` | Verify `OK`. SAN includes `localhost`, `mosquitto`, `127.0.0.1`. EKU = serverAuth | `server.crt: OK`. Subject `CN=mosquitto`, issuer `CN=MHD-CA`. SAN `DNS:localhost, DNS:mosquitto, IP Address:127.0.0.1`. EKU `TLS Web Server Authentication`. Valid 2026-11-28 → 2027-11-28 (365 days) | Pass |
| D-N-06 | TLS negative test: the server certificate is rejected when checked against a different CA | NFR-SEC, FR-2 | Self-signed `rogue.crt`, then `openssl verify -CAfile rogue.crt server.crt` | Verification fails | `error 20 at 0 depth lookup: unable to get local issuer certificate … verification failed` | Pass |
| D-N-07 | TLS listener settings and key handling | NFR-SEC, FR-2 | Inspection of `config/mosquitto-tls.conf`, `config/generate-certs.sh` | TLS 1.2 minimum, CA/cert/key paths set, private keys `chmod 600`, generated certs git-ignored | `listener 8883`, `tls_version tlsv1.2`, `cafile/certfile/keyfile` under `/mosquitto/certs/`, `require_certificate false` (server-side TLS plus password). Script runs `chmod 600` on both keys under `set -euo pipefail`. Output folder `config/certs/` is ignored | Pass (inspection) |
| D-N-08 | Live broker: anonymous clients are refused on both listeners (L1, L10) | NFR-SEC, FR-2 | Native broker. `mosquitto_sub` with no username on 1883, then on 8883 with `--cafile ca.crt` | Connection refused, not authorised | 1883: refused "not authorised" (rc 5). 8883 over TLS: refused "not authorised" | Pass |
| D-N-09 | Dashboard MQTT client has the least privilege it needs | NFR-SEC, FR-8 | Inspection of `dashboard/flows.json` against `acl.conf` | Connects as `dashboard`, has only `mqtt in` nodes, and every topic is inside its read-only ACL | User `dashboard`. 3 `mqtt in` nodes (`sensors/+/telemetry`, `alerts/#`, `forecasts/+`), all covered by `read sensors/#`, `read alerts/#`, `read forecasts/#`. No `mqtt out` nodes | Pass (inspection) |
| D-N-10 | Malformed CSV is rejected **without a partial import** | NFR (robustness), FR-7 | `CsvImporterEdgeCaseTest#missingFileThrowsIOException`, `#missingRequiredColumnIsReportedByName`, `#alertFileMissingColumnIsRejected`, `#rowWithTooFewValuesIsRejected`, `#nonNumericValueRejectsWholeFile`, `#nonNumericTimestampIsRejected`, `#emptyNumericValueIsRejected`, `#unknownSeverityRejectsWholeAlertFile`, `#nonNumericScoreRejectsWholeScoreFile` | A clear exception (the message names the missing column). Row count is still 0 afterwards | 9/9 passed (regression test for DEFECT-4) | Pass |
| D-N-11 | Invalid records are rejected by database constraints | NFR (data integrity), FR-7 | `EventStoreEdgeCaseTest#nullMachineIdIsRejectedByDatabase`, `#alertWithNullSeverityThrows`, `#scoreWithNullModelIsRejected` | An exception is thrown and nothing is stored | 3/3 passed | Pass |
| D-N-12 | Safe output: special characters in an alert reason are escaped as valid JSON. A closed store reports an error instead of returning bad data | NFR-SEC, FR-8 | `DashboardDataProviderEdgeCaseTest#specialCharactersInReasonAreEscapedAsValidJson`, `#closedStoreSurfacesSqlException` | JSON parses back to the original string. `SQLException` is thrown | 2/2 passed | Pass |
| D-N-13 | Batch insert performance | NFR (performance), FR-7 | `EventStoreEdgeCaseTest#largeBatchIsFullyInserted` (5,000 readings into an on-disk SQLite file, then count and distinct-machine query) | Finishes well under 1 s on a laptop (informal target; there's no formal Part D target) | 0.010 s (surefire `time`, one run, includes the queries) | Pass (informal) |
| D-N-14 | Builds against the Java 17 API on a newer JDK | NFR (portability) | `mvn clean verify` with `maven.compiler.release=17` on JDK 27. CI on JDK 17 | Compiles and all tests pass | Local: BUILD SUCCESS. CI: no run for this branch yet (not pushed) | Pass (local); CI pending |
| D-N-15 | Live broker: wrong password is refused (L2) | NFR-SEC, FR-2 | `mosquitto_pub -u simulator -P <wrong>` on 1883 | Connection refused | Refused (rc 5) | Pass |
| D-N-16 | Live broker: an allowed publish is delivered (positive control for D-N-17/18) (L3) | FR-2 | `dashboard` subscribes `sensors/#`; `simulator` publishes `sensors/m1/telemetry` on 1883 | Message received | Received | Pass |
| D-N-17 | Live broker ACL: `simulator` can't publish alerts (L4) | NFR-SEC, FR-2 | `dashboard` subscribes `alerts/#`; `simulator` publishes `alerts/m1` on 1883 | Not delivered | Nothing delivered before the subscriber timed out | Pass |
| D-N-18 | Live broker ACL: read-only `dashboard` can't publish (L5) | NFR-SEC, FR-2 | `detector` subscribes `sensors/#`; `dashboard` publishes `sensors/m1/telemetry` on 1883 | Not delivered | Nothing delivered | Pass |
| D-N-19 | Live broker TLS: authenticated publish/subscribe over 8883 with the project CA, by hostname and by IP (L6, L7) | NFR-SEC, FR-2 | `dashboard` subscribes `alerts/#` and `detector` publishes `alerts/m1`, both with `--cafile ca.crt -p 8883`; repeated with `-h 127.0.0.1` | Message received; certificate accepted for `localhost` and the SAN IP | Received. Broker log shows TLSv1.3, `TLS_AES_256_GCM_SHA384`. `-h 127.0.0.1` also works (SAN IP) | Pass |
| D-N-20 | Live broker TLS: certificate chain check with OpenSSL (L12) | NFR-SEC, FR-2 | `openssl s_client -CAfile ca.crt -connect localhost:8883` | Verify OK | `Verify return code: 0 (ok)`, TLSv1.3 | Pass |
| D-N-21 | Live broker TLS negative: a client that doesn't trust the project CA can't connect (L8, L9) | NFR-SEC, FR-2 | TLS client without `ca.crt`; TLS client with a different self-signed CA | Handshake fails | Both fail. Broker log: "tlsv1 alert unknown ca" | Pass |
| D-N-22 | Live broker TLS: a TLS 1.1 client is refused (`tls_version tlsv1.2`) (L11) | NFR-SEC, FR-2 | `mosquitto_pub --tls-version tlsv1.1 …` | Handshake refused by the broker | The client itself refused to set the TLS options (rc 1), so nothing reached the broker. Server-side downgrade wasn't tested with this client | Inconclusive |

### 4.3 Automated suite summary

`mvn clean verify`, 2026-11-28 (after MQTT ingest + detection-alert CSV support): **132 tests, 0 failures, 0 errors, 0 skipped**. No `@Disabled` tests in `src/test`.

| Test class | Tests | Failures / Errors / Skipped |
|---|---|---|
| `security.BrokerAclValidatorTest` | 12 | 0 / 0 / 0 |
| `security.BrokerAclValidatorRulesTest` | 19 | 0 / 0 / 0 |
| `store.EventStoreTest` | 11 | 0 / 0 / 0 |
| `store.EventStoreEdgeCaseTest` | 20 | 0 / 0 / 0 |
| `store.CsvImporterTest` | 8 | 0 / 0 / 0 |
| `store.CsvImporterEdgeCaseTest` | 23 | 0 / 0 / 0 |
| `store.EventStoreMainTest` | 5 | 0 / 0 / 0 |
| `store.MqttEventIngestorTest` | 15 | 0 / 0 / 0 |
| `dashboard.DashboardDataProviderTest` | 6 | 0 / 0 / 0 |
| `dashboard.DashboardDataProviderEdgeCaseTest` | 8 | 0 / 0 / 0 |
| `model.SensorReadingTest` | 3 | 0 / 0 / 0 |
| `PartDPipelineIntegrationTest` | 2 | 0 / 0 / 0 |
| **Total** | **132** | **0 / 0 / 0** |

JaCoCo coverage per class (from `target/site/jacoco/jacoco.csv`; `MqttIngestClient` excluded):

| Class | Line coverage | Branch coverage |
|---|---|---|
| `BrokerAclValidator` (+ `Permission`, `AclEntry`) | 100% (47/47) | 97.9% (47/48) |
| `EventStore` | 100% (138/138) | 93.8% (15/16) |
| `CsvImporter` | 100% (126/126) | 92.3% (48/52) |
| `MqttEventIngestor` (+ `Outcome`) | 100% (111/111) | 81.4% (57/70) |
| `DashboardDataProvider` | 100% (52/52) | 100% (8/8) |
| `EventStoreMain` | 68.6% (72/105) | 64.3% (36/56) |
| `SensorReading` | 100% (20/20) | n/a |
| `AlertRecord` (+ `Severity`) | 100% (14/14) | n/a |
| `AnomalyScore` | 100% (12/12) | n/a |
| **Total** | **94.7% (594/627)** | **84.1% (212/252)** |

`EventStoreMain` misses are mostly `System.exit` usage/unknown-command paths and the `ingest` CLI branch (broker I/O is in excluded `MqttIngestClient`). Live broker ingest is D-F-29 (Pass (live)).

Manual and config-level checks: 19 rows run.

- Config-level (9): D-F-19, D-N-03 to D-N-07, D-N-09, D-N-14 local, D-F-21. 8 passed (D-N-04 found DEFECT-6, now fixed). D-F-21 failed on the first run and is now fixed (DEFECT-7), pending a visual re-check with Docker.
- Live broker (10): D-N-08, D-N-15 to D-N-22, D-F-29. 9 passed (including D-F-29 Pass (live)), 1 inconclusive (D-N-22, TLS 1.1 downgrade).
- Total: 17 passed, 1 fixed, 1 inconclusive. 2 rows not run because they need Docker (D-F-20, D-F-22). Open low-severity item: DEFECT-8 (ingest SIGTERM hang when broker is already down).

## 5. Defects found

DEFECT-1 to DEFECT-5 were found while writing the expanded tests (commit `c202667`, "Add JaCoCo coverage and expand Part D unit/integration tests"; details in [part-d-testing.md](part-d-testing.md)). DEFECT-6 and DEFECT-7 were found while preparing this document.

| ID | Component | Problem | Found by | Status |
|---|---|---|---|---|
| DEFECT-1 | `BrokerAclValidator` | `topic deny …` lines were parsed but then ignored, so a broader grant still allowed access. In Mosquitto, deny wins. | `BrokerAclValidatorRulesTest#denyRuleOverridesBroaderGrant` | **Fixed** (`c202667`): a matching deny rule now always denies |
| DEFECT-2 | `BrokerAclValidator` | Wildcard matching failed for a bare `#` and for mixed filters like `sensors/+/#`. A `null` topic threw a `NullPointerException`. | `#bareHashMatchesEverything`, `#plusAndHashCanBeCombined`, `#nullUserOrTopicIsDenied` | **Fixed** (`c202667`): matching now compares one level at a time, and a null user or topic is denied |
| DEFECT-3 | `EventStore` | A failed `insertReadingsBatch` / `insertScoresBatch` didn't roll back. `setAutoCommit(true)` in `finally` then committed the rows before the bad one. | `EventStoreEdgeCaseTest#failedReadingBatchIsRolledBack`, `#failedScoreBatchIsRolledBack` | **Fixed** (`c202667`): roll back on `SQLException`, then rethrow |
| DEFECT-4 | `CsvImporter` | Alerts and scores were inserted one row at a time, so a bad row partway through left a partial import. | `CsvImporterEdgeCaseTest#unknownSeverityRejectsWholeAlertFile`, `#nonNumericScoreRejectsWholeScoreFile` | **Fixed** (`c202667`): the whole file is parsed first, then inserted |
| DEFECT-5 | `EventStoreMain` | The usage text says `summary [db_path]` and `recent-alerts [limit] [db_path]` take optional arguments, but `args.length < 2` makes them print usage and exit when no arguments are given. | Code review while writing `EventStoreMainTest` | **Fixed**. CLI now requires only the command name for those two; default db is `events.db`. Covered by `EventStoreMainTest#summaryAndRecentAlertsWithNoArgsUseDefaultDb` |
| DEFECT-6 | `config/generate-passwords.sh`, `config/pwfile` | `acl.conf` grants a `forecaster` user, but no password is created for it, so a forecast service couldn't log in. | D-N-04 inspection (also gap 11 in the threat model); seen again in the live broker run | **Fixed**: `generate-passwords.sh` now creates `forecaster` (`forecast_pass_2024`) and `pwfile-example` lists it. Re-run the script to regenerate `pwfile`. No service uses this account yet |
| DEFECT-7 | `dashboard/flows.json` | Two enabled demo generators (`sim-inject` every 0.5 s, `sim-alert-inject` every 5 s) send random telemetry and alerts into the dashboard template next to real MQTT data. Live users would see made-up `motor-01`/`motor-02` values and alerts. | D-F-21 inspection | **Fixed – generators disabled; re-verify visually with Docker.** Both inject nodes now have `"d": true` (re-enable steps in the README). Still to do: check the live UI with Docker (D-F-20) |
| DEFECT-8 | `EventStoreMain` / Paho ingest shutdown | When the broker is stopped first, `ingest` does not exit on SIGTERM for 30+ s because Paho `disconnect` in the shutdown hook blocks. With the broker still up, Ctrl+C / SIGTERM stops promptly. | D-F-29 live run (~17:00 PT, 2026-11-28) | **Open (Low).** Functional ingest on plain 1883 and TLS 8883 passed; this is a shutdown-only hang when the broker is already gone |

Known security gaps that are open by design or owned by other parts are listed in [part-d-threat-model.md](part-d-threat-model.md) §4. Examples: plaintext 1883 still open, default dev passwords committed in several places including `docker-compose.yml` and `dashboard/flows_cred.json`, and no `adminAuth` on the Node-RED editor. They are not repeated here as test defects.

Observations from the live broker run (not defects, behaviour unchanged):

- Mosquitto 2.1 warns that `per_listener_settings` is deprecated and will be removed in 3.0. The compose image is pinned to `eclipse-mosquitto:2.0`, which still supports it. A comment in `config/mosquitto-tls.conf` records this.
- Mosquitto 2.1 warns when `pwfile` / `acl.conf` are readable by group or others, and future versions will refuse them. The test copies were in a folder owned by group `wheel`. `generate-passwords.sh` doesn't `chmod 600` the file because the Docker container reads it as uid 1883, not the host user; the script and README explain this.

## 6. Summary

**Results:** All 132 automated Part D tests pass. Line coverage is 94.7% and branch coverage is 84.1% (`MqttIngestClient` excluded). Every measured Part D class is at 100% line coverage except `EventStoreMain` (68.6%, `System.exit` + live `ingest` CLI). Of the 19 config-level and live broker checks that were run, 17 passed (including D-F-29 Pass (live)), 1 (D-F-21, the dashboard demo generators) failed at first and is now fixed by disabling the generators, and 1 (D-N-22, TLS 1.1 downgrade) was inconclusive. The 2 full-stack tests that need Docker were not run (D-F-20, D-F-22). DEFECT-8 (Low) remains open: ingest SIGTERM can hang 30+ s if the broker is already down.

**How well requirements are met:**

- **FR-2 (auth, ACL, TLS): met.** ACL behaviour is checked against the real `acl.conf` (allow, deny, wildcards, deny by default). A live Mosquitto 2.1.2 broker running the shipped TLS config refused anonymous and wrong-password clients, blocked out-of-role publishes, and accepted TLS on 8883 only from clients trusting the project CA (D-N-08, D-N-15 to D-N-21). D-F-29 also confirmed ACL drop of a `simulator` → `alerts/` publish during live ingest. The `forecaster` credentials gap (DEFECT-6) is fixed. Still open: the TLS 1.2 minimum isn't shown live (D-N-22), and the compose `eclipse-mosquitto:2.0` image wasn't run.
- **FR-7 (event store): met.** Insert, batch, rollback, query, persistence, CSV import (including detection-alert exports), MQTT ingest unit tests (D-F-25–28) and the CLI are covered and passing, including malformed input. Live broker ingest (D-F-29) **Pass (live)** on plain 1883 and TLS 8883 (1500 readings / 270 alerts matching detection-alert; malformed skipped; SAFE ignored). DEFECT-5 (CLI optional arguments for `summary` / `recent-alerts`) is fixed. DEFECT-8 (shutdown hang when broker already down) is open Low.
- **FR-8 (dashboard): partly verified.** The JSON data layer and its field contract pass, and the dashboard's MQTT access is least-privilege. Topic-based routing is checked by D-F-23 (`dashboard/test-routing.js`). The live Node-RED UI wasn't run (D-F-20). The demo-data generators that mixed fake data into the view (DEFECT-7) are now disabled by default; this still needs a visual check with Docker.
- **FR-10 (broker config): met for the broker side.** Security settings and TLS are switched on only by config files and a compose override.

**Known limitations of this testing:**

1. **Live broker tested natively, not in Docker; no dashboard or full-stack tests.** Docker isn't installed on the test machine. The live broker tests used Homebrew Mosquitto 2.1.2 with `mosquitto-tls.conf`, not the compose image `eclipse-mosquitto:2.0` or the non-TLS `mosquitto.conf`. D-F-20 / D-F-22 should be run on a machine with Docker before final submission. The TLS 1.1 refusal (D-N-22) needs a client that can still offer TLS 1.1 (for example an older `openssl s_client -tls1_1`).
2. **`BrokerAclValidator` re-implements Mosquitto's ACL rules.** Passing tests prove that the ACL *file* says the right thing under our reading of the rules. The live run (D-N-16 to D-N-18, and D-F-29 ACL deny) confirms that Mosquitto agrees for the cases tested, but not for every rule. It also doesn't support `pattern` lines (`%u`, `%c`), which `acl.conf` doesn't use.
3. **`DashboardDataProvider` isn't used by the Node-RED flow.** The flow reads MQTT directly. So FR-8 tests on the JSON layer don't cover what the browser shows.
4. **Performance numbers are informal.** They come from one JUnit run on a laptop. The project's latency targets (≤ 2 s detection, ≤ 5 s end to end) need the full stack and are out of scope here.
5. **CI hasn't run for this branch yet.** It hasn't been pushed. The local run used JDK 27 with `release 17`, while CI uses JDK 17.
6. **Event store behaviours noted but not changed:** a negative `limit` returns all rows (SQLite `LIMIT -1`). `getMachineIds()` only reads the `readings` table. There is no time-range query.
7. **Ingest shutdown when broker is already down (DEFECT-8, Low):** Paho `disconnect` in the SIGTERM shutdown hook can block 30+ s if Mosquitto was stopped first; with the broker up, stop is prompt.
