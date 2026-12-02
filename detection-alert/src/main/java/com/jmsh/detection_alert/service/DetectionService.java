package com.jmsh.detection_alert.service;

import com.jmsh.detection_alert.anomaly.FailureRiskScorer;
import com.jmsh.detection_alert.domain.AlertStatus;
import com.jmsh.detection_alert.dto.EvaluationReturn;
import com.jmsh.detection_alert.dto.SensorReading;
import com.jmsh.detection_alert.dto.ThresholdEvaluation;
import com.jmsh.detection_alert.entity.Evaluation;
import com.jmsh.detection_alert.repository.EvaluationRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@Service
@RequiredArgsConstructor
public class DetectionService {
    @Value("${thresholds.airTemperature.warning}")
    private double warningAirTemperature;
    @Value("${thresholds.airTemperature.critical}")
    private double criticalAirTemperature;
    @Value("${thresholds.processTemperature.warning}")
    private double warningProcessTemperature;
    @Value("${thresholds.processTemperature.critical}")
    private double criticalProcessTemperature;
    @Value("${thresholds.rotationalSpeed.warning}")
    private double warningRotationalSpeed;
    @Value("${thresholds.rotationalSpeed.critical}")
    private double criticalRotationalSpeed;
    @Value("${thresholds.torque.warning}")
    private double warningTorque;
    @Value("${thresholds.torque.critical}")
    private double criticalTorque;
    @Value("${thresholds.toolWear.warning}")
    private double warningToolWear;
    @Value("${thresholds.toolWear.critical}")
    private double criticalToolWear;
    private final EvaluationRepository evaluationRepository;
    private final FailureRiskScorer failureRiskScorer;

    /**
     * Processes a sensor reading by evaluating it against thresholds and a predictive model, saving the evaluation to the database, and returning an EvaluationReturn object with the results.
     * @param sensorReading the sensor reading to be processed
     * @return EvaluationReturn containing the machine ID, sensor type, model score, rule-based status, overall alert status, and reasons for the alert status.
     */
    public EvaluationReturn processSensorReading(SensorReading sensorReading) {
        System.out.println("Processing sensor reading: " + sensorReading);
        ThresholdEvaluation thresholdEvaluation = evaluateThresholds(sensorReading);
        double modelScore = failureRiskScorer.probability(sensorReading);
        AlertStatus modelStatus = statusForScore(modelScore);
        if(modelStatus != AlertStatus.SAFE) {
            thresholdEvaluation.reasons().add(String.format(Locale.US,
                    "Failure model score %.3f >= WARNING threshold %.3f",
                    modelScore, failureRiskScorer.warningThreshold()));
        }
        AlertStatus alertStatus = highestSeverity(thresholdEvaluation.status(), modelStatus);

        Evaluation evaluation = Evaluation.builder()
                .machineId(sensorReading.machineId())
                .sensorType(sensorReading.sensorType())
                .airTemperature(sensorReading.airTemperature())
                .processTemperature(sensorReading.processTemperature())
                .rotationalSpeed(sensorReading.rotationalSpeed())
                .torque(sensorReading.torque())
                .toolWear(sensorReading.toolWear())
                .modelScore(modelScore)
                .alertStatus(alertStatus)
                .reasons(thresholdEvaluation.reasons())
                .build();
        evaluationRepository.save(evaluation);

        return new EvaluationReturn(
                sensorReading.machineId(),
                sensorReading.sensorType(),
                modelScore,
                thresholdEvaluation.status(),
                alertStatus,
                thresholdEvaluation.reasons()
        );
    }

    /**
     * Evaluates the sensor reading against predefined thresholds for each parameter and determines the alert status and reasons for any alerts.
     * @param reading the sensor reading to be evaluated
     * @return ThresholdEvaluation containing the overall alert status and a list of reasons for any alerts.
     */
    private ThresholdEvaluation evaluateThresholds(SensorReading reading) {
        AlertStatus status = AlertStatus.SAFE;
        List<String> reasons = new ArrayList<>();

        if (reading.airTemperature() >= criticalAirTemperature) {
            status = highestSeverity(status, AlertStatus.CRITICAL);
            reasons.add(thresholdReason(
                    "Air temperature", reading.airTemperature(), criticalAirTemperature, "°C", AlertStatus.CRITICAL));
        } else if (reading.airTemperature() >= warningAirTemperature) {
            status = highestSeverity(status, AlertStatus.WARNING);
            reasons.add(thresholdReason(
                    "Air temperature", reading.airTemperature(), warningAirTemperature, "°C", AlertStatus.WARNING));
        }

        if (reading.processTemperature() >= criticalProcessTemperature) {
            status = highestSeverity(status, AlertStatus.CRITICAL);
            reasons.add(thresholdReason(
                    "Process temperature", reading.processTemperature(), criticalProcessTemperature, "°C", AlertStatus.CRITICAL));
        } else if (reading.processTemperature() >= warningProcessTemperature) {
            status = highestSeverity(status, AlertStatus.WARNING);
            reasons.add(thresholdReason(
                    "Process temperature", reading.processTemperature(), warningProcessTemperature, "°C", AlertStatus.WARNING));
        }

        if (reading.rotationalSpeed() >= criticalRotationalSpeed) {
            status = highestSeverity(status, AlertStatus.CRITICAL);
            reasons.add(thresholdReason(
                    "Rotational speed", reading.rotationalSpeed(), criticalRotationalSpeed, "rpm", AlertStatus.CRITICAL));
        } else if (reading.rotationalSpeed() >= warningRotationalSpeed) {
            status = highestSeverity(status, AlertStatus.WARNING);
            reasons.add(thresholdReason(
                    "Rotational speed", reading.rotationalSpeed(), warningRotationalSpeed, "rpm", AlertStatus.WARNING));
        }

        if (reading.torque() >= criticalTorque) {
            status = highestSeverity(status, AlertStatus.CRITICAL);
            reasons.add(thresholdReason(
                    "Torque", reading.torque(), criticalTorque, "Nm", AlertStatus.CRITICAL));
        } else if (reading.torque() >= warningTorque) {
            status = highestSeverity(status, AlertStatus.WARNING);
            reasons.add(thresholdReason(
                    "Torque", reading.torque(), warningTorque, "Nm", AlertStatus.WARNING));
        }

        if (reading.toolWear() >= criticalToolWear) {
            status = highestSeverity(status, AlertStatus.CRITICAL);
            reasons.add(thresholdReason(
                    "Tool wear", reading.toolWear(), criticalToolWear, "min", AlertStatus.CRITICAL));
        } else if (reading.toolWear() >= warningToolWear) {
            status = highestSeverity(status, AlertStatus.WARNING);
            reasons.add(thresholdReason(
                    "Tool wear", reading.toolWear(), warningToolWear, "min", AlertStatus.WARNING));
        }

        return new ThresholdEvaluation(status, reasons);
    }

    private String thresholdReason(
            String parameter, double reading, double threshold, String unit, AlertStatus severity) {
        return String.format("%s %.2f %s >= %s threshold %.2f %s",
                parameter, reading, unit, severity, threshold, unit);
    }

    private AlertStatus statusForScore(double score) {
        if (score >= failureRiskScorer.warningThreshold()) {
            return AlertStatus.WARNING;
        }
        return AlertStatus.SAFE;
    }

    private AlertStatus highestSeverity(AlertStatus first, AlertStatus second) {
        return first.ordinal() >= second.ordinal() ? first : second;
    }

}
