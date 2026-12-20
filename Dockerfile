FROM maven:3.9.9-eclipse-temurin-21 AS build
WORKDIR /app
RUN useradd --create-home --uid 1500 tester && chown tester:tester /app
USER tester
ENV HOME=/home/tester MAVEN_CONFIG=/home/tester/.m2
COPY --chown=tester:tester pom.xml .
RUN mvn -B -ntp dependency:go-offline
USER root
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg fonts-dejavu-core
USER tester
COPY --chown=tester:tester src ./src
# Verify with an embedded PostgreSQL cluster as a non-root user before the test image starts.
RUN mvn -B -ntp clean verify >/tmp/offer-tests.log 2>&1 || { grep -E '^\[ERROR\]|^Caused by:|Тело ответа:|expected:|but was:' /tmp/offer-tests.log | head -100; exit 1; }
RUN grep -E 'Tests run: [0-9]{4}|Skipped: [1-9]|TelegramAuthServiceTest|ModerationDigestBusinessTest|SubmissionTermsBusinessTest|EarningReviewBusinessTest|CampaignAccrualServiceImplTest|PlacementFlowBusinessTest|FraudBusinessTest|Referral|PartnerLevelsTest|PayoutBotBusinessTest|PayoutAlertsTest|AdminPayoutTrialBusinessTest|coverage checks|BUILD SUCCESS' /tmp/offer-tests.log

# Test identifiers only, without test payloads or environment configuration.
RUN awk '/<testcase / {id=$0} /<skipped/ {print "SkippedCase " id}' target/surefire-reports/TEST-*.xml

FROM eclipse-temurin:21-jre

# Видео-студия: FFmpeg (с libass для субтитров) и шрифт DejaVu для ASS
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg fonts-dejavu-core \
    && rm -rf /var/lib/apt/lists/*

# Бот модерации: yt-dlp скачивает ролик с площадки, чтобы менеджер смотрел его прямо в Telegram.
# Сборка с официального релиза; извлекатели площадок ломаются часто, поэтому версия — свежая на момент сборки
# (конкретная версия: --build-arg YT_DLP_URL=https://github.com/yt-dlp/yt-dlp/releases/download/<тег>/yt-dlp_linux)
ARG YT_DLP_URL=https://github.com/yt-dlp/yt-dlp/releases/latest/download/yt-dlp_linux
ADD ${YT_DLP_URL} /usr/local/bin/yt-dlp
RUN chmod 755 /usr/local/bin/yt-dlp

WORKDIR /app

COPY --from=build /app/target/*.jar app.jar

EXPOSE 8090

ENTRYPOINT ["java", "-Xms256m", "-Xmx384m", "-XX:MetaspaceSize=128m", "-XX:MaxMetaspaceSize=256m", "-XX:+ExitOnOutOfMemoryError", "-XX:+UnlockExperimentalVMOptions", "-XX:G1MaxNewSizePercent=25", "-XX:G1PeriodicGCInterval=900000", "-Xlog:gc=info,gc+metaspace=info", "-jar", "app.jar"]
