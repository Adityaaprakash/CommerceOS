# syntax=docker/dockerfile:1

FROM eclipse-temurin:21.0.13.1_2-jdk-alpine-3.23 AS build
WORKDIR /workspace

COPY apps/backend/.mvn/ apps/backend/.mvn/
COPY apps/backend/mvnw apps/backend/pom.xml apps/backend/
RUN chmod +x apps/backend/mvnw && cd apps/backend && ./mvnw -B dependency:go-offline

COPY apps/backend/src/ apps/backend/src/
RUN cd apps/backend && ./mvnw -B clean package -DskipTests

FROM eclipse-temurin:21.0.13.1_2-jre-alpine-3.23 AS runtime
RUN addgroup -g 1001 -S commerceos && adduser -S commerceos -u 1001 -G commerceos
WORKDIR /app

COPY --from=build --chown=commerceos:commerceos /workspace/apps/backend/target/commerceos-backend-*.jar /app/app.jar

USER 1001
EXPOSE 8080

ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/app.jar"]
