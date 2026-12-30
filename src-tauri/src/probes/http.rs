//! A tunnel owns exactly one HTTP/1.1 connection. This lets the latency test
//! report actual socket reuse and upload progress count transport writes.
//! Only the local proxy sees Proxy-Authorization. TLS is end-to-end.
use super::{Failure, Probe};
use native_tls::{TlsConnector, TlsStream};
use rand::RngCore;
use serde_json::{json, Value};
use std::{
    io::{self, BufRead, BufReader, Read, Write},
    net::{SocketAddr, TcpStream},
    time::{Duration, Instant},
};
use zeroize::Zeroizing;

pub(super) struct Endpoint {
    pub(super) host: &'static str,
    pub(super) port: u16,
    pub(super) tls: TlsConnector,
}
impl Endpoint {
    fn new(host: &'static str) -> Result<Self, String> {
        let tls = TlsConnector::new().map_err(|_| "无法初始化测速安全连接".to_owned())?;
        Ok(Self {
            host,
            port: 443,
            tls,
        })
    }
    pub(super) fn latency() -> Result<Self, String> {
        Self::new("www.gstatic.com")
    }
    pub(super) fn throughput() -> Result<Self, String> {
        Self::new("speed.cloudflare.com")
    }
}

#[derive(Clone, Copy, PartialEq)]
pub(super) enum Direction {
    Download,
    Upload,
}
impl Direction {
    pub(super) fn key(self) -> &'static str {
        match self {
            Self::Download => "download",
            Self::Upload => "upload",
        }
    }
    pub(super) fn max_size(self) -> usize {
        match self {
            Self::Download => 16 << 20,
            Self::Upload => 4 << 20,
        }
    }
}

// A single budget includes CONNECT, TLS and the whole response, even when the
// peer keeps one individual read alive by dribbling data.
struct Socket {
    tcp: TcpStream,
    deadline: Instant,
}
impl Socket {
    fn left(&self) -> io::Result<Duration> {
        self.deadline
            .checked_duration_since(Instant::now())
            .filter(|d| !d.is_zero())
            .ok_or_else(|| io::ErrorKind::TimedOut.into())
    }
}
impl Read for Socket {
    fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
        self.tcp.set_read_timeout(Some(self.left()?))?;
        self.tcp.read(buf)
    }
}
impl Write for Socket {
    fn write(&mut self, buf: &[u8]) -> io::Result<usize> {
        self.tcp.set_write_timeout(Some(self.left()?))?;
        self.tcp.write(buf)
    }
    fn flush(&mut self) -> io::Result<()> {
        self.tcp.flush()
    }
}

type Stream = BufReader<TlsStream<Socket>>;
pub(super) struct Tunnel<'a> {
    address: SocketAddr,
    auth: Zeroizing<String>,
    target: &'a Endpoint,
    connection: Option<Stream>,
}
impl<'a> Tunnel<'a> {
    pub(super) fn new(probe: &Probe, index: usize, target: &'a Endpoint) -> Self {
        Self {
            address: probe.address,
            auth: probe.authorization(index),
            target,
            connection: None,
        }
    }
    fn open(&mut self, deadline: Instant) -> Result<Stream, Failure> {
        if let Some(mut stream) = self.connection.take() {
            stream.get_mut().get_mut().deadline = deadline;
            return Ok(stream);
        }
        let remaining = deadline
            .checked_duration_since(Instant::now())
            .ok_or(Failure::Timeout)?;
        let tcp = TcpStream::connect_timeout(&self.address, remaining)?;
        tcp.set_nodelay(true)?;
        let mut socket = Socket { tcp, deadline };
        let target = format!("{}:{}", self.target.host, self.target.port);
        let request = Zeroizing::new(format!(
            "CONNECT {target} HTTP/1.1\r\nHost: {target}\r\nProxy-Authorization: Basic {}\r\n\r\n",
            self.auth.as_str()
        ));
        socket.write_all(request.as_bytes())?;
        let mut buffered = BufReader::new(socket);
        match response(&mut buffered)?.code {
            200 if buffered.buffer().is_empty() => {}
            407 => return Err(Failure::Auth),
            _ => return Err(Failure::Connection),
        }
        let secure = self
            .target
            .tls
            .connect(self.target.host, buffered.into_inner())
            .map_err(|err| {
                if Instant::now() >= deadline {
                    return Failure::Timeout;
                }
                // Native TLS reports platform-specific errors. Only certificate
                // failures should override the node's own diagnostic.
                let native_tls::HandshakeError::Failure(err) = err else {
                    return Failure::Timeout;
                };
                let error = err.to_string().to_ascii_lowercase();
                if [
                    "cert",
                    "trust",
                    "issuer",
                    "证书",
                    "信任",
                    "0x800b01",
                    "0x80090322",
                    "0x80090325",
                    "0x80090328",
                ]
                .iter()
                .any(|s| error.contains(s))
                {
                    Failure::TargetTls
                } else {
                    Failure::Reset
                }
            })?;
        Ok(BufReader::with_capacity(32 * 1024, secure))
    }
    fn head(&mut self, deadline: Instant) -> Result<u64, Failure> {
        let start = Instant::now();
        let mut stream = self.open(deadline)?;
        let socket = stream.get_mut();
        let request=format!("HEAD /generate_204 HTTP/1.1\r\nHost: {}\r\nUser-Agent: SuperVPN/0.4\r\nConnection: keep-alive\r\n\r\n",self.target.host);
        socket.write_all(request.as_bytes())?;
        socket.flush()?;
        let headers = response(&mut stream)?;
        if !matches!(headers.code, 200 | 204) {
            return Err(Failure::Http);
        }
        if !headers.close && stream.buffer().is_empty() {
            self.connection = Some(stream);
        }
        if Instant::now() > deadline {
            return Err(Failure::Timeout);
        }
        Ok((start.elapsed().as_secs_f64() * 1000.).round().max(1.) as u64)
    }
    pub(super) fn latency(&mut self, timeout: Duration) -> Result<Value, Failure> {
        let deadline = Instant::now() + timeout;
        let cold = self.head(deadline)?;
        let reused = self.connection.is_some();
        Ok(match self.head(deadline) {
            Ok(warm) => {
                json!({"status":"ok","delayMs":warm,"coldDelayMs":cold,"measurement":"warm","connectionReused":reused})
            }
            Err(_) => {
                json!({"status":"ok","delayMs":cold,"coldDelayMs":cold,"measurement":"cold","warmUnavailable":true})
            }
        })
    }

