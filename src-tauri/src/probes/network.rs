//! One in-flight public-address request per route. Route changes supersede pending
//! callers; no shared HTTP pool or platform proxy configuration is touched.
use super::now_ms;
use serde_json::{json, Value};
use std::{
    net::{IpAddr, Ipv4Addr},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Condvar, Mutex,
    },
    time::Duration,
};

#[derive(PartialEq)]
struct Route {
    connected: bool,
    mode: String,
    port: u16,
    started_at: u64,
    outbound_mode: String,
}

type Answer = Result<Value, String>;

struct Job {
    route: Route,
    aborted: AtomicBool,
    answer: Mutex<Option<Answer>>,
    ready: Condvar,
}

impl Job {
    fn wait(&self) -> Answer {
        let mut reply = self.answer.lock().unwrap();
        while reply.is_none() {
            reply = self.ready.wait(reply).unwrap();
        }
        reply.as_ref().unwrap().clone()
    }
}

#[derive(Default)]
pub struct NetworkQueue {
    latest: Mutex<Option<Arc<Job>>>,
    serial: Mutex<()>,
}

impl NetworkQueue {
    pub fn cancel(&self) {
        if let Some(job) = self.latest.lock().unwrap().take() {
            job.aborted.store(true, Ordering::Release);
        }
    }

    pub fn request(
        &self,
        connected: bool,
        mode: &str,
        port: u16,
        started_at: u64,
        outbound_mode: &str,
    ) -> Answer {
        self.run(
            Route {
                connected,
                mode: mode.to_owned(),
                port,
                started_at,
                outbound_mode: outbound_mode.to_owned(),
            },
            inspect,
        )
    }

    fn run(&self, route: Route, inspect: impl FnOnce(&Job) -> Answer) -> Answer {
        let job = {
            let mut latest = self.latest.lock().unwrap();
            if let Some(prior) = latest.as_ref() {
                if prior.route == route {
                    let shared = prior.clone();
                    drop(latest);
                    return shared.wait();
                }
                prior.aborted.store(true, Ordering::Release);
            }
            let job = Arc::new(Job {
                route,
                aborted: AtomicBool::new(false),
                answer: Mutex::new(None),
                ready: Condvar::new(),
            });
            *latest = Some(job.clone());
            job
        };

        let _guard = self.serial.lock().unwrap();
        let result = if job.aborted.load(Ordering::Acquire) {
            Ok(Value::Null)
        } else {
            inspect(&job)
        };
        // A cancelled result is never allowed to label the new route, even if its
        // response raced with cancellation after the last body read.
        let mut latest = self.latest.lock().unwrap();
        let result = if latest
            .as_ref()
            .is_some_and(|active| Arc::ptr_eq(active, &job))
        {
            *latest = None;
            result
        } else {
            let mut cancelled = empty_report(vec![]);
            cancelled["error"] = json!("检测已取消，点击重试");
            Ok(cancelled)
        };
        *job.answer.lock().unwrap() = Some(result.clone());
        job.ready.notify_all();
        result
    }
}

fn empty_report(addresses: Vec<Ipv4Addr>) -> Value {
    json!({"localIps":addresses,"publicIp":null,"country":"","countryCode":"","checkedAt":now_ms()})
}

fn local_addresses(interfaces: impl IntoIterator<Item = (String, IpAddr)>) -> Vec<Ipv4Addr> {
    let mut ips = Vec::new();
    for (name, ip) in interfaces {
        let IpAddr::V4(ip) = ip else { continue };
        let name = name.to_ascii_lowercase();
        if ip.is_loopback()
            || ip.is_link_local()
            || ip.is_unspecified()
            || ips.contains(&ip)
            || [
                "loopback",
                "supervpn",
                "sing-box",
                "tun",
                "tap",
                "vethernet",
                "vmware",
                "virtualbox",
            ]
            .iter()
            .any(|marker| name.contains(marker))
        {
            continue;
        }
        ips.push(ip);
    }
    ips
}

fn parse_public(bytes: &[u8]) -> Option<Value> {
    let value: Value = serde_json::from_slice(bytes).ok()?;
    if value["success"] == false {
        return None;
    }
    let ip = value["ip"].as_str()?;
    ip.parse::<IpAddr>().ok()?;
    let country: String = value["country"]
        .as_str()
        .unwrap_or_default()
        .chars()
        .take(80)
        .collect();
    let code = value["country_code"]
        .as_str()
        .filter(|s| s.len() == 2 && s.bytes().all(|c| c.is_ascii_uppercase()))
        .unwrap_or_default();
    Some(json!({"publicIp":ip,"country":country,"countryCode":code}))
}

