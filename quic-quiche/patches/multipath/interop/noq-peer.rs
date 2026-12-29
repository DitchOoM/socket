//! The other end of the interop run for RFC 10069, on noq: an example program of its tree (run.sh puts it there).
//!
//!   noq-peer server 0 <bytes> <paths>
//!   noq-peer client <port> <bytes> <paths> [open|close]
//!
//! With `open` the client opens a second path from 127.0.0.2 before it sends most of the data, and with `close` it closes the first one in the
//! middle too.
//!
//! <paths> is how many paths it allows at once: 0 does not offer multipath, 1 offers initial_max_path_id = 0.

use std::{net::SocketAddr, sync::Arc};

use noq::{
    ClientConfig, Endpoint, FourTuple, PathId, PathStatus, ServerConfig, TransportConfig,
};
use proto::crypto::rustls::{QuicClientConfig, QuicServerConfig};
use rustls::pki_types::{CertificateDer, PrivatePkcs8KeyDer, ServerName, UnixTime};

#[tokio::main]
async fn main() {
    let args: Vec<String> = std::env::args().collect();
    let port: u16 = args[2].parse().unwrap();
    let bytes: usize = args[3].parse().unwrap();
    let paths: u32 = args[4].parse().unwrap();
    let provider = Arc::new(rustls::crypto::ring::default_provider());

    let mut transport = TransportConfig::default();
    transport.max_concurrent_multipath_paths(paths);
    let transport = Arc::new(transport);

    if args[1] == "server" {
        let cert = rcgen::generate_simple_self_signed(vec!["localhost".into()]).unwrap();
        let key = PrivatePkcs8KeyDer::from(cert.signing_key.serialize_der());
        let mut tls = rustls::ServerConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(vec![CertificateDer::from(cert.cert)], key.into())
            .unwrap();
        tls.alpn_protocols = vec![b"echo".to_vec()];
        let mut config =
            ServerConfig::with_crypto(Arc::new(QuicServerConfig::try_from(tls).unwrap()));
        config.transport_config(transport);
        let endpoint = Endpoint::server(config, SocketAddr::from(([127, 0, 0, 1], 0))).unwrap();
        println!("listening {}", endpoint.local_addr().unwrap().port());
        let conn = endpoint.accept().await.unwrap().await.unwrap();
        let (mut send, mut recv) = conn.accept_bi().await.unwrap();
        let data = recv.read_to_end(bytes).await.unwrap();
        assert_eq!(data.len(), bytes);
        send.write_all(&data).await.unwrap();
        send.finish().unwrap();
        let end = conn.closed().await;
        println!("multipath={} read={bytes} closed: {end:?}", conn.is_multipath_enabled());
    } else {
        let mut tls = rustls::ClientConfig::builder_with_provider(provider)
            .with_protocol_versions(&[&rustls::version::TLS13])
            .unwrap()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(AnyServer))
            .with_no_client_auth();
        tls.alpn_protocols = vec![b"echo".to_vec()];
        let mut config = ClientConfig::new(Arc::new(QuicClientConfig::try_from(tls).unwrap()));
        config.transport_config(transport);
        let second = args.get(5).cloned();
        // The second path has another address of this socket.
        let any = if second.is_some() { [0, 0, 0, 0] } else { [127, 0, 0, 1] };
        let endpoint = Endpoint::client(SocketAddr::from((any, 0))).unwrap();
        endpoint.set_default_client_config(config);
        let to = SocketAddr::from(([127, 0, 0, 1], port));
        let conn = endpoint.connect(to, "localhost").unwrap().await.unwrap();
        let (mut send, mut recv) = conn.open_bi().await.unwrap();
        let data = vec![0x5a; bytes];
        let writing = conn.clone();
        let writer = tokio::spawn(async move {
            let (begin, rest) = data.split_at(bytes / 16);
            send.write_all(begin).await.unwrap();
            if second.is_some() {
                let from = FourTuple::new(to, Some([127, 0, 0, 2].into()));
                let mut tries = 0;
                loop {
                    match writing.open_path(from, PathStatus::Available).await {
                        Ok(path) => break println!("opened {:?}", path.id()),
                        // The peer's ids are on their way.
                        Err(e) if tries == 100 => panic!("{e:?}"),
                        Err(_) => tries += 1,
                    }
                    tokio::time::sleep(std::time::Duration::from_millis(20)).await;
                }
            }
            let (middle, end) = rest.split_at(rest.len() / 2);
            send.write_all(middle).await.unwrap();
            if second.as_deref() == Some("close") {
                writing.path(PathId::ZERO).unwrap().close().unwrap();
                println!("closed the first path");
            }
            send.write_all(end).await.unwrap();
            send.finish().unwrap();
        });
        let back = recv.read_to_end(bytes).await.unwrap();
        writer.await.unwrap();
        assert!(back.len() == bytes && back.iter().all(|b| *b == 0x5a));
        println!("multipath={} read={bytes}", conn.is_multipath_enabled());
        conn.close(0u32.into(), b"done");
        drop(conn);
        endpoint.wait_all_draining().await;
    }
}

/// The run's certificates are made on the spot.
#[derive(Debug)]
struct AnyServer;

impl rustls::client::danger::ServerCertVerifier for AnyServer {
    fn verify_server_cert(
        &self,
        _: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<rustls::client::danger::ServerCertVerified, rustls::Error> {
        Ok(rustls::client::danger::ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        Ok(rustls::client::danger::HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &rustls::DigitallySignedStruct,
    ) -> Result<rustls::client::danger::HandshakeSignatureValid, rustls::Error> {
        Ok(rustls::client::danger::HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<rustls::SignatureScheme> {
        rustls::crypto::ring::default_provider()
            .signature_verification_algorithms
            .supported_schemes()
    }
}
