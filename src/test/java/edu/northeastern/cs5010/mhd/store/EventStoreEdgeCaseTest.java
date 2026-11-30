package edu.northeastern.cs5010.mhd.store;

import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;
import edu.northeastern.cs5010.mhd.model.SensorReading;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Edge cases for EventStore: empty results, ordering, limits, bad input, persistence. */
class EventStoreEdgeCaseTest {

    @TempDir
    Path tempDir;

    private Path dbFile;
    private EventStore store;

    @BeforeEach
    void setUp() throws SQLException {
        dbFile = tempDir.resolve("events.db");
        store = new EventStore(dbFile.toString());
    }

    @AfterEach
    void tearDown() throws SQLException {
        store.close();
    }

    private static SensorReading reading(long ts, String machine) {
        return new SensorReading(ts, machine, 298, 308, 1500, 40, 0);
    }

    // ---------- empty results ----------

    @Test
    void queriesOnEmptyStoreReturnEmptyLists() throws SQLException {
        assertEquals(0, store.getScoreCount());
        assertTrue(store.getRecentReadings("m1", 10).isEmpty());
        assertTrue(store.getRecentScores("m1", 10).isEmpty());
        assertTrue(store.getRecentAlerts(10).isEmpty());
        assertTrue(store.getMachineIds().isEmpty());
    }

    @Test
    void unknownMachineReturnsEmptyList() throws SQLException {
        store.insertReading(reading(1000L, "m1"));
        store.insertScore(new AnomalyScore(1000L, "m1", 0.5, "IF"));
        assertTrue(store.getRecentReadings("nope", 10).isEmpty());
        assertTrue(store.getRecentScores("nope", 10).isEmpty());
    }

    // ---------- ordering and limits ----------

    @Test
    void readingsAreNewestFirstRegardlessOfInsertOrder() throws SQLException {
        store.insertReading(reading(2000L, "m1"));
        store.insertReading(reading(5000L, "m1"));
        store.insertReading(reading(1000L, "m1"));
        List<SensorReading> got = store.getRecentReadings("m1", 10);
        assertEquals(List.of(5000L, 2000L, 1000L),
                got.stream().map(SensorReading::getTimestamp).toList());
    }

    @Test
    void limitReturnsTheNewestRows() throws SQLException {
        for (long ts = 1; ts <= 10; ts++) {
            store.insertScore(new AnomalyScore(ts * 1000, "m1", ts / 10.0, "IF"));
        }
        List<AnomalyScore> top3 = store.getRecentScores("m1", 3);
        assertEquals(List.of(10000L, 9000L, 8000L),
                top3.stream().map(AnomalyScore::getTimestamp).toList());
    }

    @Test
    void limitLargerThanRowCountReturnsAllRows() throws SQLException {
        store.insertReading(reading(1000L, "m1"));
        store.insertReading(reading(2000L, "m1"));
        assertEquals(2, store.getRecentReadings("m1", 1000).size());
    }

    @Test
    void zeroLimitReturnsNothing() throws SQLException {
        store.insertReading(reading(1000L, "m1"));
        store.insertAlert(new AlertRecord(1000L, "m1",
                AlertRecord.Severity.WARNING, "r", "d"));
        assertTrue(store.getRecentReadings("m1", 0).isEmpty());
        assertTrue(store.getRecentAlerts(0).isEmpty());
    }

    @Test
    void negativeLimitMeansNoLimitInSqlite() throws SQLException {
        // Documented behaviour (not changed): SQLite treats LIMIT -1 as "no limit".
        store.insertReading(reading(1000L, "m1"));
        store.insertReading(reading(2000L, "m1"));
        assertEquals(2, store.getRecentReadings("m1", -1).size());
    }

    @Test
    void alertsFromAllMachinesAreReturnedNewestFirst() throws SQLException {
        store.insertAlert(new AlertRecord(1000L, "m1", AlertRecord.Severity.WARNING, "a", "d"));
        store.insertAlert(new AlertRecord(3000L, "m2", AlertRecord.Severity.CRITICAL, "b", "d"));
        List<AlertRecord> alerts = store.getRecentAlerts(1);
        assertEquals(1, alerts.size());
        assertEquals("m2", alerts.get(0).getMachineId());
        assertEquals(AlertRecord.Severity.CRITICAL, alerts.get(0).getSeverity());
        assertEquals("b", alerts.get(0).getReason());
    }

