FROM maven:3.10.2-eclipse-temurin-27 AS build
WORKDIR /workspace
COPY pom.xml .
COPY src ./src
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /workspace/target/releaselens-api-0.1.0.jar ./releaselens.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/releaselens.jar"]
