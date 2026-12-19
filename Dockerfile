# syntax=docker/dockerfile:1
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml .
COPY src ./src
RUN --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml,required=false \
    --mount=type=cache,target=/root/.m2/repository \
    mvn clean package -B -Daether.connector.http.retryHandler.count=5 -Daether.connector.requestTimeout=60000 && \
    find target/ -maxdepth 1 -name "flashcards-quiz-*.jar" ! -name "original-*.jar" ! -name "*-sources.jar" ! -name "*-javadoc.jar" -exec cp {} /build/app.jar \; && \
    test -f /build/app.jar

FROM eclipse-temurin:21-jre
WORKDIR /app
RUN groupadd --gid 1001 appuser && \
    useradd --create-home --uid 1001 --gid 1001 --shell /usr/sbin/nologin appuser && \
    mkdir -p /app/data && \
    chown -R 1001:1001 /app/data
COPY --from=build --chown=1001:1001 /build/app.jar /app/app.jar
USER 1001:1001
ENV PORT=8010 DB_PATH=/app/data/flashcards.db
EXPOSE 8010
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75.0", "-Djava.io.tmpdir=/tmp", "-jar", "/app/app.jar"]