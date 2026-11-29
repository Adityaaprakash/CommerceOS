# syntax=docker/dockerfile:1

FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23 AS build
WORKDIR /workspace/apps/backend

COPY apps/backend/.mvn/ .mvn/
COPY apps/backend/mvnw apps/backend/pom.xml ./
RUN chmod +x mvnw && ./mvnw -B dependency:go-offline

COPY apps/backend/src/ src/
RUN ./mvnw -B clean package -DskipTests

FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.23 AS runtime
RUN apk upgrade --no-cache \
    && addgroup -g 1001 -S commerceos \
    && adduser -S commerceos -u 1001 -G commerceos
WORKDIR /app

COPY --from=build --chown=commerceos:commerceos /workspace/apps/backend/target/commerceos-backend-*.jar /app/app.jar

USER 1001
EXPOSE 8080

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
