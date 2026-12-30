# Compila con Maven y Java 25, y corre con solo el JRE. No hace falta tener Java ni Maven en la máquina.
# Sin funciones de BuildKit: también construye con el docker-compose 1.29 de Ubuntu.
FROM maven:3.9-eclipse-temurin-25 AS compilacion
WORKDIR /src
# las dependencias en su propia capa: si solo cambia el código, no se vuelven a bajar
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src src
RUN mvn -B -q -DskipTests package

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=compilacion /src/target/api-central.jar app.jar
# usuario sin privilegios; uid 1000 para que los archivos del almacén queden a nombre del usuario de la PC
USER 1000:1000
EXPOSE 8080
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
