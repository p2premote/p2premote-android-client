use futures_util::{SinkExt, StreamExt};
use p2premote_punch::{
    api,
    easyp2p::signal::{ExternalSignalSession, SendFuture, SessionIdentity, WireSender},
    ExchangeInput, UdpTunnelInput,
};
use serde::Deserialize;
use serde_json::{json, Value};
use std::{
    collections::HashMap,
    ffi::{c_char, CStr, CString},
    sync::{Arc, Mutex, OnceLock},
    time::{Duration, Instant},
};
use tokio::sync::{mpsc, oneshot};
use tokio_tungstenite::{
    connect_async,
    tungstenite::{client::IntoClientRequest, Message},
};
use uuid::Uuid;

type Result<T> = std::result::Result<T, String>;
fn runtime() -> &'static tokio::runtime::Runtime {
    static VALUE: OnceLock<tokio::runtime::Runtime> = OnceLock::new();
    VALUE.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .unwrap()
    })
}
fn default_attempt() -> u8 {
    1
}

#[derive(Clone, Deserialize)]
struct Config {
    server: String,
    access_token: String,
    device_id: i64,
    device_uuid: String,
    peer_device_id: i64,
    connection_id: String,
    access_grant: String,
    client_job_id: String,
    device_name: String,
    public_key: String,
    #[serde(default)]
    source_user_id: i64,
    #[serde(default)]
    source_username: String,
    #[serde(default)]
    source_email: String,
    #[serde(default)]
    prefer_ipv6: bool,
    #[serde(default)]
    prefer_tcp: bool,
    #[serde(default = "default_attempt")]
    attempt: u8,
    #[serde(default = "default_attempt")]
    max_attempts: u8,
}
struct Socket {
    config: Config,
    tx: mpsc::Sender<Message>,
    acks: Mutex<HashMap<String, oneshot::Sender<bool>>>,
    signal: Mutex<Option<Arc<ExternalSignalSession>>>,
    inbound: Mutex<Option<mpsc::Receiver<Value>>>,
    stop: tokio::sync::Notify,
    cancelled: std::sync::atomic::AtomicBool,
}
impl Socket {
    async fn notify(&self, data: Value, deadline: Instant) -> Result<()> {
        let id = Uuid::new_v4().to_string();
        let (tx, rx) = oneshot::channel();
        self.acks.lock().unwrap().insert(id.clone(), tx);
        let message = Message::Text(json!({"type":"p2p_notify","payload":{
            "connection_id":self.config.connection_id,"target_device_id":self.config.peer_device_id,
            "message_id":id,"access_grant":self.config.access_grant,"data":data.to_string()
        }}).to_string().into());
        let result = tokio::time::timeout_at(deadline.into(), async {
            self.tx
                .send(message)
                .await
                .map_err(|_| "信令连接已断开".to_owned())?;
            match rx.await {
                Ok(true) => Ok(()),
                _ => Err("信令被拒绝".into()),
            }
        })
        .await
        .map_err(|_| "信令发送超时".to_owned())
        .and_then(|v| v);
        self.acks.lock().unwrap().remove(&id);
        result
    }
    async fn send(&self, data: Value) -> Result<()> {
        self.notify(data, Instant::now() + Duration::from_secs(5))
            .await
    }
    fn cancel(&self) {
        self.cancelled
            .store(true, std::sync::atomic::Ordering::Release);
        self.stop.notify_one();
        if let Some(signal) = self.signal.lock().unwrap().take() {
            signal.close();
        }
        self.acks.lock().unwrap().clear();
    }
}
struct SignalSender(std::sync::Weak<Socket>);
impl WireSender for SignalSender {
    fn send(&self, data: String, deadline: Instant) -> SendFuture<'_> {
        Box::pin(async move {
            let error = |message: String| {
                p2premote_punch::error::AppError::new(
                    p2premote_punch::error::ErrorCode::SignalSendDisconnected,
                    message,
                )
            };
            let socket = self
                .0
                .upgrade()
                .ok_or_else(|| error("信令连接已关闭".into()))?;
            let data =
                serde_json::from_str(&data).map_err(|e| error(format!("信令数据无效：{e}")))?;
            socket.notify(data, deadline).await.map_err(error)
        })
    }
}
struct Active {
    socket: Arc<Socket>,
    tunnel: String,
}
fn active() -> &'static Mutex<Option<Active>> {
    static VALUE: OnceLock<Mutex<Option<Active>>> = OnceLock::new();
    VALUE.get_or_init(|| Mutex::new(None))
}
static GENERATION: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
fn stopped() -> &'static tokio::sync::Notify {
    static VALUE: OnceLock<tokio::sync::Notify> = OnceLock::new();
    VALUE.get_or_init(tokio::sync::Notify::new)
}

