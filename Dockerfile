FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY .mvn .mvn
COPY mvnw pom.xml ./
# A layer of its own, so a change in src does not download everything again. Railway rejects a plain cache mount.
RUN sh mvnw -B -q dependency:go-offline
COPY src src
# Tests need Docker, so they run in CI and not in this build.
RUN sh mvnw -B -q package -DskipTests

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/webhook-relay-*.jar app.jar
USER 10001
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
