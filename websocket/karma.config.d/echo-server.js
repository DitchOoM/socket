// A hermetic WebSocket server for the browser tests: plain Node (http + crypto), started when Karma loads this
// config on a free port, which the page reads as __karma__.config.wsPort. Behaviour is chosen by the request path:
//   /echo        echoes each text/binary message back as the same kind; close echoes code and reason
//   /close       sends a close frame with code 4001 and reason "bye" shortly after the page connected
//   /flood       sends 64 binary messages of 1 MiB at once after the page's first message
//   /protocol    answers with the first offered subprotocol and sends it as a text message
//   /last-close  sends "<code>:<reason>" of the close frame the previous connection ended with, as a text message
const http = require('http')
const crypto = require('crypto')
const childProcess = require('child_process')

// The code and reason of the last close frame a client sent.
let lastClose = 'none'

const GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'

function freePort() {
    const script = "const s=require('net').createServer();s.listen(0,'127.0.0.1',()=>{console.log(s.address().port);s.close()})"
    return parseInt(childProcess.execFileSync(process.execPath, ['-e', script]).toString().trim(), 10)
}

function frame(opcode, payload) {
    const n = payload.length
    let head
    if (n < 126) {
        head = Buffer.from([0x80 | opcode, n])
    } else if (n < 65536) {
        head = Buffer.alloc(4)
        head[0] = 0x80 | opcode
        head[1] = 126
        head.writeUInt16BE(n, 2)
    } else {
        head = Buffer.alloc(10)
        head[0] = 0x80 | opcode
        head[1] = 127
        head.writeBigUInt64BE(BigInt(n), 2)
    }
    return Buffer.concat([head, payload])
}

function closeFrame(code, reason) {
    const text = Buffer.from(reason)
    const body = Buffer.alloc(2 + text.length)
    body.writeUInt16BE(code, 0)
    text.copy(body, 2)
    return frame(8, body)
}

// Parses client frames (always masked; a browser fragments a large message) and calls on(opcode, payload) for each
// whole message or control frame.
function reader(socket, on) {
    let buf = Buffer.alloc(0)
    let fragments = []
    let messageOpcode = 0
    socket.on('data', (chunk) => {
        buf = Buffer.concat([buf, chunk])
        for (;;) {
            if (buf.length < 2) return
            const fin = (buf[0] & 0x80) !== 0
            const opcode = buf[0] & 0x0f
            let len = buf[1] & 0x7f
            let at = 2
            if (len === 126) {
                if (buf.length < 4) return
                len = buf.readUInt16BE(2)
                at = 4
            } else if (len === 127) {
                if (buf.length < 10) return
                len = Number(buf.readBigUInt64BE(2))
                at = 10
            }
            if (buf.length < at + 4 + len) return
            const mask = buf.subarray(at, at + 4)
            const payload = Buffer.from(buf.subarray(at + 4, at + 4 + len))
            for (let i = 0; i < len; i++) payload[i] ^= mask[i & 3]
            buf = buf.subarray(at + 4 + len)
            if (opcode >= 8) {
                on(opcode, payload)
            } else {
                if (opcode !== 0) messageOpcode = opcode
                fragments.push(payload)
                if (fin) {
                    on(messageOpcode, Buffer.concat(fragments))
                    fragments = []
                }
            }
        }
    })
}

const server = http.createServer((req, res) => {
    res.writeHead(404)
    res.end()
})

server.on('upgrade', (req, socket) => {
    const offered = (req.headers['sec-websocket-protocol'] || '').split(',').map((p) => p.trim()).filter((p) => p)
    const accept = crypto.createHash('sha1').update(req.headers['sec-websocket-key'] + GUID).digest('base64')
    let head = 'HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: ' + accept + '\r\n'
    if (offered.length > 0) head += 'Sec-WebSocket-Protocol: ' + offered[0] + '\r\n'
    socket.write(head + '\r\n')
    socket.on('error', () => {})
    const path = req.url
    // The server's own close frame is answered by the client's, which ends the connection; any other close is echoed.
    let closeSent = false
    if (path === '/close') {
        closeSent = true
        setTimeout(() => socket.write(closeFrame(4001, 'bye')), 50)
    }
    if (path === '/last-close') socket.write(frame(1, Buffer.from(lastClose)))
    if (path === '/protocol') socket.write(frame(1, Buffer.from(offered[0] || 'none')))
    let flooded = false
    reader(socket, (opcode, payload) => {
        if (opcode === 8) {
            // Echo the client's close code and reason, then end the connection.
            if (payload.length >= 2) lastClose = payload.readUInt16BE(0) + ':' + payload.subarray(2).toString()
            if (!closeSent) socket.write(frame(8, payload))
            socket.end()
        } else if (opcode === 9) {
            socket.write(frame(10, payload))
        } else if (path === '/flood') {
            if (flooded) return
            flooded = true
            const mib = Buffer.alloc(1 << 20, 7)
            for (let i = 0; i < 64; i++) socket.write(frame(2, mib))
        } else if (opcode === 1 || opcode === 2) {
            socket.write(frame(opcode, payload))
        }
    })
})

const port = freePort()
server.listen(port, '127.0.0.1')
server.unref()

config.client = config.client || {}
config.client.wsPort = port
