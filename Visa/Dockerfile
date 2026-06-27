# ===========================================================
#  Build + runtime do Portal VISA (Spring Boot / Java 17)
#  Usado pelo Render (e qualquer PaaS com suporte a Docker)
# ===========================================================

# ---- Estágio 1: compila o .jar ----
FROM maven:3.9-eclipse-temurin-17 AS build
WORKDIR /build

# Código-fonte: os .java ficam na raiz do projeto; recursos em src/
COPY pom.xml .
COPY *.java ./
COPY src ./src

# Gera o jar (sem rodar testes para acelerar o build)
RUN mvn -B clean package -Dmaven.test.skip=true

# ---- Estágio 2: imagem final, só com o necessário para rodar ----
FROM eclipse-temurin:17-jre
WORKDIR /app

# O PortalController lê "portal.html" no diretório de trabalho (caminho relativo),
# por isso ele precisa estar ao lado do jar, dentro de /app.
COPY --from=build /build/target/visa-portal-0.0.1-SNAPSHOT.jar app.jar
COPY portal.html portal.html

# O Render injeta a porta em $PORT; o application.properties lê server.port=${PORT:8080}
EXPOSE 8080
CMD ["java", "-jar", "app.jar"]
