# masque-go (RFC 9298 over quic-go) for the UDP tunnel's interop tests (see main.go). Run via ../run-masquego.sh.
FROM golang:1.26 AS build
WORKDIR /src
COPY main.go .
RUN go mod init interop && go get github.com/quic-go/masque-go@v0.7.0 && go mod tidy && CGO_ENABLED=0 go build -o /server .

FROM gcr.io/distroless/static
COPY --from=build /server /server
ENTRYPOINT ["/server"]
