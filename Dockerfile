FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /src
COPY deploy/maven/settings.xml /root/.m2/settings.xml
COPY pom.xml .
RUN mvn -B -q -DskipTests dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:21-jre-alpine
RUN apk add --no-cache ffmpeg \
    && addgroup -g 10001 app && adduser -D -u 10001 -G app app
WORKDIR /app
COPY --from=build /src/target/*.jar /app/app.jar
COPY deploy/docker/entrypoint.sh /app/entrypoint.sh
RUN chmod 755 /app/entrypoint.sh
USER 10001
ENTRYPOINT ["/app/entrypoint.sh"]
