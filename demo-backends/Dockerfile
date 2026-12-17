# Demo backend image. Uses a full JDK because `java DemoBackend.java` compiles the
# single source file at startup (no build step needed for a demo).
ARG JDK_IMAGE=mcr.microsoft.com/openjdk/jdk:21-distroless
FROM ${JDK_IMAGE}
WORKDIR /app
COPY DemoBackend.java /app/DemoBackend.java
EXPOSE 9000
ENTRYPOINT ["java", "/app/DemoBackend.java"]
CMD ["--port", "9000"]
