package ml.motor;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.eclipse.paho.client.mqttv3.*;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Exercises a separately running broker and forecast process using the committed fixture. */
@EnabledIfSystemProperty(named = "motor.mqtt.integration", matches = "true")
class ForecastMqttIntegrationTest {
    private final LinkedBlockingQueue<JsonObject> responses = new LinkedBlockingQueue<>();
    private final List<String> trace = new ArrayList<>();

    @Test
    @Timeout(90)
    void publishedModelsWorkThroughAuthenticatedMqtt() throws Exception {
        String broker = System.getProperty("motor.mqtt.broker", "tcp://127.0.0.1:1883");
        String prefix = "forecast-qa-" + UUID.randomUUID().toString().substring(0, 8);
        String machineA = prefix + "-a", machineB = prefix + "-b";
        var lines = Files.readAllLines(Path.of("examples/profile79-history.jsonl"));
        var expected = JsonParser.parseString(Files.readString(Path.of("examples/expected-forecast.json"))).getAsJsonObject();
        assertEquals(61, lines.size());

        try (var subscriber = new MqttClient(broker, prefix + "-in", new MemoryPersistence());
             var publisher = new MqttClient(broker, prefix + "-out", new MemoryPersistence())) {
            try {
                subscriber.setCallback(new MqttCallback() {
                    public void connectionLost(Throwable cause) { }
                    public void deliveryComplete(IMqttDeliveryToken token) { }
                    public void messageArrived(String topic, MqttMessage message) {
                        responses.add(JsonParser.parseString(new String(message.getPayload(), StandardCharsets.UTF_8)).getAsJsonObject());
                    }
                });
                subscriber.connect(credentials("DASH", "dashboard"));
                subscriber.subscribe(new String[]{"forecasts/" + machineA, "forecasts/" + machineB}, new int[]{1, 1});
                publisher.connect(credentials("SIM", "simulator"));

                // No wall-clock delay: measurement timestamps, not arrival times, define the 1 Hz history.
                for (int i = 0; i < lines.size(); i++) {
                    for (String machine : List.of(machineA, machineB)) {
                        JsonObject input = JsonParser.parseString(lines.get(i)).getAsJsonObject();
                        input.addProperty("machineId", machine);
                        JsonObject output = exchange(publisher, input);
                        assertEquals(i + 1, output.get("historyCount").getAsInt());
                        assertEquals(i < 60 ? "WARMING_UP" : "READY", output.get("forecastStatus").getAsString());
                        assertEquals(input.get("statorWinding").getAsDouble(), output.get("currentTemperatureC").getAsDouble());
                        double score = output.get("anomalyScore").getAsDouble();
                        assertTrue(Double.isFinite(score));
                        assertEquals(score > 0.5258345543130906, output.get("statisticalAnomaly").getAsBoolean());
                        for (int horizon : ForecastWindows.HORIZONS) {
                            var point = output.getAsJsonObject("forecasts").getAsJsonObject("" + horizon);
                            assertEquals(horizon, point.get("horizonSeconds").getAsInt());
                            assertEquals((i + horizon) * 1000L, point.get("targetTimestampMs").getAsLong());
                            if (i < 60) assertTrue(point.get("temperatureC").isJsonNull());
                            else {
                                assertEquals("READY", point.get("status").getAsString());
                                assertEquals(expected.getAsJsonObject("forecasts").getAsJsonObject("" + horizon)
                                        .get("temperatureC").getAsDouble(), point.get("temperatureC").getAsDouble(), 1e-6);
                            }
                        }
                    }
                }

                // Reuse the last measured values only to test protocol transitions, not prediction accuracy.
                JsonObject next = JsonParser.parseString(lines.get(60)).getAsJsonObject();
                next.addProperty("machineId", machineA);
                next.addProperty("sampleIndex", 122);
                next.addProperty("timestampMs", 61000);
                JsonObject rolled = exchange(publisher, next);
                assertEquals("READY", rolled.get("forecastStatus").getAsString());
                assertEquals(61, rolled.get("historyCount").getAsInt());
                assertEquals(62000, rolled.getAsJsonObject("forecasts").getAsJsonObject("1").get("targetTimestampMs").getAsLong());

                JsonObject invalid = next.deepCopy();
                invalid.remove("coolant");
                assertEquals("INVALID_INPUT", exchange(publisher, invalid).get("forecastStatus").getAsString());
                next.addProperty("machineId", machineB);
                assertEquals("READY", exchange(publisher, next).get("forecastStatus").getAsString());
                next.addProperty("machineId", machineA);
                assertEquals(1, exchange(publisher, next).get("historyCount").getAsInt());

                next.addProperty("machineId", machineB);
                next.addProperty("sampleIndex", 126);
                next.addProperty("timestampMs", 63000);
                assertEquals(1, exchange(publisher, next).get("historyCount").getAsInt());
                next.addProperty("profileId", 999);
                next.addProperty("sampleIndex", 0);
                next.addProperty("timestampMs", 64000);
                assertEquals(1, exchange(publisher, next).get("historyCount").getAsInt());

                assertEquals(128, trace.size());
                publisher.disconnect();
                subscriber.disconnect();
            } finally {
                if (publisher.isConnected()) publisher.disconnectForcibly(1000, 1000);
                if (subscriber.isConnected()) subscriber.disconnectForcibly(1000, 1000);
            }
        } finally {
            Files.createDirectories(Path.of("target"));
            Files.write(Path.of("target/mqtt-integration-trace.jsonl"), trace);
        }
    }

    private static MqttConnectOptions credentials(String prefix, String defaultUser) {
        String password = System.getenv(prefix + "_MQTT_PASSWORD");
        assertNotNull(password, "Set " + prefix + "_MQTT_PASSWORD for the external test broker");
        var options = new MqttConnectOptions();
        options.setConnectionTimeout(10);
        options.setCleanSession(true);
        options.setUserName(System.getenv().getOrDefault(prefix + "_MQTT_USERNAME", defaultUser));
        options.setPassword(password.toCharArray());
        return options;
    }

    private JsonObject exchange(MqttClient publisher, JsonObject input) throws Exception {
        String machine = input.get("machineId").getAsString();
        publisher.publish("sensors/" + machine + "/telemetry", input.toString().getBytes(StandardCharsets.UTF_8), 1, false);
        JsonObject output = responses.poll(10, TimeUnit.SECONDS);
        assertNotNull(output, "No forecast received for " + machine);
        trace.add(output.toString());
        assertEquals(machine, output.get("machineId").getAsString());
        return output;
    }
}