struct Inbox {
    rx: mpsc::Receiver<Value>,
    approval_required: bool,
    approval_granted: bool,
}

async fn open_socket(config: Config, attempt: String) -> Result<Arc<Socket>> {
    let base = config
        .server
        .trim_end_matches('/')
        .replacen("https://", "wss://", 1);
    let mut request = format!(
        "{base}/ws?device_id={}&device_uuid={}",
        config.device_id, config.device_uuid
    )
    .into_client_request()
    .map_err(|e| e.to_string())?;
    request.headers_mut().insert(
        "Authorization",
        format!("Bearer {}", config.access_token)
            .parse()
            .map_err(|_| "登录令牌无效")?,
    );
    let (stream, _) = tokio::time::timeout(Duration::from_secs(15), connect_async(request))
        .await
        .map_err(|_| "信令连接超时")?
        .map_err(|e| e.to_string())?;
    let (mut writer, mut reader) = stream.split();
    let (tx, mut outgoing) = mpsc::channel(32);
    let (inbound_tx, inbound) = mpsc::channel(64);
    let socket = Arc::new(Socket {
        config,
        tx,
        acks: Mutex::new(HashMap::new()),
        signal: Mutex::new(None),
        inbound: Mutex::new(Some(inbound)),
        stop: tokio::sync::Notify::new(),
        cancelled: std::sync::atomic::AtomicBool::new(false),
    });
    let weak = Arc::downgrade(&socket);
    tokio::spawn(async move {
        let mut ping = tokio::time::interval(Duration::from_secs(15));
        loop {
            let Some(socket) = weak.upgrade() else { break };
            if socket.cancelled.load(std::sync::atomic::Ordering::Acquire) {
                break;
            }
            tokio::select! {
                _ = socket.stop.notified() => break,
                _ = ping.tick() => { if writer.send(Message::Ping(vec![].into())).await.is_err() { break; } },
                value = outgoing.recv() => {
                    match value { Some(value) => if writer.send(value).await.is_err() { break; }, None => break }
                },
                value = reader.next() => {
                    match value {
                        Some(Ok(Message::Text(raw))) => {
                            let Ok(value) = serde_json::from_str::<Value>(&raw) else { continue };
                            let payload = &value["payload"];
                            if value["type"] == "p2p_notify_ack" {
                                if let Some(id) = payload["message_id"].as_str() {
                                    if let Some(tx) = socket.acks.lock().unwrap().remove(id) {
                                        let _ = tx.send(payload["accepted"].as_bool().unwrap_or(false));
                                    }
                                }
                            } else if value["type"] == "p2p_notify" && payload["connection_id"] == socket.config.connection_id
                                && payload["source_device_id"] == socket.config.peer_device_id {
                                let Some(raw) = payload["data"].as_str() else { continue };
                                let Ok(data) = serde_json::from_str::<Value>(raw) else { continue };
                                if data["attempt_id"] != attempt { continue }
                                if data["type"] == "punch_signal" {
                                    if let Some(signal) = socket.signal.lock().unwrap().as_ref() {
                                        if let Err(error) = signal.deliver_json(&socket.config.connection_id, socket.config.peer_device_id, raw) {
                                            if error.app_error().code().as_str() != "signal.receive.stale_frame" { signal.close(); }
                                        }
                                    }
                                } else if inbound_tx.try_send(data).is_err() { break }
                            }
                        },
                        Some(Ok(Message::Ping(data))) => if writer.send(Message::Pong(data)).await.is_err() { break; },
                        Some(Ok(Message::Pong(_))) => {},
                        Some(Ok(Message::Close(_))) | Some(Err(_)) | None => break,
                        _ => {},
                    }
                }
            }
        }
        if let Some(socket) = weak.upgrade() {
            socket.cancel();
        }
        let _ = writer.close().await;
    });
    Ok(socket)
}

