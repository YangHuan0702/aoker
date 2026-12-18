FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml pom.xml
COPY deploy-server/pom.xml deploy-server/pom.xml
COPY deploy-server/src deploy-server/src
RUN --mount=type=cache,target=/root/.m2,sharing=locked mvn -B -ntp -f deploy-server/pom.xml package -DskipTests

FROM eclipse-temurin:21-jre
ARG HELM_VERSION=3.17.3
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl \
    && arch="$(dpkg --print-architecture)" \
    && curl -fsSL "https://get.helm.sh/helm-v${HELM_VERSION}-linux-${arch}.tar.gz" -o /tmp/helm.tar.gz \
    && tar -xzf /tmp/helm.tar.gz -C /tmp \
    && install "/tmp/linux-${arch}/helm" /usr/local/bin/helm \
    && rm -rf /tmp/helm.tar.gz "/tmp/linux-${arch}" /var/lib/apt/lists/*
WORKDIR /charts
COPY --from=build /workspace/deploy-server/target/deploy-server-0.1.0.jar /app/app.jar
EXPOSE 8091
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
