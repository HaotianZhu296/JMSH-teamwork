package edu.northeastern.cs5010.mhd.pipeline;

import edu.northeastern.cs5010.mhd.model.MotorReading;

import java.util.Locale;

/**
 * Unified JSON telemetry format for cross-module MQTT communication.
 * Maps Electric Motor Temperature dataset fields to the shared schema
 * expected by the detection service and event store.
 */
public final class TelemetryJson {

    private TelemetryJson() {
    }

    /** Same as the four-argument version, for a message whose sample time is its publish time. */
    public static String format(MotorReading r, long timestampMs, String machineId) {
        return format(r, timestampMs, timestampMs, machineId);
    }

    /**
     * @param timestampMs   time of the reading (see {@code SensorSimulator.TimestampMode})
     * @param publishedAtMs wall-clock time at which the simulator published the message; use this one
     *                      to measure latency
     */
    public static String format(MotorReading r, long timestampMs, long publishedAtMs, String machineId) {
        return String.format(Locale.ROOT,
                "{\"timestampMs\":%d,\"publishedAtMs\":%d,\"machineId\":\"%s\",\"sensorType\":\"electric_motor\","
                        + "\"airTemperature\":%.4f,\"processTemperature\":%.4f,"
                        + "\"rotationalSpeed\":%.4f,\"torque\":%.4f,\"toolWear\":0.0,"
                        + "\"profileId\":%d,\"sampleIndex\":%d,"
                        + "\"coolantC\":%.4f,\"iD\":%.4f,\"iQ\":%.4f,\"uD\":%.4f,\"uQ\":%.4f}",
                timestampMs, publishedAtMs, machineId,
                r.ambientC(), r.statorWindingC(),
                r.motorSpeed(), r.torque(),
                r.profileId(), r.sampleIndex(),
                r.coolantC(), r.iD(), r.iQ(), r.uD(), r.uQ());
    }
}
