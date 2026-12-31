// A second third-party HTTP/3 server for the public client's interop tests: quic-go, a QUIC and HTTP/3 stack that shares no code with
// aioquic (server.py) or with this repository's quiche. It answers the same paths as server.py: /status/<code>, /big/<n>, /upload,
// /redirect, /trailers, /goaway, HEAD, and an echo of x-* request fields on anything else.
package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"errors"
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"os"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/quic-go/quic-go/http3"
)

func selfSigned() tls.Certificate {
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	template := &x509.Certificate{
		SerialNumber: big.NewInt(1),
		Subject:      pkix.Name{CommonName: "localhost"},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(10 * 365 * 24 * time.Hour),
		DNSNames:     []string{"localhost"},
	}
	der, _ := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
	return tls.Certificate{Certificate: [][]byte{der}, PrivateKey: key}
}

func handler(goaway func()) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		path := r.URL.Path
		switch {
		case r.Method == http.MethodHead:
			w.Header().Set("Content-Length", "1000")
			w.WriteHeader(200)
		case strings.HasPrefix(path, "/status/"):
			code, _ := strconv.Atoi(strings.TrimPrefix(path, "/status/"))
			w.WriteHeader(code)
			if code != 204 && code != 304 {
				fmt.Fprintf(w, "status %d", code)
			}
		case strings.HasPrefix(path, "/big/"):
			size, _ := strconv.Atoi(strings.TrimPrefix(path, "/big/"))
			w.Header().Set("Content-Length", strconv.Itoa(size))
			chunk := make([]byte, 65536)
			for i := range chunk {
				chunk[i] = byte(i % 251)
			}
			for left := size; left > 0; {
				n := min(left, len(chunk))
				w.Write(chunk[:n])
				left -= n
			}
		case path == "/upload":
			n, _ := io.Copy(io.Discard, r.Body)
			fmt.Fprintf(w, "received %d", n)
		case path == "/redirect":
			http.Redirect(w, r, "/redirected", http.StatusFound)
		case path == "/redirected":
			w.Write([]byte("arrived"))
		case path == "/trailers":
			w.Header().Set("Trailer", "X-Trailer")
			w.Write([]byte("with trailers"))
			w.Header().Set("X-Trailer", "done")
		case path == "/goaway":
			w.Write([]byte("bye"))
			go goaway()
		default:
			for name, values := range r.Header {
				if strings.HasPrefix(strings.ToLower(name), "x-") {
					w.Header().Set("Echo-"+name, values[0])
				}
			}
			w.Write([]byte("ok"))
		}
	})
	return mux
}

// serve runs one HTTP/3 server on addr for good: a /goaway makes it say GOAWAY to its connections, finish what is in flight, stop, and
// come back on the same port. The tests send /goaway to a server of its own, so no other test's connection is in the way.
func serve(addr string, cert tls.Certificate) {
	for {
		restart := make(chan struct{}, 1)
		var server *http3.Server
		server = &http3.Server{
			Addr:      addr,
			TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}, NextProtos: []string{"h3"}},
		}
		server.Handler = handler(func() {
			time.Sleep(200 * time.Millisecond)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()
			server.Shutdown(ctx)
			server.Close() // a client that kept its connection open outlasts Shutdown, and the port with it
			restart <- struct{}{}
		})
		fmt.Println("quic-go h3 server on udp/" + addr)
		if err := server.ListenAndServe(); !errors.Is(err, http.ErrServerClosed) {
			// No /goaway will come to a server that never listened: say so, and try again.
			fmt.Println("quic-go h3 server on udp/"+addr+" ended:", err)
			time.Sleep(100 * time.Millisecond)
			continue
		}
		<-restart
	}
}

// blackhole is a network that swallows QUIC: HTTP/2 over TLS on TCP at addr, and on the same port number a UDP socket that reads every
// datagram and never answers. /udp-count says how many datagrams the UDP socket has read, so a test sees whether a client tried QUIC.
func blackhole(addr string, cert tls.Certificate) {
	var datagrams atomic.Int64
	udp, err := net.ListenPacket("udp", addr)
	if err != nil {
		panic(err)
	}
	go func() {
		buf := make([]byte, 2048)
		for {
			if _, _, err := udp.ReadFrom(buf); err != nil {
				return
			}
			datagrams.Add(1)
		}
	}()
	mux := http.NewServeMux()
	mux.HandleFunc("/udp-count", func(w http.ResponseWriter, r *http.Request) { fmt.Fprintf(w, "%d", datagrams.Load()) })
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) { fmt.Fprintf(w, "over %s", r.Proto) })
	server := &http.Server{Addr: addr, Handler: mux, TLSConfig: &tls.Config{Certificates: []tls.Certificate{cert}, NextProtos: []string{"h2", "http/1.1"}}}
	fmt.Println("blackhole h2 on tcp/" + addr + ", udp sink on the same port")
	server.ListenAndServeTLS("", "")
}

func main() {
	addr := os.Getenv("HTTP3_ADDR")
	if addr == "" {
		addr = "0.0.0.0:4433"
	}
	cert := selfSigned()
	if sink := os.Getenv("HTTP3_BLACKHOLE_ADDR"); sink != "" {
		go blackhole(sink, cert)
	}
	if goaway := os.Getenv("HTTP3_GOAWAY_ADDR"); goaway != "" {
		go serve(goaway, cert)
	}
	serve(addr, cert)
}
