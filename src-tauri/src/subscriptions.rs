use crate::domain;
use reqwest::{
    blocking::{Client, Response},
    redirect::Policy,
    Url,
};
use rustls::{
    client::{
        danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier},
        verify_server_name, WebPkiServerVerifier,
    },
    pki_types::{CertificateDer, ServerName, UnixTime},
    server::ParsedCertificate,
    CertificateError, ClientConfig, DigitallySignedStruct, Error, RootCertStore, SignatureScheme,
};
use serde_json::{json, Value};
use std::{
    error::Error as _,
    io::Read,
    sync::Arc,
    time::{Duration, Instant},
};

// A self-signed TLS server sometimes also sets the CA bit. WebPKI reports
// CaUsedAsEndEntity before its issuer check. Only accept the legacy exception
// when Windows independently confirms an otherwise valid self-signed server
// certificate whose sole chain error is the untrusted root. No store changes,
// AIA network access, certificate installation or global TLS policy changes.
#[cfg(windows)]
fn self_signed_authority(cert: &CertificateDer<'_>, now: UnixTime) -> bool {
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::{Foundation::FILETIME, Security::Cryptography::*};
    let Some(ticks) = now
        .as_secs()
        .checked_add(11_644_473_600)
        .and_then(|seconds| seconds.checked_mul(10_000_000))
    else {
        return false;
    };
    let time = FILETIME {
        dwLowDateTime: ticks as u32,
        dwHighDateTime: (ticks >> 32) as u32,
    };
    let mut server_auth = szOID_PKIX_KP_SERVER_AUTH.cast_mut();
    let params = CERT_CHAIN_PARA {
        cbSize: std::mem::size_of::<CERT_CHAIN_PARA>() as u32,
        RequestedUsage: CERT_USAGE_MATCH {
            dwType: USAGE_MATCH_TYPE_AND,
            Usage: CTL_USAGE {
                cUsageIdentifier: 1,
                rgpszUsageIdentifier: &mut server_auth,
            },
        },
        ..Default::default()
    };
    let flags = CERT_CHAIN_CACHE_ONLY_URL_RETRIEVAL
        | CERT_CHAIN_DISABLE_AIA
        | CERT_CHAIN_DISABLE_AUTH_ROOT_AUTO_UPDATE;
    let Ok(len) = u32::try_from(cert.len()) else {
        return false;
    };
    // SAFETY: input bytes, OID and verification parameters live for the entire
    // call. Both local contexts are checked before use and freed exactly once.
    unsafe {
        let leaf = CertCreateCertificateContext(X509_ASN_ENCODING, cert.as_ptr(), len);
        if leaf.is_null() {
            return false;
        }
        let mut chain = null_mut();
        let info = (*leaf).pCertInfo;
        let valid = !info.is_null()
            && CertVerifyTimeValidity(&time, info) == 0
            && CertCompareCertificateName(X509_ASN_ENCODING, &(*info).Issuer, &(*info).Subject)
                != 0
            && CryptVerifyCertificateSignatureEx(
                0,
                X509_ASN_ENCODING,
                CRYPT_VERIFY_CERT_SIGN_SUBJECT_CERT,
                leaf.cast(),
                CRYPT_VERIFY_CERT_SIGN_ISSUER_CERT,
                leaf.cast(),
                CRYPT_VERIFY_CERT_SIGN_DISABLE_MD2_MD4_FLAG,
                null_mut(),
            ) != 0
            && CertGetCertificateChain(
                null_mut(),
                leaf,
                &time,
                null_mut(),
                &params,
                flags,
                null(),
                &mut chain,
            ) != 0
            && !chain.is_null()
            && (*chain).TrustStatus.dwErrorStatus == CERT_TRUST_IS_UNTRUSTED_ROOT;
        if !chain.is_null() {
            CertFreeCertificateChain(chain);
        }
        CertFreeCertificateContext(leaf);
        valid
    }
}

