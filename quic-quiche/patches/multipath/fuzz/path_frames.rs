#![no_main]
//! 1-RTT packets with any bytes as their frames, for a connection that agreed on multipath: the decoders of RFC 10069 section 4 and what a
//! connection makes of the frames. Such a peer has completed the handshake. What is looked for is a panic, an overflow or a bad access; the limits
//! of section 7.1 have tests in the patches. The feature `fuzzing` leaves the encryption out.

use std::cell::RefCell;
use std::net::SocketAddr;

use libfuzzer_sys::fuzz_target;

const SERVER_ID: [u8; 16] = [0xba; 16];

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
    config.verify_peer(false);
    config.socket_offer_multipath(MULTIPATH_OFFER).unwrap();
    config
}

/// As many as the version of the patches allows: run.sh sets it.
const MULTIPATH_OFFER: u32 = include!("offer");

thread_local! {
    static CONFIG: RefCell<quiche::Config> = RefCell::new(config());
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

fn established() -> quiche::Connection {
    let client_addr: SocketAddr = "127.0.0.1:1234".parse().unwrap();
    let server_addr: SocketAddr = "127.0.0.1:4433".parse().unwrap();
    CONFIG.with(|config| {
        let config = &mut config.borrow_mut();
        let id = |id| quiche::ConnectionId::from_ref(id);
        let mut client = quiche::connect(
            Some("quic.tech"),
            &id(&[0xc1; 16]),
            client_addr,
            server_addr,
            config,
        )
        .unwrap();
        let mut server =
            quiche::accept(&id(&SERVER_ID), None, server_addr, client_addr, config)
                .unwrap();
        for _ in 0..5 {
            carry(&mut client, &mut server);
            carry(&mut server, &mut client);
        }
        assert!(server.is_established());
        assert!(server.socket_multipath_agreed());
        server
    })
}

fuzz_target!(|data: &[u8]| {
    let mut server = established();
    let info = quiche::RecvInfo {
        from: "127.0.0.1:1234".parse().unwrap(),
        to: "127.0.0.1:4433".parse().unwrap(),
    };
    let mut out = [0; 1500];

    for (n, frames) in (quiche_fuzz::PktsData { data }).iter().enumerate() {
        let mut packet = vec![0x43];
        packet.extend_from_slice(&SERVER_ID);
        packet.extend_from_slice(&(1000 + n as u32).to_be_bytes());
        packet.extend_from_slice(frames);
        // The place of the tag.
        packet.extend_from_slice(&[0; 16]);
        server.recv(&mut packet, info).ok();
        server.send(&mut out).ok();
    }

    if let Some(max) = server.socket_max_path_id() {
        assert!(max <= MULTIPATH_OFFER);
    }
});
