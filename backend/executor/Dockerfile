FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml pom.xml
COPY executor/pom.xml executor/pom.xml
COPY executor/src executor/src
RUN --mount=type=cache,target=/root/.m2,sharing=locked mvn -B -ntp -f executor/pom.xml package -DskipTests

FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates git docker.io && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY --from=build /workspace/executor/target/executor-0.1.0.jar /app/app.jar
EXPOSE 8090
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
