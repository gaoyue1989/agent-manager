FROM golang:1.26 AS build
WORKDIR /src
COPY go.mod *.go ./
ARG BUILD_SHA=unknown
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -X main.buildSHA=${BUILD_SHA}" -o /out/nacos-skill-sync .

FROM scratch
COPY --from=build /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/
COPY --from=build /out/nacos-skill-sync /usr/local/bin/nacos-skill-sync
USER 65532:65532
ENTRYPOINT ["/usr/local/bin/nacos-skill-sync"]
