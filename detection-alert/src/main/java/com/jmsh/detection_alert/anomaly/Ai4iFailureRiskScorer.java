package com.jmsh.detection_alert.anomaly;

import com.jmsh.detection_alert.dto.SensorReading;
import org.springframework.core.io.ClassPathResource;
import smile.classification.RandomForest;
import smile.data.DataFrame;
import smile.data.Tuple;
import smile.data.formula.Formula;
import smile.io.Read;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Properties;

public final class Ai4iFailureRiskScorer implements FailureRiskScorer {
    private static final String[] FEATURES = {
            "airTemperatureC", "processTemperatureC", "rotationalSpeed", "torque"
    };
    private static final String FEATURE_SCHEMA = String.join(",", FEATURES);
    private final RandomForest model;
    private final Formula formula;
    private final double warningThreshold;

    public Ai4iFailureRiskScorer() throws IOException, ClassNotFoundException {
        Properties metadata = new Properties();
        try (InputStream input = new ClassPathResource("anomaly/model.properties").getInputStream()) {
            metadata.load(input);
        }
        if (!"1".equals(metadata.getProperty("schema.version"))
                || !"3.1.1".equals(metadata.getProperty("smile.version"))
                || !"AI4I_RF".equals(metadata.getProperty("model.type"))
                || !FEATURE_SCHEMA.equals(metadata.getProperty("feature.names"))
                || !"1".equals(metadata.getProperty("failure.class"))) {
            throw new IOException("Incompatible AI4I failure model metadata");
        }
        warningThreshold = parseThreshold(metadata.getProperty("warning.probability.threshold"));

        Path temporaryModel = Files.createTempFile("ai4i-failure-", ".ser");
        try {
            try (InputStream input = new ClassPathResource("anomaly/failure_rf.ser").getInputStream()) {
                Files.copy(input, temporaryModel, StandardCopyOption.REPLACE_EXISTING);
            }
            Object loaded = Read.object(temporaryModel);
            if (!(loaded instanceof RandomForest randomForest)) {
                throw new IOException("Unexpected AI4I classifier type");
            }
            model = randomForest;
            formula = model.formula();
        } finally {
            Files.deleteIfExists(temporaryModel);
        }
    }

    @Override
    public double probability(SensorReading reading) {
        double[] values = {
                reading.airTemperature(),
                reading.processTemperature(),
                reading.rotationalSpeed(),
                reading.torque()
        };
        if (Arrays.stream(values).anyMatch(value -> !Double.isFinite(value))) {
            throw new IllegalArgumentException("Non-finite failure-model input");
        }
        Tuple tuple = formula.x(DataFrame.of(new double[][]{values}, FEATURES)).get(0);
        double[] posterior = new double[model.numClasses()];
        model.predict(tuple, posterior);
        int[] classes = model.classes();
        for (int i = 0; i < classes.length; i++) {
            if (classes[i] == 1) {
                double probability = posterior[i];
                if (!Double.isFinite(probability) || probability < 0 || probability > 1) {
                    throw new IllegalStateException("Classifier returned an invalid failure probability");
                }
                return probability;
            }
        }
        throw new IllegalStateException("Classifier has no failure class");
    }

    @Override
    public double warningThreshold() {
        return warningThreshold;
    }

    private static double parseThreshold(String value) throws IOException {
        try {
            double threshold = Double.parseDouble(value);
            if (!Double.isFinite(threshold) || threshold < 0 || threshold > 1) {
                throw new NumberFormatException("outside [0,1]");
            }
            return threshold;
        } catch (RuntimeException e) {
            throw new IOException("Invalid failure probability threshold", e);
        }
    }
}
