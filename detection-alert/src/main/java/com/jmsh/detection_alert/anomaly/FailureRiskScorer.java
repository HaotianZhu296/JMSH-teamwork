package com.jmsh.detection_alert.anomaly;

import com.jmsh.detection_alert.dto.SensorReading;

public interface FailureRiskScorer {
    double probability(SensorReading reading);

    double warningThreshold();
}
