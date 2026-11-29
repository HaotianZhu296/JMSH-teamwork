package edu.northeastern.cs5010.mhd.store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Exercises the CLI commands that succeed. The usage/unknown-command paths call
 * System.exit, which would stop the test JVM, so they are not tested here.
 */
class EventStoreMainTest {

    @TempDir
    Path tempDir;

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private PrintStream originalOut;
    private String db;

    @BeforeEach
    void captureStdout() {
        originalOut = System.out;
        System.setOut(new PrintStream(out, true));
        db = tempDir.resolve("cli.db").toString();
    }

    @AfterEach
    void restoreStdout() {
        System.setOut(originalOut);
    }

    @Test
    void importCommandsThenSummaryAndRecentQueries() throws Exception {
        Path readings = tempDir.resolve("r.csv");
        Files.writeString(readings, """
                air_temp_k,process_temp_k,rotational_speed_rpm,torque_nm,tool_wear_min
                298.1,308.6,1551,42.8,0
                """);
        Path scores = tempDir.resolve("s.csv");
        Files.writeString(scores, "timestamp,machine_id,score,model_name\n1000,m1,0.9,IF\n");
        Path alerts = tempDir.resolve("a.csv");
        Files.writeString(alerts, """
                timestamp,machine_id,severity,reason,detector_name
                1000,m1,CRITICAL,hot,Threshold
                """);

        EventStoreMain.main(new String[]{"import-readings", readings.toString(), "m1", db});
        EventStoreMain.main(new String[]{"import-scores", scores.toString(), db});
        EventStoreMain.main(new String[]{"import-alerts", alerts.toString(), db});
        EventStoreMain.main(new String[]{"summary", db});
        EventStoreMain.main(new String[]{"recent-scores", "m1", "5", db});
        EventStoreMain.main(new String[]{"recent-alerts", "5", db});

        String text = out.toString();
        assertTrue(text.contains("Imported 1 readings"));
        assertTrue(text.contains("Imported 1 scores"));
        assertTrue(text.contains("Imported 1 alerts"));
        assertTrue(text.contains("Readings: 1"));
        assertTrue(text.contains("Machines: [m1]"));
        assertTrue(text.contains("Score[machine=m1, score=0.9000, model=IF]"));
        assertTrue(text.contains("Alert[m1 | CRITICAL | Threshold | hot]"));
    }

    @Test
    void recentQueriesOnEmptyDatabasePrintPlaceholders() throws Exception {
        EventStoreMain.main(new String[]{"recent-scores", "m1", "3", db});
        EventStoreMain.main(new String[]{"recent-alerts", "3", db});
        String text = out.toString();
        assertTrue(text.contains("(no scores)"));
        assertTrue(text.contains("(no alerts)"));
    }
}
