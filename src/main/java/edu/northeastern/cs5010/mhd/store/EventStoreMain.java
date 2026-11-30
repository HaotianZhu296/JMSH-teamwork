package edu.northeastern.cs5010.mhd.store;

import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;

public class EventStoreMain {

    private static final String DEFAULT_DB = "events.db";
    private static final String DEFAULT_BROKER = "tcp://localhost:1883";
    private static final String DEFAULT_USER = "eventstore";
    /** Dev fallback only; prefer MQTT_PASSWORD in real use. */
    private static final String DEFAULT_DEV_PASSWORD = "evt_pass_2024";

    public static void main(String[] args) throws Exception {
        // summary / recent-alerts need only the command name; other commands need more args.
        if (args.length < 1) {
            printUsage();
            System.exit(1);
        }

        String command = args[0];
        String dbPath = DEFAULT_DB;

        switch (command) {
            case "import-readings" -> {
                if (args.length < 2) {
                    printUsage();
                    System.exit(1);
                }
                Path csvFile = Paths.get(args[1]);
                String machineId = args.length > 2 ? args[2] : "machine_001";
                dbPath = args.length > 3 ? args[3] : dbPath;
                try (EventStore store = new EventStore(dbPath)) {
                    CsvImporter importer = new CsvImporter(store);
                    int count = importer.importReadings(csvFile, machineId);
                    System.out.printf("Imported %d readings from %s into %s%n",
                            count, csvFile, dbPath);
                }
            }
            case "import-scores" -> {
                if (args.length < 2) {
                    printUsage();
                    System.exit(1);
                }
                Path scoreFile = Paths.get(args[1]);
                dbPath = args.length > 2 ? args[2] : dbPath;
                try (EventStore store = new EventStore(dbPath)) {
                    CsvImporter importer = new CsvImporter(store);
                    int count = importer.importScores(scoreFile);
                    System.out.printf("Imported %d scores from %s into %s%n",
                            count, scoreFile, dbPath);
                }
            }
            case "import-alerts" -> {
                if (args.length < 2) {
                    printUsage();
                    System.exit(1);
                }
                Path csvFile = Paths.get(args[1]);
                // Optional machine id when the CSV has no machine_id column
                // (detection-alert export). If the 2nd arg looks like a .db path,
                // treat it as dbPath and use the default machine id.
                String alertMachineId = "motor-01";
                if (args.length > 2 && !args[2].endsWith(".db")) {
                    alertMachineId = args[2];
                    dbPath = args.length > 3 ? args[3] : dbPath;
                } else {
                    dbPath = args.length > 2 ? args[2] : dbPath;
                }
                try (EventStore store = new EventStore(dbPath)) {
                    CsvImporter importer = new CsvImporter(store);
                    int count = importer.importAlerts(csvFile, alertMachineId);
                    System.out.printf("Imported %d alerts from %s into %s%n",
                            count, csvFile, dbPath);
                }
            }
            case "summary" -> {
                dbPath = args.length > 1 ? args[1] : dbPath;
                try (EventStore store = new EventStore(dbPath)) {
                    System.out.println("=== Event Store Summary ===");
                    System.out.printf("Readings: %d%n", store.getReadingCount());
                    System.out.printf("Scores:   %d%n", store.getScoreCount());
                    System.out.printf("Alerts:   %d%n", store.getAlertCount());
                    System.out.printf("Machines: %s%n", store.getMachineIds());
                }
            }
            case "recent-scores" -> {
                if (args.length < 2) {
                    printUsage();
                    System.exit(1);
                }
                String machineId = args[1];
                int scoreLimit = args.length > 2 ? Integer.parseInt(args[2]) : 10;
                dbPath = args.length > 3 ? args[3] : dbPath;
                try (EventStore store = new EventStore(dbPath)) {
                    List<AnomalyScore> scores = store.getRecentScores(machineId, scoreLimit);
                    System.out.printf("=== Last %d Scores for %s ===%n", scoreLimit, machineId);
                    for (AnomalyScore s : scores) {
                        System.out.println(s);
                    }
                    if (scores.isEmpty()) {
                        System.out.println("(no scores)");
                    }
                }
            }
            case "recent-alerts" -> {
                int limit = args.length > 1 ? Integer.parseInt(args[1]) : 10;
                dbPath = args.length > 2 ? args[2] : dbPath;
                try (EventStore store = new EventStore(dbPath)) {
                    List<AlertRecord> alerts = store.getRecentAlerts(limit);
                    System.out.printf("=== Last %d Alerts ===%n", limit);
                    for (AlertRecord a : alerts) {
                        System.out.println(a);
                    }
                    if (alerts.isEmpty()) {
                        System.out.println("(no alerts)");
                    }
                }
            }
            case "ingest" -> {
                // Broker I/O is in MqttIngestClient (excluded from JaCoCo).
                if (args.length < 2) {
                    printUsage();
                    System.exit(1);
                }
                MqttIngestClient.runFromCli(args, DEFAULT_BROKER, DEFAULT_USER,
                        resolveMqttPassword());
            }
            default -> {
                System.err.println("Unknown command: " + command);
                System.exit(1);
            }
        }
    }

    /** Password from MQTT_PASSWORD, else the local-dev default. */
    static String resolveMqttPassword() {
        String fromEnv = System.getenv("MQTT_PASSWORD");
        if (fromEnv != null && !fromEnv.isBlank()) {
            return fromEnv;
        }
        return DEFAULT_DEV_PASSWORD;
    }

    private static void printUsage() {
        System.err.println("Usage: EventStoreMain <command> <args...>");
        System.err.println("Commands:");
        System.err.println("  import-readings <csv_file> [machine_id] [db_path]");
        System.err.println("  import-scores   <csv_file> [db_path]");
        System.err.println("  import-alerts   <csv_file> [machine_id] [db_path]");
        System.err.println("                  (machine_id default motor-01; omit or pass a .db path as 2nd arg)");
        System.err.println("  summary         [db_path]          (default db: events.db)");
        System.err.println("  recent-scores   <machine_id> [limit] [db_path]");
        System.err.println("  recent-alerts   [limit] [db_path]  (default limit: 10, db: events.db)");
        System.err.println("  ingest          <db_path> [brokerUrl] [username] [password]");
        System.err.println("                  (defaults: tcp://localhost:1883, eventstore,");
        System.err.println("                   MQTT_PASSWORD env or evt_pass_2024 for local dev)");
    }
}
