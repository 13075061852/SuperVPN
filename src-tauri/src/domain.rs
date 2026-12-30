//! Reuse the same audited parsers and rule ordering on desktop and in preview.
//! The interpreter only sees fixed, bundled code and receives input as JSON data.
use base64::{
    engine::general_purpose::{STANDARD, STANDARD_NO_PAD},
    Engine,
};
use rquickjs::{Context, Function, Runtime};
use serde_json::{json, Value};
use std::{
    cell::RefCell,
    time::{Duration, Instant},
};

type Result<T> = std::result::Result<T, String>;

fn parse_url(s: String) -> String {
    let Ok(url) = url::Url::parse(&s) else {
        return "null".into();
    };
    let query: Vec<_> = url.query_pairs().collect();
    json!({
        "protocol":format!("{}:",url.scheme()), "hostname":url.host_str().unwrap_or_default(),
        "username":url.username(), "password":url.password().unwrap_or_default(),
        "port":url.port().map(|x| x.to_string()).unwrap_or_default(), "pathname":url.path(),
        "search":url.query().unwrap_or_default(), "hash":url.fragment().map(|x| format!("#{x}")).unwrap_or_default(),
        "query":query
    }).to_string()
}
fn decode(data: String, fatal: bool) -> Option<String> {
    let body = STANDARD
        .decode(&data)
        .or_else(|_| STANDARD_NO_PAD.decode(&data))
        .ok()?;
    let buf = body.strip_prefix(&[239, 187, 191]).unwrap_or(&body);
    if fatal {
        String::from_utf8(buf.to_vec()).ok()
    } else {
        Some(String::from_utf8_lossy(buf).into_owned())
    }
}
struct Rules {
    ctx: Context,
    rt: Runtime,
}
impl Rules {
    fn new() -> Result<Self> {
        let rt = Runtime::new().map_err(|_| "本地规则引擎启动失败")?;
        rt.set_memory_limit(192 * 1024 * 1024);
        rt.set_max_stack_size(512 * 1024);
        let ctx = Context::full(&rt).map_err(|_| "本地规则加载失败")?;
        ctx.with(|ctx| -> rquickjs::Result<()> {
            let global = ctx.globals();
            global.set(
                "nativeUuid",
                Function::new(ctx.clone(), || uuid::Uuid::new_v4().to_string())?,
            )?;
            global.set("nativeUrl", Function::new(ctx.clone(), parse_url)?)?;
            global.set("nativeDecode", Function::new(ctx.clone(), decode)?)?;
            ctx.eval::<(), _>(include_str!(concat!(env!("OUT_DIR"), "/domain.js")))
        })
        .map_err(|_| "本地规则初始化失败")?;
        Ok(Self { rt, ctx })
    }
    fn run(&self, op: &str, state: &Value, input: &Value) -> Result<Value> {
        let deadline = Instant::now() + Duration::from_secs(12);
        self.rt
            .set_interrupt_handler(Some(Box::new(move || Instant::now() > deadline)));
        let result = self.ctx.with(|ctx| -> rquickjs::Result<String> {
            let execute: Function = ctx.globals().get("execute")?;
            execute.call((op, state.to_string(), input.to_string()))
        });
        self.rt.set_interrupt_handler(None);
        let text = result.map_err(|_| "处理配置超时或超出资源限制")?;
        let mut reply: Value = serde_json::from_str(&text).map_err(|_| "本地规则返回无效")?;
        if let Some(msg) = reply["error"].as_str() {
            return Err(msg.to_string());
        }
        Ok(reply["result"].take())
    }
}
thread_local! { static RULES: RefCell<Option<Rules>> = const { RefCell::new(None) }; }
pub fn run(op: &str, state: &Value, input: &Value) -> Result<Value> {
    RULES.with(|slot| {
        let mut rules = slot.borrow_mut();
        if rules.is_none() {
            *rules = Some(Rules::new()?);
        }
        rules.as_ref().unwrap().run(op, state, input)
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn shared_rules_compile_import_and_validate_without_webview() {
        let state = run("initial", &json!({}), &Value::Null).unwrap();
        assert!(state["websiteRules"].as_array().unwrap().len() > 10);
        let entries=run("prepare",&state,&json!({"method":"import","p":"http://example.invalid:8080#上海\nsocks5://example.org:8081"})).unwrap();
        let next = run("import", &state, &json!({"entries":entries})).unwrap();
        let s = &next["state"];
        assert_eq!(s["nodes"][0]["name"], "上海");
        let config = run("config", s, &Value::Null).unwrap();
        assert_eq!(config["outbounds"][0]["server"], "example.invalid");
        let edited=run("edit",s,&json!({"method":"setProgramRule","p":{"process":"a.exe","action":"direct"},"session":{}})).unwrap();
        assert_eq!(edited["state"]["rules"][0]["action"], "direct");
        assert!(run("edit",s,&json!({"method":"setWebsiteRule","p":{"domain":"a.invalid/path","action":"direct"},"session":{}})).is_err());
        assert!(run(
            "prepare",
            s,
            &json!({"method":"import","p":"http://example.org/sub"})
        )
        .is_err());
    }
    #[test]
    fn subscription_formats_and_usage() {
        for body in [STANDARD.encode("https://example.invalid:443#测试"), "proxies:\n  - {name: HongKong, server: example.invalid, port: 443, type: trojan, password: synthetic}".into()] {
            let result=run("parse",&Value::Null,&json!({"body":body,"header":"total=50; upload=1; download=2"})).unwrap();
            assert_eq!(result["parsed"]["nodes"][0]["host"],"example.invalid");
            assert_eq!(result["usage"]["total"],50);
        }
    }
}
