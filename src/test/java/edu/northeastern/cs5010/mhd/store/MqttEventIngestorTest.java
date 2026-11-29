package edu.northeastern.cs5010.mhd.store;

import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;
import edu.northeastern.cs5010.mhd.model.SensorReading;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class MqttEventIngestorTest {

    private static final String TELEMETRY = """
            {"timestampMs":1700000000000,"machineId":"motor-01","sensorType":"electric_motor",\
            "airTemperature":22.0,"processTemperature":65.5,"rotationalSpeed":2000.0,\
            "torque":35.0,"toolWear":0.0,"profileId":17,"sampleIndex":120,\
            "coolantC":25.0,"iD":1.2,"iQ":2.5,"uD":100.0,"uQ":150.0}""";

    @TempDir
    Path tempDir;

    private EventStore store;
    private AtomicLong clock;
    private MqttEventIngestor ingestor;

    @BeforeEach
    void setUp() throws Exception {
        store = new EventStore(tempDir.resolve("ingest.db").toString());
        clock = new AtomicLong(9_000_000_000L);
        ingestor = new MqttEventIngestor(store, clock::get);
    }

    @AfterEach
    void tearDown() throws Exception {
        store.close();
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void validTelemetryIsStoredWithCelsiusToKelvin() throws Exception {
        MqttEventIngestor.Outcome out = ingestor.handle(
                "sensors/motor-01/telemetry", utf8(TELEMETRY));
        assertEquals(MqttEventIngestor.Outcome.STORED_READING, out);
        assertEquals(1, store.getReadingCount());

        SensorReading r = store.getRecentReadings("motor-01", 1).get(0);
        assertEquals(1_700_000_000_000L, r.getTimestamp());
        assertEquals(SensorReading.celsiusToKelvin(22.0), r.getAirTempK(), 1e-9);
        assertEquals(SensorReading.celsiusToKelvin(65.5), r.getProcessTempK(), 1e-9);
        assertEquals(2000.0, r.getRotationalSpeedRpm(), 1e-9);
        assertEquals(35.0, r.getTorqueNm(), 1e-9);
        assertEquals(0.0, r.getToolWearMin(), 1e-9);
    }

    @Test
    void warningAndCriticalAlertsAreStoredWithReceiveTime() throws Exception {
        String warning = """
                {"machineId":"motor-01","sensorType":"electric_motor","modelScore":0.42,\
                "ruleStatus":"WARNING","alertStatus":"WARNING",\
                "reasons":["Process temperature rising"]}""";
        assertEquals(MqttEventIngestor.Outcome.STORED_ALERT,
                ingestor.handle("alerts/motor-01", utf8(warning)));

        clock.set(9_000_000_100L);
        String critical = """
                {"machineId":"motor-01","sensorType":"electric_motor","modelScore":0.9,\
                "ruleStatus":"CRITICAL","alertStatus":"CRITICAL",\
                "reasons":["Process temperature exceeded the critical threshold","Torque spike"]}""";
        assertEquals(MqttEventIngestor.Outcome.STORED_ALERT,
                ingestor.handle("alerts/motor-01", utf8(critical)));

        List<AlertRecord> alerts = store.getRecentAlerts(10);
        assertEquals(2, alerts.size());
        // newest first
        AlertRecord crit = alerts.get(0);
        assertEquals(AlertRecord.Severity.CRITICAL, crit.getSeverity());
        assertEquals(9_000_000_100L, crit.getTimestamp());
        assertEquals("detection-alert", crit.getDetectorName());
        assertEquals(
                "Process temperature exceeded the critical threshold; Torque spike",
                crit.getReason());

        AlertRecord warn = alerts.get(1);
        assertEquals(AlertRecord.Severity.WARNING, warn.getSeverity());
        assertEquals(9_000_000_000L, warn.getTimestamp());

        List<AnomalyScore> scores = store.getRecentScores("motor-01", 10);
        assertEquals(2, scores.size());
        assertEquals(0.9, scores.get(0).getScore(), 1e-9);
        assertEquals("detection-alert", scores.get(0).getModelName());
    }

    @Test
    void safeAlertIsNotStored() throws Exception {
        String safe = """
                {"machineId":"motor-01","sensorType":"electric_motor","modelScore":0.0,\
                "ruleStatus":"SAFE","alertStatus":"SAFE","reasons":[]}""";
        assertEquals(MqttEventIngestor.Outcome.IGNORED,
                ingestor.handle("alerts/motor-01", utf8(safe)));
        assertEquals(0, store.getAlertCount());
        assertEquals(0, store.getScoreCount());
    }

    @Test
    void malformedJsonIsSkipped() throws Exception {
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", utf8("{not-json")));
        assertEquals(0, store.getReadingCount());
        assertEquals(1, ingestor.getSkipped());
    }

    /**
     * Non-object JSON and wrongly typed fields must be SKIPPED, never crash the subscriber.
     */
    @Test
    void nonObjectAndWronglyTypedJsonAreSkipped() throws Exception {
        // Array payload on both topics
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", utf8("[1,2]")));
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("alerts/motor-01", utf8("[1,2]")));
        // Bare string, bare number, JSON null
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", utf8("\"text\"")));
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", utf8("123")));
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", utf8("null")));
        // Object-typed machineId (getAsString → UnsupportedOperationException)
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry",
                        utf8("{\"machineId\":{\"a\":1},\"airTemperature\":1,\"processTemperature\":1,"
                                + "\"rotationalSpeed\":1,\"torque\":1,\"toolWear\":0,\"timestampMs\":1}")));
        // Array of objects in reasons (item.getAsString fails)
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("alerts/motor-01",
                        utf8("{\"machineId\":\"m1\",\"alertStatus\":\"WARNING\","
                                + "\"reasons\":[{\"x\":1}]}")));
        // Non-numeric airTemperature
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry",
                        utf8("{\"machineId\":\"m1\",\"airTemperature\":\"abc\","
                                + "\"processTemperature\":1,\"rotationalSpeed\":1,"
                                + "\"torque\":1,\"toolWear\":0,\"timestampMs\":1}")));

        assertEquals(0, store.getReadingCount());
        assertEquals(0, store.getAlertCount());
        assertEquals(8, ingestor.getSkipped());
    }

    @Test
    void missingMachineIdIsSkipped() throws Exception {
        String noMachine = """
                {"timestampMs":1,"airTemperature":20,"processTemperature":30,\
                "rotationalSpeed":1,"torque":1,"toolWear":0}""";
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/m1/telemetry", utf8(noMachine)));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void unknownTopicIsIgnored() throws Exception {
        assertEquals(MqttEventIngestor.Outcome.IGNORED,
                ingestor.handle("forecasts/motor-01", utf8("{\"x\":1}")));
        assertEquals(MqttEventIngestor.Outcome.IGNORED,
                ingestor.handle("sensors/motor-01/other", utf8(TELEMETRY)));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void emptyAndNonUtf8PayloadAreSkipped() throws Exception {
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", new byte[0]));
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", null));
        // Invalid UTF-8 continuation byte
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", new byte[]{(byte) 0x80}));
        assertEquals(0, store.getReadingCount());
    }

    @Test
    void duplicateRedeliveryIsDropped() throws Exception {
        assertEquals(MqttEventIngestor.Outcome.STORED_READING,
                ingestor.handle("sensors/motor-01/telemetry", utf8(TELEMETRY)));
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/motor-01/telemetry", utf8(TELEMETRY)));
        assertEquals(1, store.getReadingCount());
    }

    @Test
    void reasonJoiningUsesSemicolonSpace() throws Exception {
        String multi = """
                {"machineId":"m1","sensorType":"electric_motor","modelScore":0.1,\
                "ruleStatus":"WARNING","alertStatus":"WARNING",\
                "reasons":["one","two","three"]}""";
        ingestor.handle("alerts/m1", utf8(multi));
        assertEquals("one; two; three", store.getRecentAlerts(1).get(0).getReason());
    }

    @Test
    void topicHelpersRecognizeShapes() throws Exception {
        assertTrue(MqttEventIngestor.isTelemetryTopic("sensors/motor-01/telemetry"));
        assertFalse(MqttEventIngestor.isTelemetryTopic("sensors/telemetry"));
        assertTrue(MqttEventIngestor.isAlertTopic("alerts/motor-01"));
        assertFalse(MqttEventIngestor.isAlertTopic("alerts/motor-01/extra"));
    }

    @Test
    void blankTopicAndBlankMachineIdAreSkipped() throws Exception {
        assertEquals(MqttEventIngestor.Outcome.SKIPPED, ingestor.handle("  ", utf8("{}")));
        assertEquals(MqttEventIngestor.Outcome.SKIPPED, ingestor.handle(null, utf8("{}")));
        String blankMachine = """
                {"timestampMs":1,"machineId":"  ","airTemperature":20,"processTemperature":30,\
                "rotationalSpeed":1,"torque":1,"toolWear":0}""";
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/m1/telemetry", utf8(blankMachine)));
    }

    @Test
    void missingTelemetryFieldsAndUnknownAlertStatusAreSkipped() throws Exception {
        String incomplete = "{\"timestampMs\":1,\"machineId\":\"m1\",\"airTemperature\":20}";
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("sensors/m1/telemetry", utf8(incomplete)));
        String weird = """
                {"machineId":"m1","alertStatus":"PANIC","reasons":[]}""";
        assertEquals(MqttEventIngestor.Outcome.SKIPPED,
                ingestor.handle("alerts/m1", utf8(weird)));
    }

    @Test
    void alertWithoutModelScoreStillStoresAlert() throws Exception {
        String json = """
                {"machineId":"m1","alertStatus":"WARNING","reasons":"single-string-reason"}""";
        assertEquals(MqttEventIngestor.Outcome.STORED_ALERT,
                ingestor.handle("alerts/m1", utf8(json)));
        assertEquals(1, ingestor.getAlertsStored());
        assertEquals(0, ingestor.getScoresStored());
        assertEquals(1, store.getAlertCount());
        assertEquals("single-string-reason", store.getRecentAlerts(1).get(0).getReason());
        assertNotNull(ingestor.getLastAlert());
    }

    @Test
    void alertWithNullReasonsAndDefaultConstructor() throws Exception {
        MqttEventIngestor liveClock = new MqttEventIngestor(store);
        String json = "{\"machineId\":\"m1\",\"alertStatus\":\"WARNING\",\"reasons\":null}";
        assertEquals(MqttEventIngestor.Outcome.STORED_ALERT,
                liveClock.handle("alerts/m1", utf8(json)));
        assertEquals("", store.getRecentAlerts(1).get(0).getReason());
        assertEquals(1, liveClock.getReadingsStored() + liveClock.getAlertsStored());
    }

    @Test
    void telemetryWithoutProfileFieldsStillStores() throws Exception {
        String noProfile = """
                {"timestampMs":42,"machineId":"m2","airTemperature":10.0,"processTemperature":20.0,\
                "rotationalSpeed":100.0,"torque":5.0,"toolWear":1.0}""";
        assertEquals(MqttEventIngestor.Outcome.STORED_READING,
                ingestor.handle("sensors/m2/telemetry", utf8(noProfile)));
        // Second copy is also stored (no dedup key without profileId/sampleIndex)
        assertEquals(MqttEventIngestor.Outcome.STORED_READING,
                ingestor.handle("sensors/m2/telemetry", utf8(noProfile)));
        assertEquals(2, store.getReadingCount());
        assertEquals(2, ingestor.getReadingsStored());
    }
}