    pub(super) fn transfer(
        &mut self,
        direction: Direction,
        size: usize,
        timeout: Duration,
        mut add: impl FnMut(usize),
    ) -> Result<Duration, Failure> {
        if size == 0 || size > direction.max_size() {
            return Err(Failure::Http);
        }
        let start = Instant::now();
        let deadline = start + timeout;
        let mut stream = self.open(deadline)?;
        let socket = stream.get_mut();
        let downloading = direction == Direction::Download;
        let line = if downloading {
            format!("GET /__down?bytes={size}")
        } else {
            "POST /__up".to_owned()
        };
        let mut request=format!("{line} HTTP/1.1\r\nHost: {}\r\nUser-Agent: SuperVPN-SpeedTest\r\nAccept-Encoding: identity\r\nCache-Control: no-cache\r\nConnection: keep-alive\r\n",self.target.host);
        if !downloading {
            request.push_str(&format!(
                "Content-Length: {size}\r\nContent-Type: application/octet-stream\r\n"
            ));
        }
        request.push_str("\r\n");
        socket.write_all(request.as_bytes())?;
        let mut buf = vec![0u8; 65536];
        if !downloading {
            let mut left = size;
            let mut rng = rand::thread_rng();
            while left > 0 {
                let len = left.min(buf.len());
                rng.try_fill_bytes(&mut buf[..len])
                    .map_err(|_| Failure::Connection)?;
                socket.write_all(&buf[..len])?;
                socket.flush()?;
                // This is live progress only. A complete, valid 200 response
                // is still required before this sample contributes to totals.
                add(len);
                left -= len;
            }
        }
        socket.flush()?;
        let headers = response(&mut stream)?;
        if headers.code != 200 || !headers.identity {
            return Err(Failure::Http);
        }
        let limit = if downloading { size } else { 65536 };
        let received = body(&mut stream, &headers, limit, &mut buf, |n| {
            if downloading {
                add(n)
            }
        })?;
        if downloading && received != size {
            return Err(Failure::Reset);
        }
        if Instant::now() > deadline {
            return Err(Failure::Timeout);
        }
        if !headers.close
            && (headers.chunked || headers.length.is_some())
            && stream.buffer().is_empty()
        {
            self.connection = Some(stream);
        }
        Ok(start.elapsed().max(Duration::from_nanos(1)))
    }
}

struct Response {
    code: u16,
    close: bool,
    identity: bool,
    chunked: bool,
    length: Option<usize>,
}

fn read_line(reader: &mut impl BufRead, buf: &mut Vec<u8>) -> Result<usize, Failure> {
    let n = reader
        .take(32_768u64.saturating_sub(buf.len() as u64))
        .read_until(b'\n', buf)?;
    if n == 0 {
        return Err(Failure::Reset);
    }
    if n < 2 || !buf.ends_with(b"\r\n") {
        return Err(Failure::Http);
    }
    Ok(n)
}

