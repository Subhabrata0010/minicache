FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app
COPY --from=build /app/target/minicache-1.0.0.jar app.jar
EXPOSE 6380
VOLUME /data
CMD ["java", "-jar", "app.jar", "--aof", "/data/minicache.aof"]
