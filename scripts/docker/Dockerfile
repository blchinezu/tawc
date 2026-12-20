# Build environment for TAWC APKs; see notes/building.md "Docker build".
#
# The image holds only Debian packages (the set from notes/building.md
# "Host packages", minus rustup, plus flex and Python's mako, yaml and
# packaging for Mesa-Zink builds). The Android SDK/NDK, the Rust
# toolchain, cargo-ndk and the Gradle/cargo caches live in the container
# user's home, which scripts/docker/build-apk.sh bind-mounts from
# tmp/docker-home/, so the image stays small and the bulk stays on the
# project's disk.
FROM debian:trixie-slim

ARG UID=1000
ARG GID=1000

RUN apt-get update \
    && apt-get install -y --no-install-recommends \
        ca-certificates git curl unzip xz-utils bzip2 patch gawk \
        openjdk-21-jdk-headless build-essential make pkg-config \
        libarchive-tools file meson ninja-build bison autoconf automake libtool \
        libtool-bin libltdl-dev perl python3 python3-libxml2 xsltproc libexpat1-dev \
        libwayland-dev libwayland-bin libwayland-egl-backend-dev wayland-protocols \
        libpipewire-0.3-dev libvulkan-dev patchelf libx11-dev libx11-xcb-dev libxcb1-dev \
        gcc-aarch64-linux-gnu g++-aarch64-linux-gnu \
        binutils-aarch64-linux-gnu libc6-arm64-cross linux-libc-dev-arm64-cross \
        flex python3-mako python3-yaml python3-packaging \
    && rm -rf /var/lib/apt/lists/*

# GTK 3 headers for imtawc/ (its own layer, so adding it didn't refetch
# the one above).
RUN apt-get update \
    && apt-get install -y --no-install-recommends libgtk-3-dev \
    && rm -rf /var/lib/apt/lists/*

# Same uid/gid as the host user: files written into the bind-mounted
# repo stay owned by them, and Java/Gradle find a real home directory.
RUN groupadd -g "$GID" builder \
    && useradd -m -u "$UID" -g "$GID" -s /bin/bash builder

ENV JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64 \
    ANDROID_HOME=/home/builder/Android/Sdk \
    CARGO_HOME=/home/builder/.cargo \
    RUSTUP_HOME=/home/builder/.rustup \
    PATH=/home/builder/.cargo/bin:/home/builder/Android/Sdk/cmdline-tools/latest/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

USER builder
WORKDIR /home/builder
