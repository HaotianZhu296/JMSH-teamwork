package com.jmsh.detection_alert;

import com.jmsh.detection_alert.dto.SensorReading;
import com.jmsh.detection_alert.anomaly.FailureRiskScorer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = {
		"failure-model.enabled=false",
		"spring.datasource.url=jdbc:sqlite::memory:"
})
@Import(DetectionAlertApplicationTests.TestModelConfiguration.class)
class DetectionAlertApplicationTests {

	@Test
	void contextLoads() {
	}

	@TestConfiguration
	static class TestModelConfiguration {
		@Bean
		FailureRiskScorer testFailureRiskScorer() {
			return new FailureRiskScorer() {
				@Override
				public double probability(SensorReading reading) {
					return 0.0;
				}

				@Override
				public double warningThreshold() {
					return 1.0;
				}
			};
		}
	}
}
