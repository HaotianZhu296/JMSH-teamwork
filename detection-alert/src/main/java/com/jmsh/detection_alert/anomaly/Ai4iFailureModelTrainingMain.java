package com.jmsh.detection_alert.anomaly;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import smile.base.cart.SplitRule;
import smile.classification.RandomForest;
import smile.data.DataFrame;
import smile.data.Tuple;
import smile.data.formula.Formula;
import smile.data.vector.IntVector;
import smile.io.Write;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.Random;
import java.util.stream.LongStream;

/** Trains a pointwise AI4I machine-failure classifier and packages it for detection-alert. */
public final class Ai4iFailureModelTrainingMain {
    private static final String[] FEATURES = {
            "airTemperatureC", "processTemperatureC", "rotationalSpeed", "torque"
    };
    private static final String LABEL_COLUMN = "failure";
    private static final String CSV_FAILURE_COLUMN = "Machine failure";
    private static final long SEED = 42;
    private static final int TREES = 300;

    private record Sample(double[] features, int failure) {}

    private Ai4iFailureModelTrainingMain() {}

    public static void main(String[] args) throws Exception {
        if (args.length > 2) {
            throw new IllegalArgumentException(
                    "Usage: Ai4iFailureModelTrainingMain [dataset.csv] [output-directory]");
        }
        Path csv = args.length > 0
                ? Path.of(args[0])
                : moduleRoot().resolve(
                        "src/main/java/com/jmsh/detection_alert/anomaly/ai4i2020.csv");
        Path output = args.length > 1
                ? Path.of(args[1])
                : moduleRoot().resolve("src/main/resources/anomaly");
        List<Sample> samples = readSamples(csv);

        List<Integer> normal = new ArrayList<>();
        List<Integer> failures = new ArrayList<>();
        for (int i = 0; i < samples.size(); i++) {
            (samples.get(i).failure() == 1 ? failures : normal).add(i);
        }
        if (failures.size() < 2 || normal.size() < 2) {
            throw new IllegalArgumentException("Need at least two records of each failure class");
        }

        byte[] partition = new byte[samples.size()];
        assignPartitions(normal, partition, SEED);
        assignPartitions(failures, partition, SEED + 1);
        List<Sample> train = new ArrayList<>();
        List<Sample> calibration = new ArrayList<>();
        List<Sample> test = new ArrayList<>();
        for (int i = 0; i < samples.size(); i++) {
            switch (partition[i]) {
                case 0 -> train.add(samples.get(i));
                case 1 -> calibration.add(samples.get(i));
                case 2 -> test.add(samples.get(i));
                default -> throw new IllegalStateException("Unknown dataset partition");
            }
        }

        Formula formula = Formula.lhs(LABEL_COLUMN);
        RandomForest model = RandomForest.fit(
                formula, toFrame(train), TREES, 0, SplitRule.GINI,
                12, 128, 5, 1.0, null, LongStream.range(0, TREES).map(i -> SEED + i + 2));

        double threshold = chooseThreshold(model, formula, calibration);
        int tp = 0, fp = 0, fn = 0, tn = 0;
        for (Sample sample : test) {
            boolean predicted = failureProbability(model, formula, sample.features()) >= threshold;
            if (predicted && sample.failure() == 1) tp++;
            else if (predicted) fp++;
            else if (sample.failure() == 1) fn++;
            else tn++;
        }
        double precision = ratio(tp, tp + fp);
        double recall = ratio(tp, tp + fn);
        double f1 = precision + recall == 0 ? 0 : 2 * precision * recall / (precision + recall);

        Files.createDirectories(output);
        Write.object(model, output.resolve("failure_rf.ser"));
        Properties metadata = new Properties();
        metadata.setProperty("schema.version", "1");
        metadata.setProperty("smile.version", "3.1.1");
        metadata.setProperty("model.type", "AI4I_RF");
        metadata.setProperty("feature.names", String.join(",", FEATURES));
        metadata.setProperty("failure.class", "1");
        metadata.setProperty("warning.probability.threshold", Double.toString(threshold));
        metadata.setProperty("training.seed", Long.toString(SEED));
        metadata.setProperty("training.rows", Integer.toString(train.size()));
        metadata.setProperty("calibration.rows", Integer.toString(calibration.size()));
        metadata.setProperty("test.rows", Integer.toString(test.size()));
        metadata.setProperty("test.tp", Integer.toString(tp));
        metadata.setProperty("test.fp", Integer.toString(fp));
        metadata.setProperty("test.fn", Integer.toString(fn));
        metadata.setProperty("test.tn", Integer.toString(tn));
        metadata.setProperty("test.precision", Double.toString(precision));
        metadata.setProperty("test.recall", Double.toString(recall));
        metadata.setProperty("test.f1", Double.toString(f1));
        try (var writer = Files.newBufferedWriter(
                output.resolve("model.properties"), StandardCharsets.UTF_8)) {
            metadata.store(writer, "AI4I machine-failure model and held-out validation");
        }
        writeThresholdReport(model, formula, test, output.resolve("threshold-report.csv"), threshold);

        System.out.printf("Rows=%d train=%d calibration=%d test=%d failures(train/test)=%d/%d%n",
                samples.size(), train.size(), calibration.size(), test.size(),
                train.stream().filter(s -> s.failure() == 1).count(),
                test.stream().filter(s -> s.failure() == 1).count());
        System.out.printf("Threshold=%.6f held-out-test precision=%.4f recall=%.4f F1=%.4f%n",
                threshold, precision, recall, f1);
        System.out.println("Packaged model at " + output.toAbsolutePath());
    }

