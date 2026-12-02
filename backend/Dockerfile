FROM maven:3.9-eclipse-temurin-17@sha256:1a352420f7aba21f5ad08df31bab55f74c013fb491f1ae8ab1dd7ff9ed698584 AS build
WORKDIR /workspace/backend
COPY backend/pom.xml ./
# The pinned build image already provides Maven; no wrapper download is needed.
RUN mvn -B -ntp dependency:go-offline
COPY backend/src ./src
RUN mvn -B -ntp package -DskipTests

FROM eclipse-temurin:17-jre-alpine@sha256:2b4113ae80e31f103b284dd3bc3e008add670cf8555417b5b289fa1128f2f0a3
RUN addgroup -S classroom && adduser -S -G classroom classroom
WORKDIR /app
COPY --from=build /workspace/backend/target/classroom-backend-*.jar app.jar
USER classroom
EXPOSE 8080 8081
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=70", "-jar", "/app/app.jar"]
