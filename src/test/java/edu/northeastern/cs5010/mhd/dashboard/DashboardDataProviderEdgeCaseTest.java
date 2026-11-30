package edu.northeastern.cs5010.mhd.dashboard;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;
import edu.northeastern.cs5010.mhd.model.SensorReading;
import edu.northeastern.cs5010.mhd.store.EventStore;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** JSON shape, limits and ordering of the dashboard API. */
class DashboardDataProviderEdgeCaseTest {

    private static final Gson GSON = new Gson();

    @TempDir
    Path tempDir;

    private EventStore store;
    private DashboardDataProvider provider;

    @BeforeEach
    void setUp() throws SQLException {
        store = new EventStore(tempDir.resolve("dash.db").toString());
        provider = new DashboardDataProvider(store);
    }

    @AfterEach
    void tearDown() throws SQLException {
        store.close();
    }

    @Test
    void readingJsonHasExactlyTheDocumentedFields() throws SQLException {
        store.insertReading(new SensorReading(1000L, "m1", 300, 312, 1500, 40, 7));
        JsonObject obj = GSON.fromJson(provider.getRecentReadingsJson("m1", 1), JsonArray.class)
                .get(0).getAsJsonObject();
        // Node-RED flows depend on these names, so changing them would break the dashboard.
        assertEquals(Set.of("timestamp", "machineId", "airTempK", "processTempK",
                "rpm", "torqueNm", "toolWearMin", "tempDiffK"), obj.keySet());
        assertEquals(12.0, obj.get("tempDiffK").getAsDouble(), 1e-9);
        assertEquals(7.0, obj.get("toolWearMin").getAsDouble(), 1e-9);
    }

    @Test
    void alertJsonHasExactlyTheDocumentedFields() throws SQLException {
        store.insertAlert(new AlertRecord(1L, "m1", AlertRecord.Severity.CRITICAL, "r", "d"));
        JsonObject obj = GSON.fromJson(provider.getRecentAlertsJson(1), JsonArray.class)
                .get(0).getAsJsonObject();
        assertEquals(Set.of("timestamp", "machineId", "severity", "reason", "detector"),
                obj.keySet());
        assertEquals("r", obj.get("reason").getAsString());
        assertEquals(1L, obj.get("timestamp").getAsLong());
    }

    @Test
    void summaryListsMachinesSorted() throws SQLException {
        store.insertReading(new SensorReading(1L, "m2", 298, 308, 1500, 40, 0));
        store.insertReading(new SensorReading(2L, "m1", 298, 308, 1500, 40, 0));
        JsonObject obj = GSON.fromJson(provider.getSummaryJson(), JsonObject.class);
        JsonArray ids = obj.getAsJsonArray("machineIds");
        assertEquals(2, ids.size());
        assertEquals("m1", ids.get(0).getAsString());
        assertEquals("m2", ids.get(1).getAsString());
        assertEquals(0, obj.get("scoreCount").getAsInt());
    }

    @Test
    void emptyStoreSummaryHasZerosAndEmptyMachineList() throws SQLException {
        JsonObject obj = GSON.fromJson(provider.getSummaryJson(), JsonObject.class);
        assertEquals(0, obj.get("readingCount").getAsInt());
        assertEquals(0, obj.get("scoreCount").getAsInt());
        assertEquals(0, obj.get("alertCount").getAsInt());
        assertEquals(0, obj.getAsJsonArray("machineIds").size());
        assertEquals("[]", provider.getRecentScoresJson("m1", 10));
    }

    @Test
    void limitAndNewestFirstOrderArePassedThrough() throws SQLException {
        for (long ts = 1; ts <= 5; ts++) {
            store.insertScore(new AnomalyScore(ts, "m1", ts / 10.0, "IF"));
        }
        JsonArray arr = GSON.fromJson(provider.getRecentScoresJson("m1", 2), JsonArray.class);
        assertEquals(2, arr.size());
        assertEquals(5L, arr.get(0).getAsJsonObject().get("timestamp").getAsLong());
        assertEquals(4L, arr.get(1).getAsJsonObject().get("timestamp").getAsLong());
    }

    @Test
    void unknownMachineGivesEmptyArray() throws SQLException {
        store.insertReading(new SensorReading(1L, "m1", 298, 308, 1500, 40, 0));
        assertEquals("[]", provider.getRecentReadingsJson("other", 10));
    }

    @Test
    void specialCharactersInReasonAreEscapedAsValidJson() throws SQLException {
        String reason = "temp \"spike\" > 313K\nsee \\logs";
        store.insertAlert(new AlertRecord(1L, "m1", AlertRecord.Severity.WARNING, reason, "d"));
        JsonArray arr = GSON.fromJson(provider.getRecentAlertsJson(5), JsonArray.class);
        assertEquals(reason, arr.get(0).getAsJsonObject().get("reason").getAsString());
    }

    @Test
    void closedStoreSurfacesSqlException() throws SQLException {
        store.close();
        assertThrows(SQLException.class, () -> provider.getSummaryJson());
    }
}