async fn public_summary(route: &Route) -> Option<Value> {
    let mut builder = reqwest::Client::builder()
        .use_native_tls()
        .https_only(true)
        .no_proxy()
        .no_gzip()
        .no_brotli()
        .no_deflate()
        .no_zstd()
        .redirect(reqwest::redirect::Policy::none())
        .timeout(Duration::from_secs(8));
    if route.connected {
        builder =
            builder.proxy(reqwest::Proxy::all(format!("http://127.0.0.1:{}", route.port)).ok()?);
    }
    let mut reply = builder
        .build()
        .ok()?
        .get("https://ipwho.is/")
        .header("Cache-Control", "no-store")
        .header("Accept-Encoding", "identity")
        .send()
        .await
        .ok()?;
    if !reply.status().is_success() || reply.content_length().is_some_and(|len| len > 32_768) {
        return None;
    }
    let mut body = Vec::new();
    while let Some(chunk) = reply.chunk().await.ok()? {
        if body.len() + chunk.len() > 32_768 {
            return None;
        }
        body.extend_from_slice(&chunk);
    }
    parse_public(&body)
}

fn inspect(job: &Job) -> Answer {
    let addresses = if_addrs::get_if_addrs()
        .unwrap_or_default()
        .into_iter()
        .map(|i| {
            let ip = i.ip();
            (i.name, ip)
        });
    let mut report = empty_report(local_addresses(addresses));
    let route = &job.route;
    if route.connected && route.mode != "system" {
        report["error"] = json!("当前接管模式暂不支持出口检测");
        return Ok(report);
    }
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|_| "网络检测初始化失败".to_owned())?;
    let summary = runtime.block_on(async {
        // Drop the same future on cancellation, including in DNS/CONNECT or
        // during a stalled response. A poll interval is not a retry.
        let mut request = Box::pin(public_summary(route));
        while !job.aborted.load(Ordering::Acquire) {
            if let Ok(result) = tokio::time::timeout(Duration::from_millis(35), &mut request).await
            {
                return result;
            }
        }
        None
    });
    runtime.shutdown_background();
    if let Some(summary) = summary {
        report
            .as_object_mut()
            .unwrap()
            .extend(summary.as_object().unwrap().clone());
        report["path"] = json!(if route.connected { "proxy" } else { "direct" });
    } else {
        report["error"] = json!("检测失败，点击重试");
    }
    Ok(report)
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::thread;

    #[test]
    fn filter_private_interfaces_and_validate_public_result() {
        let v4 = |name: &str, ip: &str| (name.to_string(), ip.parse().unwrap());
        let ips = local_addresses([
            v4("Ethernet", "192.0.2.10"),
            v4("Wi-Fi", "192.0.2.10"),
            v4("Ethernet", "169.254.1.1"),
            v4("LAN", "127.0.0.1"),
            v4("vEthernet", "192.0.2.11"),
            v4("TUN", "192.0.2.12"),
            v4("LAN", "::1"),
        ]);
        assert_eq!(ips, [Ipv4Addr::new(192, 0, 2, 10)]);
        assert!(parse_public(br#"{"ip":"malformed"}"#).is_none());
        assert!(parse_public(br#"{"ip":"192.0.2.1","success":false}"#).is_none());
        let summary =
            parse_public(br#"{"ip":"2001:db8::1","country_code":"xx","other":42}"#).unwrap();
        assert_eq!(
            summary,
            json!({"publicIp":"2001:db8::1","country":"","countryCode":""})
        );
    }

    fn route(time: u64) -> Route {
        Route {
            connected: true,
            mode: "system".into(),
            started_at: time,
            port: 8080,
            outbound_mode: "rule".into(),
        }
    }

    #[test]
    fn identical_requests_coalesce_and_late_success_is_discarded() {
        use std::sync::mpsc::channel;
        let queue = NetworkQueue::default();
        let (tx, rx) = channel();
        let deadline = std::time::Instant::now() + Duration::from_secs(5);
        thread::scope(|s| {
            let old = s.spawn(|| {
                queue.run(route(1), |job| {
                    tx.send(()).unwrap();
                    while !job.aborted.load(Ordering::Acquire)
                        && std::time::Instant::now() < deadline
                    {
                        thread::sleep(Duration::from_millis(1));
                    }
                    Ok(json!({"publicIp":"192.0.2.100"}))
                })
            });
            rx.recv_timeout(Duration::from_secs(5)).unwrap();
            let duplicate = s.spawn(|| queue.run(route(1), |_| panic!("duplicate fetch")));
            while Arc::strong_count(queue.latest.lock().unwrap().as_ref().unwrap()) < 3 {
                assert!(std::time::Instant::now() < deadline);
                thread::sleep(Duration::from_millis(1));
            }
            let next = queue
                .run(route(2), |_| Ok(json!({"publicIp":"192.0.2.101"})))
                .unwrap();
            assert_eq!(next["publicIp"], "192.0.2.101");
            for handle in [old, duplicate] {
                let stale = handle.join().unwrap().unwrap();
                assert!(stale["publicIp"].is_null());
                assert!(stale.get("path").is_none());
            }
            assert_eq!(queue.run(route(2), |_| Ok(json!(42))).unwrap(), 42);
            queue.cancel();
        });
    }
}
