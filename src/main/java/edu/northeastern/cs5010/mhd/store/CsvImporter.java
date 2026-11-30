package edu.northeastern.cs5010.mhd.store;

import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;
import edu.northeastern.cs5010.mhd.model.SensorReading;
import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public class CsvImporter {

    private static final String DEFAULT_ALERT_MACHINE = "motor-01";
    private static final String DETECTION_ALERT_DETECTOR = "detection-alert";

    private final EventStore store;

    public CsvImporter(EventStore store) {
        this.store = store;
    }

    public int importReadings(Path csvFile, String defaultMachineId) throws IOException, SQLException {
        List<SensorReading> readings = parseReadings(csvFile, defaultMachineId);
        store.insertReadingsBatch(readings);
        return readings.size();
    }

    // Alerts and scores are parsed completely before anything is inserted, so a
    // bad row rejects the whole file instead of leaving a partial import
    // (DEFECT-4 fix; importReadings already worked this way).
    public int importAlerts(Path csvFile) throws IOException, SQLException {
        return importAlerts(csvFile, DEFAULT_ALERT_MACHINE);
    }

    /**
     * Imports alerts from either the classic Part D CSV
     * ({@code timestamp,machine_id,severity,reason,detector_name}) or a
     * detection-alert {@code evaluations} export
     * ({@code created_at,alert_status,reasons,...}). SAFE rows in the export
     * are skipped. {@code defaultMachineId} is used only when the file has no
     * {@code machine_id} column.
     */
    public int importAlerts(Path csvFile, String defaultMachineId)
            throws IOException, SQLException {
        List<AlertRecord> alerts = new ArrayList<>();
        try (Reader reader = bomSkippingReader(csvFile);
             CSVParser parser = CSVFormat.DEFAULT.builder()
                     .setHeader()
                     .setSkipHeaderRecord(true)
                     .setIgnoreHeaderCase(true)
                     .setTrim(true)
                     .build()
                     .parse(reader)) {
            for (CSVRecord row : parser) {
                AlertRecord alert = parseAlertRow(row, defaultMachineId);
                if (alert != null) {
                    alerts.add(alert);
                }
            }
        }
        for (AlertRecord alert : alerts) {
            store.insertAlert(alert);
        }
        return alerts.size();
    }

    public int importScores(Path csvFile) throws IOException, SQLException {
        List<AnomalyScore> scores = new ArrayList<>();
        try (Reader reader = bomSkippingReader(csvFile);
             CSVParser parser = CSVFormat.DEFAULT.builder()
                     .setHeader()
                     .setSkipHeaderRecord(true)
                     .setIgnoreHeaderCase(true)
                     .setTrim(true)
                     .build()
                     .parse(reader)) {
            for (CSVRecord row : parser) {
                scores.add(new AnomalyScore(
                        Long.parseLong(row.get("timestamp")),
                        row.get("machine_id"),
                        Double.parseDouble(row.get("score")),
                        row.get("model_name")));
            }
        }
        store.insertScoresBatch(scores);   // one transaction, rolled back on error
        return scores.size();
    }

    List<SensorReading> parseReadings(Path csvFile, String defaultMachineId)
            throws IOException {
        List<SensorReading> readings = new ArrayList<>();
        long baseTimestamp = System.currentTimeMillis();

        try (Reader reader = bomSkippingReader(csvFile);
             CSVParser parser = CSVFormat.DEFAULT.builder()
                     .setHeader()
                     .setSkipHeaderRecord(true)
                     .setIgnoreHeaderCase(true)
                     .setTrim(true)
                     .build()
                     .parse(reader)) {

            int index = 0;
            for (CSVRecord row : parser) {
                String machineId = firstPresent(row, "machine_id", "machineId");
                if (machineId == null) {
                    machineId = defaultMachineId;
                }
                long timestamp = parseTimestamp(row, baseTimestamp + index * 1000L);

                // Kelvin names first (AI4I / existing snake_case), then °C aliases
                // from the detection-alert evaluations export (converted to K).
                double airTemp = getTempKelvin(row,
                        new String[]{"Air temperature [K]", "air_temp_k"},
                        new String[]{"air_temperature", "airTemperature"});
                double procTemp = getTempKelvin(row,
                        new String[]{"Process temperature [K]", "process_temp_k"},
                        new String[]{"process_temperature", "processTemperature"});
                double rpm = getDouble(row,
                        "Rotational speed [rpm]", "rotational_speed_rpm",
                        "rotational_speed", "rotationalSpeed");
                double torque = getDouble(row,
                        "Torque [Nm]", "torque_nm", "torque");
                double toolWear = getDouble(row,
                        "Tool wear [min]", "tool_wear_min", "tool_wear", "toolWear");

                readings.add(new SensorReading(
                        timestamp, machineId, airTemp, procTemp, rpm, torque, toolWear));
                index++;
            }
        }
        return readings;
    }

    private AlertRecord parseAlertRow(CSVRecord row, String defaultMachineId) {
        // Classic Part D format
        if (hasColumn(row, "severity") && hasColumn(row, "reason")) {
            return new AlertRecord(
                    Long.parseLong(row.get("timestamp")),
                    row.get("machine_id"),
                    AlertRecord.Severity.valueOf(row.get("severity").toUpperCase()),
                    row.get("reason"),
                    row.get("detector_name"));
        }

        // detection-alert evaluations export
        if (hasColumn(row, "alert_status")) {
            String status = row.get("alert_status").trim().toUpperCase();
            if ("SAFE".equals(status)) {
                return null; // ignore SAFE
            }
            AlertRecord.Severity severity = AlertRecord.Severity.valueOf(status);
            long timestamp = parseTimestamp(row, System.currentTimeMillis());
            String machineId = firstPresent(row, "machine_id", "machineId");
            if (machineId == null) {
                machineId = defaultMachineId;
            }
            String reason = "";
            if (hasColumn(row, "reasons")) {
                String raw = row.get("reasons");
                if (raw != null && !raw.isBlank()) {
                    reason = String.join("; ", raw.split(";;", -1));
                }
            } else if (hasColumn(row, "reason")) {
                reason = row.get("reason");
            }
            return new AlertRecord(
                    timestamp, machineId, severity, reason, DETECTION_ALERT_DETECTOR);
        }

        throw new IllegalArgumentException(
                "Alert CSV needs severity+reason or alert_status columns");
    }

    /** Prefer Kelvin columns; otherwise treat as °C and convert. */
    private double getTempKelvin(CSVRecord row, String[] kelvinNames, String[] celsiusNames) {
        for (String name : kelvinNames) {
            if (hasColumn(row, name)) {
                return Double.parseDouble(row.get(name));
            }
        }
        for (String name : celsiusNames) {
            if (hasColumn(row, name)) {
                return SensorReading.celsiusToKelvin(Double.parseDouble(row.get(name)));
            }
        }
        throw new IllegalArgumentException(
                "None of the column names found: "
                        + String.join(", ", kelvinNames) + ", "
                        + String.join(", ", celsiusNames));
    }

    private long parseTimestamp(CSVRecord row, long fallback) {
        if (hasColumn(row, "timestamp")) {
            return Long.parseLong(row.get("timestamp"));
        }
        if (hasColumn(row, "created_at")) {
            return Long.parseLong(row.get("created_at"));
        }
        return fallback;
    }

    private String firstPresent(CSVRecord row, String... names) {
        for (String name : names) {
            if (hasColumn(row, name)) {
                return row.get(name);
            }
        }
        return null;
    }

    private double getDouble(CSVRecord row, String... names) {
        for (String name : names) {
            if (hasColumn(row, name)) {
                return Double.parseDouble(row.get(name));
            }
        }
        throw new IllegalArgumentException(
                "None of the column names found: " + String.join(", ", names));
    }

    private boolean hasColumn(CSVRecord row, String name) {
        try {
            row.get(name);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static Reader bomSkippingReader(Path path) throws IOException {
        BufferedReader br = Files.newBufferedReader(path, StandardCharsets.UTF_8);
        br.mark(1);
        int first = br.read();
        if (first != '﻿') {
            br.reset();
        }
        return br;
    }
}
