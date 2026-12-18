FROM eclipse-temurin:21-jre
WORKDIR /app
COPY target/deploy-server-0.1.0.jar /app/app.jar
EXPOSE 8091
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