// Only the subscription client supports the legacy unknown-authority exception.
// WebPKI checks leaf validity and usage before looking for a trusted issuer.
// Require SAN hostname/IP matching and TLS handshake signatures in either case.
#[derive(Debug)]
struct SubscriptionVerifier(Arc<WebPkiServerVerifier>);
impl ServerCertVerifier for SubscriptionVerifier {
    fn verify_server_cert(
        &self,
        cert: &CertificateDer<'_>,
        chain: &[CertificateDer<'_>],
        name: &ServerName<'_>,
        ocsp: &[u8],
        now: UnixTime,
    ) -> Result<ServerCertVerified, Error> {
        match self.0.verify_server_cert(cert, chain, name, ocsp, now) {
            Err(Error::InvalidCertificate(CertificateError::UnknownIssuer)) => {
                verify_server_name(&ParsedCertificate::try_from(cert)?, name)?;
                Ok(ServerCertVerified::assertion())
            }
            #[cfg(windows)]
            Err(Error::InvalidCertificate(CertificateError::Other(other)))
                if chain.is_empty()
                    && matches!(
                        other.0.downcast_ref::<webpki::Error>(),
                        Some(webpki::Error::CaUsedAsEndEntity)
                    )
                    && self_signed_authority(cert, now) =>
            {
                verify_server_name(&ParsedCertificate::try_from(cert)?, name)?;
                Ok(ServerCertVerified::assertion())
            }
            other => other,
        }
    }
    fn verify_tls12_signature(
        &self,
        msg: &[u8],
        cert: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        self.0.verify_tls12_signature(msg, cert, sig)
    }
    fn verify_tls13_signature(
        &self,
        msg: &[u8],
        cert: &CertificateDer<'_>,
        sig: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, Error> {
        self.0.verify_tls13_signature(msg, cert, sig)
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.0.supported_verify_schemes()
    }
}
fn verifier() -> Result<(Arc<rustls::crypto::CryptoProvider>, SubscriptionVerifier), String> {
    #[allow(deprecated)] // Use the project's explicitly selected provider.
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let roots = RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let verifier = WebPkiServerVerifier::builder_with_provider(Arc::new(roots), provider.clone())
        .build()
        .map_err(|_| "无法加载订阅证书")?;
    Ok((provider, SubscriptionVerifier(verifier)))
}
fn tls() -> Result<ClientConfig, String> {
    let (provider, verifier) = verifier()?;
    Ok(ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|_| "无法配置安全协议")?
        .dangerous()
        .with_custom_certificate_verifier(Arc::new(verifier))
        .with_no_client_auth())
}
fn safe(url: &Url) -> bool {
    url.scheme() == "https"
        && url.has_host()
        && url.username().is_empty()
        && url.password().is_none()
}
fn header(r: &Response) -> Option<String> {
    let mut values = r.headers().get_all("subscription-userinfo").iter();
    let value = values.next()?.to_str().ok()?;
    (values.next().is_none() && value.len() <= 4096).then(|| value.to_owned())
}
const TIMEOUT: &str = "订阅获取超时，请稍后重试";
fn request_error(error: reqwest::Error) -> &'static str {
    if error.is_timeout() {
        return TIMEOUT;
    }
    // Classify the inner protocol error locally. The outer message frequently
    // embeds the entire URL and must never reach state, logs or the renderer.
    let mut source = error.source();
    while let Some(cause) = source {
        let detail = cause.to_string().to_ascii_lowercase();
        if cause.is::<rustls::Error>() || detail.contains("certificate") || detail.contains("tls") {
            return "订阅 HTTPS 证书无效，请检查有效期及域名或 IP 是否匹配";
        }
        if detail.contains("dns error") || detail.contains("failed to lookup address") {
            return "订阅域名解析失败，请检查 DNS";
        }
        if detail.contains("proxy")
            || detail.contains("tunnel")
            || cause
                .downcast_ref::<std::io::Error>()
                .is_some_and(|e| e.kind() == std::io::ErrorKind::ConnectionRefused)
        {
            return "订阅网络或代理连接失败，请检查当前代理";
        }
        source = cause.source();
    }
    "订阅获取失败，请检查网络或订阅有效期"
}
fn read(client: &Client, initial: &Url, ua: &str, deadline: Instant) -> Result<Response, String> {
    let mut url = initial.clone();
    for _ in 0..5 {
        if !safe(&url) {
            return Err("订阅必须使用 HTTPS，且不能包含 URL 用户名密码".into());
        }
        let remaining = deadline
            .checked_duration_since(Instant::now())
            .ok_or(TIMEOUT)?;
        let res = client
            .get(url.clone())
            .header("User-Agent", ua)
            .header("Accept", "text/plain, */*")
            .timeout(remaining)
            .send()
            .map_err(request_error)?;
        if !matches!(res.status().as_u16(), 301 | 302 | 303 | 307 | 308) {
            if !res.status().is_success() {
                return Err(format!("订阅服务器返回 HTTP {}", res.status().as_u16()));
            }
            return Ok(res);
        }
        let location = res
            .headers()
            .get("location")
            .and_then(|v| v.to_str().ok())
            .filter(|s| !s.trim().is_empty())
            .ok_or("订阅重定向无效")?;
        url = url.join(location).map_err(|_| "订阅重定向无效")?;
        if !safe(&url) {
            return Err("拒绝不安全的订阅重定向".into());
        }
    }
    Err("订阅重定向过多".into())
}
pub fn fetch(source: &str, port: Option<u16>) -> Result<Value, String> {
    let url = Url::parse(source).map_err(|_| "订阅地址无效")?;
    if !safe(&url) {
        return Err("订阅必须使用 HTTPS，且不能包含 URL 用户名密码".into());
    }
    let deadline = Instant::now() + Duration::from_secs(25);
    let mut builder = client_builder()?;
    if let Some(p) = port {
        builder = builder.proxy(
            reqwest::Proxy::all(format!("http://127.0.0.1:{p}")).map_err(|_| "订阅代理配置错误")?,
        );
    }
    let client = builder.build().map_err(|_| "订阅网络初始化失败")?;
    download(&client, &url, deadline)
}
fn client_builder() -> Result<reqwest::blocking::ClientBuilder, String> {
    Ok(Client::builder()
        .use_preconfigured_tls(tls()?)
        .https_only(true)
        .redirect(Policy::none())
        .referer(false))
}
fn download(client: &Client, url: &Url, deadline: Instant) -> Result<Value, String> {
    let res = read(
        client,
        url,
        concat!("SuperVPN/", env!("CARGO_PKG_VERSION")),
        deadline,
    )?;
    let first = header(&res);
    let mut buf = Vec::new();
    res.take(2097153).read_to_end(&mut buf).map_err(|e| {
        if e.kind() == std::io::ErrorKind::TimedOut || Instant::now() >= deadline {
            TIMEOUT
        } else {
            "订阅读取未完成"
        }
    })?;
    if buf.len() > 2097152 {
        return Err("订阅内容超过 2 MB".into());
    }
    let extra = if domain::run("usage", &Value::Null, &json!(first))?.is_null() {
        read(client, url, "ClashMetaForAndroid/2.11.5", deadline)
            .ok()
            .and_then(|r| header(&r))
    } else {
        None
    };
    domain::run(
        "parse",
        &Value::Null,
        &json!({"body":String::from_utf8_lossy(&buf),"header":first,"extra":extra}),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use rustls::pki_types::pem::PemObject;

    fn fixture(name: &str) -> String {
        let source = include_str!("../../tests/fixtures/localhost-tls.js");
        let line = source
            .lines()
            .find(|s| s.starts_with(&format!("export const {name} = ")))
            .unwrap();
        serde_json::from_str(line.split_once(" = ").unwrap().1.trim_end_matches(';')).unwrap()
    }

    #[cfg(windows)]
    #[test]
    fn subscription_only_unknown_authority_checks_name_time_and_signature() {
        let (_, verification) = verifier().unwrap();
        let cert = CertificateDer::from_pem_slice(fixture("cert").as_bytes()).unwrap();
        let valid = 1_893_456_000;
        let check = |leaf: &CertificateDer, host: &str, seconds: u64| {
            let name = ServerName::try_from(host).unwrap();
            let time = UnixTime::since_unix_epoch(Duration::from_secs(seconds));
            verification.verify_server_cert(leaf, &[], &name, &[], time)
        };
        check(&cert, "localhost", valid).unwrap();
        check(&cert, "LOCALHOST.", valid).unwrap();
        assert!(check(&cert, "127.0.0.1", valid).is_err());
        assert!(check(&cert, "other.invalid", valid).is_err());
        assert!(check(&cert, "localhost", 1_577_836_799).is_err());
        assert!(check(&cert, "localhost", 2_208_988_801).is_err());
        let mut altered = cert.to_vec();
        *altered.last_mut().unwrap() ^= 1;
        assert!(check(&CertificateDer::from(altered), "localhost", valid).is_err());
        assert!(check(&CertificateDer::from(vec![0]), "localhost", valid).is_err());
    }

    #[cfg(windows)]
    fn loopback(script: &[(u16, &str, &str)]) -> (Result<Value, String>, Vec<String>) {
        use rustls::{pki_types::PrivateKeyDer, ServerConfig, ServerConnection, StreamOwned};
        use std::{
            io::{BufRead, BufReader, Write},
            net::TcpListener,
            thread,
        };
        let (provider, _) = verifier().unwrap();
        let server = ServerConfig::builder_with_provider(provider)
            .with_safe_default_protocol_versions()
            .unwrap()
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from_pem_slice(fixture("cert").as_bytes()).unwrap()],
                PrivateKeyDer::from_pem_slice(fixture("key").as_bytes()).unwrap(),
            )
            .unwrap();
        let server = Arc::new(server);
        let listener = TcpListener::bind(("127.0.0.1", 0)).unwrap();
        listener.set_nonblocking(true).unwrap();
        let address = listener.local_addr().unwrap();
        let timeout = Duration::from_secs(5);
        let url = Url::parse(&format!("https://localhost:{}/original", address.port())).unwrap();
        let client = client_builder()
            .unwrap()
            .no_proxy()
            .resolve("localhost", address)
            .build()
            .unwrap();
        thread::scope(|scope| {
            let deadline = Instant::now() + timeout;
            let handle=scope.spawn(move|| {
                let mut requests=Vec::new();
                for (status,headers,body) in script {
                    let tcp=loop {
                        if let Ok((tcp,_))=listener.accept(){break tcp;}
                        if Instant::now()>deadline {return requests;}
                        thread::sleep(Duration::from_millis(2));
                    };
                    tcp.set_nonblocking(false).unwrap();
                    tcp.set_read_timeout(Some(timeout)).unwrap();
                    tcp.set_write_timeout(Some(timeout)).unwrap();
                    let tls=StreamOwned::new(ServerConnection::new(server.clone()).unwrap(),tcp);
                    let mut request=String::new();
                    let mut stream=BufReader::new(tls);
                    while !request.ends_with("\r\n\r\n") {
                        if !matches!(stream.read_line(&mut request),Ok(n) if n>0){return requests;}
                    }
                    requests.push(request.to_ascii_lowercase());
                    let out=stream.get_mut();
                    let _=write!(out,"HTTP/1.1 {status} Reply\r\nConnection: close\r\n{headers}Content-Length: {}\r\n\r\n{body}",body.len());
                    let _=out.flush();
                }
                requests
            });
            let result = download(&client, &url, deadline);
            (result, handle.join().unwrap())
        })
    }

    #[cfg(windows)]
    #[test]
    fn quota_fallback_ignores_metadata_body_and_redirects_stay_https() {
        let node = "https://example.invalid:443#original";
        let usage = "Subscription-Userinfo: upload=1; download=2; total=10\r\n";
        let (result, requests) = loopback(&[
            (302, "Location: /moved\r\nSet-Cookie: ignored=1\r\n", ""),
            (200, "", node),
            (200, usage, "https://replacement.invalid:443#replacement"),
        ]);
        let result = result.unwrap();
        assert_eq!(result["parsed"]["nodes"][0]["host"], "example.invalid");
        assert_eq!(result["usage"], json!({"upload":1,"download":2,"total":10}));
        assert_eq!(requests.len(), 3);
        assert!(requests[0].starts_with("get /original "));
        assert!(requests[1].starts_with("get /moved "));
        assert!(requests[2].starts_with("get /original "));
        assert!(requests[0].contains(concat!("user-agent: supervpn/", env!("CARGO_PKG_VERSION"))));
        assert!(requests[2].contains("user-agent: clashmetaforandroid/2.11.5"));
        assert!(requests
            .iter()
            .all(|r| r.contains("accept: text/plain, */*")
                && !r.contains("cookie:")
                && !r.contains("referer:")));
        let (result, requests) = loopback(&[(200, usage, node)]);
        assert_eq!(result.unwrap()["usage"]["total"], 10);
        assert_eq!(requests.len(), 1);
        let (result, _) = loopback(&[(200, "", node), (503, "", "")]);
        let result = result.unwrap();
        assert!(result["usage"].is_null());
        assert_eq!(result["parsed"]["nodes"][0]["host"], "example.invalid");
    }

    #[cfg(windows)]
    #[test]
    fn unsafe_or_excessive_redirects_and_oversized_responses_are_rejected() {
        for header in [
            "Location: http://127.0.0.1/\r\n",
            "Location: https://user:secret@127.0.0.1/\r\n",
        ] {
            let (result, _) = loopback(&[(307, header, "")]);
            assert_eq!(result.unwrap_err(), "拒绝不安全的订阅重定向");
        }
        let (result, _) = loopback(&[(308, "Location: /again\r\n", ""); 5]);
        assert_eq!(result.unwrap_err(), "订阅重定向过多");
        let (result, _) = loopback(&[(301, "Location: \r\n", "")]);
        assert_eq!(result.unwrap_err(), "订阅重定向无效");
        let (result, _) = loopback(&[(200, "", &"a".repeat(2_097_153))]);
        assert_eq!(result.unwrap_err(), "订阅内容超过 2 MB");
    }
    #[test]
    fn reject_unsafe_sources_before_network() {
        for s in [
            "http://example.invalid/",
            "https://user:pw@example.invalid/",
            "file:///c:/test",
        ] {
            let err = fetch(s, None).unwrap_err();
            assert!(!err.contains("pw") && !err.contains("invalid"));
        }
        assert!(tls().is_ok());
    }
}
