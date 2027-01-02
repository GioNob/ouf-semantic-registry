FROM scratch AS maven-repository
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /build
ENV MAVEN_OPTS="-Dmaven.wagon.http.connectionTimeout=10000 -Dmaven.wagon.http.readTimeout=30000 -Djava.net.preferIPv4Stack=true \
    -Daether.connector.http.retryHandler.count=5 -Daether.connector.http.retryHandler.interval=5000 \
    -Daether.connector.http.retryHandler.intervalMax=3600000 -Daether.connector.http.retryHandler.serviceUnavailable=429,503"
COPY --from=maven-repository / /root/.m2/repository/
COPY pom.xml ./
COPY vendor/authorization-sdk vendor/authorization-sdk
RUN cd vendor/authorization-sdk && sha256sum -c SOURCE_SHA256SUMS && timeout --signal=TERM --kill-after=30s 10m mvn -B -ntp clean install
RUN timeout --signal=TERM --kill-after=30s 10m mvn -B -ntp -DskipTests dependency:go-offline
COPY src ./src
COPY contracts ./contracts
RUN timeout --signal=TERM --kill-after=30s 15m mvn -B -ntp -DskipTests package

FROM scratch AS maven-repository-export
COPY --from=build /root/.m2/repository/ /

# CI supplies its already verified JAR through a named context of the same name.
FROM scratch AS packaged-app
COPY --from=build /build/target/semantic-registry-*.jar /application.jar

FROM eclipse-temurin:21-jre
# Security updates published after the base image, as the Alpine modules do with apk upgrade.
RUN sed -i -E 's#http://(archive|security)\.ubuntu\.com/#https://\1.ubuntu.com/#g' /etc/apt/sources.list.d/ubuntu.sources \
 && apt-get -o Acquire::Retries=3 update --error-on=any \
 && DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 upgrade -y --no-install-recommends \
 && rm -rf /var/lib/apt/lists/*
RUN useradd --system --uid 10001 --no-create-home --shell /usr/sbin/nologin ouf
# The base-image Pebble supervisor is unused by the explicit Java ENTRYPOINT.
# Remove its separately reported Go executable from this new candidate only.
RUN rm -f /usr/bin/pebble
WORKDIR /app
COPY --from=packaged-app /application.jar /app/application.jar
USER 10001:10001
EXPOSE 8080
# A process without memory ends, and the container starts it again. MemoryGuard ends the one that only collects.
ENV JDK_JAVA_OPTIONS="-XX:+ExitOnOutOfMemoryError"
ENTRYPOINT ["java","-XX:MaxRAMPercentage=75","-jar","/app/application.jar"]
