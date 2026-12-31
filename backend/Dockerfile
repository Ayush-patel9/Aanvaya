FROM node:22-alpine AS console
WORKDIR /workspace/console-ui
COPY console-ui/package.json console-ui/package-lock.json ./
RUN npm ci
COPY console-ui/investigation.jsx ./
RUN npm run build

FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml .
COPY src ./src
COPY --from=console /workspace/target/classes/static/console/investigation-react.js ./src/main/resources/static/console/
RUN mvn -B -ntp -DskipTests package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /workspace/target/releaselens-api-0.2.0.jar ./releaselens.jar
USER 10001:10001
ENTRYPOINT ["java", "-jar", "/app/releaselens.jar"]
