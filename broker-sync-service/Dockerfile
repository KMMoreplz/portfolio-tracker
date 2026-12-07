FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
COPY --from=maven:3.9-eclipse-temurin-25 /usr/share/maven /opt/maven
COPY . .
RUN /opt/maven/bin/mvn -B -pl broker-sync-service -am package -Dmaven.test.skip=true \
    && cp broker-sync-service/target/broker-sync-service-*-exec.jar /build/app.jar

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /build/app.jar app.jar
USER 10001:10001
ENTRYPOINT ["java","-jar","app.jar"]
