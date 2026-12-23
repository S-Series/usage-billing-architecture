# 서버 한 개 컨테이너. 접수, 워커, 청구, 원본 보관이 한 프로그램에서 돈다.
# 빌드 위치(context)는 server/ 폴더다.
FROM eclipse-temurin:25-jdk AS build
WORKDIR /src
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle gradle
RUN chmod +x gradlew && ./gradlew --no-daemon --version
COPY src src
RUN ./gradlew --no-daemon bootJar -x test

FROM eclipse-temurin:25-jre
WORKDIR /app
COPY --from=build /src/build/libs/usage-billing-0.0.1-SNAPSHOT.jar app.jar
# 시연에 쓰는 호출 기록 표본 (BurstGPT, CC BY 4.0). 출처는 demo-data/README.md
COPY demo-data demo-data
# 원본 보관 폴더. 컨테이너가 바뀌어도 남아야 하므로 이 자리에 볼륨을 붙인다.
RUN useradd --system --uid 10001 app && mkdir -p /data/archive && chown -R app /data /app
USER app
ENV APP_ARCHIVE_DIR=/data/archive \
    APP_WORKER_COUNT=2 \
    JAVA_TOOL_OPTIONS="-Xmx256m -Xss512k -XX:+UseSerialGC -XX:MaxMetaspaceSize=160m"
EXPOSE 8080
# 받을 포트는 PORT 환경 변수(기본 8080)로 정한다.
ENTRYPOINT ["java", "-jar", "app.jar"]
