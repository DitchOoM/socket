# quic-go HTTP/3 server for the public client's interop tests (see main.go). Run via ../run-server.sh quicgo.
FROM golang:1.26@sha256:32e4116251cf38ec753a68834050bf4c973d3fd6678ffc02a0d932d1bcd4b0f3 AS build
WORKDIR /src
COPY main.go .
RUN go mod init interop && go get github.com/quic-go/quic-go@v0.67.0 && go mod tidy && CGO_ENABLED=0 go build -o /server .

FROM gcr.io/distroless/static:latest@sha256:4c2cd1dee442c9a99924a378c7c126fac8fef14771579ef567c3f2bdd7a5122a
COPY --from=build /server /server
EXPOSE 4435/udp 4436/udp 4437/tcp 4437/udp
ENTRYPOINT ["/server"]
