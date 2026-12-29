//! What two connections send when they do not offer multipath, one line a frame: `same-packets.sh` puts this file into two trees, one with the
//! patches of this folder and one without, and compares what they print.
//!
//! The clock is virtual and quiche's own draws are seeded (`--cfg socket_sim`), and with the feature `fuzzing` a packet is not encrypted, so
//! that all of it can be read here. TLS draws for itself: of a CRYPTO frame only place and length are told. The transport parameters it carries
//! are printed apart.

use crate::test_utils;
use crate::test_utils::Pipe;
use crate::*;

struct Wire {
    now: u64,
    sent: u64,
    lose_every: u64,
}

fn tell(who: &str, data: &[u8], info: &SendInfo) {
    println!("PKT {who} {} -> {} len={}", info.from, info.to, data.len());

    let mut rest = data.to_vec();
    while !rest.is_empty() {
        if rest[0] & 0xc0 == 0 {
            println!("PKT   padding {}", rest.len());
            return;
        }

        let first = rest[0];
        let mut b = octets::OctetsMut::with_slice(&mut rest);
        let hdr = Header::from_bytes(&mut b, 16).unwrap();
        let len = if hdr.ty == Type::Short {
            b.cap()
        } else {
            b.get_varint().unwrap() as usize
        };
        let end = b.off() + len;
        let pn_len = (first & 3) as usize + 1;
        let number = b.get_bytes(pn_len).unwrap().to_vec();
        println!(
            "PKT   {:?} first={first:02x} dcid={:?} scid={:?} token={:?} number={number:02x?}",
            hdr.ty,
            hdr.dcid,
            hdr.scid,
            hdr.token.as_ref().map(|t| t.len()),
        );

        let mut payload = b.get_bytes(len - pn_len - 16).unwrap();
        while payload.cap() > 0 {
            println!(
                "PKT     {:?}",
                frame::Frame::from_bytes(&mut payload, hdr.ty).unwrap()
            );
        }

        rest.drain(..end);
    }
}

impl Wire {
    /// Every datagram there is now, each way, one of `lose_every` lost, and 5 ms on.
    fn turn(&mut self, pipe: &mut Pipe) {
        for from_client in [true, false] {
            let (who, from, to) = if from_client {
                ("client", &mut pipe.client, &mut pipe.server)
            } else {
                ("server", &mut pipe.server, &mut pipe.client)
            };

            for (mut data, info) in
                test_utils::emit_flight(from).unwrap_or_default()
            {
                tell(who, &data, &info);
                self.sent += 1;
                if self.sent % self.lose_every != 0 {
                    let info = RecvInfo {
                        to: info.to,
                        from: info.from,
                    };
                    let _ = to.recv(&mut data, info);
                }
            }
        }

        self.now += 5_000_000;
        set_virtual_time_nanos(self.now);
        for conn in [&mut pipe.client, &mut pipe.server] {
            if conn.timeout() == Some(std::time::Duration::ZERO) {
                conn.on_timeout();
            }
        }
    }

    fn carry(&mut self, pipe: &mut Pipe, id: u64, len: usize) {
        let data = vec![id as u8; len];
        let mut buf = vec![0; 65535];
        let (mut sent, mut read) = (0, 0);
        for _ in 0..20_000 {
            if read == len {
                break;
            }
            let server = id & 1 == 1;
            let from = if server {
                &mut pipe.server
            } else {
                &mut pipe.client
            };
            if sent < len {
                sent += from.stream_send(id, &data[sent..], true).unwrap_or(0);
            }
            self.turn(pipe);
            let to = if server {
                &mut pipe.client
            } else {
                &mut pipe.server
            };
            while let Ok((n, _)) = to.stream_recv(id, &mut buf) {
                read += n;
            }
        }
        assert_eq!(read, len);
    }
}

#[test]
fn same_packets() {
    for (seed, algorithm, lose_every) in [
        (1, "cubic", u64::MAX),
        (2, "cubic", 13),
        (3, "bbr2_gcongestion", 17),
        (4, "reno", 7),
    ] {
        rand::set_thread_random_state(seed);
        let mut wire = Wire {
            now: 1_000_000_000,
            sent: 0,
            lose_every,
        };
        set_virtual_time_nanos(wire.now);
        println!("PKT seed {seed} {algorithm} {lose_every}");

        let mut config = Pipe::default_config(algorithm).unwrap();
        config.set_initial_max_data(10_000_000);
        config.set_initial_max_stream_data_bidi_local(1_000_000);
        config.set_initial_max_stream_data_bidi_remote(1_000_000);
        config.set_initial_max_streams_bidi(100);
        config.set_active_connection_id_limit(4);
        config.enable_dgram(true, 10, 10);
        config.enable_early_data();
        config.set_ticket_key(&[7; 48]).unwrap();

        let mut session: Option<Vec<u8>> = None;
        for round in 0..2 {
            let mut pipe = Pipe::with_config(&mut config).unwrap();
            if let Some(session) = session.take() {
                pipe.client.set_session(&session).unwrap();
                pipe.client.stream_send(0, b"early", true).ok();
            }
            for conn in [&pipe.client, &pipe.server] {
                let mut params = [0; 512];
                println!(
                    "PKT params {:02x?}",
                    TransportParams::encode(
                        &conn.local_transport_params,
                        conn.is_server,
                        &mut params
                    )
                    .unwrap()
                );
            }

            for _ in 0..400 {
                wire.turn(&mut pipe);
            }
            assert!(pipe.client.is_established());
            session = pipe.client.session().map(|s| s.to_vec());

            for _ in 0..2 {
                for conn in [&mut pipe.client, &mut pipe.server] {
                    let (cid, token) = test_utils::create_cid_and_reset_token(16);
                    conn.new_scid(&cid, token, false).unwrap();
                }
            }
            wire.carry(&mut pipe, 4, 200_000);
            wire.carry(&mut pipe, 1, 200_000);

            assert!(pipe.client.socket_key_update_allowed());
            pipe.client.socket_start_key_update(now()).unwrap();
            wire.carry(&mut pipe, 8, 60_000);
            assert_eq!(pipe.server.socket_key_updates, 1);

            let local = "127.0.0.1:5678".parse().unwrap();
            pipe.client.probe_path(local, Pipe::server_addr()).unwrap();
            for _ in 0..60 {
                wire.turn(&mut pipe);
            }
            pipe.client.migrate(local, Pipe::server_addr()).unwrap();
            pipe.client.dgram_send(b"datagram").unwrap();
            wire.carry(&mut pipe, 12, 60_000);
            wire.carry(&mut pipe, 5, 60_000);

            // What is under way is acknowledged first.
            for _ in 0..60 {
                wire.turn(&mut pipe);
            }
            pipe.client.stream_send(16, b"stopped", false).unwrap();
            wire.turn(&mut pipe);
            pipe.server.stream_shutdown(16, Shutdown::Read, 5).unwrap();
            pipe.client.stream_shutdown(16, Shutdown::Write, 6).ok();
            wire.turn(&mut pipe);
            pipe.server.close(round == 0, 7, b"done").unwrap();
            wire.turn(&mut pipe);
        }
    }
}
