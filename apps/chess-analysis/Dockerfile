# Builds the chess analysis application as a native executable, and packages it in two images from scratch, built from
# the repository root:
#
#   docker build -f apps/chess-analysis/Dockerfile --target app -t tits-chess-analysis .
#   docker build -f apps/chess-analysis/Dockerfile --target engine -t tits-chess-analysis-engine .
#
# The engine image also has Stockfish, and runs the engine service, `chess-analysis engine`.

# GraalVM Community 25 (multi-arch index digest), the Java version the libraries target.
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3-ol10@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS build

# Maven Central is much faster than archive.apache.org, and keeps every release.
ARG MAVEN_VERSION=3.10.0
ARG MAVEN_SHA512=908b1501bfb420bf7c8affb855534a9c407fd6099367bfb9f2f2dcb8e9799102bffb84518cde74c679bd76870247c6528683abdd620581bffa90f95d92d175aa
RUN curl -fsSL -o /tmp/maven.tar.gz https://repo.maven.apache.org/maven2/org/apache/maven/apache-maven/${MAVEN_VERSION}/apache-maven-${MAVEN_VERSION}-bin.tar.gz \
 && echo "${MAVEN_SHA512}  /tmp/maven.tar.gz" | sha512sum -c - \
 && tar -xzf /tmp/maven.tar.gz -C /opt \
 && rm /tmp/maven.tar.gz
ENV PATH=/opt/apache-maven-${MAVEN_VERSION}/bin:$PATH

WORKDIR /src
COPY . .
RUN --mount=type=cache,target=/root/.m2 \
    mvn -B -q package -pl apps/chess-analysis -am -DskipTests \
      -Daether.artifactResolver.postProcessor.trustedChecksums.failIfMissing=true

# NATIVE_IMAGE_OPTS passes extra options to native-image. CI sets it to -Ob (quick build mode), which builds faster
# but optimizes less, as it only checks that the image runs.
ARG NATIVE_IMAGE_OPTS=

# As in the hello world demo: everything but glibc is linked statically, and glibc and the dynamic loader are copied
# into the image.
RUN mkdir -p /rootfs \
 && native-image \
      ${NATIVE_IMAGE_OPTS} \
      --static-nolibc \
      -march=compatibility \
      -o /rootfs/chess-analysis \
      -jar apps/chess-analysis/target/chess-analysis.jar \
 && ldd /rootfs/chess-analysis | grep -o '/[^ ]*' | xargs -I{} cp --parents -L {} /rootfs \
 && mkdir -m 1777 /rootfs/tmp

# Stockfish 19, the latest release, verified by the SHA-256 digests GitHub gives of the release assets. The universal
# executable picks the fastest code the CPU supports when it starts. It is linked dynamically, so its libraries are
# copied into the image as well.
FROM ghcr.io/graalvm/native-image-community:25i5-25.0.5.0.3-ol10@sha256:2800b5bd11cbb9bf11c92591d05ea37d9a735522bdc0e86827302d998843ad79 AS stockfish
ARG TARGETARCH
ARG STOCKFISH_VERSION=19
ARG STOCKFISH_SHA256_AMD64=9defc0d4e55d49c65a6d042f3e571a39fcea499ade6dbe741b53b8c65e03611f
ARG STOCKFISH_SHA256_ARM64=fe26cfd1d9db4c8af3d21e24d9ff34cacb31c1f940085a7583da11796f2bac01
COPY --from=build /rootfs /rootfs
RUN case "${TARGETARCH}" in \
      amd64) arch=x86-64; sha256=${STOCKFISH_SHA256_AMD64} ;; \
      arm64) arch=arm64; sha256=${STOCKFISH_SHA256_ARM64} ;; \
      *) echo "No Stockfish for ${TARGETARCH}"; exit 1 ;; \
    esac \
 && curl -fsSL -o /tmp/stockfish.tar.gz https://github.com/official-stockfish/Stockfish/releases/download/sf_${STOCKFISH_VERSION}/stockfish-linux-${arch}-universal.tar.gz \
 && echo "${sha256}  /tmp/stockfish.tar.gz" | sha256sum -c - \
 && tar -xzf /tmp/stockfish.tar.gz -C /tmp stockfish/stockfish-linux-${arch}-universal stockfish/Copying.txt \
 && install -m 755 /tmp/stockfish/stockfish-linux-${arch}-universal /rootfs/stockfish \
 && mkdir -p /rootfs/licenses && cp /tmp/stockfish/Copying.txt /rootfs/licenses/stockfish.txt \
 && rm -rf /tmp/stockfish /tmp/stockfish.tar.gz \
 && if ldd /rootfs/stockfish | grep -q 'not found'; then ldd /rootfs/stockfish; exit 1; fi \
 && ldd /rootfs/stockfish | grep -o '/[^ ]*' | xargs -I{} cp --parents -L {} /rootfs \
 && echo uci | /rootfs/stockfish | grep "id name Stockfish ${STOCKFISH_VERSION}"

# The engine service, with Stockfish
FROM scratch AS engine
COPY --from=stockfish /rootfs /
ENV STOCKFISH_PATH=/stockfish
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/chess-analysis", "engine"]

# The application, the last stage, so that it is built by default
FROM scratch AS app
COPY --from=build /rootfs /
USER 65532:65532
EXPOSE 8080
ENTRYPOINT ["/chess-analysis"]
