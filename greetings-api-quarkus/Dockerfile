# Built from the sources, no JDK or Maven needed on the machine:
#   docker build -t ghcr.io/orgkeep/greetings-api-quarkus .
# (the demo compose builds it with docker compose up --build)

FROM maven:3.10.0-eclipse-temurin-27 AS build
WORKDIR /build
# the dependencies first, in their own layer: rebuilt only when the pom changes
COPY pom.xml .
RUN mvn -q -B dependency:go-offline
COPY src src
RUN mvn -q -B package -DskipTests

FROM eclipse-temurin:25-jre
WORKDIR /app
# the fast-jar layout of Quarkus: the runner, and its lib/ next to it
COPY --from=build /build/target/quarkus-app/ quarkus-app/
EXPOSE 8293
# not root
USER 1000
ENTRYPOINT ["java", "-jar", "quarkus-app/quarkus-run.jar"]
