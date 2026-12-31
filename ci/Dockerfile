# Середовище збірки jabberX. SDK, NDK, Rust і кеші Gradle живуть поза образом, у /cache.
FROM ubuntu:26.04
ENV DEBIAN_FRONTEND=noninteractive LANG=C.UTF-8 TERM=xterm
COPY packages.sh /tmp/
RUN bash /tmp/packages.sh && rm /tmp/packages.sh
ENV ANDROID_SDK_ROOT=/cache/android-sdk ANDROID_HOME=/cache/android-sdk \
    ANDROID_USER_HOME=/cache/android-user \
    GRADLE_USER_HOME=/cache/gradle RUSTUP_HOME=/cache/rustup CARGO_HOME=/cache/cargo
WORKDIR /work/src
