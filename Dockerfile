FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /app
COPY pom.xml .
COPY src ./src
COPY sample-data ./sample-data
COPY evaluation ./evaluation
RUN mvn -B -ntp package

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/servicemind-0.1.0.jar app.jar
ENTRYPOINT ["java", "-jar", "app.jar"]
