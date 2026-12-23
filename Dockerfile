# syntax=docker/dockerfile:1
FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /build
COPY pom.xml ./
COPY src ./src
RUN --mount=type=cache,target=/root/.m2 mvn -B -DskipTests package

FROM python:3.12-slim AS decoder
COPY src/main/python/requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir --target=/opt/heif --only-binary=:all: -r /tmp/requirements.txt

FROM eclipse-temurin:25-jre-noble AS runtime
RUN apt-get update \
    && apt-get upgrade -y \
    && apt-get install -y --no-install-recommends curl python3 \
    && rm -rf /var/lib/apt/lists/* \
    && groupadd --gid 10001 app && useradd --uid 10001 --gid app --no-create-home app
WORKDIR /app
COPY --from=decoder /opt/heif /usr/local/lib/python3.12/dist-packages/
RUN --mount=type=bind,source=src,target=/src,readonly \
    python3 -I /src/main/resources/heif_to_jpeg.py < /src/test/resources/photos/grid.heic > /dev/null
COPY --from=build --chown=app:app /build/target/signalements-0.0.1-SNAPSHOT.jar ./app.jar
USER app
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]
