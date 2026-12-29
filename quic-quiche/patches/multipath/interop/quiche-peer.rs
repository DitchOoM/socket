//! One end of the interop run for RFC 10069, on quiche: an example program of the patched tree (run.sh puts it there).
//!
//!   quiche-peer server 0 <bytes> <plain|offer|paths|two|stay> [hq]
//!   quiche-peer client <port> <bytes> <plain|offer|paths|two|stay> [hq]
//!
//! `offer` allows path 0 alone; `paths` allows three more and gives the peer ids for each of them that both ends allow.
//!
//! With `stay` a second path is opened from 127.0.0.2, by whichever end is the client, and most of the data waits for it. This end changes
//! between the two while it sends. With `two` it also loses the first path's network in the middle: from then on it neither sends nor
//! hears anything there. A tenth of a second later it abandons that path.
//!
//! The server takes a free port of the loopback interface and tells it. The client sends <bytes> on one stream, the server sends each of them
//! back, and both count the frames they got. With `hq` the client asks for a page of <bytes> instead, as picoquic's demo programs do.

use std::collections::HashMap;
use std::sync::atomic::AtomicUsize;
use std::sync::atomic::Ordering;

const MAX_DATAGRAM: usize = 1350;

static PATH_ACKS: AtomicUsize = AtomicUsize::new(0);
static ACKS: AtomicUsize = AtomicUsize::new(0);
static PATH_IDS: AtomicUsize = AtomicUsize::new(0);

/// quiche tells each frame it reads at the level `trace`.
struct Counter;

impl log::Log for Counter {
    fn enabled(&self, _: &log::Metadata) -> bool {
        true
    }

    fn log(&self, record: &log::Record) {
        let line = record.args().to_string();
        if line.contains(" rx frm PATH_ACK") {
            PATH_ACKS.fetch_add(1, Ordering::Relaxed);
        } else if line.contains(" rx frm ACK") {
            ACKS.fetch_add(1, Ordering::Relaxed);
        } else if line.contains(" rx frm PATH_NEW_CONNECTION_ID") {
            PATH_IDS.fetch_add(1, Ordering::Relaxed);
        }
    }

    fn flush(&self) {}
}

