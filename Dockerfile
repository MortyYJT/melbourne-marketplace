FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml ./
COPY marketplace-common/ marketplace-common/
COPY marketplace-gateway/ marketplace-gateway/
COPY marketplace-user/ marketplace-user/
COPY marketplace-listing/ marketplace-listing/
COPY marketplace-trade/ marketplace-trade/
COPY marketplace-search/ marketplace-search/
ARG MODULE=marketplace-gateway
# Optional for networks where Maven Central is unreachable; no mirror is required on the server.
ARG MAVEN_MIRROR_URL
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    if [ -n "$MAVEN_MIRROR_URL" ]; then \
      printf '<settings><mirrors><mirror><id>build-mirror</id><mirrorOf>central</mirrorOf><url>%s</url></mirror></mirrors></settings>' "$MAVEN_MIRROR_URL" > /tmp/settings.xml; \
      mvn -B -s /tmp/settings.xml -pl "$MODULE" -am package; \
    else mvn -B -pl "$MODULE" -am package; fi && \
    cp "$MODULE/target/$MODULE-0.1.0-SNAPSHOT.jar" /workspace/application.jar

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10001 --user-group --create-home app
WORKDIR /app
COPY --from=build --chown=app:app /workspace/application.jar ./application.jar
ENV JAVA_TOOL_OPTIONS="-Xmx160m -XX:+UseSerialGC -XX:MaxMetaspaceSize=96m"
USER app
ENTRYPOINT ["java", "-jar", "/app/application.jar"]
