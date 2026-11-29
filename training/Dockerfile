# Forecast service image: runs ml.motor.MotorForecastMqttMain with the published GBDT models.
# Build context: ./training (see docker-compose.yml). MQTT credentials come from
# FORECAST_MQTT_USERNAME / FORECAST_MQTT_PASSWORD.

# Build stage: compile and collect runtime jars.
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /src

COPY pom.xml .
COPY src ./src

# Only the GBDT models are used at runtime, so the native-library jars for other
# platforms (PyTorch for macOS, OpenBLAS/JavaCPP for x86/macOS/Windows) are left out.
RUN mvn -B -q -DskipTests package dependency:copy-dependencies \
      -DincludeScope=runtime \
      -DexcludeClassifiers=osx-aarch64,linux-x86_64,windows-x86_64,macosx-x86_64,macosx-arm64 \
      -DoutputDirectory=target/lib

# Runtime stage
FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /src/target/classes ./classes
COPY --from=build /src/target/lib ./lib
COPY results/rolling_full_v1 ./results/rolling_full_v1
COPY integration/forecast-docker.properties ./forecast.properties

CMD ["java", "-Xmx512m", "-Djava.awt.headless=true", "-cp", "classes:lib/*", \
     "ml.motor.MotorForecastMqttMain", "forecast.properties"]
