# Self-hosted relay (README.md in this directory). The build context is relay/, not this directory:
#   docker build -f selfhost/Dockerfile -t wristcards-relay relay/
FROM node:22-trixie-slim@sha256:45721e27b64d8e502e2f73c1662ecc4ec1e21da6c750402cbff7b508b4e42298 AS workerd
WORKDIR /build
COPY package.json package-lock.json ./
# The lockfile pins workerd (version and hash): the same binary the relay tests run in.
RUN npm ci --ignore-scripts --no-audit --no-fund \
  && cp node_modules/@cloudflare/workerd-linux-*/bin/workerd /workerd

FROM busybox:1.37-musl@sha256:ab3c17bffe320906cb217e1ef8d840a2c188a4a133b53216f6f10acb6360981d AS busybox

FROM gcr.io/distroless/cc-debian13:nonroot@sha256:147226966a55b5d45e282d5c504872f2b0abcc2ef2a3a7eba44f8e175f872bdd
COPY --from=workerd /workerd /usr/local/bin/workerd
# For start.sh and the health check; the base image has no shell.
COPY --from=busybox /bin/busybox /usr/local/bin/busybox
COPY src/ /relay/src/
COPY selfhost/config.capnp selfhost/start.sh /relay/selfhost/
# The value of PAGE_ORIGINS in ../wrangler.jsonc (checked by smoke.mjs).
ENV PAGE_ORIGINS="https://setup.wristcards.mcdax.de https://setup2.wristcards.mcdax.de"
# 65532 is "nonroot" of the base image.
USER 65532:65532
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --start-interval=1s \
  CMD ["busybox", "wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/v1/health"]
ENTRYPOINT ["busybox", "sh", "/relay/selfhost/start.sh"]
