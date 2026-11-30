package edu.northeastern.cs5010.mhd.store;

import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;
import edu.northeastern.cs5010.mhd.model.SensorReading;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Malformed and unusual CSV input for CsvImporter. */
class CsvImporterEdgeCaseTest {

    private static final String READINGS_HEADER =
            "air_temp_k,process_temp_k,rotational_speed_rpm,torque_nm,tool_wear_min\n";

    @TempDir
    Path tempDir;

    private EventStore store;
    private CsvImporter importer;

    @BeforeEach
    void setUp() throws SQLException {
        store = new EventStore(tempDir.resolve("events.db").toString());
        importer = new CsvImporter(store);
    }

    @AfterEach
    void tearDown() throws SQLException {
        store.close();
    }

    private Path csv(String content) throws IOException {
        Path file = Files.createTempFile(tempDir, "data-", ".csv");
        Files.writeString(file, content);
        return file;
    }

    // ---------- empty input ----------

    @Test
    void emptyFileImportsNothing() throws Exception {
        Path file = csv("");
        assertEquals(0, importer.importReadings(file, "m1"));
        assertEquals(0, importer.importScores(file));
        assertEquals(0, importer.importAlerts(file));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void headerOnlyFileImportsNothing() throws Exception {
        assertEquals(0, importer.importReadings(csv(READINGS_HEADER), "m1"));
        assertEquals(0, importer.importScores(csv("timestamp,machine_id,score,model_name\n")));
        assertEquals(0, importer.importAlerts(
                csv("timestamp,machine_id,severity,reason,detector_name\n")));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void missingFileThrowsIOException() {
        Path missing = tempDir.resolve("missing.csv");
        assertThrows(IOException.class, () -> importer.importReadings(missing, "m1"));
        assertThrows(IOException.class, () -> importer.importScores(missing));
        assertThrows(IOException.class, () -> importer.importAlerts(missing));
    }

    // ---------- malformed readings ----------

    @Test
    void missingRequiredColumnIsReportedByName() throws Exception {
        // tool_wear_min column missing entirely
        Path file = csv("""
                air_temp_k,process_temp_k,rotational_speed_rpm,torque_nm
                298.1,308.6,1551,42.8
                """);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> importer.importReadings(file, "m1"));
        assertTrue(ex.getMessage().contains("tool_wear_min"));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void rowWithTooFewValuesIsRejected() throws Exception {
        Path file = csv(READINGS_HEADER + "298.1,308.6,1551,42.8\n");
        assertThrows(IllegalArgumentException.class, () -> importer.importReadings(file, "m1"));
    }

    @Test
    void nonNumericValueRejectsWholeFile() throws Exception {
        // Readings are parsed before inserting, so a bad row leaves the store untouched.
        Path file = csv(READINGS_HEADER
                + "298.1,308.6,1551,42.8,0\n"
                + "298.1,hot,1551,42.8,0\n");
        assertThrows(NumberFormatException.class, () -> importer.importReadings(file, "m1"));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void emptyNumericValueIsRejected() throws Exception {
        Path file = csv(READINGS_HEADER + "298.1,,1551,42.8,0\n");
        assertThrows(NumberFormatException.class, () -> importer.importReadings(file, "m1"));
    }

    @Test
    void nonNumericTimestampIsRejected() throws Exception {
        Path file = csv("timestamp," + READINGS_HEADER + "yesterday,298.1,308.6,1551,42.8,0\n");
        assertThrows(NumberFormatException.class, () -> importer.importReadings(file, "m1"));
    }

    // ---------- lenient parsing ----------

    @Test
    void headerCaseWhitespaceAndExtraColumnsAreTolerated() throws Exception {
        Path file = csv("""
                UDI, AIR_TEMP_K , Process_Temp_K,rotational_speed_rpm,torque_nm,tool_wear_min,notes
                1, 298.1 , 308.6 ,1551,42.8,0,"quoted, with comma"
                """);
        assertEquals(1, importer.importReadings(file, "m1"));
        SensorReading r = store.getRecentReadings("m1", 1).get(0);
        assertEquals(298.1, r.getAirTempK(), 1e-9);
        assertEquals(308.6, r.getProcessTempK(), 1e-9);
    }

    @Test
    void generatedTimestampsAreOneSecondApartInFileOrder() throws Exception {
        Path file = csv(READINGS_HEADER
                + "298.0,308.0,1500,40,0\n"
                + "298.1,308.1,1500,40,1\n"
                + "298.2,308.2,1500,40,2\n");
        List<SensorReading> parsed = importer.parseReadings(file, "m1");
        assertEquals(3, parsed.size());
        assertEquals(1000L, parsed.get(1).getTimestamp() - parsed.get(0).getTimestamp());
        assertEquals(1000L, parsed.get(2).getTimestamp() - parsed.get(1).getTimestamp());
        assertEquals("m1", parsed.get(0).getMachineId());
    }

    @Test
    void machineIdColumnOverridesDefault() throws Exception {
        Path file = csv("machine_id," + READINGS_HEADER
                + "mA,298,308,1500,40,0\n"
                + "mB,298,308,1500,40,0\n");
        importer.importReadings(file, "default");
        assertEquals(List.of("mA", "mB"), store.getMachineIds());
    }

    @Test
    void bomReaderHandlesEmptyFile() throws Exception {
        try (Reader r = CsvImporter.bomSkippingReader(csv(""))) {
            assertEquals(-1, r.read());
        }
    }

    @Test
    void bomReaderKeepsFirstCharWhenNoBom() throws Exception {
        try (Reader r = CsvImporter.bomSkippingReader(csv("abc"))) {
            assertEquals('a', r.read());
        }
    }

    // ---------- alerts ----------

    @Test
    void alertSeverityIsCaseInsensitive() throws Exception {
        Path file = csv("""
                timestamp,machine_id,severity,reason,detector_name
                1000,m1,critical,too hot,Threshold
                """);
        assertEquals(1, importer.importAlerts(file));
        assertEquals(AlertRecord.Severity.CRITICAL, store.getRecentAlerts(1).get(0).getSeverity());
    }

    @Test
    void unknownSeverityRejectsWholeAlertFile() throws Exception {
        // DEFECT-4 (fixed): alerts were inserted row by row, so a bad row in the
        // middle left the earlier rows in the store (partial import).
        Path file = csv("""
                timestamp,machine_id,severity,reason,detector_name
                1000,m1,WARNING,ok row,Threshold
                2000,m1,PANIC,bad severity,Threshold
                """);
        assertThrows(IllegalArgumentException.class, () -> importer.importAlerts(file));
        assertEquals(0, store.getAlertCount());
    }

    @Test
    void alertFileMissingColumnIsRejected() throws Exception {
        Path file = csv("timestamp,machine_id,severity,reason\n1000,m1,WARNING,r\n");
        assertThrows(IllegalArgumentException.class, () -> importer.importAlerts(file));
    }

    // ---------- scores ----------

    @Test
    void nonNumericScoreRejectsWholeScoreFile() throws Exception {
        // DEFECT-4 (fixed): same partial-import problem as alerts.
        Path file = csv("""
                timestamp,machine_id,score,model_name
                1000,m1,0.5,IF
                2000,m1,high,IF
                """);
        assertThrows(NumberFormatException.class, () -> importer.importScores(file));
        assertEquals(0, store.getScoreCount());
    }

    @Test
    void scoreValuesAreStoredExactly() throws Exception {
        Path file = csv("timestamp,machine_id,score,model_name\n42,m7,-0.125,IsolationForest\n");
        importer.importScores(file);
        AnomalyScore s = store.getRecentScores("m7", 1).get(0);
        assertEquals(42L, s.getTimestamp());
        assertEquals(-0.125, s.getScore(), 1e-12);
        assertEquals("IsolationForest", s.getModelName());
    }

    @Test
    void camelCaseCelsiusHeadersConvertToKelvin() throws Exception {
        Path file = csv("""
                created_at,airTemperature,processTemperature,rotationalSpeed,torque,toolWear
                5000,22.0,65.5,2000,35,0
                """);
        importer.importReadings(file, "motor-01");
        SensorReading r = store.getRecentReadings("motor-01", 1).get(0);
        assertEquals(5000L, r.getTimestamp());
        assertEquals(SensorReading.celsiusToKelvin(22.0), r.getAirTempK(), 1e-9);
        assertEquals(SensorReading.celsiusToKelvin(65.5), r.getProcessTempK(), 1e-9);
    }

    @Test
    void detectionAlertExportWithoutMachineIdUsesDefault() throws Exception {
        Path file = csv("""
                created_at,alert_status,reasons
                1000,WARNING,too hot
                """);
        assertEquals(1, importer.importAlerts(file, "motor-01"));
        AlertRecord a = store.getRecentAlerts(1).get(0);
        assertEquals("motor-01", a.getMachineId());
        assertEquals("too hot", a.getReason());
        assertEquals("detection-alert", a.getDetectorName());
    }

    @Test
    void detectionAlertExportUsesReasonColumnWhenReasonsAbsent() throws Exception {
        Path file = csv("""
                created_at,alert_status,reason,machine_id
                1000,CRITICAL,plain reason,m9
                """);
        assertEquals(1, importer.importAlerts(file));
        assertEquals("plain reason", store.getRecentAlerts(1).get(0).getReason());
    }

    @Test
    void alertCsvWithoutRecognizedColumnsIsRejected() throws Exception {
        Path file = csv("foo,bar\n1,2\n");
        assertThrows(IllegalArgumentException.class, () -> importer.importAlerts(file));
    }

    @Test
    void readingsMissingAllTemperatureAliasesAreRejected() throws Exception {
        Path file = csv("""
                rotational_speed,torque,tool_wear
                1500,40,0
                """);
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> importer.importReadings(file, "m1"));
        assertTrue(ex.getMessage().contains("air_temperature")
                || ex.getMessage().contains("air_temp_k"));
    }
}

