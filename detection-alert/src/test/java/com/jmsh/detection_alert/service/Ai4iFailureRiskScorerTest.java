package com.jmsh.detection_alert.service;

import com.jmsh.detection_alert.anomaly.Ai4iFailureRiskScorer;
import com.jmsh.detection_alert.dto.SensorReading;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class Ai4iFailureRiskScorerTest {
    @Test
    void loadsPackagedClassifierAndReturnsFailureClassProbability() throws Exception {
        Ai4iFailureRiskScorer scorer = new Ai4iFailureRiskScorer();
        SensorReading reading = new SensorReading(
                "motor-01", "electric_motor",
                25.0, 35.0, 1500.0, 42.0, 0.0);

        double probability = scorer.probability(reading);

        assertTrue(Double.isFinite(probability));
        assertTrue(probability >= 0.0 && probability <= 1.0);
        assertTrue(scorer.warningThreshold() >= 0.0 && scorer.warningThreshold() <= 1.0);
    }
}
