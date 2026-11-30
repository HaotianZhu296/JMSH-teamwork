package ml.motor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ForecastDeploymentTest {
    @TempDir Path temporary;

    private Properties config(String name) throws Exception {
        Properties p=new Properties();
        try(var reader=Files.newBufferedReader(Path.of("integration",name))){p.load(reader);}
        return p;
    }

    @Test void nativeAndDockerUseTheBrokerForecasterAccount() throws Exception {
        String acl=Files.readString(Path.of("..","config","acl.conf"));
        for(String name:new String[]{"forecast.properties","forecast-docker.properties"}) {
            Properties p=config(name);
            var options=MotorForecastMqttMain.connectionOptions(p,Map.of("FORECAST_MQTT_PASSWORD","test-password"));
            assertEquals("forecaster",options.getUserName());
            assertTrue(acl.contains("user "+options.getUserName()+"\n"));
            assertEquals("true",p.getProperty("anomaly.required"));
            assertEquals("models",p.getProperty("legacy.models.directory"));
        }
    }

    @Test void credentialsMustBeProvidedAndCanBeOverridden() {
        assertThrows(IllegalArgumentException.class,()->MotorForecastMqttMain.connectionOptions(new Properties(),Map.of()));
        var options=MotorForecastMqttMain.connectionOptions(new Properties(),
                Map.of("FORECAST_MQTT_USERNAME","custom-user","FORECAST_MQTT_PASSWORD","test-password"));
        assertEquals("custom-user",options.getUserName());
    }

    @Test void requiredMissingModelStopsStartupWithInstallInstructions() {
        Properties p=new Properties();p.setProperty("legacy.models.directory",temporary.toString());p.setProperty("anomaly.required","true");
        var error=assertThrows(IllegalStateException.class,()->MotorForecastMqttMain.loadAnomaly(p));
        assertTrue(error.getMessage().contains("download-anomaly-model.sh"));
    }

    @Test void optionalAnomalyExplicitlyReturnsUnavailable() throws Exception {
        Properties p=new Properties();p.setProperty("legacy.models.directory",temporary.toString());
        var result=MotorForecastMqttMain.loadAnomaly(p);
        assertNull(result.score());assertEquals(.6,result.threshold());
    }

    @Test void acceleratedReplayUsesMeasurementTimeAndStillRejectsGaps() throws Exception {
        var rows=MotorPredictMain.readHistory(Path.of("examples/profile79-history.jsonl"));
        var model=new BaselineForecaster(1,false);
        var service=new RollingForecastService(Map.of(1,model),null,DetectionConfig.experimental(.6),2,250);
        ForecastEnvelope result=null;
        for(var row:rows)result=service.onReading(row); // No delay between arrivals.
        assertEquals(61,result.historyCount());
        assertEquals("READY",result.forecasts().get("1").status());
        assertEquals(61000,result.forecasts().get("1").targetTimestampMs());
        var last=rows.get(60);
        var r=last.reading();
        var next=new MotorSensorMessage(last.machineId(),r.profileId(),r.sampleIndex()+2,
                r.statorWinding(),r.coolant(),r.ambient(),r.motorSpeed(),r.torque(),r.iD(),r.iQ(),r.uD(),r.uQ());
        result=service.onReading(new ForecastTelemetry(last.machineId(),61000,next.toMotorReading()));
        assertEquals(62000,result.forecasts().get("1").targetTimestampMs());
        assertEquals(61,result.historyCount());
        result=service.onReading(new ForecastTelemetry(last.machineId(),61010,next.toMotorReading()));
        assertEquals("WARMING_UP",result.forecastStatus());assertEquals(1,result.historyCount());
    }

    @Test
    @EnabledIfSystemProperty(named="motor.anomaly.integration",matches="true")
    void downloadedBundleMatchesManifestAndProducesAnomalyScores() throws Exception {
        Path bundle=Path.of("models");
        for(String line:Files.readAllLines(Path.of("integration/anomaly-model.sha256"))) {
            String[] parts=line.split("  ",2);
            String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(bundle.resolve(parts[1]))));
            assertEquals(parts[0],hash,parts[1]);
        }
        var setup=MotorForecastMqttMain.loadAnomaly(config("forecast.properties"));
        assertNotNull(setup.score());assertEquals(0.5258345543130906,setup.threshold());
        try(var registry=ForecastModelRegistry.load(Path.of("results/rolling_full_v1"))) {
            var service=new RollingForecastService(registry.models(),setup.score(),
                    new DetectionConfig(80,95,.5,80,setup.threshold()),2,250);
            ForecastEnvelope result=null;
            for(var row:MotorPredictMain.readHistory(Path.of("examples/profile79-history.jsonl"))) {
                result=service.onReading(row);
                assertNotNull(result.anomalyScore());assertTrue(Double.isFinite(result.anomalyScore()));
                assertNotNull(result.statisticalAnomaly());
                assertEquals(result.anomalyScore()>setup.threshold(),result.statisticalAnomaly());
            }
            assertEquals("READY",result.forecastStatus());
        }
    }
}
