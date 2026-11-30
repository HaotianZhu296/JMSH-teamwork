package edu.northeastern.cs5010.mhd.pipeline;

import edu.northeastern.cs5010.mhd.model.MotorReading;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/**
 * Replays the Electric Motor Temperature dataset as live MQTT telemetry: one machine, the configured
 * profiles in order, one reading every {@code sim.interval} ms (default 1 s = 1 Hz).
 *
 * <p>Usage: {@code mvn exec:java -Dexec.mainClass=edu.northeastern.cs5010.mhd.pipeline.SensorSimulator}
 * (optional argument: path to a properties file; without it the built-in defaults are used, which are
 * the same as {@code src/main/resources/simulator.properties}).
 *
 * <p>Credentials come from the environment, never from files in Git: {@code MQTT_USERNAME},
 * {@code MQTT_PASSWORD}. For {@code ssl://} brokers, point the JVM at the trust store with
 * {@code -Djavax.net.ssl.trustStore=... -Djavax.net.ssl.trustStorePassword=...}.
 */
public final class SensorSimulator {

    private static final Logger LOG = Logger.getLogger(SensorSimulator.class.getName());
    /** Built-in defaults, packaged with the program (src/main/resources/simulator.properties). */
    static final String BUILT_IN_CONFIG = "/simulator.properties";
    private static final String CLIENT_ID = "sensor-simulator";
    /** The dataset is sampled at 2 Hz, so two consecutive rows of a profile are 500 ms apart. */
    static final long SOURCE_PERIOD_MS = 500;

    private SensorSimulator() {
    }

    /**
     * What goes into the {@code timestampMs} field of a message.
     *
     * <p>{@link #SIMULATED}: the time of the reading on the dataset's own clock. It starts at the
     * wall-clock time of the first message and then grows by exactly {@code stride * 500} ms per
     * message (1000 ms with the default stride 2), however fast the replay runs. Consumers that need
     * readings one second apart, such as the forecast service, therefore work at any {@code sim.interval}.
     *
     * <p>{@link #WALLCLOCK}: the time the message is published (the behaviour before this option existed).
     * With an interval below about 750 ms the forecast service resets its history on every message.
     *
     * <p>The real publish time is always sent as {@code publishedAtMs}.
     */
    public enum TimestampMode {
        SIMULATED, WALLCLOCK;

        static TimestampMode parse(String text) {
            try {
                return valueOf(text.trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(
                        "sim.timestamp_mode must be 'simulated' or 'wallclock', got '" + text + "'");
            }
        }
    }

    /** Settings keys follow README.md "Pipeline configuration". */
    public record Settings(
            String brokerUri,
            Path dataFile,
            int limit,
            int stride,
            List<Integer> profiles,
            long intervalMs,
            String machineId,
            String topicTemplate,
            long reconnectMaxWaitMs,
            OverheatScenario scenario,
            Path scenarioLogFile,
            double scenarioWarningC,
            double scenarioCriticalC,
            long connectMaxWaitMs,
            TimestampMode timestampMode) {

        /** Settings without a scenario log, with the default connect wait and simulated timestamps. */
        public Settings(String brokerUri, Path dataFile, int limit, int stride, List<Integer> profiles,
                        long intervalMs, String machineId, String topicTemplate,
                        long reconnectMaxWaitMs, OverheatScenario scenario) {
            this(brokerUri, dataFile, limit, stride, profiles, intervalMs, machineId, topicTemplate,
                    reconnectMaxWaitMs, scenario, null, 80.0, 95.0, 60_000, TimestampMode.SIMULATED);
        }

        public static Settings load(Path file) throws IOException {
            try (InputStream in = Files.newInputStream(file)) {
                return load(in);
            }
        }

        /** Reads settings from a properties stream; keys that are missing get their defaults. */
        public static Settings load(InputStream in) throws IOException {
            Properties p = new Properties();
            p.load(in);
            return new Settings(
                    p.getProperty("mqtt.broker", "tcp://localhost:1883"),
                    Path.of(p.getProperty("data.file", "data/measures_v2.csv")),
                    Integer.parseInt(p.getProperty("data.limit", "0")),
                    Integer.parseInt(p.getProperty("data.stride", "2")),
                    parseProfiles(p.getProperty("sim.profiles", "")),
                    Long.parseLong(p.getProperty("sim.interval", "1000")),
                    p.getProperty("sim.machine_id", "motor-01"),
                    p.getProperty("sim.topic_template", "sensors/{machine_id}/telemetry"),
                    Long.parseLong(p.getProperty("sim.reconnect_max_wait_ms", "60000")),
                    loadScenario(p),
                    logFile(p),
                    Double.parseDouble(p.getProperty("scenario.warning_c", "80").trim()),
                    Double.parseDouble(p.getProperty("scenario.critical_c", "95").trim()),
                    Long.parseLong(p.getProperty("mqtt.connect_max_wait_ms", "60000").trim()),
                    TimestampMode.parse(p.getProperty("sim.timestamp_mode", "simulated")));
        }

        /** Returns null unless {@code scenario.log_file} is set. */
        static Path logFile(Properties p) {
            String file = p.getProperty("scenario.log_file", "").trim();
            return file.isEmpty() ? null : Path.of(file);
        }

        static List<Integer> parseProfiles(String text) {
            List<Integer> out = new ArrayList<>();
            for (String part : text.split(",")) {
                if (!part.isBlank()) {
                    out.add(Integer.parseInt(part.trim()));
                }
            }
            return out;
        }

        /** Returns null unless {@code scenario.enabled=true}. */
        static OverheatScenario loadScenario(Properties p) {
            if (!Boolean.parseBoolean(p.getProperty("scenario.enabled", "false").trim())) {
                return null;
            }
            String base = p.getProperty("scenario.base_c", "").trim();
            return new OverheatScenario(
                    Integer.parseInt(p.getProperty("scenario.start", "100").trim()),
                    Integer.parseInt(p.getProperty("scenario.ramp", "120").trim()),
                    Integer.parseInt(p.getProperty("scenario.hold", "60").trim()),
                    base.isEmpty() ? Double.NaN : Double.parseDouble(base),
                    Double.parseDouble(p.getProperty("scenario.target_c", "125").trim()));
        }
    }

