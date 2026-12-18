FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./pom.xml
COPY platform-api/pom.xml platform-api/pom.xml
COPY gateway/pom.xml gateway/pom.xml
COPY executor/pom.xml executor/pom.xml
COPY platform-api/src platform-api/src
COPY gateway/src gateway/src
COPY executor/src executor/src
RUN mvn -B -pl executor -am package -DskipTests

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends git docker.io && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /workspace/executor/target/executor-0.1.0.jar /app/executor.jar
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/executor.jar"]
