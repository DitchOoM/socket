// masque-go, both ways, for MasqueGoTests. One HTTP/3 server:
//
//   - a CONNECT-UDP proxy at the well-known template, which sends to whatever it is asked for;
//   - GET /dial?proxy=<port>&target=<port>&count=<n>: masque-go as the client of the proxy on that port of this host, asking for a tunnel to
//     the UDP echo on the target port. 200 when n datagrams of growing sizes came back as they went, else 502 with the reason.
package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"fmt"
	"math/big"
	"net"
	"net/http"
	"os"
	"strconv"
	"time"

	"github.com/quic-go/masque-go"
	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
	"github.com/yosida95/uritemplate/v3"
)

const path = "/.well-known/masque/udp/{target_host}/{target_port}/"

func selfSigned() tls.Certificate {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	template := x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "localhost"},
		DNSNames:     []string{"localhost"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(240 * time.Hour),
	}
	der, _ := x509.CreateCertificate(rand.Reader, &template, &template, &key.PublicKey, key)
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
}

// dial asks the proxy for a tunnel to the echo and sends count datagrams through it, each until it comes back.
func dial(ctx context.Context, proxy, target string, count int) error {
	template := uritemplate.MustNew("https://localhost:" + proxy + path)
	quicConn, err := quic.DialAddr(ctx, "127.0.0.1:"+proxy,
		&tls.Config{InsecureSkipVerify: true, ServerName: "localhost", NextProtos: []string{http3.NextProtoH3}},
		&quic.Config{EnableDatagrams: true, InitialPacketSize: 1400})
	if err != nil {
		return err
	}
	defer quicConn.CloseWithError(0, "")
	transport := &http3.Transport{EnableDatagrams: true}
	client := masque.NewClientConn(transport.NewClientConn(quicConn))
	request, err := masque.NewRequest(ctx, template, "127.0.0.1:"+target)
	if err != nil {
		return err
	}
	conn, _, err := client.Dial(request)
	if err != nil {
		return err
	}
	defer conn.Close()
	got := make([]byte, 2048)
	for i := 0; i < count; i++ {
		sent := bytes.Repeat([]byte{byte(i)}, 1+i*1100/count)
		for try := 0; ; try++ {
			if try == 20 {
				return fmt.Errorf("datagram %d never came back", i)
			}
			if _, err := conn.WriteTo(sent, nil); err != nil {
				return err
			}
			conn.SetReadDeadline(time.Now().Add(500 * time.Millisecond))
			n, _, err := conn.ReadFrom(got)
			var late net.Error
			if errors.As(err, &late) && late.Timeout() {
				continue
			}
			if err != nil {
				return err
			}
			if bytes.Equal(got[:n], sent) {
				break
			}
		}
	}
	return nil
}

func main() {
	addr := os.Getenv("MASQUE_ADDR")
	mux := http.NewServeMux()
	server := http3.Server{
		Addr:            addr,
		TLSConfig:       http3.ConfigureTLSConfig(&tls.Config{Certificates: []tls.Certificate{selfSigned()}}),
		QUICConfig:      &quic.Config{EnableDatagrams: true},
		EnableDatagrams: true,
		Handler:         mux,
	}
	var proxy masque.Proxy
	// The port is in it: the authority a client asks at must be the template's.
	_, port, _ := net.SplitHostPort(addr)
	template := uritemplate.MustNew("https://localhost:" + port + path)
	mux.HandleFunc("/.well-known/masque/udp/", func(w http.ResponseWriter, r *http.Request) {
		request, err := masque.ParseProxyRequest(r, template)
		if err != nil {
			var bad *masque.ProxyRequestParseError
			if errors.As(err, &bad) {
				w.WriteHeader(bad.HTTPStatus)
				return
			}
			w.WriteHeader(http.StatusBadRequest)
			return
		}
		if err := proxy.Proxy(r.Context(), w, request); err != nil {
			fmt.Println("proxy:", err)
		}
	})
	mux.HandleFunc("/dial", func(w http.ResponseWriter, r *http.Request) {
		count, _ := strconv.Atoi(r.URL.Query().Get("count"))
		ctx, cancel := context.WithTimeout(r.Context(), 20*time.Second)
		defer cancel()
		if err := dial(ctx, r.URL.Query().Get("proxy"), r.URL.Query().Get("target"), count); err != nil {
			fmt.Println("dial:", err)
			w.WriteHeader(http.StatusBadGateway)
			fmt.Fprint(w, err)
			return
		}
		fmt.Println("dial: brought back every one of", count)
		fmt.Fprint(w, "ok")
	})
	fmt.Println("masque-go on udp/" + addr)
	fmt.Println(server.ListenAndServe())
	os.Exit(1)
}
