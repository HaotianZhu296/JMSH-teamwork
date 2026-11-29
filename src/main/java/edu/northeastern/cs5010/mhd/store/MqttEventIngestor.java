package edu.northeastern.cs5010.mhd.store;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import edu.northeastern.cs5010.mhd.model.AlertRecord;
import edu.northeastern.cs5010.mhd.model.AnomalyScore;
import edu.northeastern.cs5010.mhd.model.SensorReading;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Pure MQTT → EventStore message handler (no broker I/O).
 *
 * <p>Telemetry on {@code sensors/&lt;machine&gt;/telemetry} is stored as {@link SensorReading}
 * with °C → K conversion ({@link SensorReading#celsiusToKelvin(double)}). Alerts on
 * {@code alerts/&lt;machine&gt;} use the receive time as the timestamp (payloads have none).
 * Only WARNING/CRITICAL alerts become {@link AlertRecord} rows; SAFE is ignored.
 * {@code modelScore} is stored as an {@link AnomalyScore} with model name {@code detection-alert}.
 * Forecast topics are ignored. Malformed input is logged and skipped.
 *
 * <p>Calls are synchronized because Paho delivers on one callback thread but
 * {@link EventStore} uses a single SQLite connection.
 */
public class MqttEventIngestor {

    private static final Logger LOG = Logger.getLogger(MqttEventIngestor.class.getName());
    static final String DETECTOR_NAME = "detection-alert";
    private static final int DEDUP_CAPACITY = 1000;

    public enum Outcome {
        STORED_READING,
        STORED_ALERT,
        SKIPPED,
        IGNORED
    }

    private final EventStore store;
    private final LongSupplier clock;
    /** Recent (machineId|profileId|sampleIndex) keys to drop QoS-1 redeliveries. */
    private final Map<String, Boolean> recentReadingKeys;

    private int readingsStored;
    private int alertsStored;
    private int scoresStored;
    private int skipped;
    private AlertRecord lastAlert;

    public MqttEventIngestor(EventStore store) {
        this(store, System::currentTimeMillis);
    }

    public MqttEventIngestor(EventStore store, LongSupplier clock) {
        this.store = store;
        this.clock = clock;
        this.recentReadingKeys = new LinkedHashMap<>(256, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
                return size() > DEDUP_CAPACITY;
            }
        };
    }

    /**
     * Parse one MQTT message and store it when valid.
     * Never throws for bad payloads — logs and returns {@link Outcome#SKIPPED}.
     */
    public synchronized Outcome handle(String topic, byte[] payload) {
        if (topic == null || topic.isBlank()) {
            skip("missing topic");
            return Outcome.SKIPPED;
        }
        if (payload == null || payload.length == 0) {
            skip("empty payload on " + topic);
            return Outcome.SKIPPED;
        }

        String text;
        try {
            text = decodeUtf8(payload);
        } catch (CharacterCodingException e) {
            skip("non-UTF-8 payload on " + topic);
            return Outcome.SKIPPED;
        }

        try {
            if (isTelemetryTopic(topic)) {
                return handleTelemetry(topic, text);
            }
            if (isAlertTopic(topic)) {
                return handleAlert(topic, text);
            }
            // forecasts/# and anything else: ignore quietly
            return Outcome.IGNORED;
        } catch (SQLException e) {
            // Store/DB failure — skip this message, keep the subscriber alive.
            skip("bad message on " + topic + ": " + e.getMessage());
            return Outcome.SKIPPED;
        } catch (RuntimeException e) {
            // Non-object JSON, wrong field types, etc. — never crash the subscriber.
            skip("bad message on " + topic + ": " + e.getMessage());
            return Outcome.SKIPPED;
        }
    }

    private Outcome handleTelemetry(String topic, String text) throws SQLException {
        JsonObject json = JsonParser.parseString(text).getAsJsonObject();
        String machineId = requireString(json, "machineId");
        if (!json.has("airTemperature") || !json.has("processTemperature")
                || !json.has("rotationalSpeed") || !json.has("torque")
                || !json.has("toolWear") || !json.has("timestampMs")) {
            throw new IllegalArgumentException("telemetry missing required fields");
        }

        long timestamp = json.get("timestampMs").getAsLong();
        // Simulator publishes °C; EventStore keeps AI4I-style Kelvin.
        double airK = SensorReading.celsiusToKelvin(json.get("airTemperature").getAsDouble());
        double procK = SensorReading.celsiusToKelvin(json.get("processTemperature").getAsDouble());
        double rpm = json.get("rotationalSpeed").getAsDouble();
        double torque = json.get("torque").getAsDouble();
        double toolWear = json.get("toolWear").getAsDouble();

        // Cheap QoS-1 dedup using fields that are not in the readings table.
        if (json.has("profileId") && json.has("sampleIndex")) {
            String key = machineId + "|" + json.get("profileId").getAsInt()
                    + "|" + json.get("sampleIndex").getAsInt();
            if (recentReadingKeys.containsKey(key)) {
                skip("duplicate reading " + key);
                return Outcome.SKIPPED;
            }
            recentReadingKeys.put(key, Boolean.TRUE);
        }

        store.insertReading(new SensorReading(
                timestamp, machineId, airK, procK, rpm, torque, toolWear));
        readingsStored++;
        return Outcome.STORED_READING;
    }

    private Outcome handleAlert(String topic, String text) throws SQLException {
        JsonObject json = JsonParser.parseString(text).getAsJsonObject();
        String machineId = requireString(json, "machineId");
        String status = requireString(json, "alertStatus").toUpperCase();

        if ("SAFE".equals(status)) {
            return Outcome.IGNORED;
        }
        if (!"WARNING".equals(status) && !"CRITICAL".equals(status)) {
            throw new IllegalArgumentException("unknown alertStatus: " + status);
        }

        // Alert JSON has no timestamp — use receive time.
        long timestamp = clock.getAsLong();
        String reason = joinReasons(json);
        AlertRecord.Severity severity = AlertRecord.Severity.valueOf(status);
        AlertRecord alert = new AlertRecord(
                timestamp, machineId, severity, reason, DETECTOR_NAME);
        store.insertAlert(alert);
        alertsStored++;
        lastAlert = alert;

        if (json.has("modelScore") && !json.get("modelScore").isJsonNull()) {
            double score = json.get("modelScore").getAsDouble();
            store.insertScore(new AnomalyScore(
                    timestamp, machineId, score, DETECTOR_NAME));
            scoresStored++;
        }

        return Outcome.STORED_ALERT;
    }

    private static String joinReasons(JsonObject json) {
        if (!json.has("reasons") || json.get("reasons").isJsonNull()) {
            return "";
        }
        JsonElement el = json.get("reasons");
        if (el.isJsonArray()) {
            JsonArray arr = el.getAsJsonArray();
            List<String> parts = new ArrayList<>();
            for (JsonElement item : arr) {
                parts.add(item.getAsString());
            }
            return String.join("; ", parts);
        }
        return el.getAsString();
    }

    private static String requireString(JsonObject json, String field) {
        if (!json.has(field) || json.get(field).isJsonNull()) {
            throw new IllegalArgumentException("missing field: " + field);
        }
        String value = json.get(field).getAsString();
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("blank field: " + field);
        }
        return value;
    }

    static boolean isTelemetryTopic(String topic) {
        String[] parts = topic.split("/", -1);
        return parts.length == 3
                && "sensors".equals(parts[0])
                && "telemetry".equals(parts[2])
                && !parts[1].isEmpty();
    }

    static boolean isAlertTopic(String topic) {
        String[] parts = topic.split("/", -1);
        return parts.length == 2
                && "alerts".equals(parts[0])
                && !parts[1].isEmpty();
    }

    private static String decodeUtf8(byte[] payload) throws CharacterCodingException {
        CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        return decoder.decode(ByteBuffer.wrap(payload)).toString();
    }

    private void skip(String message) {
        skipped++;
        LOG.log(Level.WARNING, "MqttEventIngestor skip: {0}", message);
    }

    public synchronized int getReadingsStored() { return readingsStored; }
    public synchronized int getAlertsStored() { return alertsStored; }
    public synchronized int getScoresStored() { return scoresStored; }
    public synchronized int getSkipped() { return skipped; }
    public synchronized AlertRecord getLastAlert() { return lastAlert; }
}
