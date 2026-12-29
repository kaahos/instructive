# Build and test environments for the Linux code paths, used locally and in CI by
# scripts/test-linux.sh. Select the distribution with --target and the JDK with
# --build-arg JDK=17|21|25; both linux/amd64 and linux/arm64 are supported. python3 runs
# the command-line tool (cli/bin/instructive) in agent-test's CommandLineToolTest.
ARG JDK=25

# glibc: Ubuntu 22.04 (glibc 2.35), so libraries built here load on newer distributions.
FROM eclipse-temurin:${JDK}-jdk-jammy AS ubuntu
RUN apt-get update \
    && apt-get install -y --no-install-recommends g++ rsync python3 \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /work

# The ubuntu stage plus what builds the command-line tool's native image (:cli:nativeImage):
# GraalVM at /opt/graalvm (pinned by fetch-graalvm.sh) and, on x86-64, a musl toolchain
# (Ubuntu's musl-gcc, as x86_64-linux-musl-gcc, where native-image looks for it) with
# zlib built against it, for a fully static executable that runs on glibc and musl alike.
# GraalVM supports musl only on AMD64, so on AArch64 the image links libc dynamically and
# the rest, zlib too (zlib1g-dev's libz.a), statically.
FROM ubuntu AS native-image
ARG TARGETARCH
RUN apt-get update \
    && apt-get install -y --no-install-recommends curl ca-certificates make musl-tools zlib1g-dev \
    && rm -rf /var/lib/apt/lists/*
RUN if [ "$TARGETARCH" = amd64 ]; then \
        curl -fsSL --retry 3 -o /tmp/zlib.tar.gz https://github.com/madler/zlib/releases/download/v1.3.1/zlib-1.3.1.tar.gz \
        && echo "9a93b2b7dfdac77ceba5a558a580e74667dd6fede4585b91eefb60f03b72df23  /tmp/zlib.tar.gz" | sha256sum -c - \
        && mkdir /tmp/zlib && tar -xzf /tmp/zlib.tar.gz -C /tmp/zlib --strip-components=1 \
        && cd /tmp/zlib \
        && CC=musl-gcc ./configure --static --libdir=/usr/lib/x86_64-linux-musl --includedir=/usr/include/x86_64-linux-musl \
        && make -j"$(nproc)" install \
        && cd / && rm -rf /tmp/zlib /tmp/zlib.tar.gz \
        && ln -s /usr/bin/musl-gcc /usr/local/bin/x86_64-linux-musl-gcc; \
    fi
COPY fetch-graalvm.sh /usr/local/bin/
RUN fetch-graalvm.sh /opt/graalvm
ENV GRAALVM_HOME=/opt/graalvm

# musl: Alpine, with Alpine's OpenJDK packages, which exist for every supported JDK on
# both architectures (Temurin has no Alpine JDK 17 for aarch64).
FROM alpine:3.23 AS alpine
ARG JDK
RUN apk add --no-cache bash g++ rsync linux-headers python3 "openjdk${JDK}-jdk"
ENV JAVA_HOME=/usr/lib/jvm/java-${JDK}-openjdk
ENV PATH=${JAVA_HOME}/bin:${PATH}
WORKDIR /work
