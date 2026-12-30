# Kheya: build the jar, then run it on a JRE as a non-root user.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle build.gradle ./
COPY gradle gradle
RUN sed -i 's/\r$//' gradlew && ./gradlew --no-daemon --quiet dependencies > /dev/null
COPY src src
# A release passes its version (0.1.0); a local build is a snapshot.
ARG VERSION=
RUN ./gradlew --no-daemon --quiet bootJar ${VERSION:+-PreleaseVersion=$VERSION}

FROM eclipse-temurin:25-jre
RUN useradd --system --uid 10001 --no-create-home kheya
WORKDIR /app
COPY --from=build /src/build/libs/kheya-*.jar /app/kheya.jar
COPY LICENSE /app/LICENSE
USER kheya
# Outside "local" the API needs keys (KHEYA_API_KEYS or kheya.security.keys): the app refuses to start without them.
ENV KHEYA_ENVIRONMENT=production \
    KHEYA_DEFINITIONS=file:/definitions/
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/kheya.jar"]
