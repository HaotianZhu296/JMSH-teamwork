package com.jmsh.detection_alert.anomaly;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;

@Configuration
public class FailureModelConfiguration {
    @Bean
    @ConditionalOnProperty(name = "failure-model.enabled", havingValue = "true", matchIfMissing = true)
    public FailureRiskScorer failureRiskScorer() throws IOException, ClassNotFoundException {
        return new Ai4iFailureRiskScorer();
    }
}
