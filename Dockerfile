# Load balancer image.
#
# Build the jar first, then the image:
#   mvn -DskipTests package
#   docker build -t load-balancer .
#
# Runtime: Google's distroless Java 21 (JRE only, no shell, no package manager, runs as the
# unprivileged "nonroot" user). An internet-facing proxy should have as little in its image as
# possible. The jar is built outside the image (as CI usually does) so the image never contains
# Maven, sources or a compiler.
ARG RUNTIME_IMAGE=gcr.io/distroless/java21-debian12:nonroot
FROM ${RUNTIME_IMAGE}

WORKDIR /app
COPY target/load-balancer.jar /app/load-balancer.jar
COPY config.yaml /app/config.yaml

ENV LB_CONFIG=/app/config.yaml
EXPOSE 8080 9090

# No curl in distroless: a tiny Java class does the check.
HEALTHCHECK --interval=10s --timeout=3s --start-period=10s --retries=3 \
  CMD ["java", "-cp", "/app/load-balancer.jar", "io.github.raj_diwate.lb.HealthProbe"]

# Container-aware heap sizing; TCP_NODELAY is set by the app itself (see NetworkDefaults).
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/load-balancer.jar"]