    @Test
    void machineIdsAreDistinctAndOnlyComeFromReadings() throws SQLException {
        store.insertReading(reading(1000L, "m1"));
        store.insertReading(reading(2000L, "m1"));
        // Scores/alerts for other machines do not add to the machine list (by design).
        store.insertScore(new AnomalyScore(1000L, "score-only", 0.1, "IF"));
        store.insertAlert(new AlertRecord(1000L, "alert-only",
                AlertRecord.Severity.WARNING, "r", "d"));
        assertEquals(List.of("m1"), store.getMachineIds());
    }

    // ---------- round trip of all fields ----------

    @Test
    void readingRoundTripKeepsAllFields() throws SQLException {
        store.insertReading(new SensorReading(1234L, "m9", 298.15, 309.25, 1551.5, 42.75, 108));
        SensorReading r = store.getRecentReadings("m9", 1).get(0);
        assertEquals(1234L, r.getTimestamp());
        assertEquals("m9", r.getMachineId());
        assertEquals(298.15, r.getAirTempK(), 1e-9);
        assertEquals(309.25, r.getProcessTempK(), 1e-9);
        assertEquals(1551.5, r.getRotationalSpeedRpm(), 1e-9);
        assertEquals(42.75, r.getTorqueNm(), 1e-9);
        assertEquals(108, r.getToolWearMin(), 1e-9);
    }

    // ---------- batches ----------

    @Test
    void emptyBatchesInsertNothing() throws SQLException {
        store.insertReadingsBatch(List.of());
        store.insertScoresBatch(List.of());
        assertEquals(0, store.getReadingCount());
        assertEquals(0, store.getScoreCount());
    }

    @Test
    void largeBatchIsFullyInserted() throws SQLException {
        List<SensorReading> batch = new ArrayList<>();
        for (int i = 0; i < 5000; i++) {
            batch.add(reading(i, "m" + (i % 3)));
        }
        store.insertReadingsBatch(batch);
        assertEquals(5000, store.getReadingCount());
        assertEquals(List.of("m0", "m1", "m2"), store.getMachineIds());
    }

    @Test
    void failedReadingBatchIsRolledBack() throws SQLException {
        // DEFECT-3 (fixed): a failing batch used to commit the rows before the bad one.
        List<SensorReading> batch = List.of(
                reading(1000L, "m1"),
                reading(2000L, null),   // violates NOT NULL machine_id
                reading(3000L, "m1"));
        assertThrows(SQLException.class, () -> store.insertReadingsBatch(batch));
        assertEquals(0, store.getReadingCount());

        // Store is still usable afterwards (auto-commit restored).
        store.insertReading(reading(4000L, "m1"));
        assertEquals(1, store.getReadingCount());
    }

    @Test
    void failedScoreBatchIsRolledBack() throws SQLException {
        List<AnomalyScore> batch = List.of(
                new AnomalyScore(1000L, "m1", 0.1, "IF"),
                new AnomalyScore(2000L, "m1", 0.2, null));  // NOT NULL model_name
        assertThrows(SQLException.class, () -> store.insertScoresBatch(batch));
        assertEquals(0, store.getScoreCount());
    }

    // ---------- invalid input ----------

    @Test
    void nullMachineIdIsRejectedByDatabase() {
        assertThrows(SQLException.class, () -> store.insertReading(reading(1000L, null)));
    }

    @Test
    void alertWithNullSeverityThrows() {
        AlertRecord bad = new AlertRecord(1000L, "m1", null, "r", "d");
        assertThrows(NullPointerException.class, () -> store.insertAlert(bad));
    }

    @Test
    void scoreWithNullModelIsRejected() {
        assertThrows(SQLException.class,
                () -> store.insertScore(new AnomalyScore(1000L, "m1", 0.5, null)));
    }

    @Test
    void openingStoreInMissingDirectoryFails() {
        String badPath = tempDir.resolve("no-such-dir").resolve("x.db").toString();
        assertThrows(SQLException.class, () -> new EventStore(badPath));
    }

    // ---------- lifecycle ----------

    @Test
    void dataSurvivesReopen() throws SQLException {
        store.insertReading(reading(1000L, "m1"));
        store.close();
        try (EventStore reopened = new EventStore(dbFile.toString())) {
            assertEquals(1, reopened.getReadingCount());
        }
        store = new EventStore(dbFile.toString()); // so tearDown has something to close
    }

    @Test
    void closeTwiceIsSafeAndUseAfterCloseFails() throws SQLException {
        store.close();
        assertDoesNotThrow(() -> store.close());
        assertThrows(SQLException.class, () -> store.getReadingCount());
    }
}
