package edu.northeastern.cs5010.mhd.store;

import edu.northeastern.cs5010.mhd.model.AlertRecord;
import org.eclipse.paho.client.mqttv3.IMqttMessageListener;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Thin Paho v3 wiring around {@link MqttEventIngestor}. Connects, subscribes, and
 * forwards each message to {@link MqttEventIngestor#handle(String, byte[])}.
 * Excluded from JaCoCo — needs a live broker to exercise.
 */
public class MqttIngestClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(MqttIngestClient.class.getName());
    private static final int QOS = 1;
    /** Upper bounds for shutdown, so a dead broker cannot stall SIGTERM / docker stop. */
    static final long DISCONNECT_QUIESCE_MS = 500;
    static final long DISCONNECT_TIMEOUT_MS = 1_000;
    static final long SHUTDOWN_WAIT_MS = 3_000;

    private final MqttEventIngestor ingestor;
    private final MqttClient client;

    public MqttIngestClient(MqttEventIngestor ingestor, String brokerUrl) throws MqttException {
        this.ingestor = ingestor;
        String clientId = "eventstore-ingest-" + UUID.randomUUID().toString().substring(0, 8);
        this.client = new MqttClient(brokerUrl, clientId, new MemoryPersistence());
    }

    /**
     * CLI entry used by {@code EventStoreMain ingest}:
     * {@code ingest <dbPath> [brokerUrl] [username] [password]}.
     */
    public static void runFromCli(String[] args, String defaultBroker, String defaultUser,
                                  String defaultPassword) throws Exception {
        String dbPath = args[1];
        String brokerUrl = args.length > 2 ? args[2] : defaultBroker;
        String username = args.length > 3 ? args[3] : defaultUser;
        String password = args.length > 4 ? args[4] : defaultPassword;

        // The shutdown hook stops the loop, then waits (bounded) until the MQTT client and the
        // store are closed. Without the wait the JVM halts as soon as the hook returns.
        AtomicBoolean running = new AtomicBoolean(true);
        CountDownLatch closed = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            running.set(false);
            try {
                closed.await(SHUTDOWN_WAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "ingest-shutdown"));

        try (EventStore store = new EventStore(dbPath)) {
            MqttEventIngestor ingestor = new MqttEventIngestor(store);
            try (MqttIngestClient client = new MqttIngestClient(ingestor, brokerUrl)) {
                client.connect(username, password);
                client.runUntilStopped(running, brokerUrl, username, dbPath);
            }
        } finally {
            closed.countDown();
        }
    }

    public void connect(String username, String password) throws MqttException {
        MqttConnectOptions options = new MqttConnectOptions();
        options.setCleanSession(true);
        options.setAutomaticReconnect(true);
        options.setUserName(username);
        options.setPassword(password == null ? new char[0] : password.toCharArray());
        client.connect(options);

        IMqttMessageListener listener = (topic, message) -> {
            try {
                ingestor.handle(topic, message.getPayload());
            } catch (Exception e) {
                // Never crash the subscriber callback.
                LOG.log(Level.SEVERE, "Unexpected error handling " + topic, e);
            }
        };
        client.subscribe("sensors/+/telemetry", QOS, listener);
        client.subscribe("alerts/+", QOS, listener);
        LOG.info("Subscribed to sensors/+/telemetry and alerts/+ on " + client.getServerURI());
    }

    /**
     * Blocks until {@code running} is cleared (by the shutdown hook on Ctrl+C / SIGTERM).
     * Prints each newly stored alert and a count line about every 10 seconds.
     */
    public void runUntilStopped(AtomicBoolean running, String brokerUrl, String username,
                                String dbPath) throws InterruptedException {
        System.out.printf("Ingesting from %s as %s into %s (Ctrl+C to stop)%n",
                brokerUrl, username, dbPath);

        int lastAlertCount = 0;
        long lastReportMs = System.currentTimeMillis();
        while (running.get()) {
            Thread.sleep(500);
            int alerts = ingestor.getAlertsStored();
            if (alerts > lastAlertCount) {
                AlertRecord a = ingestor.getLastAlert();
                if (a != null) {
                    System.out.println("Stored alert: " + a);
                }
                lastAlertCount = alerts;
            }
            long now = System.currentTimeMillis();
            if (now - lastReportMs >= 10_000) {
                System.out.printf("Ingest totals: readings=%d alerts=%d scores=%d skipped=%d%n",
                        ingestor.getReadingsStored(),
                        ingestor.getAlertsStored(),
                        ingestor.getScoresStored(),
                        ingestor.getSkipped());
                lastReportMs = now;
            }
        }
        System.out.println("Ingest stopped.");
    }

    public boolean isConnected() {
        return client.isConnected();
    }

    /**
     * Disconnects with short timeouts (a plain {@code disconnect()} can wait 30+ s on a broker
     * that is already gone), then force-closes so a pending auto-reconnect does not block.
     */
    @Override
    public void close() {
        try {
            client.disconnectForcibly(DISCONNECT_QUIESCE_MS, DISCONNECT_TIMEOUT_MS);
        } catch (MqttException e) {
            LOG.log(Level.FINE, "Disconnect on close failed (broker may be down)", e);
        }
        try {
            client.close(true);
        } catch (MqttException e) {
            LOG.log(Level.WARNING, "Error closing MQTT client", e);
        }
    }
}
