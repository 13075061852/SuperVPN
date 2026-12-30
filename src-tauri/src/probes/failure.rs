//! Classify locally; the renderer must never see credentials, endpoints or raw core logs.
use serde_json::{json, Value};
use std::io;

#[derive(Debug, Clone, Copy, PartialEq, Eq, PartialOrd, Ord)]
pub(super) enum Failure {
    TargetTls,
    Expired,
    Name,
    Trust,
    Verify,
    Auth,
    Dns,
    Refused,
    Reset,
    Unreachable,
    Timeout,
    Core,
    Http,
    Connection,
}

impl From<io::Error> for Failure {
    fn from(error: io::Error) -> Self {
        use io::ErrorKind::*;
        match error.kind() {
            TimedOut | WouldBlock => Self::Timeout,
            ConnectionRefused => Self::Refused,
            UnexpectedEof | ConnectionReset | ConnectionAborted | BrokenPipe => Self::Reset,
            NetworkUnreachable | HostUnreachable => Self::Unreachable,
            _ => Self::Connection,
        }
    }
}

impl Failure {
    pub(super) fn classify(text: &str) -> Self {
        let s = text.to_ascii_lowercase();
        let has = |terms: &[&str]| terms.iter().any(|term| s.contains(term));
        if has(&["tls_target"]) {
            Self::TargetTls
        } else if has(&[
            "certificate has expired",
            "certificate expired",
            "cert_has_expired",
            "not yet valid",
        ]) {
            Self::Expired
        } else if has(&[
            "not valid for",
            "certificate is valid for",
            "contain any ip sans",
            "cannot validate certificate",
            "err_tls_cert_altname_invalid",
        ]) || (has(&["certificate"]) && has(&["name"]) && has(&["mismatch"]))
        {
            Self::Name
        } else if has(&[
            "unknown authority",
            "self-signed",
            "self signed",
            "self_signed",
            "unable to verify",
            "unable_to_verify_leaf_signature",
        ]) {
            Self::Trust
        } else if has(&[
            "x509",
            "failed to verify certificate",
            "certificate verify failed",
        ]) {
            Self::Verify
        } else if has(&[
            "authentication failed",
            "authentication failure",
            "unauthorized",
            "invalid password",
            "bad credentials",
            "status 407",
            "status_407",
            "status407",
        ]) {
            Self::Auth
        } else if has(&["no such host", "enotfound", "eai_again"])
            || (has(&["dns", "lookup"]) && has(&["failed", "timeout"]))
        {
            Self::Dns
        } else if has(&["refused"]) {
            Self::Refused
        } else if has(&[
            "econnreset",
            "reset by peer",
            "connection reset",
            "unexpected eof",
            "closed by peer",
        ]) {
            Self::Reset
        } else if has(&[
            "network is unreachable",
            "no route to host",
            "enetunreach",
            "ehostunreach",
        ]) {
            Self::Unreachable
        } else if has(&["deadline exceeded", "timed out", "timeout", "etimedout"]) {
            Self::Timeout
        } else if has(&[
            "unknown field",
            "decode config",
            "parse config",
            "initialize outbound",
            "start failed",
        ]) {
            Self::Core
        } else if has(&["http_status_"]) {
            Self::Http
        } else {
            Self::Connection
        }
    }

    pub(super) fn result(self) -> Value {
        let(code,label,reason)=match self {
            Self::TargetTls=>("target_tls","测试站证书异常","代理通道已建立，但 HTTPS 测试站证书未通过验证"),
            Self::Expired=>("tls_expired","证书过期","代理证书已过期或尚未生效，请检查服务器证书和系统时间"),
            Self::Name=>("tls_name","证书名称不符","代理证书与节点 SNI / 服务器名称不匹配"),
            Self::Trust=>("tls_untrusted","证书不受信任","代理使用自签名或不受信任证书。严格校验已拒绝连接；只有确认风险后才能按订阅要求启用兼容模式"),
            Self::Verify=>("tls_verify","证书校验失败","代理证书未通过验证，请检查证书、SNI 和系统时间"),
            Self::Auth=>("auth","认证失败","代理服务器拒绝认证，请更新订阅或核对凭据"),
            Self::Dns=>("dns","DNS 解析失败","无法解析代理服务器或测试目标域名"),
            Self::Refused=>("refused","连接被拒绝","服务器拒绝连接，请检查节点端口和服务状态"),
            Self::Reset=>("reset","连接被重置","代理服务器或测试目标中断了连接，可换线路或稍后重试"),
            Self::Unreachable=>("unreachable","网络不可达","当前网络无法到达节点服务器"),
            Self::Timeout=>("timeout","连接超时","节点未在测试时限内完成连接"),
            Self::Core=>("core_config","内核配置错误","测速内核无法启动此节点，请检查协议参数与内核版本"),
            Self::Http=>("http_status","测试站响应异常","已收到测试站响应，但状态码不是 200 / 204"),
            Self::Connection=>("connection","连接失败","代理通道未完成请求，请尝试更新订阅、换线路或检查服务端状态")
        };
        json!({"status":"failed","code":code,"label":label,"reason":reason})
    }
}
