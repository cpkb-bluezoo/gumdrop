//! Closed-loop HTTP/3 load client, the counterpart of RawLoadClient and
//! H2LoadClient: `--concurrency` requests in flight over `--connections`
//! connections, a new one opened as each response ends. Each connection has its
//! own UDP socket. The certificate is not verified. Prints the same CSV line
//! as the other load clients:
//! CSV,label,concurrency,requests,errors,seconds,rps,mbps,p50,p90,p99,p999

use std::collections::HashMap;
use std::net::ToSocketAddrs;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use bytes::{Buf, Bytes};
use quinn::crypto::rustls::QuicClientConfig;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{DigitallySignedStruct, SignatureScheme};

type Sender = h3::client::SendRequest<h3_quinn::OpenStreams, Bytes>;
type Error = Box<dyn std::error::Error + Send + Sync>;

#[derive(Default)]
struct Totals {
    counting: AtomicBool,
    stopped: AtomicBool,
    ok: AtomicU64,
    errors: AtomicU64,
    bytes: AtomicU64,
    /// Latencies of successful requests, in microseconds.
    latencies: Mutex<Vec<u32>>,
}

#[derive(Debug)]
struct AnyCertificate(Arc<rustls::crypto::CryptoProvider>);

impl ServerCertVerifier for AnyCertificate {
    fn verify_server_cert(
        &self,
        _: &CertificateDer<'_>,
        _: &[CertificateDer<'_>],
        _: &ServerName<'_>,
        _: &[u8],
        _: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn verify_tls13_signature(
        &self,
        _: &[u8],
        _: &CertificateDer<'_>,
        _: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.signature_verification_algorithms.supported_schemes()
    }
}

fn client_config() -> Result<quinn::ClientConfig, Error> {
    let provider = Arc::new(rustls::crypto::aws_lc_rs::default_provider());
    let mut tls = rustls::ClientConfig::builder_with_provider(provider.clone())
        .with_protocol_versions(&[&rustls::version::TLS13])?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(AnyCertificate(provider)))
        .with_no_client_auth();
    tls.alpn_protocols = vec![b"h3".to_vec()];
    Ok(quinn::ClientConfig::new(Arc::new(QuicClientConfig::try_from(tls)?)))
}

async fn exchange(sender: &mut Sender, uri: &http::Uri) -> Result<(u16, usize), Error> {
    let request = http::Request::get(uri.clone()).body(())?;
    let mut stream = sender.send_request(request).await?;
    stream.finish().await?;
    let status = stream.recv_response().await?.status().as_u16();
    let mut length = 0;
    while let Some(data) = stream.recv_data().await? {
        length += data.remaining();
    }
    Ok((status, length))
}

/// One request after another on a connection, until told to stop.
async fn requests(mut sender: Sender, uri: http::Uri, totals: Arc<Totals>) {
    let mut latencies = Vec::new();
    while !totals.stopped.load(Ordering::Relaxed) {
        let start = Instant::now();
        let result = exchange(&mut sender, &uri).await;
        let counting = totals.counting.load(Ordering::Relaxed) && !totals.stopped.load(Ordering::Relaxed);
        match result {
            Ok((200, length)) => {
                if counting {
                    totals.ok.fetch_add(1, Ordering::Relaxed);
                    totals.bytes.fetch_add(length as u64, Ordering::Relaxed);
                    latencies.push(start.elapsed().as_micros() as u32);
                }
            }
            Ok(_) => {
                if counting {
                    totals.errors.fetch_add(1, Ordering::Relaxed);
                }
            }
            Err(e) => {
                // counted even in the warmup: it leaves fewer requests in flight
                if !totals.stopped.load(Ordering::Relaxed) {
                    eprintln!("request failed: {e}");
                    totals.errors.fetch_add(1, Ordering::Relaxed);
                }
                break;
            }
        }
    }
    totals.latencies.lock().unwrap().extend(latencies);
}

async fn connect(uri: &http::Uri) -> Result<(quinn::Endpoint, Sender), Error> {
    let host = uri.host().ok_or("no host")?;
    let port = uri.port_u16().ok_or("no port")?;
    let address = (host, port)
        .to_socket_addrs()?
        .find(|a| a.is_ipv4())
        .ok_or("no IPv4 address")?;
    let mut endpoint = quinn::Endpoint::client("0.0.0.0:0".parse()?)?;
    endpoint.set_default_client_config(client_config()?);
    let connection = endpoint.connect(address, host)?.await?;
    let (mut driver, sender) = h3::client::new(h3_quinn::Connection::new(connection)).await?;
    tokio::spawn(async move {
        let _ = futures_util::future::poll_fn(|cx| driver.poll_close(cx)).await;
    });
    Ok((endpoint, sender))
}

#[tokio::main]
async fn main() -> Result<(), Error> {
    let options: HashMap<String, String> = std::env::args()
        .skip(1)
        .filter_map(|a| {
            a.strip_prefix("--")
                .and_then(|a| a.split_once('='))
                .map(|(k, v)| (k.to_string(), v.to_string()))
        })
        .collect();
    let number = |name: &str, default: u64| {
        options.get(name).and_then(|v| v.parse().ok()).unwrap_or(default)
    };
    let uri: http::Uri = options.get("url").ok_or("--url=https://host:port/ is required")?.parse()?;
    let concurrency = number("concurrency", 50);
    let connections = number("connections", 1);
    let warmup = number("warmup", 3);
    let duration = number("duration", 10);
    let label = options.get("label").cloned().unwrap_or_else(|| uri.to_string());

    let totals = Arc::new(Totals::default());
    let mut endpoints = Vec::new();
    let mut tasks = Vec::new();
    for i in 0..connections {
        let (endpoint, sender) = connect(&uri).await?;
        endpoints.push(endpoint);
        let streams = concurrency / connections + u64::from(i < concurrency % connections);
        for _ in 0..streams {
            tasks.push(tokio::spawn(requests(sender.clone(), uri.clone(), totals.clone())));
        }
    }

    tokio::time::sleep(Duration::from_secs(warmup)).await;
    totals.counting.store(true, Ordering::Relaxed);
    let start = Instant::now();
    tokio::time::sleep(Duration::from_secs(duration)).await;
    totals.stopped.store(true, Ordering::Relaxed);
    let seconds = start.elapsed().as_secs_f64();
    // a request still unanswered five seconds after the end is a failure
    let deadline = tokio::time::Instant::now() + Duration::from_secs(5);
    let mut stuck = 0;
    for task in tasks {
        if tokio::time::timeout_at(deadline, task).await.is_err() {
            stuck += 1;
        }
    }

    let ok = totals.ok.load(Ordering::Relaxed);
    let errors = totals.errors.load(Ordering::Relaxed) + stuck;
    let mut latencies = totals.latencies.lock().unwrap().clone();
    latencies.sort_unstable();
    let percentile = |p: f64| match latencies.len() {
        0 => 0.0,
        n => f64::from(latencies[((p / 100.0 * n as f64) as usize).min(n - 1)]) / 1000.0,
    };
    if stuck > 0 {
        eprintln!("{stuck} requests never finished");
    }
    let rps = ok as f64 / seconds;
    let mbps = totals.bytes.load(Ordering::Relaxed) as f64 / (1024.0 * 1024.0) / seconds;
    println!(
        "CSV,{label},{concurrency},{ok},{errors},{seconds:.4},{rps:.2},{mbps:.2},{:.3},{:.3},{:.3},{:.3}",
        percentile(50.0),
        percentile(90.0),
        percentile(99.0),
        percentile(99.9)
    );
    for endpoint in &endpoints {
        endpoint.close(0u32.into(), b"");
    }
    Ok(())
}
