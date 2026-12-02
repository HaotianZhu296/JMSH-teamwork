package com.jmsh.detection_alert.mqtt;

import com.jmsh.detection_alert.domain.AlertStatus;
import com.jmsh.detection_alert.dto.EvaluationReturn;
import com.jmsh.detection_alert.dto.SensorReading;
import com.jmsh.detection_alert.service.DetectionService;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.integration.mqtt.support.MqttHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class MqttConfigTest {

    @Test
    void clientFactoryUsesConfiguredBrokerAndCredentialsWithoutConnecting() throws MqttException {
        MqttConfig config = config("tcp://test-broker:1883", "detector", "test-password");

        MqttConnectOptions options = config.mqttClientFactory().getConnectionOptions();

        assertArrayEquals(new String[]{"tcp://test-broker:1883"}, options.getServerURIs());
        assertTrue(options.isCleanSession());
        assertEquals("detector", options.getUserName());
        assertArrayEquals("test-password".toCharArray(), options.getPassword());
    }

    @Test
    void clientFactoryOmitsCredentialsWhenUsernameIsBlank() throws MqttException {
        MqttConfig config = config("tcp://test-broker:1883", "", "unused-password");

        MqttConnectOptions options = config.mqttClientFactory().getConnectionOptions();

        assertNull(options.getUserName());
        assertNull(options.getPassword());
    }

    @Test
    void receivedReadingIsProcessedAndAlertIsSentToMachineTopic() {
        DetectionService detectionService = mock(DetectionService.class);
        MqttConfig config = config("tcp://test-broker:1883", "detector", "test-password",
                detectionService);
        SensorReading expectedReading = new SensorReading("motor-7", "telemetry",
                40.0, 96.0, 1800.0, 30.0, 12.0);
        EvaluationReturn evaluation = new EvaluationReturn("motor-7", "telemetry", 0.8,
                AlertStatus.CRITICAL, AlertStatus.CRITICAL, List.of("Process temperature high"));
        when(detectionService.processSensorReading(any(SensorReading.class))).thenReturn(evaluation);
        MessageChannel alertChannel = mock(MessageChannel.class);

        config.handleInboundMessage("""
                {"machineId":"motor-7","sensorType":"telemetry","airTemperature":40.0,
                 "processTemperature":96.0,"rotationalSpeed":1800.0,"torque":30.0,"toolWear":12.0}
                """, alertChannel);

        verify(detectionService).processSensorReading(expectedReading);
        var messageCaptor = org.mockito.ArgumentCaptor.forClass(Message.class);
        verify(alertChannel).send(messageCaptor.capture());
        Message<?> sent = messageCaptor.getValue();
        assertEquals("alerts/motor-7", sent.getHeaders().get(MqttHeaders.TOPIC));
        assertEquals(evaluation, new ObjectMapper().readValue(sent.getPayload().toString(),
                EvaluationReturn.class));
    }

    @Test
    void safeReadingIsProcessedWithoutPublishingAnAlert() {
        DetectionService detectionService = mock(DetectionService.class);
        MqttConfig config = config("tcp://test-broker:1883", "", "", detectionService);
        EvaluationReturn evaluation = new EvaluationReturn("motor-2", "telemetry", 0.1,
                AlertStatus.SAFE, AlertStatus.SAFE, List.of());
        when(detectionService.processSensorReading(any(SensorReading.class))).thenReturn(evaluation);
        MessageChannel alertChannel = mock(MessageChannel.class);

        config.handleInboundMessage("""
                {"machineId":"motor-2","sensorType":"telemetry","airTemperature":40.0,
                 "processTemperature":50.0,"rotationalSpeed":1800.0,"torque":30.0,"toolWear":12.0}
                """, alertChannel);

        verify(detectionService).processSensorReading(any(SensorReading.class));
        verifyNoInteractions(alertChannel);
    }

    private static MqttConfig config(String brokerUrl, String username, String password) {
        return config(brokerUrl, username, password, mock(DetectionService.class));
    }

    private static MqttConfig config(String brokerUrl, String username, String password,
                                     DetectionService detectionService) {
        MqttConfig config = new MqttConfig(detectionService, new ObjectMapper());
        ReflectionTestUtils.setField(config, "brokerUrl", brokerUrl);
        ReflectionTestUtils.setField(config, "username", username);
        ReflectionTestUtils.setField(config, "password", password);
        return config;
    }
}