async fn receive(inbox: &mut Inbox, kind: &str, seconds: u64) -> Result<Value> {
    tokio::time::timeout(Duration::from_secs(seconds), async {
        while let Some(value) = inbox.rx.recv().await {
            if value["type"] == "approval_required" {
                inbox.approval_required = true;
            }
            if value["type"] == "approval_granted" {
                inbox.approval_granted = true;
            }
            match value["type"].as_str().unwrap_or("") {
                "attempt_failed" | "attempt_cancel" | "approval_denied" | "approval_timeout" => {
                    return Err(value["error"]["message"]
                        .as_str()
                        .unwrap_or("对端取消或拒绝连接")
                        .to_owned())
                }
                current if current == kind => return Ok(value),
                _ => {}
            }
        }
        Err("信令连接已断开".into())
    })
    .await
    .map_err(|_| format!("等待 {kind} 超时"))?
}
async fn frame(rx: &mut Inbox, round: usize, kind: &str, seconds: u64) -> Result<Value> {
    let deadline = tokio::time::Instant::now() + Duration::from_secs(seconds);
    loop {
        let value = tokio::time::timeout_at(deadline, receive(rx, "traversal", seconds))
            .await
            .map_err(|_| format!("等待 {kind} 超时"))??;
        let value = value["frame"].clone();
        if value["round"].as_u64().unwrap_or(0) < round as u64 {
            continue;
        }
        if value["round"].as_u64().unwrap_or(0) != round as u64 || value["kind"] != kind {
            return Err("打洞轮次顺序不一致".into());
        }
        return Ok(value);
    }
}
async fn send_frame(socket: &Socket, attempt: &str, value: Value) -> Result<()> {
    socket
        .send(json!({"type":"traversal","attempt_id":attempt,"frame":value}))
        .await
}

fn plan(
    ipv6: bool,
    tcp: bool,
    local: &[Value],
    remote: &[Value],
    local_v6: Option<bool>,
    remote_v6: Option<bool>,
) -> Vec<String> {
    let order = match (ipv6, tcp) {
        (true, true) => ["tcp6", "tcp4", "udp6", "udp4"],
        (false, true) => ["tcp4", "tcp6", "udp4", "udp6"],
        (true, false) => ["udp6", "udp4", "tcp6", "tcp4"],
        _ => ["udp4", "udp6", "tcp4", "tcp6"],
    };
    order
        .into_iter()
        .filter(|network| {
            if network.ends_with('6') && (local_v6 == Some(false) || remote_v6 == Some(false)) {
                return false;
            }
            if network.starts_with("udp") {
                return true;
            }
            let valid = |e: &&Value| {
                e["network"] == *network
                    && matches!(e["nat_type"].as_str(), Some("easy" | "hard" | "symm"))
            };
            local.iter().filter(valid).next().is_some()
                && remote.iter().filter(valid).next().is_some()
                && local
                    .iter()
                    .chain(remote)
                    .any(|e| e["network"] == *network && e["nat_type"] == "easy")
        })
        .map(str::to_owned)
        .collect()
}

