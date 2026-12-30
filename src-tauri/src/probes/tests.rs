//! Synthetic, loopback-only tests. The service is a TLS peer after CONNECT,
//! not an HTTP proxy capable of forwarding a request outside the machine.
use super::*;
use http::Direction;
use native_tls::{Certificate, TlsConnector};
use rustls::{
    pki_types::{pem::PemObject, CertificateDer, PrivateKeyDer},
    ServerConfig, ServerConnection, StreamOwned,
};
use std::{
    io::{BufRead, BufReader, Read, Write},
    net::{TcpListener, TcpStream},
    sync::Arc,
    time::Instant,
};

const TIMEOUT: Duration = Duration::from_secs(5);

fn listen() -> TcpListener {
    TcpListener::bind(("127.0.0.1", 0)).unwrap()
}
fn accept(listener: &TcpListener) -> TcpStream {
    listener.set_nonblocking(true).unwrap();
    let start = Instant::now();
    loop {
        if let Ok((stream, _)) = listener.accept() {
            stream.set_nonblocking(false).unwrap();
            stream.set_read_timeout(Some(TIMEOUT)).unwrap();
            stream.set_write_timeout(Some(TIMEOUT)).unwrap();
            return stream;
        }
        assert!(start.elapsed() < TIMEOUT, "local request never arrived");
        thread::sleep(Duration::from_millis(2));
    }
}

fn headers(stream: &mut impl BufRead) -> String {
    let mut text = String::new();
    while !text.ends_with("\r\n\r\n") {
        match stream.read_line(&mut text) {
            Ok(0) => break,
            Ok(_) => {}
            Err(error) if error.kind() == std::io::ErrorKind::UnexpectedEof && text.is_empty() => {
                break
            }
            Err(error) => panic!("local test connection failed: {}", error.kind()),
        }
    }
    text
}

type Peer = BufReader<StreamOwned<ServerConnection, TcpStream>>;
fn fixture() -> (Endpoint, Arc<ServerConfig>) {
    let source = include_str!("../../../tests/fixtures/localhost-tls.js");
    let pem = |name: &str| {
        let line = source
            .lines()
            .find(|s| s.starts_with(&format!("export const {name} = ")))
            .unwrap();
        serde_json::from_str::<String>(line.split_once(" = ").unwrap().1.trim_end_matches(';'))
            .unwrap()
    };
    let cert = pem("cert");
    #[allow(deprecated)] // Same TLS provider as the app, only for a synthetic test peer.
    let config =
        ServerConfig::builder_with_provider(Arc::new(rustls::crypto::ring::default_provider()))
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from_pem_slice(cert.as_bytes()).unwrap()],
                PrivateKeyDer::from_pem_slice(pem("key").as_bytes()).unwrap(),
            )
            .unwrap();
    let tls = TlsConnector::builder()
        .add_root_certificate(Certificate::from_pem(cert.as_bytes()).unwrap())
        .build()
        .unwrap();
    (
        Endpoint {
            host: "localhost",
            port: 443,
            tls,
        },
        Arc::new(config),
    )
}

fn peer(listener: &TcpListener, tls: &Arc<ServerConfig>) -> Peer {
    let mut stream = BufReader::new(accept(listener));
    let first = headers(&mut stream);
    assert!(first.starts_with("CONNECT localhost:443 HTTP/1.1\r\n"));
    assert!(first.contains("Proxy-Authorization: Basic "));
    let mut tcp = stream.into_inner();
    tcp.write_all(b"HTTP/1.1 200 OK\r\n\r\n").unwrap();
    BufReader::new(StreamOwned::new(
        ServerConnection::new(tls.clone()).unwrap(),
        tcp,
    ))
}

