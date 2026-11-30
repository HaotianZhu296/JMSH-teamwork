package edu.northeastern.cs5010.mhd.pipeline;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsAndPathsTest {

    private static InputStream stream(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void builtInDefaultsAreAvailableWithoutAnyFileOrArgument() throws Exception {
        // This is what "no argument" runs with; it must be on the classpath, not in a working-directory path.
        assertNotNull(SensorSimulator.class.getResource(SensorSimulator.BUILT_IN_CONFIG));
        SensorSimulator.Settings s = SensorSimulator.loadSettings(new String[0]);
        assertEquals("tcp://localhost:1883", s.brokerUri());
        assertEquals(Path.of("data/measures_v2.csv"), s.dataFile());
        assertEquals(2, s.stride());
        assertEquals(List.of(57), s.profiles());
        assertEquals(1000, s.intervalMs());
        assertEquals(SensorSimulator.TimestampMode.SIMULATED, s.timestampMode());
        assertEquals(60_000, s.connectMaxWaitMs());
        assertNull(s.scenario());
    }

    @Test
    void thePackagedDefaultsPointToTheSharedSplitFileInTheirComment() throws Exception {
        String text = new String(SensorSimulator.class.getResourceAsStream(SensorSimulator.BUILT_IN_CONFIG)
                .readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(text.contains("config/profile_split.csv"), "comment should name config/profile_split.csv");
        assertTrue(!text.contains("data/profile_split.csv"), "the old, wrong path must be gone");
    }

    @Test
    void anExplicitFileOverridesTheDefaults(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("s.properties");
        Files.writeString(file, "mqtt.broker=tcp://mosquitto:1883\nsim.interval=100\n"
                + "mqtt.connect_max_wait_ms=5000\nsim.timestamp_mode=wallclock\n");
        SensorSimulator.Settings s = SensorSimulator.loadSettings(new String[]{file.toString()});
        assertEquals("tcp://mosquitto:1883", s.brokerUri());
        assertEquals(100, s.intervalMs());
        assertEquals(5000, s.connectMaxWaitMs());
        assertEquals(SensorSimulator.TimestampMode.WALLCLOCK, s.timestampMode());
    }

    @Test
    void aMissingSettingsFileSaysWhichOne(@TempDir Path tmp) {
        IOException e = assertThrows(IOException.class,
                () -> SensorSimulator.loadSettings(new String[]{tmp.resolve("nope.properties").toString()}));
        assertTrue(e.getMessage().contains("nope.properties"), e.getMessage());
    }

    @Test
    void aBadTimestampModeIsRejectedWhenLoading() {
        assertThrows(IllegalArgumentException.class,
                () -> SensorSimulator.Settings.load(stream("sim.timestamp_mode=warp\n")));
    }

    @Test
    void anAbsoluteOrExistingDataPathIsLeftAlone(@TempDir Path tmp) throws Exception {
        Path csv = Files.writeString(tmp.resolve("measures_v2.csv"), "x\n");
        assertEquals(csv, SensorSimulator.resolveDataFile(csv));
    }

    @Test
    void aMissingDatasetGivesAnActionableMessage(@TempDir Path tmp) {
        IOException e = assertThrows(IOException.class,
                () -> SensorSimulator.requireDataset(tmp.resolve("measures_v2.csv")));
        assertTrue(e.getMessage().contains("download-dataset.sh"), e.getMessage());
        assertTrue(e.getMessage().contains("data.file"), e.getMessage());
    }

    @Test
    void requireDatasetAcceptsAnExistingFile(@TempDir Path tmp) throws Exception {
        SensorSimulator.requireDataset(Files.writeString(tmp.resolve("measures_v2.csv"), "x\n"));
    }

    @Test
    void theProgramReturnsAnErrorCodeInsteadOfAStackTraceWhenTheDatasetIsMissing(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("s.properties");
        Files.writeString(file, "data.file=" + tmp.resolve("missing.csv").toString().replace("\\", "/") + "\n");
        assertEquals(2, SensorSimulator.runProgram(new String[]{file.toString()}));
    }
}
