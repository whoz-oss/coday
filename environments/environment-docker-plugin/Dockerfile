ARG CLI_IMAGE=docker:27-cli
ARG JRE_IMAGE=eclipse-temurin:25-jre
FROM ${CLI_IMAGE} AS cli
FROM ${JRE_IMAGE}
COPY --from=cli /usr/local/bin/docker /usr/local/bin/docker
COPY environment-manager-service.jar /app.jar
ENV MANAGER_PLUGINSDIRECTORY=/plugins
ENTRYPOINT ["java","-jar","/app.jar"]
