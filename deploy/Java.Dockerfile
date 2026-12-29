FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /src
COPY pom.xml .
COPY ledger ledger
COPY console console
COPY relay relay
RUN mvn -B -ntp package
FROM eclipse-temurin:17-jre
ARG MODULE
COPY --from=build /src/${MODULE}/target/${MODULE}-1.0.0.jar /app.jar
USER 10001
ENTRYPOINT ["java","-jar","/app.jar"]