fn response(reader: &mut impl BufRead) -> Result<Response, Failure> {
    let mut buf = Vec::with_capacity(1024);
    while read_line(reader, &mut buf)? > 2 {}
    let mut slots = [httparse::EMPTY_HEADER; 96];
    let mut parsed = httparse::Response::new(&mut slots);
    if !parsed.parse(&buf).map_err(|_| Failure::Http)?.is_complete() {
        return Err(Failure::Http);
    }
    let mut headers = Response {
        code: parsed.code.ok_or(Failure::Http)?,
        close: parsed.version != Some(1),
        identity: true,
        chunked: false,
        length: None,
    };
    for h in parsed.headers.iter() {
        let value = h.value;
        if h.name.eq_ignore_ascii_case("Content-Length") {
            if headers.length.is_some() || !value.iter().all(u8::is_ascii_digit) {
                return Err(Failure::Http);
            }
            headers.length = Some(
                std::str::from_utf8(value)
                    .ok()
                    .and_then(|n| n.parse().ok())
                    .ok_or(Failure::Http)?,
            );
        } else if h.name.eq_ignore_ascii_case("Transfer-Encoding") {
            if headers.chunked || !value.eq_ignore_ascii_case(b"chunked") {
                return Err(Failure::Http);
            }
            headers.chunked = true;
        } else if h.name.eq_ignore_ascii_case("Content-Encoding") {
            headers.identity &= value.eq_ignore_ascii_case(b"identity");
        } else if h.name.eq_ignore_ascii_case("Connection") {
            headers.close |= value
                .split(|b| *b == b',')
                .any(|v| v.trim_ascii().eq_ignore_ascii_case(b"close"));
        }
    }
    if headers.chunked && headers.length.is_some() {
        return Err(Failure::Http);
    }
    Ok(headers)
}

// Consume exactly the declared body (including chunk trailers). Neither encoded
// bytes nor overlong/truncated bodies qualify as throughput measurements.
fn body(
    reader: &mut impl BufRead,
    headers: &Response,
    limit: usize,
    buf: &mut [u8],
    mut add: impl FnMut(usize),
) -> Result<usize, Failure> {
    let mut total = 0;
    let mut line = Vec::new();
    loop {
        let length = if headers.chunked {
            line.clear();
            read_line(reader, &mut line)?;
            match httparse::parse_chunk_size(&line).map_err(|_| Failure::Http)? {
                httparse::Status::Complete((_, 0)) => {
                    line.clear();
                    while read_line(reader, &mut line)? > 2 {}
                    return Ok(total);
                }
                httparse::Status::Complete((_, n)) => {
                    Some(usize::try_from(n).map_err(|_| Failure::Http)?)
                }
                _ => return Err(Failure::Http),
            }
        } else {
            headers.length
        };
        if length.is_some_and(|n| n > limit - total) {
            return Err(Failure::Http);
        }
        let end = length.map(|n| total + n);
        while Some(total) != end {
            let max = buf.len().min(end.unwrap_or(limit + 1) - total);
            let n = reader.read(&mut buf[..max])?;
            if n == 0 {
                return if end.is_none() {
                    Ok(total)
                } else {
                    Err(Failure::Reset)
                };
            }
            total += n;
            if total > limit {
                return Err(Failure::Http);
            }
            add(n);
        }
        if !headers.chunked {
            return Ok(total);
        }
        let mut crlf = [0; 2];
        reader.read_exact(&mut crlf)?;
        if crlf != *b"\r\n" {
            return Err(Failure::Http);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn size(input: &[u8], limit: usize) -> Result<usize, Failure> {
        let mut reader = BufReader::new(input);
        let headers = response(&mut reader)?;
        body(&mut reader, &headers, limit, &mut [0u8; 4], |_| {})
    }
    #[test]
    fn enforce_transfer_framing_and_size() {
        let chunked=b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n4\r\ndefg\r\n0\r\nTest: yes\r\n\r\n";
        assert_eq!(size(chunked, 7), Ok(7));
        assert_eq!(size(chunked, 6), Err(Failure::Http));
        assert_eq!(
            size(b"HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nabc", 5),
            Err(Failure::Reset)
        );
        assert_eq!(
            size(
                b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nContent-Length: 4\r\n\r\ntest",
                4
            ),
            Err(Failure::Http)
        );
        assert_eq!(size(b"HTTP/1.1 200 OK\r\n\r\n12345", 4), Err(Failure::Http));
        assert_eq!(size(b"HTTP/1.1 200 OK\r\n\r\n1234", 4), Ok(4));
    }
}
