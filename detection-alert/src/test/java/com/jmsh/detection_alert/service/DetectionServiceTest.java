package com.jmsh.detection_alert.service;

import com.jmsh.detection_alert.anomaly.FailureRiskScorer;
import com.jmsh.detection_alert.domain.AlertStatus;
import com.jmsh.detection_alert.dto.EvaluationReturn;
import com.jmsh.detection_alert.dto.SensorReading;
import com.jmsh.detection_alert.entity.Evaluation;
import com.jmsh.detection_alert.repository.EvaluationRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DetectionServiceTest {

    @Mock
    private EvaluationRepository evaluationRepository;

    @Mock
    private FailureRiskScorer failureRiskScorer;

    private DetectionService detectionService;

    @BeforeEach
    void setUp() {
        detectionService = new DetectionService(evaluationRepository, failureRiskScorer);
        when(failureRiskScorer.warningThreshold()).thenReturn(0.5);
        when(failureRiskScorer.probability(any())).thenReturn(0.1);
        ReflectionTestUtils.setField(detectionService, "warningAirTemperature", 75.0);
        ReflectionTestUtils.setField(detectionService, "criticalAirTemperature", 90.0);
        ReflectionTestUtils.setField(detectionService, "warningProcessTemperature", 80.0);
        ReflectionTestUtils.setField(detectionService, "criticalProcessTemperature", 95.0);
        ReflectionTestUtils.setField(detectionService, "warningRotationalSpeed", 4000.0);
        ReflectionTestUtils.setField(detectionService, "criticalRotationalSpeed", 5500.0);
        ReflectionTestUtils.setField(detectionService, "warningTorque", 0.8);
        ReflectionTestUtils.setField(detectionService, "criticalTorque", 1.0);
        ReflectionTestUtils.setField(detectionService, "warningToolWear", 50.0);
        ReflectionTestUtils.setField(detectionService, "criticalToolWear", 75.0);
    }

    @Test
    void processSensorReadingReturnsSafeEvaluationForNormalReading() {
        EvaluationReturn result = detectionService.processSensorReading(
                new SensorReading("machine-1", "baseline", 25.0, 40.0, 500.0, 0.3, 0.0)
        );

        assertEquals(AlertStatus.SAFE, result.ruleStatus());
        assertEquals(AlertStatus.SAFE, result.alertStatus());
        assertTrue(result.reasons().isEmpty());
        verifySavedEvaluation(AlertStatus.SAFE);
    }

    @Test
    void processSensorReadingChecksAllFieldsAndCriticalOverridesWarnings() {
        when(failureRiskScorer.probability(any())).thenReturn(0.6);
        EvaluationReturn result = detectionService.processSensorReading(
                new SensorReading("machine-2", "mixed", 80.0, 96.0, 4500.0, 0.9, 80.0)
        );

        assertEquals(AlertStatus.CRITICAL, result.ruleStatus());
        assertEquals(AlertStatus.CRITICAL, result.alertStatus());
        assertEquals(6, result.reasons().size());
        assertTrue(result.reasons().contains("Air temperature 80.00 °C >= WARNING threshold 75.00 °C"));
        assertTrue(result.reasons().contains("Process temperature 96.00 °C >= CRITICAL threshold 95.00 °C"));
        assertTrue(result.reasons().contains("Rotational speed 4500.00 rpm >= WARNING threshold 4000.00 rpm"));
        assertTrue(result.reasons().contains("Torque 0.90 Nm >= WARNING threshold 0.80 Nm"));
        assertTrue(result.reasons().contains("Tool wear 80.00 min >= CRITICAL threshold 75.00 min"));
        assertTrue(result.reasons().contains("Failure model score 0.600 >= WARNING threshold 0.500"));
        verifySavedEvaluation(AlertStatus.CRITICAL);
    }

    @Test
    void processSensorReadingAddsModelReasonWhenProbabilityReachesThreshold() {
        when(failureRiskScorer.probability(any())).thenReturn(0.5);
        EvaluationReturn result = detectionService.processSensorReading(
                new SensorReading("machine-3", "model-risk", 25.0, 70.0, 3000.0, 0.7, 0.0)
        );

        assertEquals(AlertStatus.SAFE, result.ruleStatus());
        assertEquals(AlertStatus.WARNING, result.alertStatus());
        assertEquals(0.5, result.modelScore());
        assertTrue(result.reasons().contains("Failure model score 0.500 >= WARNING threshold 0.500"));
    }

    @Test
    void modelScoreIsPersistedWithEvaluation() {
        when(failureRiskScorer.probability(any())).thenReturn(0.42);
        detectionService.processSensorReading(
                new SensorReading("machine-4", "model-risk", 25.0, 40.0, 500.0, 0.3, 0.0)
        );

        ArgumentCaptor<Evaluation> captor = ArgumentCaptor.forClass(Evaluation.class);
        verify(evaluationRepository).save(captor.capture());
        assertEquals(0.42, captor.getValue().getModelScore(), 1e-10);
    }

    private void verifySavedEvaluation(AlertStatus expectedStatus) {
        ArgumentCaptor<Evaluation> captor = ArgumentCaptor.forClass(Evaluation.class);
        verify(evaluationRepository).save(captor.capture());
        assertEquals(expectedStatus, captor.getValue().getAlertStatus());
    }
}
