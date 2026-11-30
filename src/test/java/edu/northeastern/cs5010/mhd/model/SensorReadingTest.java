package edu.northeastern.cs5010.mhd.model;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SensorReadingTest {

    @Test
    void tempDiffIsProcessMinusAir() {
        SensorReading r = new SensorReading(0L, "m1", 300.0, 295.5, 1500, 40, 0);
        // Can be negative if process temp is below air temp (no clamping).
        assertEquals(-4.5, r.getTempDiffK(), 1e-9);
    }

    @Test
    void toStringShowsKeyValues() {
        SensorReading r = new SensorReading(0L, "m1", 298.14, 308.66, 1551.4, 40, 0);
        assertEquals("Reading[machine=m1, procTemp=308.7K, airTemp=298.1K, rpm=1551]",
                r.toString());
    }

    @Test
    void celsiusToKelvinAddsOffset() {
        assertEquals(295.15, SensorReading.celsiusToKelvin(22.0), 1e-9);
        assertEquals(SensorReading.CELSIUS_TO_KELVIN, SensorReading.celsiusToKelvin(0.0), 1e-9);
    }
}

