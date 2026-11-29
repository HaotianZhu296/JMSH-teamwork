# Event store image: runs EventStoreMain ingest (Part D) against the compose broker.
# Build context: repo root (see docker-compose.yml and .dockerignore).

# Build stage
FROM maven:3.9-eclipse-temurin-17 AS build

WORKDIR /src

COPY pom.xml .
COPY src ./src

RUN mvn -B -q -DskipTests package dependency:copy-dependencies \
      -DincludeScope=runtime -DoutputDirectory=target/lib

# Runtime stage
FROM eclipse-temurin:17-jre

WORKDIR /app

COPY --from=build /src/target/lib ./lib
COPY --from=build /src/target/machine-overheating-detection-0.1.0-SNAPSHOT.jar app.jar

VOLUME ["/data"]

# Password comes from MQTT_PASSWORD (set in docker-compose.yml).
# Inspect the store: docker exec mhd-event-store java -jar app.jar summary /data/events.db
CMD ["java", "-jar", "app.jar", "ingest", "/data/events.db", "tcp://mosquitto:1883", "eventstore"]
