# syntax=docker/dockerfile:1.7
# Keep the existing data format and mc health check. BuildKit verifies both upstream archives.
FROM golang:1.22.12-alpine3.20@sha256:ffd1cc7cf6bd432b951db453439c546f388d8e63100b86b585d2432cbbfa4cea AS go-base
ENV CGO_ENABLED=0 GOTOOLCHAIN=local

FROM go-base AS minio-build
WORKDIR /src/minio
ADD --checksum=sha256:558275de8aaf5fa04cca55cfd712ea76886e34b47458a591e2754b3caeaab2c3 \
    https://codeload.github.com/minio/minio/tar.gz/f79a4ef4d0dc3e6562cad0d1d1db674bc8c75531 /tmp/minio-source.tar.gz
RUN tar -xzf /tmp/minio-source.tar.gz --strip-components=1
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    go build -trimpath -tags kqueue \
    -ldflags '-s -w -X github.com/minio/minio/cmd.Version=2024-05-28T17:19:04Z -X github.com/minio/minio/cmd.ReleaseTag=RELEASE.2024-05-28T17-19-04Z -X github.com/minio/minio/cmd.CopyrightYear=2024 -X github.com/minio/minio/cmd.CommitID=f79a4ef4d0dc3e6562cad0d1d1db674bc8c75531 -X github.com/minio/minio/cmd.ShortCommitID=f79a4ef4d0dc' \
    -o /out/minio .

FROM go-base AS mc-build
WORKDIR /src/mc
ADD --checksum=sha256:12e0b875d43c51f8919e23056588a3d552ff1e009922477ea523c7e5f46855b7 \
    https://codeload.github.com/minio/mc/tar.gz/fdb36acbb1d793b6cca622a55e6292f0d52309f0 /tmp/mc-source.tar.gz
RUN tar -xzf /tmp/mc-source.tar.gz --strip-components=1
RUN --mount=type=cache,target=/go/pkg/mod --mount=type=cache,target=/root/.cache/go-build \
    go build -trimpath -tags kqueue \
    -ldflags '-s -w -X github.com/minio/mc/cmd.Version=2024-05-09T17:04:24Z -X github.com/minio/mc/cmd.ReleaseTag=RELEASE.2024-05-09T17-04-24Z -X github.com/minio/mc/cmd.CopyrightYear=2024 -X github.com/minio/mc/cmd.CommitID=fdb36acbb1d793b6cca622a55e6292f0d52309f0 -X github.com/minio/mc/cmd.ShortCommitID=fdb36acbb1d7' \
    -o /out/mc .

FROM alpine:3.21@sha256:ce64758a109eb420d874a118f87920e625e12d3634e03b4a5573fd9f6e5d3507
LABEL org.opencontainers.image.title="StoreAgent MinIO" \
      org.opencontainers.image.source="https://github.com/minio/minio" \
      org.opencontainers.image.revision="f79a4ef4d0dc3e6562cad0d1d1db674bc8c75531" \
      org.opencontainers.image.version="RELEASE.2024-05-28T17-19-04Z" \
      org.opencontainers.image.licenses="AGPL-3.0"
ENV MC_CONFIG_DIR=/tmp/.mc
COPY --from=minio-build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
COPY --from=minio-build /out/minio /usr/bin/minio
COPY --from=mc-build /out/mc /usr/bin/mc
COPY --chmod=0755 --from=minio-build /src/minio/dockerscripts/docker-entrypoint.sh /usr/bin/docker-entrypoint.sh
COPY --from=minio-build /src/minio/LICENSE /licenses/minio/LICENSE
COPY --from=minio-build /src/minio/CREDITS /licenses/minio/CREDITS
COPY --from=mc-build /src/mc/LICENSE /licenses/mc/LICENSE
EXPOSE 9000 9001
ENTRYPOINT ["/usr/bin/docker-entrypoint.sh"]
CMD ["minio"]
