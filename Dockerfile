# --- Stage 1: Build ---
FROM eclipse-temurin:21-jdk AS build
WORKDIR /app

COPY .mvn/ .mvn/
COPY mvnw pom.xml ./
RUN ./mvnw dependency:go-offline

COPY src ./src
RUN ./mvnw clean package -DskipTests

# --- Stage 2: Runtime ---
FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
COPY --from=build /app/target/*.jar app.jar

# Port 80 to match the existing ECS target group/ALB (biztrip-alb -> biztrip tg);
# overridable locally via SERVER_PORT (see application.properties).
ENV SERVER_PORT=80
EXPOSE 80
ENTRYPOINT ["java", "-jar", "app.jar"]
