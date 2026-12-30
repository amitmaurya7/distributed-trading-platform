FROM eclipse-temurin:21-jdk@sha256:a23dfdaf46f0fed2a5332565fe504fc02cfe0149ca68f6a58722ab96020cf68d AS build
WORKDIR /build
COPY mvnw pom.xml ./
COPY .mvn/wrapper/maven-wrapper.properties .mvn/wrapper/
COPY src/main src/main
RUN --mount=type=cache,target=/root/.m2,sharing=locked \
    --mount=type=secret,id=build_ca,target=/etc/ssl/certs/ca-certificates.crt \
    --mount=type=secret,id=build_jks \
    --mount=type=secret,id=maven_settings,target=/root/.m2/settings.xml \
    if [ -f /run/secrets/build_jks ]; then export MAVEN_OPTS=-Djavax.net.ssl.trustStore=/run/secrets/build_jks; fi; \
    sh mvnw -B -ntp package -DskipTests && cp target/*.jar /app.jar

# Apply fixed shadow-utils packages until the pinned runtime includes them (linux/amd64).
FROM eclipse-temurin:21-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7 AS fixes
ADD --checksum=sha256:6b746d6b5a1181d3b966edcaa7c7fa7cdeda5049153ba6f41cfeedae973616b0 https://archive.ubuntu.com/ubuntu/pool/main/s/shadow/login_4.13+dfsg1-4ubuntu3.4_amd64.deb /updates/login.deb
ADD --checksum=sha256:58a25490f051a4e0d40407d908d619c60c0dfecf23fa6bc1fb8af3c93227a892 https://archive.ubuntu.com/ubuntu/pool/main/s/shadow/passwd_4.13+dfsg1-4ubuntu3.4_amd64.deb /updates/passwd.deb
FROM eclipse-temurin:21-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7
RUN --mount=type=bind,from=fixes,source=/updates,target=/updates dpkg -i /updates/*.deb
ENV TZ=UTC
COPY --from=build --chmod=0444 /app.jar /app.jar
USER 10001:10001
STOPSIGNAL SIGTERM
ENTRYPOINT ["java","-XX:MaxRAMPercentage=50","-Xmx384m","-Djava.io.tmpdir=/tmp","-jar","/app.jar"]