    private static Path moduleRoot() {
        Path current = Path.of("").toAbsolutePath();
        if (Files.isRegularFile(current.resolve(
                "src/main/java/com/jmsh/detection_alert/anomaly/ai4i2020.csv"))) {
            return current;
        }
        Path nestedModule = current.resolve("detection-alert");
        if (Files.isRegularFile(nestedModule.resolve(
                "src/main/java/com/jmsh/detection_alert/anomaly/ai4i2020.csv"))) {
            return nestedModule;
        }
        throw new IllegalStateException(
                "Could not locate detection-alert module and its anomaly/ai4i2020.csv dataset");
    }

    private static List<Sample> readSamples(Path csv) throws IOException {
        if (!Files.isRegularFile(csv)) {
            throw new IllegalArgumentException("AI4I CSV not found: " + csv.toAbsolutePath());
        }
        CSVFormat format = CSVFormat.DEFAULT.builder()
                .setHeader()
                .setSkipHeaderRecord(true)
                .setTrim(true)
                .get();
        try (Reader reader = withoutBom(csv);
             CSVParser parser = format.parse(reader)) {
            for (String required : List.of(
                    "Air temperature [K]", "Process temperature [K]",
                    "Rotational speed [rpm]", "Torque [Nm]", CSV_FAILURE_COLUMN)) {
                if (!parser.getHeaderMap().containsKey(required)) {
                    throw new IOException("AI4I CSV is missing column: " + required);
                }
            }
            List<Sample> samples = new ArrayList<>();
            for (CSVRecord row : parser) {
                double airC = Double.parseDouble(row.get("Air temperature [K]")) - 273.15;
                double processC = Double.parseDouble(row.get("Process temperature [K]")) - 273.15;
                double rpm = Double.parseDouble(row.get("Rotational speed [rpm]"));
                double torque = Double.parseDouble(row.get("Torque [Nm]"));
                int failure = Integer.parseInt(row.get(CSV_FAILURE_COLUMN));
                if ((failure != 0 && failure != 1)
                        || !Double.isFinite(airC) || !Double.isFinite(processC)
                        || !Double.isFinite(rpm) || !Double.isFinite(torque)) {
                    throw new IOException("Invalid AI4I data at row " + row.getRecordNumber());
                }
                samples.add(new Sample(new double[]{airC, processC, rpm, torque}, failure));
            }
            return samples;
        }
    }

    private static Reader withoutBom(Path csv) throws IOException {
        BufferedReader reader = Files.newBufferedReader(csv, StandardCharsets.UTF_8);
        reader.mark(1);
        if (reader.read() != '\uFEFF') reader.reset();
        return reader;
    }