async fn connect(config: Config, expected: u64) -> Result<Value> {
    let attempt = Uuid::new_v4().to_string();
    let token = Uuid::new_v4().to_string();
    let socket = open_socket(config.clone(), attempt.clone()).await?;
    {
        let mut slot = active().lock().unwrap();
        if GENERATION.load(std::sync::atomic::Ordering::Acquire) != expected {
            socket.cancel();
            return Err("连接已取消".into());
        }
        if slot.is_some() {
            socket.cancel();
            return Err("已有连接任务".into());
        }
        *slot = Some(Active {
            socket: socket.clone(),
            tunnel: String::new(),
        });
    }
    let result = connect_inner(socket.clone(), &attempt, &token).await;
    if result.is_err() {
        let _ = socket
            .send(json!({"type":"attempt_cancel","attempt_id":attempt,"reason":"active_failed"}))
            .await;
        socket.cancel();
        let old = active().lock().unwrap().take();
        if let Some(old) = old {
            if !old.tunnel.is_empty() {
                api::stop_udp_tunnel(&old.tunnel);
            }
        }
    }
    result
}
async fn connect_inner(socket: Arc<Socket>, attempt: &str, token: &str) -> Result<Value> {
    let c = &socket.config;
    let mut rx = Inbox {
        rx: socket
            .inbound
            .lock()
            .unwrap()
            .take()
            .ok_or("缺少信令接收队列")?,
        approval_required: false,
        approval_granted: false,
    };
    let signal = ExternalSignalSession::new(
        SessionIdentity {
            connection_id: c.connection_id.clone(),
            attempt_id: attempt.into(),
            local_device_id: c.device_id,
            peer_device_id: c.peer_device_id,
        },
        Arc::new(SignalSender(Arc::downgrade(&socket))),
    )
    .map_err(|e| e.to_string())?;
    *socket.signal.lock().unwrap() = Some(signal.clone());
    signal
        .register_call(
            "wg-config",
            &format!("{token}-kx"),
            Duration::from_secs(120),
        )
        .map_err(|e| e.to_string())?;
    let attempt_num = c.attempt.max(1);
    let max_attempts = c.max_attempts.max(attempt_num);
    socket.send(json!({"type":"attempt_start","protocol_version":1,"error_contract_version":1,
        "client_job_id":c.client_job_id,"attempt_id":attempt,"attempt":attempt_num,"max_attempts":max_attempts,"punch_token":token,
        "source_user_id":c.source_user_id,"source_username":c.source_username,"source_email":c.source_email,
        "source_device_name":c.device_name,"source_device_alias":"",
        "traversal_negotiation":{"version":2,"preferences":{"prefer_ipv6":c.prefer_ipv6,"prefer_tcp":c.prefer_tcp}},
        "signal_transport":{"version":1,"supported":["ws-v1","mqtt-legacy"]}
    })).await?;
    let ready = receive(&mut rx, "attempt_ready", 30).await?;
    let negotiated = !ready["traversal_negotiation"].is_null();
    if negotiated
        && ready["traversal_negotiation"]
            != json!({"version":2,"preferences":{"prefer_ipv6":c.prefer_ipv6,"prefer_tcp":c.prefer_tcp}})
    {
        return Err("对端连接偏好协商不一致".into());
    }
    let ws = ready["signal_transport"]["selected"] == "ws-v1";
    let passive_ip = (100u32 << 24)
        | (99 << 16)
        | (71 << 8)
        | (2 + (c.peer_device_id.unsigned_abs() % 253) as u32);
    let payload = json!({"pubkey":c.public_key,"device_id":c.device_id,
        "ip_range_start":1684227842u32,"ip_range_end":1684228094u32,"assigned_ip":0,"my_ip":passive_ip,"exposed_lan_cidrs":[]});
    let request = ExchangeInput {
        token: format!("{token}-kx"),
        send_data: payload.to_string(),
        role_hint: "active".into(),
        exmode: 0,
        timeout_secs: 60,
    };
    let exchanged = if ws {
        api::exchange_with_signal(
            request,
            Duration::from_secs(60),
            signal.lookup_call("wg-config").ok_or("缺少密钥交换会话")?,
        )
        .await
    } else {
        api::exchange(request, Duration::from_secs(60)).await
    }
    .map_err(|e| e.to_string())?;
    let peer: Value = serde_json::from_str(&exchanged.recv_data).map_err(|e| e.to_string())?;
    signal.close_call("wg-config");
    let assigned = peer["assigned_ip"].as_u64().ok_or("对端未分配虚拟 IP")? as u32;
    let peer_ip = peer["my_ip"].as_u64().ok_or("缺少对端虚拟 IP")? as u32;
    if assigned == 0 || peer_ip == 0 || peer["pubkey"].as_str().unwrap_or("").is_empty() {
        return Err("密钥交换结果不完整".into());
    }
    let template = UdpTunnelInput {
        token: token.into(),
        role_hint: "active".into(),
        traversal_mode: "auto".into(),
        network: "udp4".into(),
        timeout_secs: 100,
        local_listen_ip: "127.0.0.1".into(),
        remote_target_ip: "127.0.0.1".into(),
        remote_target_port: 51820,
        ..Default::default()
    };
    let mut selected = None;
    if negotiated {
        let evidence = api::detect_nat(&["udp4", "udp6", "tcp4", "tcp6"], Duration::from_secs(6))
            .await
            .unwrap_or_default();
        let local: Vec<Value> = evidence
            .iter()
            .map(|e| json!({"network":e.network,"nat_type":e.nat_type}))
            .collect();
        let ipv6 = api::physical_ipv6_available();
        send_frame(&socket, attempt, json!({"kind":"capabilities","evidence":local,"ipv6_gate_supported":true,"ipv6_available":ipv6,"lan_probe_budget_secs":1})).await?;
        let remote = frame(&mut rx, 0, "capabilities", 12).await?;
        let remote_evidence = remote["evidence"].as_array().ok_or("对端打洞能力无效")?;
        let remote_v6 = if remote["ipv6_gate_supported"] == true {
            remote["ipv6_available"].as_bool()
        } else {
            None
        };
        let networks = plan(
            c.prefer_ipv6,
            c.prefer_tcp,
            &local,
            remote_evidence,
            if remote["ipv6_gate_supported"] == true {
                ipv6
            } else {
                None
            },
            remote_v6,
        );
        send_frame(&socket, attempt, json!({"kind":"plan","networks":networks})).await?;
        let acknowledged = frame(&mut rx, 0, "plan_ack", 12).await?;
        if acknowledged["networks"] != json!(networks) {
            return Err("对端打洞计划不一致".into());
        }
        let lan_budget = remote["lan_probe_budget_secs"].as_i64().unwrap_or(6);
        if !(1..=6).contains(&lan_budget) {
            return Err("局域网探测时限无效".into());
        }
        for (index, network) in std::iter::once("udp4".to_owned())
            .chain(networks)
            .enumerate()
        {
            let round = index + 1;
            let seconds = if index == 0 { lan_budget } else { 30 };
            let round_token = Uuid::new_v4().to_string();
            let call_id = format!("network/{round}");
            if ws {
                signal
                    .register_call(
                        &call_id,
                        &round_token,
                        Duration::from_secs(seconds as u64 + 12),
                    )
                    .map_err(|e| e.to_string())?;
            }
            send_frame(&socket, attempt, json!({"kind":"prepare","round":round,"network":network,
                "mode":if index == 0 {"lan"} else {"internet"},"token":round_token,"timeout_secs":seconds})).await?;
            frame(&mut rx, round, "ready", 12).await?;
            let mut request = template.clone();
            request.token = round_token;
            request.network = network;
            request.timeout_secs = seconds as i32;
            request.traversal_mode = if index == 0 { "lan" } else { "internet" }.into();
            let result = if ws {
                api::start_udp_tunnel_with_signal(
                    request,
                    Duration::from_secs(seconds as u64 + 10),
                    signal.lookup_call(&call_id).ok_or("打洞会话已关闭")?,
                )
                .await
            } else {
                api::start_udp_tunnel(request, Duration::from_secs(seconds as u64 + 10)).await
            };
            let local_ok = result.is_ok();
            let error = result
                .as_ref()
                .err()
                .map(|e| e.to_string())
                .unwrap_or_default();
            if let Ok(value) = result.as_ref() {
                let mut guard = active().lock().unwrap();
                if let Some(active) = guard.as_mut() {
                    active.tunnel = value.handle_id.clone();
                } else {
                    api::stop_udp_tunnel(&value.handle_id);
                    return Err("连接已取消".into());
                }
            }
            signal.close_call(&call_id);
            send_frame(&socket, attempt, json!({"kind":"result","round":round,"ok":local_ok,"error":if local_ok {Value::Null} else {json!({"code":"traversal.punch.failed","message":error})}})).await?;
            let remote_result = frame(&mut rx, round, "result", seconds as u64 + 12).await?;
            let success = local_ok && remote_result["ok"] == true;
            send_frame(
                &socket,
                attempt,
                json!({"kind":if success {"commit"} else {"close"},"round":round}),
            )
            .await?;
            frame(
                &mut rx,
                round,
                if success { "committed" } else { "closed" },
                12,
            )
            .await?;
            if success {
                selected = result.ok();
                break;
            }
            if let Ok(value) = result {
                api::stop_udp_tunnel(&value.handle_id);
            }
        }
    } else {
        let value = api::start_udp_tunnel(template, Duration::from_secs(110))
            .await
            .map_err(|e| e.to_string())?;
        let mut guard = active().lock().unwrap();
        if let Some(active) = guard.as_mut() {
            active.tunnel = value.handle_id.clone();
        } else {
            api::stop_udp_tunnel(&value.handle_id);
            return Err("连接已取消".into());
        }
        selected = Some(value);
    }
    let selected = selected.ok_or("所有打洞方式均未成功")?;
    let pending_approval =
        (ready["approval_required"] == true || rx.approval_required) && !rx.approval_granted;
    *socket.inbound.lock().unwrap() = Some(rx.rx);
    let health = health_port(&peer);
    Ok(
        json!({"ok":true,"approval_required":pending_approval,"virtual_ip":std::net::Ipv4Addr::from(assigned).to_string(),
        "peer_virtual_ip":std::net::Ipv4Addr::from(peer_ip).to_string(),"peer_public_key":peer["pubkey"],
        "exposed_lan_cidrs":peer["exposed_lan_cidrs"],"health_port":health,
        "local_forward_port":selected.local_forward_port,"network":selected.network}),
    )
}

