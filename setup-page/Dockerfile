# The setup page as a container (README.md, "Deploy"). The build context is setup-page/:
#   docker build --build-arg COMMIT=<sha> "https://github.com/mcdax/wristcards.git#<sha>:setup-page"
FROM nginx:1.30-alpine-slim@sha256:2192246648c6f5e77d39051cc572201eca0eb006a4bad0347eeab4768415b682
# The commit the files come from, for version.txt; ci/setup_page_verify.sh compares the live page with it.
ARG COMMIT
COPY public/ /page/
COPY nginx.conf /etc/nginx/nginx.conf
# _headers stays the only place with the headers: every line of it becomes an add_header.
RUN echo "$COMMIT" | grep -Eqx '[0-9a-f]{40}' || { echo "build argument COMMIT missing"; exit 1; }; \
  echo "$COMMIT" > /page/version.txt \
  && sed -nE 's/^  ([A-Za-z-]+): ([^"$\\]*)$/add_header \1 "\2" always;/p' /page/_headers > /etc/nginx/headers.conf \
  && [ "$(grep -c '^  ' /page/_headers)" = "$(grep -c . /etc/nginx/headers.conf)" ] \
  && rm /page/_headers && chmod -R a+rX /page \
  && nginx -t && rm -rf /tmp/*
USER 101:101
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --start-interval=1s \
  CMD ["wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8080/version.txt"]
# Not the image's own entrypoint: it edits the configuration at the start, and the file system is read-only.
ENTRYPOINT ["nginx", "-g", "daemon off;"]
