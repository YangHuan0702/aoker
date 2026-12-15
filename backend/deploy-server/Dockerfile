FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml pom.xml
COPY deploy-server/pom.xml deploy-server/pom.xml
COPY deploy-server/src deploy-server/src
RUN mvn -B -f deploy-server/pom.xml package -DskipTests
FROM eclipse-temurin:21-jre
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl && curl -fsSL https://raw.githubusercontent.com/helm/helm/main/scripts/get-helm-3 | bash && apt-get purge -y curl && apt-get autoremove -y && rm -rf /var/lib/apt/lists/*
COPY --from=build /workspace/deploy-server/target/deploy-server-0.1.0.jar /app.jar
EXPOSE 8091
ENTRYPOINT ["java","-jar","/app.jar"]
