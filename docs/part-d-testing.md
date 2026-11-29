# Part D – Tests, Coverage and Defects

Run from the repository root:

```bash
mvn clean verify     # runs all root-module tests and writes target/site/jacoco/{index.html,jacoco.xml,jacoco.csv}
```

## Test suites (root module)

| Test class | Tests | What it covers |
|---|---|---|
| BrokerAclValidatorTest | 12 | Real `config/acl.conf`: each service's allowed and denied topics |
| BrokerAclValidatorRulesTest | 19 | ACL parsing (keywords, comments, reload, missing file), read vs write, unknown/null users, deny rules, `+`/`#` wildcards |
| EventStoreTest | 11 | Basic inserts, counts, filtering, ordering, limits |
| EventStoreEdgeCaseTest | 20 | Empty results, newest-first ordering, limit 0/large/negative, batch rollback, NOT NULL violations, reopen, close |
| CsvImporterTest | 8 | Simple/AI4I headers, BOM, alerts, scores, detection-alert °C export |
| CsvImporterEdgeCaseTest | 23 | Empty file, header only, missing file, missing columns, short rows, non-numeric values, bad severity, lenient headers, camelCase °C, alert export edges |
| EventStoreMainTest | 5 | CLI import/summary/recent commands; optional alert machine id (System.exit / live ingest not unit-tested) |
| MqttEventIngestorTest | 15 | MQTT JSON → store: °C→K, alerts, SAFE skip, malformed/duplicate/unknown topic |
| DashboardDataProviderTest | 6 | JSON content for summary, readings, scores, alerts |
| DashboardDataProviderEdgeCaseTest | 8 | Exact JSON field names used by Node-RED, limits, sorting, escaping, closed store |
| SensorReadingTest | 3 | Temperature difference, `toString`, °C→K helper |
| PartDPipelineIntegrationTest | 2 | CSV files → CsvImporter → on-disk SQLite → reopen → DashboardDataProvider JSON; least-privilege checks on the shipped ACL |
| **Total** | **132** | |

## Coverage (JaCoCo 0.8.15)

| Class | Line | Branch |
|---|---|---|
| BrokerAclValidator | 100% (45/45) | 97.9% (47/48) |
| EventStore | 100% (138/138) | 93.8% (15/16) |
| CsvImporter | 100% (126/126) | 92.3% (48/52) |
| MqttEventIngestor | 100% (106/106) | 81.4% (57/70) |
| DashboardDataProvider | 100% (52/52) | 100% (8/8) |
| EventStoreMain | 68.6% (72/105) | 64.3% (36/56) |
| Model classes | 100% | n/a |
| **Overall** | **94.7% (594/627)** | **84.1% (212/252)** |

`MqttIngestClient` (thin Paho connect/subscribe/run loop) is excluded from JaCoCo — it needs a live broker. Missed `EventStoreMain` lines are mostly `System.exit` usage/unknown-command paths and the `ingest` CLI branch that only calls the excluded client.

## Defects found

| ID | Class | Problem | Status |
|---|---|---|---|
| DEFECT-1 | BrokerAclValidator | `topic deny ...` lines were parsed but ignored, so a broader `readwrite` rule still allowed access. Mosquitto lets deny win. | Fixed: a matching deny rule now always denies. |
| DEFECT-2 | BrokerAclValidator | `topicMatches` failed for a bare `#` and for filters that mix both wildcards, like `sensors/+/#`. A `null` topic threw a NullPointerException. | Fixed: matching now compares one level at a time, and a null user or topic is denied. |
| DEFECT-3 | EventStore | When `insertReadingsBatch` / `insertScoresBatch` failed partway, they did not roll back. The `setAutoCommit(true)` in `finally` then committed the rows that came before the bad one. | Fixed: roll back on `SQLException`, then rethrow. |
| DEFECT-4 | CsvImporter | `importAlerts` / `importScores` inserted one row at a time, so a malformed row partway through left a partial import. | Fixed: the whole file is parsed first, then inserted (scores go in as one batch). |
| DEFECT-5 | EventStoreMain | The usage text says `summary [db_path]` and `recent-alerts [limit] [db_path]` take optional args, but `args.length < 2` makes `summary` or `recent-alerts` with no args print usage and exit. | **Fixed**: require only the command name; default db is `events.db`. Covered by `EventStoreMainTest#summaryAndRecentAlertsWithNoArgsUseDefaultDb`. |

## Observations (not changed)

- Passing a negative `limit` to `getRecent*` returns every row, because SQLite reads `LIMIT -1` as "no limit".
- `getMachineIds()` only reads the `readings` table, so a machine that has only scores or alerts does not show up in the dashboard machine list.
- EventStore has no time-range query. Tests cover "most recent N" ordering instead.
- BrokerAclValidator skips `topic` lines that come before any `user` line, and it does not support Mosquitto `pattern` lines (`%u`, `%c`). The current `acl.conf` uses neither.