    private static void assignPartitions(List<Integer> indices, byte[] partitions, long seed) {
        Collections.shuffle(indices, new Random(seed));
        if (indices.size() < 3) {
            throw new IllegalArgumentException("Need at least three examples per failure class");
        }
        int trainCount = Math.max(1, (int) Math.floor(indices.size() * 0.70));
        int calibrationCount = Math.max(1, (int) Math.floor(indices.size() * 0.15));
        while (trainCount + calibrationCount >= indices.size()) trainCount--;
        for (int i = 0; i < indices.size(); i++) {
            partitions[indices.get(i)] = (byte) (i < trainCount ? 0
                    : i < trainCount + calibrationCount ? 1 : 2);
        }
    }

    private static DataFrame toFrame(List<Sample> samples) {
        double[][] x = new double[samples.size()][FEATURES.length];
        int[] y = new int[samples.size()];
        for (int i = 0; i < samples.size(); i++) {
            x[i] = samples.get(i).features();
            y[i] = samples.get(i).failure();
        }
        return DataFrame.of(x, FEATURES).merge(IntVector.of(LABEL_COLUMN, y));
    }

    private static double chooseThreshold(RandomForest model, Formula formula, List<Sample> validation) {
        double best = 0.5;
        double bestF1 = -1;
        double bestPrecision = -1;
        for (int step = 1; step <= 99; step++) {
            double threshold = step / 100.0;
            int tp = 0, fp = 0, fn = 0;
            for (Sample sample : validation) {
                boolean predicted = failureProbability(model, formula, sample.features()) >= threshold;
                if (predicted && sample.failure() == 1) tp++;
                else if (predicted) fp++;
                else if (sample.failure() == 1) fn++;
            }
            double recall = ratio(tp, tp + fn);
            double precision = ratio(tp, tp + fp);
            double f1 = precision + recall == 0 ? 0
                    : 2 * precision * recall / (precision + recall);
            if (f1 > bestF1 || (f1 == bestF1 && precision > bestPrecision)) {
                best = threshold;
                bestF1 = f1;
                bestPrecision = precision;
            }
        }
        return best;
    }

    private static void writeThresholdReport(
            RandomForest model,
            Formula formula,
            List<Sample> test,
            Path output,
            double selectedThreshold) throws IOException {
        List<String> rows = new ArrayList<>();
        rows.add("threshold,tp,fp,fn,tn,precision,recall,f1");
        for (int step = 1; step <= 99; step++) {
            double threshold = step / 100.0;
            int tp = 0, fp = 0, fn = 0, tn = 0;
            for (Sample sample : test) {
                boolean predicted = failureProbability(model, formula, sample.features()) >= threshold;
                if (predicted && sample.failure() == 1) tp++;
                else if (predicted) fp++;
                else if (sample.failure() == 1) fn++;
                else tn++;
            }
            double precision = ratio(tp, tp + fp);
            double recall = ratio(tp, tp + fn);
            double f1 = precision + recall == 0 ? 0
                    : 2 * precision * recall / (precision + recall);
            rows.add(String.format(java.util.Locale.ROOT,
                    "%.2f,%d,%d,%d,%d,%.6f,%.6f,%.6f,%s",
                    threshold, tp, fp, fn, tn, precision, recall, f1,
                    Math.abs(threshold - selectedThreshold) < 1e-9 ? "selected" : ""));
        }
        rows.set(0, rows.get(0) + ",selection");
        Files.write(output, rows, StandardCharsets.UTF_8);
    }

    private static double failureProbability(RandomForest model, Formula formula, double[] features) {
        DataFrame input = DataFrame.of(new double[][]{features}, FEATURES);
        Tuple tuple = formula.x(input).get(0);
        double[] posterior = new double[model.numClasses()];
        model.predict(tuple, posterior);
        int[] classes = model.classes();
        for (int i = 0; i < classes.length; i++) {
            if (classes[i] == 1) return posterior[i];
        }
        throw new IllegalStateException("Trained classifier has no failure class");
    }

    private static double ratio(int numerator, int denominator) {
        return denominator == 0 ? 0 : (double) numerator / denominator;
    }
}
