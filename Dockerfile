FROM alpine:3.21 AS jre-builder

RUN apk add --no-cache openjdk17-jdk openjdk17-jmods binutils && \
    /usr/lib/jvm/java-17-openjdk/bin/jlink \
        --add-modules java.base,java.logging,java.management,java.naming,java.sql,java.xml,java.instrument,java.security.jgss,jdk.crypto.ec,jdk.unsupported,jdk.zipfs \
        --strip-debug \
        --no-man-pages \
        --no-header-files \
        --compress=2 \
        --output /javaruntime && \
    rm -f /javaruntime/lib/security/cacerts && \
    cp -L /etc/ssl/certs/java/cacerts /javaruntime/lib/security/cacerts && \
    test -s /javaruntime/lib/security/cacerts

FROM alpine:3.21 AS runner

ENV JAVA_HOME=/opt/java/openjdk
ENV PATH="${JAVA_HOME}/bin:${PATH}"

RUN apk add --no-cache libstdc++ && \
    addgroup -S app && adduser -S app -G app

COPY --from=jre-builder /javaruntime "${JAVA_HOME}"

WORKDIR /app
COPY --chown=app:app ./build/libs/*-all.jar /app/ktor-docker.jar

USER app

EXPOSE 8086/tcp

CMD ["java", "-XX:MaxRAMPercentage=75.0", "-jar", "/app/ktor-docker.jar"]
