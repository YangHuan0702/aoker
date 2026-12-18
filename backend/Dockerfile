# Compatibility entry point for the platform API image.
FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml pom.xml
COPY platform-api/pom.xml platform-api/pom.xml
COPY platform-api/src platform-api/src
RUN --mount=type=cache,target=/root/.m2,sharing=locked mvn -B -ntp -f platform-api/pom.xml package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /workspace/platform-api/target/platform-api-0.1.0.jar /app/app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
