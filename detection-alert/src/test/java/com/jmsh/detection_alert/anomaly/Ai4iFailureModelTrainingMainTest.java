package com.jmsh.detection_alert.anomaly;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import smile.classification.RandomForest;
import smile.io.Read;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class Ai4iFailureModelTrainingMainTest {

    @TempDir
    Path tempDir;

    @Test
    void trainsAndPackagesModelFromBOMCsvWithStratifiedHoldoutReports() throws Exception {
        Path csv = tempDir.resolve("training.csv");
        Path output = tempDir.resolve("model");
        Files.writeString(csv, syntheticDataset(40), StandardCharsets.UTF_8);

        Ai4iFailureModelTrainingMain.main(new String[]{csv.toString(), output.toString()});

        Properties metadata = new Properties();
        try (var reader = Files.newBufferedReader(output.resolve("model.properties"))) {
            metadata.load(reader);
        }
        assertEquals("1", metadata.getProperty("schema.version"));
        assertEquals("3.1.1", metadata.getProperty("smile.version"));
        assertEquals("AI4I_RF", metadata.getProperty("model.type"));
        assertEquals("airTemperatureC,processTemperatureC,rotationalSpeed,torque",
                metadata.getProperty("feature.names"));
        assertEquals("1", metadata.getProperty("failure.class"));
        assertEquals("42", metadata.getProperty("training.seed"));
        assertEquals("56", metadata.getProperty("training.rows"));
        assertEquals("12", metadata.getProperty("calibration.rows"));
        assertEquals("12", metadata.getProperty("test.rows"));
        assertTrue(Double.parseDouble(metadata.getProperty("warning.probability.threshold"))
                >= 0.01);
        assertTrue(Double.parseDouble(metadata.getProperty("warning.probability.threshold"))
                <= 0.99);

        assertInstanceOf(RandomForest.class, Read.object(output.resolve("failure_rf.ser")));
        var report = Files.readAllLines(output.resolve("threshold-report.csv"));
        assertEquals("threshold,tp,fp,fn,tn,precision,recall,f1,selection", report.get(0));
        assertEquals(100, report.size());
        assertEquals(1, report.stream().filter(row -> row.endsWith(",selected")).count());
    }

    @Test
    void rejectsMoreThanTwoArguments() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Ai4iFailureModelTrainingMain.main(new String[]{"a.csv", "out", "extra"}));

        assertTrue(error.getMessage().contains("Usage:"));
    }

    @Test
    void rejectsCsvMissingRequiredColumns() throws Exception {
        Path csv = tempDir.resolve("missing-column.csv");
        Files.writeString(csv, "Air temperature [K],Machine failure\n298,0\n");

        IOException error = assertThrows(IOException.class,
                () -> Ai4iFailureModelTrainingMain.main(
                        new String[]{csv.toString(), tempDir.resolve("model").toString()}));

        assertTrue(error.getMessage().contains("missing column"));
    }

    @Test
    void rejectsDatasetWithTooFewExamplesPerClass() throws Exception {
        Path csv = tempDir.resolve("too-small.csv");
        Files.writeString(csv, datasetHeader()
                + row(0, 25) + row(0, 26) + row(1, 80) + row(1, 81));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Ai4iFailureModelTrainingMain.main(
                        new String[]{csv.toString(), tempDir.resolve("model").toString()}));

        assertTrue(error.getMessage().contains("at least three examples per failure class"));
    }

    @Test
    void rejectsInvalidFailureLabelsAndNonFiniteFeatures() throws Exception {
        Path badLabelCsv = tempDir.resolve("bad-label.csv");
        Files.writeString(badLabelCsv, datasetHeader()
                + row(0, 25) + row(0, 26) + row(0, 27) + row(1, 80) + row(1, 81)
                + "298,308,1500,40,2\n");
        IOException labelError = assertThrows(IOException.class,
                () -> Ai4iFailureModelTrainingMain.main(
                        new String[]{badLabelCsv.toString(), tempDir.resolve("bad-label").toString()}));
        assertTrue(labelError.getMessage().contains("Invalid AI4I data"));

        Path nonFiniteCsv = tempDir.resolve("non-finite.csv");
        Files.writeString(nonFiniteCsv, datasetHeader()
                + row(0, 25) + row(0, 26) + row(0, 27) + row(1, 80) + row(1, 81)
                + "NaN,308,1500,40,1\n");
        IOException featureError = assertThrows(IOException.class,
                () -> Ai4iFailureModelTrainingMain.main(
                        new String[]{nonFiniteCsv.toString(), tempDir.resolve("non-finite").toString()}));
        assertTrue(featureError.getMessage().contains("Invalid AI4I data"));
    }

    private static String syntheticDataset(int examplesPerClass) {
        StringBuilder csv = new StringBuilder("\uFEFF").append(datasetHeader());
        for (int i = 0; i < examplesPerClass; i++) {
            csv.append(row(0, 25 + i % 5));
            csv.append(row(1, 80 + i % 5));
        }
        return csv.toString();
    }

    private static String datasetHeader() {
        return "Air temperature [K],Process temperature [K],Rotational speed [rpm],"
                + "Torque [Nm],Machine failure\n";
    }

    private static String row(int failure, int airTemperatureC) {
        double airK = airTemperatureC + 273.15;
        double processK = airTemperatureC + 10 + 273.15;
        double rpm = failure == 1 ? 2500 : 1500;
        double torque = failure == 1 ? 65 : 35;
        return airK + "," + processK + "," + rpm + "," + torque + "," + failure + "\n";
    }
}
