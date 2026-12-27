# Build stage: compile and package with the Maven wrapper
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN sh ./mvnw -q -B dependency:go-offline
COPY src src
RUN sh ./mvnw -q -B package -DskipTests

# Runtime stage: just a JRE and the jar
FROM eclipse-temurin:21-jre
WORKDIR /data
COPY --from=build /src/target/denis.jar /opt/denis/denis.jar
EXPOSE 6379
VOLUME /data
ENTRYPOINT ["java", "-jar", "/opt/denis/denis.jar", "--dir", "/data"]
