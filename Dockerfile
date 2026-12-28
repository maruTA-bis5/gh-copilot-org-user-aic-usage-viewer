FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /build

COPY pom.xml .
COPY src ./src

RUN mvn package -Dmaven.test.skip=true --batch-mode

FROM eclipse-temurin:21-jre

RUN groupadd --system app \
    && useradd --system --gid app --home-dir /app --create-home app \
    && mkdir -p /app/wildfly \
    && chown -R app:app /app

WORKDIR /app

COPY --from=builder --chown=app:app /build/target/gh-copilot-org-user-aic-usage-viewer-bootable.jar /app/app.jar

USER app

EXPOSE 8080

ENTRYPOINT ["java", "-jar", "/app/app.jar", "--install-dir=/app/wildfly", "-b=0.0.0.0"]