#[test]
fn two_heads_reuse_the_authenticated_tunnel_and_preserve_cold_fallback() {
    for ok in [true, false] {
        let listener = listen();
        let cancel = AtomicBool::new(false);
        let probe = Probe::new(listener.local_addr().unwrap().port(), 1, &cancel).unwrap();
        let (target, tls) = fixture();
        let server = thread::spawn(move || {
            let mut stream = peer(&listener, &tls);
            for pass in 0..2 {
                let head = headers(&mut stream);
                assert!(head.starts_with("HEAD /generate_204 HTTP/1.1\r\n"));
                assert!(!head.contains("Proxy-Authorization"));
                let line = if !ok && pass == 1 {
                    "403 Forbidden"
                } else {
                    "204 No Content"
                };
                write!(stream.get_mut(), "HTTP/1.1 {line}\r\n\r\n").unwrap();
                stream.get_mut().flush().unwrap();
            }
        });
        let result = Tunnel::new(&probe, 0, &target).latency(TIMEOUT).unwrap();
        server.join().unwrap();
        assert_eq!(result["status"], "ok");
        assert!(result["delayMs"].as_u64().unwrap() > 0);
        if ok {
            assert_eq!(result["measurement"], "warm");
            assert_eq!(result["connectionReused"], true);
        } else {
            assert_eq!(result["measurement"], "cold");
            assert_eq!(result["warmUnavailable"], true);
            assert_eq!(result["delayMs"], result["coldDelayMs"]);
        }
    }
}

#[test]
fn untrusted_tls_never_reports_success() {
    let listener = listen();
    let cancel = AtomicBool::new(false);
    let probe = Probe::new(listener.local_addr().unwrap().port(), 1, &cancel).unwrap();
    let (mut target, tls) = fixture();
    target.tls = TlsConnector::new().unwrap();
    let server = thread::spawn(move || {
        let mut stream = peer(&listener, &tls);
        assert!(!matches!(stream.read(&mut [0]), Ok(1)));
    });
    let result = Tunnel::new(&probe, 0, &target).latency(TIMEOUT);
    server.join().unwrap();
    assert_eq!(result, Err(Failure::TargetTls));
}

#[test]
fn upload_writes_are_live_progress_but_need_a_valid_ack() {
    let listener = listen();
    let cancel = AtomicBool::new(false);
    let probe = Probe::new(listener.local_addr().unwrap().port(), 1, &cancel).unwrap();
    let (target, tls) = fixture();
    let server = thread::spawn(move || {
        let mut stream = peer(&listener, &tls);
        for status in [200, 403] {
            let head = headers(&mut stream);
            assert!(head.starts_with("POST /__up HTTP/1.1"));
            assert!(head.contains("Content-Length: 131072\r\n"));
            stream.read_exact(&mut vec![0; 131072]).unwrap();
            write!(
                stream.get_mut(),
                "HTTP/1.1 {status} Reply\r\nContent-Length: 0\r\n\r\n"
            )
            .unwrap();
            stream.get_mut().flush().unwrap();
        }
    });
    let mut session = Tunnel::new(&probe, 0, &target);
    let mut progress = Vec::new();
    session
        .transfer(Direction::Upload, 131072, TIMEOUT, |n| progress.push(n))
        .unwrap();
    assert_eq!(progress, [65536, 65536]);
    assert_eq!(
        session.transfer(Direction::Upload, 131072, TIMEOUT, |_| {}),
        Err(Failure::Http)
    );
    server.join().unwrap();
}

#[test]
fn warmed_parallel_download_counts_only_completed_samples_and_caps_total() {
    let listener = listen();
    let cancel = AtomicBool::new(false);
    let probe = Probe::new(listener.local_addr().unwrap().port(), 1, &cancel).unwrap();
    let (target, tls) = fixture();
    let server = thread::spawn(move || {
        thread::scope(|scope| {
            for _ in 0..4 {
                let mut stream = peer(&listener, &tls);
                scope.spawn(move || {
                    for sample in 0..2 {
                        let line = headers(&mut stream);
                        if line.is_empty() {
                            break;
                        }
                        let size = line
                            .strip_prefix("GET /__down?bytes=")
                            .unwrap()
                            .split(' ')
                            .next()
                            .unwrap()
                            .parse::<usize>()
                            .unwrap();
                        if sample == 0 {
                            assert_eq!(size, 131072);
                        } else {
                            thread::sleep(Duration::from_millis(300));
                        }
                        let out = stream.get_mut();
                        write!(out, "HTTP/1.1 200 OK\r\nContent-Length: {size}\r\n\r\n").unwrap();
                        out.write_all(&vec![42; size]).unwrap();
                        out.flush().unwrap();
                    }
                });
            }
        })
    });
    let mut updates = Vec::new();
    let result = speed::sustained(
        &probe,
        &target,
        Direction::Download,
        TIMEOUT,
        131072,
        &mut |value| updates.push(value),
    )
    .unwrap();
    server.join().unwrap();
    assert_eq!(result["status"], "ok");
    assert_eq!(result["connections"], 4);
    assert_eq!(result["bytes"], 131072);
    assert_eq!(result["samples"], 1);
    assert_eq!(updates[0]["phase"], "warmup-download");
    assert_eq!(updates[1]["phase"], "download");
    assert_eq!(updates[2]["live"]["direction"], "download");
    assert_eq!(updates[2]["live"]["bytes"], 0);
}

