# syntax=docker/dockerfile:1
FROM eclipse-temurin:21-jdk AS builder
WORKDIR /workspace

COPY project.yaml libs.versions.toml kotlin ./
COPY domain ./domain
COPY database ./database
COPY server ./server

RUN chmod +x ./kotlin && ./kotlin package -m server -f executable-jar

FROM eclipse-temurin:21-jre
WORKDIR /app

COPY --from=builder /workspace/build/tasks/_server_executableJarJvm/server-jvm-executable.jar ./server.jar

ENV PORT=8080
ENV DEV_MODE=true
EXPOSE 8080

CMD ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "/app/server.jar"]