    /** Sends one message. Implemented by the MQTT client in {@link #main}; a fake in tests. */
    @FunctionalInterface
    public interface Publisher {
        void publish(String topic, String payload) throws MqttException, InterruptedException;
    }

    /**
     * Settings from the file named by the first argument, or the built-in defaults without an argument.
     * Logs which one is used.
     */
    static Settings loadSettings(String[] args) throws IOException {
        if (args.length > 0) {
            Path file = Path.of(args[0]);
            if (!Files.isRegularFile(file)) {
                throw new IOException("settings file not found: " + file.toAbsolutePath());
            }
            LOG.info("settings from " + file.toAbsolutePath());
            return Settings.load(file);
        }
        try (InputStream in = SensorSimulator.class.getResourceAsStream(BUILT_IN_CONFIG)) {
            if (in == null) {
                throw new IOException("built-in settings " + BUILT_IN_CONFIG + " are missing from the program");
            }
            LOG.info("no settings file given, using the built-in defaults");
            return Settings.load(in);
        }
    }

    /**
     * A relative dataset path is looked up in the working directory first and then in its parent,
     * so the program works when started from the repository root or from {@code simulator/}.
     */
    static Path resolveDataFile(Path configured) {
        if (configured.isAbsolute() || Files.exists(configured)) {
            return configured;
        }
        Path inParent = Path.of("..").resolve(configured).normalize();
        return Files.exists(inParent) ? inParent : configured;
    }

    /** Throws a message that says what to do when the dataset file is not there. */
    static void requireDataset(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new IOException("dataset not found: " + file.toAbsolutePath()
                    + ". Run ./scripts/download-dataset.sh from the repository root, or set data.file "
                    + "to the location of measures_v2.csv.");
        }
    }

    /**
     * Publishes every reading in order, applying the scripted scenario if one is configured.
     * Returns the number of messages sent.
     */
    public static int run(List<MotorReading> readings, Settings settings,
                          Publisher publisher, LongSupplier clockMs)
            throws MqttException, InterruptedException {
        return run(readings, settings, publisher, clockMs, null);
    }

