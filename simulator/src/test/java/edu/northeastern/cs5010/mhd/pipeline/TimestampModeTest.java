package edu.northeastern.cs5010.mhd.pipeline;

import edu.northeastern.cs5010.mhd.model.MotorReading;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The forecast service needs readings 1000 ms apart (+- 250 ms) however fast the replay runs. */
class TimestampModeTest {

    private static List<MotorReading> readings(int n) {
        List<MotorReading> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(new MotorReading(57, i * 2, 40.0, 25.0, 22.0, 1500.0, 10.0, 1.0, 2.0, 3.0, 4.0));
        }
        return out;
    }

    private static SensorSimulator.Settings settings(int stride, SensorSimulator.TimestampMode mode) {
        return new SensorSimulator.Settings("tcp://x", Path.of("x"), 0, stride, List.of(57), 0,
                "motor-01", "sensors/{machine_id}/telemetry", 0, null, null, 80, 95, 60_000, mode);
    }

    private static long field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\":(-?[0-9]+)").matcher(json);
        assertTrue(m.find(), name + " missing in " + json);
        return Long.parseLong(m.group(1));
    }

    private static List<String> run(SensorSimulator.Settings s, int n, long[] clock, long tickMs) throws Exception {
        List<String> payloads = new ArrayList<>();
        SensorSimulator.run(readings(n), s, (t, p) -> payloads.add(p), () -> {
            long v = clock[0];
            clock[0] += tickMs;
            return v;
        });
        return payloads;
    }

    @Test
    void simulatedTimestampsAreExactlyOneSecondApartEvenWhenPublishedTenTimesFaster() throws Exception {
        // Real clock advances 100 ms per message (a 10x faster replay).
        List<String> payloads = run(settings(2, SensorSimulator.TimestampMode.SIMULATED), 8, new long[]{5_000_000}, 100);

        for (int i = 1; i < payloads.size(); i++) {
            assertEquals(1000, field(payloads.get(i), "timestampMs") - field(payloads.get(i - 1), "timestampMs"),
                    "sample time gap at message " + i);
            assertEquals(100, field(payloads.get(i), "publishedAtMs") - field(payloads.get(i - 1), "publishedAtMs"),
                    "publish time gap at message " + i);
        }
        // The first message starts the dataset clock at the real time.
        assertEquals(5_000_000, field(payloads.get(0), "timestampMs"));
        assertEquals(5_000_000, field(payloads.get(0), "publishedAtMs"));
    }

    @Test
    void simulatedStepFollowsTheStride() throws Exception {
        // The dataset is 2 Hz: stride 1 keeps every row, 500 ms apart.
        List<String> payloads = run(settings(1, SensorSimulator.TimestampMode.SIMULATED), 3, new long[]{0}, 1);
        assertEquals(500, field(payloads.get(1), "timestampMs") - field(payloads.get(0), "timestampMs"));
        payloads = run(settings(4, SensorSimulator.TimestampMode.SIMULATED), 3, new long[]{0}, 1);
        assertEquals(2000, field(payloads.get(1), "timestampMs") - field(payloads.get(0), "timestampMs"));
    }

    @Test
    void wallclockModeSendsThePublishTimeInBothFields() throws Exception {
        List<String> payloads = run(settings(2, SensorSimulator.TimestampMode.WALLCLOCK), 4, new long[]{9_000}, 100);
        for (int i = 0; i < payloads.size(); i++) {
            assertEquals(9_000 + i * 100L, field(payloads.get(i), "timestampMs"));
            assertEquals(field(payloads.get(i), "timestampMs"), field(payloads.get(i), "publishedAtMs"));
        }
    }

    @Test
    void sampleTimeNeverGoesBackwardsAcrossProfiles() throws Exception {
        // Readings of two profiles in a row: sampleIndex restarts at 0, the timestamp must keep growing.
        List<MotorReading> rows = new ArrayList<>(readings(3));
        rows.add(new MotorReading(3, 0, 40.0, 25.0, 22.0, 1500.0, 10.0, 1.0, 2.0, 3.0, 4.0));
        rows.add(new MotorReading(3, 2, 40.0, 25.0, 22.0, 1500.0, 10.0, 1.0, 2.0, 3.0, 4.0));
        List<String> payloads = new ArrayList<>();
        SensorSimulator.run(rows, settings(2, SensorSimulator.TimestampMode.SIMULATED),
                (t, p) -> payloads.add(p), () -> 0L);
        for (int i = 1; i < payloads.size(); i++) {
            assertTrue(field(payloads.get(i), "timestampMs") > field(payloads.get(i - 1), "timestampMs"));
        }
        assertEquals(3, field(payloads.get(3), "profileId"));
    }

    @Test
    void parsesTheModeFromSettings() {
        assertEquals(SensorSimulator.TimestampMode.SIMULATED, SensorSimulator.TimestampMode.parse(" Simulated "));
        assertEquals(SensorSimulator.TimestampMode.WALLCLOCK, SensorSimulator.TimestampMode.parse("WALLCLOCK"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> SensorSimulator.TimestampMode.parse("fast"));
        assertTrue(e.getMessage().contains("'fast'"));
    }
}