fn main() {
    let args: Vec<String> = std::env::args().collect();
    let server = args[1] == "server";
    let port: u16 = args[2].parse().unwrap();
    let bytes: usize = args[3].parse().unwrap();
    let paths = match args[4].as_str() {
        "plain" => None,
        "offer" => Some(0),
        "paths" | "two" | "stay" => Some(3),
        other => panic!("{other}"),
    };
    let two = args[4] == "two";
    let second = two || args[4] == "stay";
    let hq = args.get(5).is_some_and(|arg| arg == "hq");

    log::set_logger(&Counter).unwrap();
    log::set_max_level(log::LevelFilter::Trace);

    let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION).unwrap();
    config.set_application_protos(&[if hq { b"hq-interop" } else { b"echo".as_slice() }]).unwrap();
    config.verify_peer(false);
    config.set_max_idle_timeout(10_000);
    config.set_max_recv_udp_payload_size(MAX_DATAGRAM);
    config.set_max_send_udp_payload_size(MAX_DATAGRAM);
    config.set_initial_max_data(10_000_000);
    config.set_initial_max_stream_data_bidi_local(1_000_000);
    config.set_initial_max_stream_data_bidi_remote(1_000_000);
    config.set_initial_max_streams_bidi(10);
    config.set_active_connection_id_limit(4);
    if server {
        config
            .load_cert_chain_from_pem_file("examples/cert.crt")
            .unwrap();
        config
            .load_priv_key_from_pem_file("examples/cert.key")
            .unwrap();
    }
    if let Some(largest) = paths {
        config.socket_offer_multipath(largest).unwrap();
    }

    let to = std::net::SocketAddr::from(([127, 0, 0, 1], port));
    let socket = std::net::UdpSocket::bind(("127.0.0.1", 0)).unwrap();
    let local = socket.local_addr().unwrap();
    let mut sockets = vec![socket];
    if second && !server {
        sockets.push(std::net::UdpSocket::bind(("127.0.0.2", 0)).unwrap());
    }
    let elsewhere = sockets.last().unwrap().local_addr().unwrap();

    let mut buf = [0; 65535];
    let mut out = [0; MAX_DATAGRAM];
    let scid = [if server { 0x5e } else { 0xc1 }; 16];
    let scid = quiche::ConnectionId::from_ref(&scid);

    let mut conn = if server {
        println!("listening {}", local.port());
        let (_, from) = sockets[0].peek_from(&mut buf).unwrap();
        quiche::accept(&scid, None, local, from, &mut config).unwrap()
    } else {
        quiche::connect(Some("localhost"), &scid, local, to, &mut config)
            .unwrap()
    };

    // What comes to any of the sockets.
    let (post, came) = std::sync::mpsc::sync_channel(4096);
    for socket in &sockets {
        let (socket, post) = (socket.try_clone().unwrap(), post.clone());
        std::thread::spawn(move || {
            let at = socket.local_addr().unwrap();
            let mut buf = [0; 65535];
            while let Ok((len, from)) = socket.recv_from(&mut buf) {
                if post.send((buf[..len].to_vec(), from, at)).is_err() {
                    break;
                }
            }
        });
    }

    // The first path's addresses, ours and the peer's, and since when nothing passes there.
    let first = conn.path_stats().next().map(|p| (p.local_addr, p.peer_addr)).unwrap();
    let mut lost: Option<std::time::Instant> = None;
    let mut over: HashMap<bool, (usize, usize)> = HashMap::new();
    let mut opened = false;

    let request = format!("GET /{bytes}\r\n");
    let data = vec![0x5a; 65535];
    let data = if hq && !server {
        request.as_bytes()
    } else {
        &data
    };
    let total = if hq && !server { data.len() } else { bytes };
    let mut owed = if server { 0 } else { total };
    let mut given = false;
    let (mut sent, mut read) = (0, 0);
    let mut told = false;

    while !conn.is_closed() {
        while let Ok((len, info)) = conn.send(&mut out) {
            let on_first = (info.from, info.to) == first;
            if on_first && lost.is_some() {
                continue;
            }
            over.entry(on_first).or_default().0 += len;
            let socket = sockets.iter().find(|s| s.local_addr().unwrap() == info.from);
            socket.unwrap().send_to(&out[..len], info.to).unwrap();
        }

        let wait = conn
            .timeout()
            .unwrap_or(std::time::Duration::from_secs(1))
            .max(std::time::Duration::from_millis(1));
        let mut next = came.recv_timeout(wait).ok();
        if next.is_none() {
            conn.on_timeout();
        }
        while let Some((mut bytes, from, to)) = next {
            let on_first = (to, from) == first;
            if !(on_first && lost.is_some()) {
                over.entry(on_first).or_default().1 += bytes.len();
                let info = quiche::RecvInfo { from, to };
                if let Err(e) = conn.recv(&mut bytes, info) {
                    println!("recv: {e:?}");
                }
            }
            next = came.try_recv().ok();
        }

        if second {
            if !server && !opened {
                let open: quiche::Result<u32> =
                    conn.socket_open_path(elsewhere, to, std::time::Duration::ZERO);
                opened = open.is_ok();
            }
            let moved = sent.max(read);
            if lost.is_none() && moved < total.max(bytes) / 2 {
                // One end's choice after the other; what the other end does is its own.
                let turn = (moved * 8 / total.max(bytes)) % 2;
                let _ = conn.socket_carry_on_path(Some(turn as u32));
            } else if two && lost.is_none() && proven(&conn) {
                lost = Some(std::time::Instant::now());
                let _ = conn.socket_carry_on_path(None);
            }
            if lost.is_some_and(|at| at.elapsed().as_millis() >= 100) {
                let _ = conn.socket_abandon_path(0, 0);
            }
        }

        while let Ok((len, _)) = conn.stream_recv(0, &mut buf) {
            assert!(hq || buf[..len].iter().all(|b| *b == 0x5a));
            read += len;
            if server {
                owed = if hq { total } else { read };
            }
        }

        if !given && paths == Some(3) && conn.is_established() {
            given = true;
            for path in 1..=conn.socket_max_path_id().unwrap_or(0) {
                for n in 0..2 {
                    let id = [scid[0] ^ (path as u8) << 4 ^ n; 16];
                    let id = quiche::ConnectionId::from_ref(&id);
                    conn.socket_new_scid_on_path(path, &id, u128::from(path * 2) + u128::from(n))
                        .unwrap();
                }
            }
        }

        if conn.is_established() && sent < owed {
            // Most of it waits for the second path.
            let may = if second && !proven(&conn) { total / 16 } else { total };
            let part = (owed - sent).min(data.len()).min(may.saturating_sub(sent));
            let fin = sent + part == total;
            if part > 0 {
                sent += conn.stream_send(0, &data[..part], fin).unwrap_or(0);
            }
        }

        let done = if hq && server {
            sent == total && conn.stream_finished(0)
        } else {
            read == bytes
        };
        if !told && done {
            told = true;
            println!(
                "multipath={} read={read} sent={sent} path_acks={} acks={} path_ids={}",
                conn.socket_multipath_agreed(),
                PATH_ACKS.load(Ordering::Relaxed),
                ACKS.load(Ordering::Relaxed),
                PATH_IDS.load(Ordering::Relaxed),
            );
            if second {
                let on = |first| over.get(&first).copied().unwrap_or_default();
                println!(
                    "first={:?} second={:?} lost={} open={:?}",
                    on(true),
                    on(false),
                    lost.is_some(),
                    conn.socket_paths().map(|p| p.path_id).collect::<Vec<_>>(),
                );
            }
            if !server {
                conn.close(true, 0, b"done").unwrap();
            }
        }
    }

    println!("closed: local={:?} peer={:?}", conn.local_error(), conn.peer_error());
    assert!(told, "the transfer did not end");
}

/// Whether the second path works, or did.
fn proven(conn: &quiche::Connection) -> bool {
    conn.socket_paths().any(|p| p.path_id > 0 && p.proven)
}