    /** Same as above; if {@code recorder} is not null it sees every reading changed by the scenario. */
    public static int run(List<MotorReading> readings, Settings settings,
                          Publisher publisher, LongSupplier clockMs, ScenarioRecorder recorder)
            throws MqttException, InterruptedException {
        OverheatScenario scenario = settings.scenario();
        double datasetStartC = Double.NaN;
        if (scenario != null && scenario.startReading() < readings.size()) {
            datasetStartC = readings.get(scenario.startReading()).statorWindingC();
        }
        String topic = settings.topicTemplate().replace("{machine_id}", settings.machineId());
        long stepMs = (long) settings.stride() * SOURCE_PERIOD_MS;
        long startMs = 0;
        int sent = 0;
        for (int i = 0; i < readings.size(); i++) {
            MotorReading reading = readings.get(i);
            if (scenario != null) {
                reading = scenario.apply(reading, i, datasetStartC);
            }
            long publishedAtMs = clockMs.getAsLong();
            if (i == 0) {
                startMs = publishedAtMs;
            }
            long timestampMs = settings.timestampMode() == TimestampMode.WALLCLOCK
                    ? publishedAtMs
                    : startMs + i * stepMs;
            publisher.publish(topic,
                    TelemetryJson.format(reading, timestampMs, publishedAtMs, settings.machineId()));
            if (recorder != null) {
                recorder.observe(i, reading, timestampMs, publishedAtMs);
            }
            sent++;
            if (settings.intervalMs() > 0) {
                Thread.sleep(settings.intervalMs());
            }
        }
        return sent;
    }

    public static void main(String[] args) {
        int code = runProgram(args);
        if (code != 0) {
            System.exit(code);
        }
    }

    /** The whole program; returns the exit code (0 = ok). Problems the user can fix are logged in one line. */
    static int runProgram(String[] args) {
        try {
            Settings settings = loadSettings(args);
            Path dataFile = resolveDataFile(settings.dataFile());
            requireDataset(dataFile);
            List<MotorReading> readings = MotorDataReader.read(
                    dataFile, settings.profiles(), settings.stride(), settings.limit());
            LOG.info("loaded " + readings.size() + " readings from " + dataFile.toAbsolutePath());
            replay(readings, settings);
            return 0;
        } catch (MqttException e) {
            if (ConnectRetry.isTlsProblem(e)) {
                LOG.severe("TLS error: " + ConnectRetry.describe(e) + ". Check that the broker's CA certificate "
                        + "is in the trust store (-Djavax.net.ssl.trustStore and -Djavax.net.ssl.trustStorePassword) "
                        + "and that the host name in mqtt.broker is one of the names in the certificate.");
            } else {
                LOG.severe("MQTT error: " + ConnectRetry.describe(e) + " (reason code " + e.getReasonCode() + ")"
                        + (ConnectRetry.isRetryable(e) ? "" : ". Check MQTT_USERNAME and MQTT_PASSWORD."));
            }
            return 1;
        } catch (IOException | IllegalArgumentException e) {
            LOG.severe(e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.severe("interrupted");
            return 130;
        }
    }

    private static void replay(List<MotorReading> readings, Settings settings)
            throws MqttException, InterruptedException, IOException {
        MqttClient client = new MqttClient(settings.brokerUri(), CLIENT_ID, new MemoryPersistence());
        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(true);
        options.setAutomaticReconnect(true);
        String user = System.getenv("MQTT_USERNAME");
        String password = System.getenv("MQTT_PASSWORD");
        if (user != null && !user.isEmpty()) {
            options.setUserName(user);
            options.setPassword(password == null ? new char[0] : password.toCharArray());
        }
        ConnectRetry.connect(() -> client.connect(options), settings.connectMaxWaitMs(), Thread::sleep);
        try {
            Publisher direct = (topic, payload) -> {
                MqttMessage message = new MqttMessage(payload.getBytes(StandardCharsets.UTF_8));
                message.setQos(1);
                client.publish(topic, message);
            };
            Publisher publisher = new RetryingPublisher(direct, settings.reconnectMaxWaitMs(), Thread::sleep);
            ScenarioRecorder recorder = null;
            if (settings.scenario() != null && settings.scenarioLogFile() != null) {
                recorder = new ScenarioRecorder(settings.scenario(), settings.machineId(),
                        settings.scenarioWarningC(), settings.scenarioCriticalC());
            }
            try {
                int sent = run(readings, settings, publisher, System::currentTimeMillis, recorder);
                LOG.info("published " + sent + " messages to " + settings.brokerUri());
            } finally {
                if (recorder != null) {
                    recorder.writeTo(settings.scenarioLogFile());
                    LOG.info("scenario log written to " + settings.scenarioLogFile());
                }
            }
        } finally {
            if (client.isConnected()) {
                client.disconnect();
            }
            client.close();
        }
    }
}
