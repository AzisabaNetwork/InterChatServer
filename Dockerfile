FROM eclipse-temurin:21-jdk AS build
WORKDIR /src
COPY . .
RUN sh ./gradlew --no-daemon test installDist

FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build --chown=10001:10001 /src/build/install/InterChatServer/ ./
RUN chown 10001:10001 /app
USER 10001:10001
ENV HOST=0.0.0.0
EXPOSE 8080
ENTRYPOINT ["/app/bin/InterChatServer"]
