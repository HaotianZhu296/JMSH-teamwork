package com.jmsh.detection_alert.dto;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SensorReadingTest {
    @Test
    void normalizesNegativeTorqueToItsAbsoluteValue() {
        SensorReading reading = new SensorReading(
                "motor-01", "electric_motor", 25.0, 35.0, 1500.0, -42.8, 0.0);

        assertEquals(42.8, reading.torque(), 1e-10);
    }
}
