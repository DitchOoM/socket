#![no_main]
//! The paths of a connection in any order (RFC 10069 section 3): packets on any path and from any address with any bytes as their frames, what an
//! application asks for, and time. The connection is a server or a client that completed the handshake with a sound peer, whose packets are
//! written here from then on. What is looked for is a panic, an overflow, a bad access or more paths than are allowed. The feature `fuzzing`
//! leaves the encryption out.
//!
//! The input: one byte for the role, then steps. A step is a byte that says what, one that says which path and address, and for a packet
//! one more with the length of its frames, which follow.

use std::cell::RefCell;
use std::net::SocketAddr;

use libfuzzer_sys::fuzz_target;

const CLIENT_ID: u8 = 0xc1;
const SERVER_ID: u8 = 0x5e;

fn config() -> quiche::Config {
    let (crt, key) = quiche_fuzz::get_cert_path();
    let mut config = quiche::Config::new(quiche::PROTOCOL_VERSION).unwrap();
    config.load_cert_chain_from_pem_file(&crt).unwrap();
    config.load_priv_key_from_pem_file(&key).unwrap();
    config.set_application_protos(&[b"fuzz"]).unwrap();
    config.set_initial_max_data(1_000_000);
    config.set_initial_max_stream_data_bidi_local(100_000);
    config.set_initial_max_stream_data_bidi_remote(100_000);
    config.set_initial_max_streams_bidi(10);
    config.set_active_connection_id_limit(4);
    config.enable_dgram(true, 10, 10);
    config.verify_peer(false);
    config.socket_offer_multipath(3).unwrap();
    config
}

thread_local! {
    static CONFIG: RefCell<quiche::Config> = RefCell::new(config());
}

fn client_addr(n: u8) -> SocketAddr {
    SocketAddr::from(([127, 0, 0, 1], 1234 + u16::from(n)))
}

fn server_addr() -> SocketAddr {
    SocketAddr::from(([127, 0, 0, 1], 4433))
}

/// An end's id for a path.
fn id(end: u8, path: u8, n: u8) -> [u8; 16] {
    let mut id = [end; 16];
    if path > 0 || n > 0 {
        id[14] = path;
        id[15] = n + 1;
    }
    id
}

fn carry(from: &mut quiche::Connection, to: &mut quiche::Connection) {
    let mut buf = [0; 1500];
    while let Ok((len, info)) = from.send(&mut buf) {
        let info = quiche::RecvInfo {
            from: info.from,
            to: info.to,
        };
        to.recv(&mut buf[..len], info).ok();
    }
}

fn established(server: bool) -> quiche::Connection {
    CONFIG.with(|config| {
        let config = &mut config.borrow_mut();
        let first = |end| quiche::ConnectionId::from_vec(id(end, 0, 0).to_vec());
        let mut client = quiche::connect(
            Some("quic.tech"),
            &first(CLIENT_ID),
            client_addr(0),
            server_addr(),
            config,
        )
        .unwrap();
        let mut accepted = quiche::accept(
            &first(SERVER_ID),
            None,
            server_addr(),
            client_addr(0),
            config,
        )
        .unwrap();
        for _ in 0..5 {
            carry(&mut client, &mut accepted);
            carry(&mut accepted, &mut client);
        }
        for (conn, end) in [(&mut client, CLIENT_ID), (&mut accepted, SERVER_ID)] {
            for path in 1..4 {
                for n in 0..3 {
                    let cid = quiche::ConnectionId::from_vec(id(end, path, n).to_vec());
                    conn.socket_new_scid_on_path(path.into(), &cid, n.into())
                        .unwrap();
                }
            }
        }
        for _ in 0..5 {
            carry(&mut client, &mut accepted);
            carry(&mut accepted, &mut client);
        }
        assert!(client.socket_multipath_agreed());
        if server {
            accepted
        } else {
            client
        }
    })
}

/// The next byte, 0 after the end.
fn byte(data: &mut &[u8]) -> u8 {
    let Some((first, rest)) = data.split_first() else {
        return 0;
    };
    *data = rest;
    *first
}

fuzz_target!(|data: &[u8]| {
    let mut data = data;
    let server = byte(&mut data) % 2 == 0;
    let mut clock = 1_000_000_000;
    quiche::socket_fuzz_clock(clock);
    let mut conn = established(server);
    let end = if server { SERVER_ID } else { CLIENT_ID };
    let mut out = [0; 1500];
    let mut number = 1000u32;

    for _ in 0..60 {
        if data.is_empty() {
            break;
        }
        let what = byte(&mut data);
        let which = byte(&mut data);
        let (path, addr) = (which % 5, which / 5 % 4);
        let path_id = u32::from(path);

        match what % 16 {
            0..=6 => {
                let len = usize::from(byte(&mut data)).min(data.len());
                let (frames, rest) = data.split_at(len);
                data = rest;
                let mut packet = vec![0x43];
                packet.extend_from_slice(&id(end, path, which / 20 % 3));
                packet.extend_from_slice(&number.to_be_bytes());
                number += 1;
                packet.extend_from_slice(frames);
                // The place of the tag.
                packet.extend_from_slice(&[0; 16]);
                let (from, to) = if server {
                    (client_addr(addr), server_addr())
                } else {
                    (server_addr(), client_addr(addr))
                };
                conn.recv(&mut packet, quiche::RecvInfo { from, to }).ok();
            },
            7 => {
                conn.socket_open_path(client_addr(addr), server_addr(), Default::default())
                    .ok();
            },
            8 => {
                conn.socket_abandon_path(path_id, 0).ok();
            },
            9 => {
                let status = if addr % 2 == 0 {
                    quiche::PathStatus::Backup
                } else {
                    quiche::PathStatus::Available
                };
                conn.socket_set_path_status(path_id, status).ok();
            },
            10 => {
                conn.socket_carry_on_path((path < 4).then_some(path_id)).ok();
            },
            11 => {
                let stream = if server { 1 } else { 0 };
                conn.stream_send(stream, &[7; 900], false).ok();
                let wish = match addr {
                    0 => quiche::StreamPath::Carrying,
                    1 => quiche::StreamPath::Prefer(path_id),
                    2 => quiche::StreamPath::Only(path_id),
                    _ => quiche::StreamPath::Both,
                };
                conn.socket_set_stream_path(stream, wish).ok();
            },
            12 => {
                conn.socket_move_path(path_id, client_addr(addr), server_addr()).ok();
            },
            13 => {
                conn.socket_raise_max_path_id(3 + path_id).ok();
            },
            // Time passes, up to the next timer or not as far.
            _ => {
                let most = conn.timeout().map_or(0, |wait| wait.as_nanos() as u64);
                clock += most / (1 + u64::from(addr));
                quiche::socket_fuzz_clock(clock);
                conn.on_timeout();
            },
        }

        for _ in 0..20 {
            if conn.send(&mut out).is_err() {
                break;
            }
        }
        while conn.path_event_next().is_some() {}
        while conn.retired_scid_next().is_some() {}

        let mut open: Vec<u32> = conn.socket_paths().map(|p| p.path_id).collect();
        assert!(open.len() <= 8);
        let count = open.len();
        open.sort_unstable();
        open.dedup();
        assert_eq!(open.len(), count);
        assert!(conn.socket_paths().filter(|p| p.carries).count() <= 1);
    }
});
