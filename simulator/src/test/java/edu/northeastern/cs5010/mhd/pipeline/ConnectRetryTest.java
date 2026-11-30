package edu.northeastern.cs5010.mhd.pipeline;

import org.eclipse.paho.client.mqttv3.MqttException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConnectRetryTest {

    private static MqttException brokerDown() {
        return new MqttException(MqttException.REASON_CODE_SERVER_CONNECT_ERROR);
    }

    @Test
    void connectsFirstTimeWithoutWaiting() throws Exception {
        List<Long> pauses = new ArrayList<>();
        int[] calls = {0};
        ConnectRetry.connect(() -> calls[0]++, 60_000, pauses::add);
        assertEquals(1, calls[0]);
        assertTrue(pauses.isEmpty());
    }

    @Test
    void retriesWithGrowingPausesUntilTheBrokerIsUp() throws Exception {
        List<Long> pauses = new ArrayList<>();
        int[] failuresLeft = {6};
        int[] calls = {0};
        ConnectRetry.connect(() -> {
            calls[0]++;
            if (failuresLeft[0]-- > 0) {
                throw brokerDown();
            }
        }, 60_000, pauses::add);

        assertEquals(7, calls[0]);
        // 0.5 s, 1 s, 2 s, 4 s, then 5 s at most.
        assertEquals(List.of(500L, 1000L, 2000L, 4000L, 5000L, 5000L), pauses);
    }

    @Test
    void givesUpAfterTheMaximumWaitAndThrowsTheLastError() {
        List<Long> pauses = new ArrayList<>();
        MqttException e = assertThrows(MqttException.class, () ->
                ConnectRetry.connect(() -> {
                    throw brokerDown();
                }, 1_200, pauses::add));
        assertEquals(MqttException.REASON_CODE_SERVER_CONNECT_ERROR, e.getReasonCode());
        assertEquals(1_200L, pauses.stream().mapToLong(Long::longValue).sum());
    }

    @Test
    void zeroMaxWaitMeansASingleAttempt() {
        int[] calls = {0};
        assertThrows(MqttException.class, () -> ConnectRetry.connect(() -> {
            calls[0]++;
            throw brokerDown();
        }, 0, ms -> {
            throw new AssertionError("must not wait");
        }));
        assertEquals(1, calls[0]);
    }

    @Test
    void refusalsThatWaitingCannotFixAreThrownImmediately() {
        for (int code : new int[]{
                MqttException.REASON_CODE_FAILED_AUTHENTICATION,
                MqttException.REASON_CODE_NOT_AUTHORIZED,
                MqttException.REASON_CODE_INVALID_CLIENT_ID,
                MqttException.REASON_CODE_INVALID_PROTOCOL_VERSION}) {
            int[] calls = {0};
            assertThrows(MqttException.class, () -> ConnectRetry.connect(() -> {
                calls[0]++;
                throw new MqttException(code);
            }, 60_000, ms -> {
                throw new AssertionError("must not wait for code " + code);
            }));
            assertEquals(1, calls[0], "code " + code);
        }
    }

    @Test
    void classifiesTheCommonBrokerDownCodesAsRetryable() {
        assertTrue(ConnectRetry.isRetryable(brokerDown()));
        assertTrue(ConnectRetry.isRetryable(new MqttException(MqttException.REASON_CODE_CLIENT_TIMEOUT)));
        assertTrue(ConnectRetry.isRetryable(new MqttException(MqttException.REASON_CODE_BROKER_UNAVAILABLE)));
        assertFalse(ConnectRetry.isRetryable(new MqttException(MqttException.REASON_CODE_NOT_AUTHORIZED)));
    }
}
