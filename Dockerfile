
# ==========================================
# STAGE 1: BUILD
# ==========================================
FROM maven:3.9.9-eclipse-temurin-17 AS build

WORKDIR /workspace

# Copy the entire Maven project.
# This includes sacco-parent and sacco-events.
COPY . .

ARG SERVICE
ARG BUILD_TYPE=reactor

# Build the selected microservice and its dependencies.
RUN set -eux; \
    if [ "$BUILD_TYPE" = "reactor" ]; then \
        mvn -B -f sacco-parent/pom.xml \
            -pl "../${SERVICE}" \
            -am clean package -DskipTests; \
    else \
        mvn -B -f "${SERVICE}/pom.xml" \
            clean package -DskipTests; \
    fi; \
    find "/workspace/${SERVICE}/target" \
        -maxdepth 1 \
        -type f \
        -name "*.jar" \
        ! -name "*.original" \
        -exec cp {} /tmp/app.jar \;

# ==========================================
# STAGE 2: RUNTIME
# ==========================================
FROM eclipse-temurin:17-jre

WORKDIR /app

# Copy only the executable JAR.
COPY --from=build /tmp/app.jar app.jar

# Run as a non-root user.
RUN useradd --system --uid 10001 appuser
USER appuser

ENTRYPOINT ["java", "-jar", "app.jar"]
