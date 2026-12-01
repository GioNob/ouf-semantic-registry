FROM scratch AS maven-repository
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
ENV MAVEN_OPTS="-Daether.connector.http.retryHandler.count=5 -Daether.connector.http.retryHandler.interval=5000 \
    -Daether.connector.http.retryHandler.intervalMax=3600000 -Daether.connector.http.retryHandler.serviceUnavailable=429,503"
COPY --from=maven-repository / /root/.m2/repository/
COPY pom.xml .
COPY src src
RUN mvn -B -ntp clean package -DskipTests

FROM scratch AS maven-repository-export
COPY --from=build /root/.m2/repository/ /

FROM eclipse-temurin:21-jre
RUN useradd --system --uid 10002 --no-create-home fixture
WORKDIR /app
COPY --from=build /workspace/target/semantic-provider-gateway-fixture-1.0.0.jar app.jar
USER 10002:10002
ENTRYPOINT ["java","-jar","/app/app.jar"]
