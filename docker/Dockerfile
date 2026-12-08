# Venture Watch dev container: Android SDK + headless emulator + ESP32 tooling.
# Versions checked against Google's SDK index (repository2-3.xml) on 2026-12-08.
FROM ubuntu:24.04

ARG USER_UID=1000
ARG USER_GID=1000
# JDK 21: AGP 9.x needs >= 17, and AGP 9.3 notes report a lint crash on JDK 17.
ARG JDK_VERSION=21
ARG CMDLINE_TOOLS_BUILD=17093898
ARG CMDLINE_TOOLS_SHA1=004febf4fc1c08a429c3a8bb9811ce5b48c69652
# 37.2 (minor SDK): Compose 1.13 requires compileSdk 37.1 or later.
ARG ANDROID_PLATFORM=platforms;android-37.2
ARG ANDROID_BUILD_TOOLS=build-tools;37.0.0
ARG ANDROID_SYSTEM_IMAGE=system-images;android-37.0;google_apis;x86_64

ENV DEBIAN_FRONTEND=noninteractive \
    LANG=C.UTF-8 \
    ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    JAVA_HOME=/usr/lib/jvm/java-${JDK_VERSION}-openjdk-amd64
ENV PATH=${ANDROID_HOME}/cmdline-tools/latest/bin:${ANDROID_HOME}/platform-tools:${ANDROID_HOME}/emulator:/opt/pio/bin:${PATH}

# Base tools, JDK, and the shared libraries the emulator needs even when headless.
RUN apt-get update && apt-get install -y --no-install-recommends \
        openjdk-${JDK_VERSION}-jdk-headless \
        ca-certificates curl git unzip zip jq socat \
        python3 python3-venv python3-pip python3-websockets \
        g++ make \
        libpulse0 libnss3 libnspr4 libxcomposite1 libxcursor1 libxdamage1 libxi6 libxtst6 \
        libxrandr2 libxkbfile1 libx11-xcb1 libxkbcommon0 libgbm1 libdrm2 libgl1 libegl1 \
        libasound2t64 libdbus-1-3 libfontconfig1 libbz2-1.0 \
        sudo \
    && rm -rf /var/lib/apt/lists/*

# Replace the image's default "ubuntu" user (uid 1000) with "dev" matching the host user,
# so files written into /workspace keep the host user's ownership.
RUN userdel -r ubuntu 2>/dev/null || true; \
    groupadd -o -g ${USER_GID} dev && \
    useradd -o -m -u ${USER_UID} -g ${USER_GID} -s /bin/bash dev && \
    echo 'dev ALL=(ALL) NOPASSWD:ALL' > /etc/sudoers.d/dev

# Android command-line tools (checksum-verified), then SDK packages.
RUN mkdir -p ${ANDROID_HOME}/cmdline-tools && cd /tmp && \
    curl -fsSLo clt.zip https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_BUILD}_latest.zip && \
    echo "${CMDLINE_TOOLS_SHA1}  clt.zip" | sha1sum -c - && \
    unzip -q clt.zip && mv cmdline-tools ${ANDROID_HOME}/cmdline-tools/latest && rm clt.zip && \
    chown -R dev:dev ${ANDROID_HOME}

USER dev
RUN yes | sdkmanager --licenses >/dev/null && \
    sdkmanager --install \
        "platform-tools" \
        "emulator" \
        "${ANDROID_PLATFORM}" \
        "${ANDROID_BUILD_TOOLS}" \
        "${ANDROID_SYSTEM_IMAGE}" \
    > /tmp/sdkmanager.log && tail -n 3 /tmp/sdkmanager.log && rm /tmp/sdkmanager.log
USER root

# Standalone Gradle, only used to generate the project's wrapper (T4). Builds use ./gradlew.
ARG GRADLE_VERSION=9.9.3
ARG GRADLE_SHA256=4f2135b741f272acc88c168a52202a0a63fceee0cd61ee753da79694cd2b1e4b
RUN cd /tmp && \
    curl -fsSLo gradle.zip https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip && \
    echo "${GRADLE_SHA256}  gradle.zip" | sha256sum -c - && \
    unzip -q gradle.zip -d /opt && ln -s /opt/gradle-${GRADLE_VERSION}/bin/gradle /usr/local/bin/gradle && rm gradle.zip

# ESP32 tooling for the watch (T15): PlatformIO Core and esptool in their own venv.
RUN python3 -m venv /opt/pio && \
    /opt/pio/bin/pip install --no-cache-dir platformio esptool && \
    chown -R dev:dev /opt/pio

# Pre-create mount points so named volumes inherit dev ownership.
RUN mkdir -p /workspace /home/dev/.gradle /home/dev/.android/avd /home/dev/.platformio && \
    chown -R dev:dev /workspace /home/dev

USER dev
ENV ANDROID_AVD_HOME=/home/dev/.android/avd
WORKDIR /workspace
CMD ["sleep", "infinity"]