#[test]
fn startup_errors_and_cancellation_preserve_per_node_state() {
    assert_eq!(concurrency(0), 0);
    assert_eq!(concurrency(42), 32);
    let nodes = [json!({"id":"a"}), json!({"id":"b"})];
    let cancel = AtomicBool::new(false);
    let mut events = Vec::new();
    let mut change = |id: &str, result: Value| events.push((id.to_owned(), result));
    test_latency(&nodes, &Value::Null, Path::new(""), &cancel, &mut change).unwrap();
    cancel.store(true, Ordering::Release);
    test_latency(&nodes, &Value::Null, Path::new(""), &cancel, &mut change).unwrap();
    assert_eq!(events.len(), 4);
    for (pair, node) in events.chunks(2).zip(&nodes) {
        assert_eq!(&pair[0].0, node["id"].as_str().unwrap());
        assert_eq!(pair[0].1["status"], "testing");
        assert_eq!(pair[1].1["code"], "core_config");
        assert!(pair[1].1["checkedAt"].is_number());
    }
}

fn local_config() -> Value {
    json!({"dns":{"servers":[{"type":"udp","tag":"bootstrap","server":"127.0.0.1","server_port":9}]}})
}

#[test]
fn authenticated_per_node_routes_reject_every_other_request() {
    let cancel = AtomicBool::new(false);
    let probe = Probe::new(49152, 2, &cancel).unwrap();
    let nodes = [
        json!({"outbound":{"type":"http","tag":"old"}}),
        json!({"outbound":{"type":"http"}}),
    ];
    let config = probe.config(&nodes, &local_config()).unwrap();
    assert_eq!(config["inbounds"][0]["listen"], "127.0.0.1");
    assert!(config.get("experimental").is_none());
    assert_eq!(nodes[0]["outbound"]["tag"], "old");
    for i in 0..2 {
        let route = &config["route"]["rules"][i];
        assert!(route["auth_user"][0] == config["inbounds"][0]["users"][i]["username"]);
        assert_eq!(route["outbound"], config["outbounds"][i]["tag"]);
    }
    assert!(probe.authorization(0).as_str() != probe.authorization(1).as_str());
    assert_eq!(config["route"]["rules"][2]["action"], "reject");
}

#[cfg(windows)]
#[test]
fn isolate_process_cancel_stalled_probe_and_release_port() {
    let core = Path::new(env!("CARGO_MANIFEST_DIR"))
        .join(file!())
        .parent()
        .unwrap()
        .join("../../../resources/core/sing-box.exe");
    if !core.is_file() {
        return;
    } // Source-only checkouts may omit the optional binary.
    let upstream = listen();
    let nodes = [
        json!({"outbound":{"type":"http","server":"127.0.0.1","server_port":upstream.local_addr().unwrap().port()}}),
    ];
    let cancel = AtomicBool::new(false);
    let mut address = None;
    let mut seen = Vec::new();
    let (mut target, _) = fixture();
    target.host = "127.0.0.1";
    let (signal, receiver) = mpsc::channel();
    let mut cancelled = None;
    thread::scope(|scope| {
        scope.spawn(|| {
            let mut stream = BufReader::new(accept(&upstream));
            let request = headers(&mut stream);
            assert!(request.starts_with("CONNECT 127.0.0.1:443 "));
            signal.send(Instant::now()).unwrap();
            cancel.store(true, Ordering::Release);
            // Do not reply. The monitor must close this tunnel on cancellation.
            let _ = stream.read(&mut [0]);
        });
        with_core(&nodes, &local_config(), &core, &cancel, |probe| {
            address = Some(probe.address);
            batch(1, probe, &target, &mut |_, state| seen.push(state));
        })
        .unwrap();
        cancelled = Some(receiver.recv_timeout(TIMEOUT).unwrap().elapsed());
    });
    assert!(cancelled.unwrap() < Duration::from_secs(2));
    assert_eq!(seen, vec![None]);
    assert!(TcpListener::bind(address.unwrap()).is_ok());
}
