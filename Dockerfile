# facet-mcp in a container. Use docker-compose.yml: finding the boards needs the host's network.
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package -DskipTests

# Debian-family, not Alpine: OpenCV's library needs glibc. ffmpeg makes GIFs small for the boards.
FROM eclipse-temurin:21-jre-noble
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg curl && rm -rf /var/lib/apt/lists/* \
 && useradd --create-home facet \
 && mkdir -p /data /config && chown facet: /data /config
COPY --from=build /src/target/facet-mcp.jar /app/facet-mcp.jar
USER facet
VOLUME ["/data", "/config"]
EXPOSE 8282
HEALTHCHECK --interval=30s --timeout=5s --start-period=60s \
  CMD curl -fsS "http://localhost:${SERVER_PORT:-8282}/actuator/health" || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-jar", "/app/facet-mcp.jar", \
  "--mcp.hub.data-dir=/data", "--mcp.config-dir=/config", "--spring.config.additional-location=optional:file:/config/"]
