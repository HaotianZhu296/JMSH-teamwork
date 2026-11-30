package edu.northeastern.cs5010.mhd.pipeline;

import org.eclipse.paho.client.mqttv3.MqttException;

import javax.net.ssl.SSLException;

import java.util.logging.Logger;

/**
 * Retries the first connection to the broker, so the simulator can be started before the broker
 * is ready (for example in the same {@code docker compose up}). Paho only reconnects by itself after
 * a connection has worked once, so a broker that is not up yet needs this.
 *
 * <p>Only problems that can go away are retried (broker not reachable, timeout). A refusal that a
 * retry cannot fix is thrown at once: wrong user or password, not authorised, bad client id, and a
 * TLS problem (certificate not trusted, host name not in the certificate). A TLS error means the
 * broker is up and answering, so waiting does not help.
 */
public final class ConnectRetry {

    /** One connection attempt. */
    @FunctionalInterface
    public interface Connector {
        void connect() throws MqttException;
    }

    private static final Logger LOG = Logger.getLogger(ConnectRetry.class.getName());
    private static final long FIRST_BACKOFF_MS = 500;
    private static final long MAX_BACKOFF_MS = 5000;

    private ConnectRetry() {
    }

    /**
     * Calls the connector until it succeeds or {@code maxWaitMs} of pauses have been used up.
     * The last exception is thrown when giving up.
     */
    public static void connect(Connector connector, long maxWaitMs, RetryingPublisher.Sleeper sleeper)
            throws MqttException, InterruptedException {
        long waited = 0;
        long backoff = FIRST_BACKOFF_MS;
        int attempt = 1;
        while (true) {
            try {
                connector.connect();
                if (attempt > 1) {
                    LOG.info("connected to the broker after " + attempt + " attempts");
                }
                return;
            } catch (MqttException e) {
                if (!isRetryable(e)) {
                    throw e;
                }
                if (waited >= maxWaitMs) {
                    throw e;
                }
                long pause = Math.min(backoff, maxWaitMs - waited);
                LOG.warning("broker not reachable (" + describe(e) + "), attempt " + attempt
                        + ", retrying in " + pause + " ms");
                sleeper.sleep(pause);
                waited += pause;
                backoff = Math.min(backoff * 2, MAX_BACKOFF_MS);
                attempt++;
            }
        }
    }

    /** False for refusals that waiting cannot fix. */
    static boolean isRetryable(MqttException e) {
        if (isTlsProblem(e)) {
            return false;
        }
        switch (e.getReasonCode()) {
            case MqttException.REASON_CODE_INVALID_PROTOCOL_VERSION:
            case MqttException.REASON_CODE_INVALID_CLIENT_ID:
            case MqttException.REASON_CODE_FAILED_AUTHENTICATION:
            case MqttException.REASON_CODE_NOT_AUTHORIZED:
                return false;
            default:
                return true;
        }
    }

    /** True if an SSL/TLS error (handshake, untrusted certificate, wrong host name) is anywhere in the cause chain. */
    static boolean isTlsProblem(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SSLException) {
                return true;
            }
        }
        return false;
    }

    /**
     * A readable reason: the message of the innermost cause that has one. Paho wraps many errors in an
     * {@code MqttException} whose own message is only its class name.
     */
    static String describe(Throwable e) {
        String best = e.getMessage();
        for (Throwable t = e.getCause(); t != null; t = t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                best = t.getMessage();
            }
        }
        return best == null || best.isBlank() ? e.getClass().getSimpleName() : best;
    }
}