fn health_port(peer: &Value) -> u64 {
    peer["health_port"]
        .as_u64()
        .filter(|p| *p > 0 && *p <= 65535)
        .unwrap_or(48082)
}

#[no_mangle]
pub unsafe extern "C" fn p2p_mobile_start(input: *const c_char) -> *mut c_char {
    let expected = GENERATION.load(std::sync::atomic::Ordering::Acquire);
    let result = std::panic::catch_unwind(|| {
        if input.is_null() {
            return Err("缺少连接参数".into());
        }
        let config: Config =
            serde_json::from_slice(CStr::from_ptr(input).to_bytes()).map_err(|e| e.to_string())?;
        runtime().block_on(async {
            let cancelled = stopped().notified();
            tokio::pin!(cancelled);
            cancelled.as_mut().enable();
            if GENERATION.load(std::sync::atomic::Ordering::Acquire) != expected { return Err("连接已取消".into()) }
            tokio::select! { result = connect(config, expected) => result, _ = cancelled => Err("连接已取消".into()) }
        })
    });
    let output = match result {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => json!({"ok":false,"message":error}),
        Err(_) => json!({"ok":false,"message":"连接模块异常"}),
    };
    CString::new(output.to_string()).unwrap().into_raw()
}
#[no_mangle]
pub extern "C" fn p2p_mobile_stop() {
    GENERATION.fetch_add(1, std::sync::atomic::Ordering::AcqRel);
    stopped().notify_waiters();
    if let Some(old) = active().lock().unwrap().take() {
        old.socket.cancel();
        if !old.tunnel.is_empty() {
            api::stop_udp_tunnel(&old.tunnel);
        }
    }
}
#[no_mangle]
pub extern "C" fn p2p_mobile_wait_approval() -> *mut c_char {
    let result = std::panic::catch_unwind(|| -> Result<()> {
        let socket = active()
            .lock()
            .unwrap()
            .as_ref()
            .map(|a| a.socket.clone())
            .ok_or("连接已取消")?;
        let rx = socket
            .inbound
            .lock()
            .unwrap()
            .take()
            .ok_or("缺少审批会话")?;
        let mut inbox = Inbox {
            rx,
            approval_required: true,
            approval_granted: false,
        };
        runtime()
            .block_on(receive(&mut inbox, "approval_granted", 120))
            .map(|_| ())
    });
    let value = match result {
        Ok(Ok(())) => json!({"ok":true}),
        Ok(Err(e)) => json!({"ok":false,"message":e}),
        Err(_) => json!({"ok":false,"message":"审批会话异常"}),
    };
    CString::new(value.to_string()).unwrap().into_raw()
}
#[no_mangle]
pub unsafe extern "C" fn p2p_mobile_free(value: *mut c_char) {
    if !value.is_null() {
        drop(CString::from_raw(value));
    }
}

