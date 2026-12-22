// The server of the HTTP client comparison (HttpClientCompare.kt): one TLS port that speaks HTTP/2 and HTTP/1.1, whichever the client's
// handshake picks, so both clients meet the same peer. Node, because it is neither library's own code.
//
//   node compare-server.mjs <key.pem> <cert.pem> [port=0]      prints "PORT <n>" once it listens
//
// GET /small: 100 bytes. GET /big: 1 MiB. POST /up: reads everything, answers 2 bytes. An unused connection stays open.
import { readFileSync } from "node:fs";
import { createSecureServer } from "node:http2";

const [key, cert, port = "0"] = process.argv.slice(2);
const small = Buffer.alloc(100, "s");
const big = Buffer.alloc(1 << 20, "b");
const ok = Buffer.from("ok");

const server = createSecureServer(
  {
    key: readFileSync(key),
    cert: readFileSync(cert),
    allowHTTP1: true,
    settings: { maxConcurrentStreams: 1000, initialWindowSize: 4 << 20 },
  },
  (request, response) => {
    const body = request.url === "/big" ? big : request.url === "/small" ? small : ok;
    const answer = () => {
      response.writeHead(200, { "content-type": "application/octet-stream", "content-length": body.length });
      response.end(body);
    };
    if (request.method === "POST") {
      request.on("end", answer);
      request.resume();
    } else {
      answer();
    }
  },
);
// Without this the connection's window (64 KiB) limits an upload, whatever the client.
server.on("session", (session) => session.setLocalWindowSize(16 << 20));
server.keepAliveTimeout = 600_000;
server.listen(Number(port), "127.0.0.1", () => console.log(`PORT ${server.address().port}`));
