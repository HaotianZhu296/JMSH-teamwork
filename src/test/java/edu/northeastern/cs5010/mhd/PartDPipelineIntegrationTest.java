package edu.northeastern.cs5010.mhd;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import edu.northeastern.cs5010.mhd.dashboard.DashboardDataProvider;
import edu.northeastern.cs5010.mhd.security.BrokerAclValidator;
import edu.northeastern.cs5010.mhd.store.CsvImporter;
import edu.northeastern.cs5010.mhd.store.EventStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test for the whole Part D path, using real files only (no mocks):
 * CSV files -> CsvImporter -> SQLite EventStore on disk -> DashboardDataProvider JSON.
 */
class PartDPipelineIntegrationTest {

    private static final Gson GSON = new Gson();

    @TempDir
    Path tempDir;

    @Test
    void csvToStoreToDashboardEndToEnd() throws Exception {
        Path readings = tempDir.resolve("readings.csv");
        Files.writeString(readings, """
                timestamp,machine_id,air_temp_k,process_temp_k,rotational_speed_rpm,torque_nm,tool_wear_min
                1000,m1,298.0,308.0,1500,40.0,0
                2000,m1,299.0,311.5,1490,45.0,1
                1500,m2,297.0,306.0,1600,38.0,10
                """);
        Path scores = tempDir.resolve("scores.csv");
        Files.writeString(scores, """
                timestamp,machine_id,score,model_name
                1000,m1,0.10,IsolationForest
                2000,m1,0.95,IsolationForest
                """);
        Path alerts = tempDir.resolve("alerts.csv");
        Files.writeString(alerts, """
                timestamp,machine_id,severity,reason,detector_name
                2000,m1,critical,process temp > 311K,ThresholdDetector
                """);
        String dbPath = tempDir.resolve("events.db").toString();

        // 1) Import into a fresh on-disk database, then close it.
        try (EventStore store = new EventStore(dbPath)) {
            CsvImporter importer = new CsvImporter(store);
            assertEquals(3, importer.importReadings(readings, "unused-default"));
            assertEquals(2, importer.importScores(scores));
            assertEquals(1, importer.importAlerts(alerts));
        }

        // 2) Reopen (like the dashboard process would) and read the JSON API.
        try (EventStore store = new EventStore(dbPath)) {
            DashboardDataProvider provider = new DashboardDataProvider(store);

            JsonObject summary = GSON.fromJson(provider.getSummaryJson(), JsonObject.class);
            assertEquals(3, summary.get("readingCount").getAsInt());
            assertEquals(2, summary.get("scoreCount").getAsInt());
            assertEquals(1, summary.get("alertCount").getAsInt());
            assertEquals("[\"m1\",\"m2\"]", summary.get("machineIds").toString());

            JsonArray m1 = GSON.fromJson(provider.getRecentReadingsJson("m1", 10), JsonArray.class);
            assertEquals(2, m1.size());
            JsonObject newest = m1.get(0).getAsJsonObject();
            assertEquals(2000L, newest.get("timestamp").getAsLong());
            assertEquals(12.5, newest.get("tempDiffK").getAsDouble(), 1e-9);

            JsonArray topScore = GSON.fromJson(provider.getRecentScoresJson("m1", 1), JsonArray.class);
            assertEquals(0.95, topScore.get(0).getAsJsonObject().get("score").getAsDouble(), 1e-9);

            JsonObject alert = GSON.fromJson(provider.getRecentAlertsJson(10), JsonArray.class)
                    .get(0).getAsJsonObject();
            assertEquals("CRITICAL", alert.get("severity").getAsString());
            assertEquals("ThresholdDetector", alert.get("detector").getAsString());
        }
    }

    @Test
    void shippedAclGivesEachServiceOnlyWhatItNeeds() throws Exception {
        // Checks the real broker config file used by docker compose.
        Path acl = Path.of("config/acl.conf");
        assertTrue(Files.exists(acl), "config/acl.conf should be in the repo");
        BrokerAclValidator v = new BrokerAclValidator();
        v.loadAclFile(acl);

        String[] services = {"simulator", "detector", "forecaster", "eventstore", "dashboard"};
        for (String s : services) {
            // Nobody may publish fake telemetry except the simulator.
            assertEquals(s.equals("simulator"), v.canPublish(s, "sensors/m1/telemetry"), s);
            // Nobody may publish alerts except the detector.
            assertEquals(s.equals("detector"), v.canPublish(s, "alerts/m1"), s);
        }
        // Anonymous / unknown clients get nothing.
        assertFalse(v.canSubscribe("anonymous", "sensors/m1/telemetry"));
        assertFalse(v.canPublish("anonymous", "alerts/m1"));
    }
}
