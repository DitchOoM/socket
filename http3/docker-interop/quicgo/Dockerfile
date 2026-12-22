# quic-go HTTP/3 server for the public client's interop tests (see main.go). Run via ../run-server.sh quicgo.
FROM golang:1.26 AS build
WORKDIR /src
COPY main.go .
RUN go mod init interop && go get github.com/quic-go/quic-go@v0.67.0 && go mod tidy && CGO_ENABLED=0 go build -o /server .

FROM gcr.io/distroless/static
COPY --from=build /server /server
EXPOSE 4435/udp 4436/udp 4437/tcp 4437/udp
ENTRYPOINT ["/server"]
