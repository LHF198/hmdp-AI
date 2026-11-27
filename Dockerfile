FROM maven:3.9-eclipse-temurin-17 AS builder
WORKDIR /build

COPY pom.xml .
COPY src ./src

RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -DskipTests clean package && \
    cp target/hm-dianping-*.jar /tmp/ && \
    rm -f /tmp/*.jar.original && \
    mv /tmp/hm-dianping-*.jar /build/app.jar

FROM eclipse-temurin:17-jre
WORKDIR /app
ENV TZ=Asia/Shanghai

RUN apt-get update && \
    apt-get install -y --no-install-recommends curl && \
    rm -rf /var/lib/apt/lists/*

COPY --from=builder /build/app.jar /app/app.jar

EXPOSE 8081
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