#[no_mangle]
pub unsafe extern "C" fn p2p_mobile_speed(input: *const c_char) -> *mut c_char {
    let result = std::panic::catch_unwind(|| -> Result<Value> {
        if input.is_null() {
            return Err("缺少测速参数".into());
        }
        let request: Value =
            serde_json::from_slice(CStr::from_ptr(input).to_bytes()).map_err(|e| e.to_string())?;
        let host = request["host"].as_str().ok_or("缺少测速地址")?;
        let client = riperf3::ClientBuilder::new(host)
            .port(Some(48084))
            .protocol(riperf3::TransportProtocol::Tcp)
            .reverse(request["reverse"] == true)
            .duration(6)
            .json_output(true)
            .get_server_output(true)
            .build()
            .map_err(|e| e.to_string())?;
        runtime().block_on(async {
            let report = tokio::time::timeout(Duration::from_secs(21), client.run())
                .await
                .map_err(|_| "测速超时")?
                .map_err(|e| e.to_string())?;
            let bps = if request["reverse"] == true {
                report.end.sum_received.as_ref().map(|v| v.bits_per_second)
            } else {
                report
                    .server_output_json
                    .as_ref()
                    .and_then(|v| v["end"]["sum_received"]["bits_per_second"].as_f64())
                    .or_else(|| report.end.sum_sent.as_ref().map(|v| v.bits_per_second))
            }
            .ok_or("测速响应缺少吞吐数据")?;
            Ok(json!({"ok":true,"mbps":bps / 1_000_000.0}))
        })
    });
    let value = match result {
        Ok(Ok(v)) => v,
        Ok(Err(e)) => json!({"ok":false,"message":e}),
        Err(_) => json!({"ok":false,"message":"测速模块异常"}),
    };
    CString::new(value.to_string()).unwrap().into_raw()
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn health_port_supports_legacy_and_negotiated_peers() {
        assert_eq!(health_port(&json!({})), 48082);
        assert_eq!(health_port(&json!({"health_port":50123})), 50123);
    }
    #[test]
    fn tcp_requires_evidence_and_ipv6_gate_is_applied() {
        let easy = [json!({"network":"tcp4","nat_type":"easy"})];
        let hard = [json!({"network":"tcp4","nat_type":"hard"})];
        assert_eq!(
            plan(false, true, &easy, &hard, Some(false), None),
            ["tcp4", "udp4"]
        );
        assert_eq!(plan(true, true, &hard, &hard, None, None), ["udp6", "udp4"]);
    }
    #[tokio::test]
    async fn approval_before_ready_is_retained() {
        let (tx, rx) = mpsc::channel(4);
        tx.send(json!({"type":"approval_required"})).await.unwrap();
        tx.send(json!({"type":"approval_granted"})).await.unwrap();
        tx.send(json!({"type":"attempt_ready","approval_required":true}))
            .await
            .unwrap();
        let mut inbox = Inbox {
            rx,
            approval_required: false,
            approval_granted: false,
        };
        receive(&mut inbox, "attempt_ready", 1).await.unwrap();
        assert!(inbox.approval_required && inbox.approval_granted);
    }
    #[tokio::test]
    async fn websocket_notify_uses_authorized_envelope_and_receives_ack() {
        let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
        let address = listener.local_addr().unwrap();
        let server = tokio::spawn(async move {
            let (stream, _) = listener.accept().await.unwrap();
            let mut ws = tokio_tungstenite::accept_hdr_async(
                stream,
                |request: &tokio_tungstenite::tungstenite::handshake::server::Request, response| {
                    assert_eq!(request.headers()["Authorization"], "Bearer test-token");
                    Ok(response)
                },
            )
            .await
            .unwrap();
            while let Some(Ok(message)) = ws.next().await {
                match message {
                    Message::Ping(data) => ws.send(Message::Pong(data)).await.unwrap(),
                    Message::Text(raw) => {
                        let request: Value = serde_json::from_str(&raw).unwrap();
                        assert_eq!(request["payload"]["access_grant"], "test-grant");
                        ws.send(Message::Text(json!({"type":"p2p_notify_ack","payload":{"message_id":request["payload"]["message_id"],"accepted":true}}).to_string().into())).await.unwrap();
                        ws.send(Message::Text(json!({"type":"p2p_notify","payload":{"connection_id":"connection-1","source_device_id":2,
                            "data":json!({"type":"attempt_ready","attempt_id":"attempt-1"}).to_string()}}).to_string().into())).await.unwrap();
                    }
                    Message::Close(_) => break,
                    _ => {}
                }
            }
        });
        let config: Config = serde_json::from_value(json!({"server":format!("ws://{address}"),"access_token":"test-token","device_id":1,
            "device_uuid":"device-1","peer_device_id":2,"connection_id":"connection-1","access_grant":"test-grant", "client_job_id":"job-1",
            "device_name":"phone","public_key":"public-key"})).unwrap();
        let socket = open_socket(config, "attempt-1".into()).await.unwrap();
        let mut inbox = Inbox {
            rx: socket.inbound.lock().unwrap().take().unwrap(),
            approval_required: false,
            approval_granted: false,
        };
        socket.send(json!({"type":"attempt_start"})).await.unwrap();
        receive(&mut inbox, "attempt_ready", 2).await.unwrap();
        socket.cancel();
        tokio::time::timeout(Duration::from_secs(2), server)
            .await
            .unwrap()
            .unwrap();
    }
}
