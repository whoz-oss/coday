ARG JRE_IMAGE=eclipse-temurin:25-jre
FROM ${JRE_IMAGE}
COPY environment-gateway-service.jar /app.jar
USER 10001:10001
ENTRYPOINT ["java","-jar","/app.jar"]
