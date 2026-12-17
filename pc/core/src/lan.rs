//! 局域网连接：手机扫电脑上的二维码绑定，以后在同一个网络里（能互相连通就行，不一定同一网段）自动走 TCP 连上。
//! 加密和认证在 suanniao-lan 里（TLS + 手机钉住证书指纹 + 一次性配对码 / 长期令牌），这里管：
//! - 什么时候开始听：绑定过手机，或者主界面打开了二维码（没用过局域网的电脑不开端口，也不会弹防火墙提示）
//! - 主界面的指令（lan-command.json）：要配对码、作废配对码、解除绑定
//! - 这台电脑的地址（有线、无线网卡的 IPv4），变了告诉连着的手机
//! - 状态写进 status.json 的 lan，主界面据此画二维码、列已绑定的手机
//!
//! 认证过的连接交给 link::run_lan，和蓝牙连接跑一样的会话。

use std::collections::HashMap;
use std::net::{IpAddr, Ipv4Addr, TcpListener};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

use serde_json::json;
use suanniao_config::{self as config, LanPhone, LanPipeReq, LanPipeResp};
use suanniao_lan::{Identity, Pairings, Server};
use windows::core::HSTRING;
use windows::Win32::Foundation::{CloseHandle, GetLastError, ERROR_IO_PENDING, ERROR_PIPE_CONNECTED, HANDLE, WAIT_OBJECT_0};
use windows::Win32::Storage::FileSystem::{ReadFile, WriteFile, FILE_FLAG_OVERLAPPED, PIPE_ACCESS_DUPLEX};
use windows::Win32::System::IO::{CancelIoEx, GetOverlappedResult, OVERLAPPED};
use windows::Win32::System::Pipes::{
    ConnectNamedPipe, CreateNamedPipeW, DisconnectNamedPipe, PIPE_READMODE_BYTE, PIPE_REJECT_REMOTE_CLIENTS, PIPE_TYPE_BYTE,
    PIPE_UNLIMITED_INSTANCES, PIPE_WAIT,
};
use windows::Win32::System::Threading::{CreateEventW, WaitForSingleObject, INFINITE};

use crate::{link, log, state};

/// 默认端口；被占了就让系统挑一个，记在 lan\port 里，下次还用它（手机记着的是上次的端口）
const DEFAULT_PORT: u16 = 47820;
/// 配对码 10 分钟有效；二维码开着时剩不到 1 分钟就换一个新的
const PAIR_SECS: u64 = 600;
const PAIR_RENEW_SECS: u64 = 60;
/// 局域网同时处于 TLS/鉴权握手或会话中的最大并发连接数
const MAX_CONCURRENT_ACCEPTS: usize = 16;
/// 本地命名管道同时处理的并发客户端上限与单次读写超时（ms）
const MAX_PIPE_CLIENTS: usize = 4;
const PIPE_IO_TIMEOUT_MS: u32 = 3000;
/// 单个 IP 60 秒内鉴权失败超过这么多次则短暂拒连
const AUTH_FAIL_LIMIT: u32 = 10;
const AUTH_FAIL_WINDOW: Duration = Duration::from_secs(60);
const AUTH_BAN_DURATION: Duration = Duration::from_secs(60);

struct Lan {
    identity: Identity,
    pairings: Arc<Pairings>,
    server: Server,
    listening: AtomicBool,
    port: Mutex<u16>,
    addrs: Mutex<Vec<String>>,
    /// 现在的配对码和过期时刻（Unix 秒）：仅保留在内存和管道响应中，不写入 status.json
    pair: Mutex<Option<(String, u64)>>,
    /// 上次界面确认二维码还开着的时刻（超过 90 秒自动关闭 btpair/配对码）
    pair_alive_at: Mutex<u64>,
    /// 刚扫码绑定上的手机名、时刻、走的哪种连接（"lan" / "bt"）
    just_paired: Mutex<(String, u64, &'static str)>,
    accepts: Arc<AtomicUsize>,
    limiter: Mutex<AuthLimiter>,
}

struct AcceptPermit(Arc<AtomicUsize>);

impl AcceptPermit {
    fn try_acquire(counter: &Arc<AtomicUsize>, max: usize) -> Option<Self> {
        let mut cur = counter.load(Ordering::Relaxed);
        loop {
            if cur >= max {
                return None;
            }
            match counter.compare_exchange_weak(cur, cur + 1, Ordering::AcqRel, Ordering::Relaxed) {
                Ok(_) => return Some(Self(Arc::clone(counter))),
                Err(next) => cur = next,
            }
        }
    }
}

impl Drop for AcceptPermit {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::AcqRel);
    }
}

#[derive(Default)]
struct FailEntry {
    fails: u32,
    window_start: Option<Instant>,
    banned_until: Option<Instant>,
}

#[derive(Default)]
pub struct AuthLimiter {
    entries: HashMap<IpAddr, FailEntry>,
}

impl AuthLimiter {
    pub fn allow(&mut self, ip: IpAddr, now: Instant) -> bool {
        self.prune(now);
        self.entries
            .get(&ip)
            .is_none_or(|e| e.banned_until.is_none_or(|until| now >= until))
    }

    pub fn record_failure(&mut self, ip: IpAddr, now: Instant) {
        self.prune(now);
        let entry = self.entries.entry(ip).or_default();
        if entry.window_start.is_none_or(|t| now.duration_since(t) > AUTH_FAIL_WINDOW) {
            entry.window_start = Some(now);
            entry.fails = 0;
        }
        entry.fails += 1;
        if entry.fails > AUTH_FAIL_LIMIT {
            entry.banned_until = Some(now + AUTH_BAN_DURATION);
        }
    }

    pub fn record_success(&mut self, ip: IpAddr) {
        self.entries.remove(&ip);
    }

    fn prune(&mut self, now: Instant) {
        if self.entries.len() > 256 {
            self.entries.retain(|_, e| {
                e.banned_until.is_some_and(|u| now < u)
                    || e.window_start.is_some_and(|t| now.duration_since(t) <= AUTH_FAIL_WINDOW)
            });
        }
    }
}

static LAN: OnceLock<Lan> = OnceLock::new();

fn dir() -> PathBuf {
    config::lan_dir()
}

/// 后台启动时调：读证书和绑定过的手机，有绑定过的手机就开始听；之后看主界面的指令、网卡地址的变化
pub fn start() {
    std::thread::spawn(|| {
        let loaded = (|| -> std::io::Result<Lan> {
            std::fs::create_dir_all(dir())?;
            let identity = Identity::load_or_create(&dir())?;
            let pairings = Arc::new(Pairings::load(&dir())?);
            let server = Server::new(&identity)?;
            Ok(Lan {
                identity,
                pairings,
                server,
                listening: AtomicBool::new(false),
                port: Mutex::new(0),
                addrs: Mutex::new(local_addrs()),
                pair: Mutex::new(None),
                pair_alive_at: Mutex::new(0),
                just_paired: Mutex::new((String::new(), 0, "")),
                accepts: Arc::new(AtomicUsize::new(0)),
                limiter: Mutex::new(AuthLimiter::default()),
            })
        })();
        let lan = match loaded {
            Ok(lan) => lan,
            Err(e) => {
                log!("❌ 局域网连接开不起来：{e}");
                state::update_status(|s| s.lan.error = format!("读不出局域网证书或绑定记录：{e}"));
                return;
            }
        };
        let _ = LAN.set(lan);
        let lan = LAN.get().unwrap();
        if !lan.pairings.phones().is_empty() {
            listen(lan);
        }
        refresh_status();
        std::thread::Builder::new().name("lan-pipe".into()).spawn(move || pipe_server(lan)).ok();
        watch(lan);
    });
}

/// 开始听（已经在听就什么都不做）
fn listen(lan: &'static Lan) {
    if lan.listening.swap(true, Ordering::SeqCst) {
        return;
    }
    let port_file = dir().join("port");
    let saved = std::fs::read_to_string(&port_file).ok().and_then(|t| t.trim().parse::<u16>().ok()).unwrap_or(DEFAULT_PORT);
    let bound = TcpListener::bind((Ipv4Addr::UNSPECIFIED, saved)).or_else(|_| TcpListener::bind((Ipv4Addr::UNSPECIFIED, 0)));
    let listener = match bound {
        Ok(l) => l,
        Err(e) => {
            lan.listening.store(false, Ordering::SeqCst);
            log!("❌ 局域网端口开不起来：{e}");
            state::update_status(|s| s.lan.error = format!("端口开不起来：{e}"));
            return;
        }
    };
    let port = listener.local_addr().map(|a| a.port()).unwrap_or(saved);
    if port != saved || !port_file.exists() {
        let _ = std::fs::write(&port_file, port.to_string());
    }
    *lan.port.lock().unwrap() = port;
    log!("✅ 局域网连接已就绪：端口 {port}，地址 {}", lan.addrs.lock().unwrap().join("、"));
    state::update_status(|s| s.lan.error.clear());
    std::thread::spawn(move || {
        let mut last_limit_log = Instant::now() - Duration::from_secs(60);
        for stream in listener.incoming() {
            let Ok(tcp) = stream else { continue };
            let peer_ip = tcp.peer_addr().map(|a| a.ip()).ok();
            let peer = peer_ip.map(|ip| ip.to_string()).unwrap_or_else(|| "?".into());
            if let Some(ip) = peer_ip {
                if !lan.limiter.lock().unwrap_or_else(|e| e.into_inner()).allow(ip, Instant::now()) {
                    if last_limit_log.elapsed() >= Duration::from_secs(10) {
                        last_limit_log = Instant::now();
                        log!("🚫 暂时拒绝了来自 {peer} 的频繁局域网连接");
                    }
                    continue;
                }
            }
            let Some(permit) = AcceptPermit::try_acquire(&lan.accepts, MAX_CONCURRENT_ACCEPTS) else {
                if last_limit_log.elapsed() >= Duration::from_secs(10) {
                    last_limit_log = Instant::now();
                    log!("🚫 局域网连接太密集（上限 {MAX_CONCURRENT_ACCEPTS}），已限流丢弃 {peer}");
                }
                continue;
            };
            std::thread::spawn(move || {
                let _permit = permit;
                match lan.server.accept(tcp, &lan.pairings) {
                    Ok((conn, phone)) => {
                        if let Some(ip) = peer_ip {
                            lan.limiter.lock().unwrap_or_else(|e| e.into_inner()).record_success(ip);
                        }
                        if phone.newly_paired {
                            log!("🔗 扫码绑定了手机：{}（{}）", phone.name, phone.model);
                            *lan.pair.lock().unwrap_or_else(|e| e.into_inner()) = None;
                            *lan.just_paired.lock().unwrap_or_else(|e| e.into_inner()) = (phone.name.clone(), config::now_secs(), "lan");
                        }
                        drop(_permit);
                        link::run_lan(conn, phone.id);
                    }
                    Err(e) => {
                        if let Some(ip) = peer_ip {
                            if matches!(e.reason(), "badCode" | "badToken" | "unknown" | "protocol") {
                                lan.limiter.lock().unwrap_or_else(|e| e.into_inner()).record_failure(ip, Instant::now());
                            }
                        }
                        let why = match e.reason() {
                            "badCode" => "二维码过期了或者已经用过",
                            "unknown" => "这部手机已经解除绑定",
                            "badToken" => "手机的凭证不对",
                            "timeout" => "超时",
                            _ => "不是蒜鸟手机端或者数据不对",
                        };
                        log!("🚫 拒绝了来自 {peer} 的局域网连接：{why}（{}）", e.reason());
                    }
                }
            });
        }
    });
}

/// 每 2 秒扫一次过期蓝牙配对、每 10 秒看一次网卡地址、检查二维码心跳超时
fn watch(lan: &'static Lan) {
    // 兼容清理旧版残留的 lan-command.json
    if let Some(command) = config::read_lan_command() {
        remove_phones(lan, &command.remove);
        let _ = std::fs::remove_file(config::lan_command_path());
        refresh_status();
    }
    let mut tick = 0u64;
    loop {
        std::thread::sleep(Duration::from_millis(500));
        tick += 1;
        // 界面开着二维码时每 30 秒会调一次 RenewPair；超过 90 秒没收到（界面关了/崩溃）就自动关闭配对窗口
        let alive_at = *lan.pair_alive_at.lock().unwrap_or_else(|e| e.into_inner());
        let has_pair = lan.pair.lock().unwrap_or_else(|e| e.into_inner()).is_some();
        if has_pair && config::now_secs().saturating_sub(alive_at) >= 90 {
            close_pairing(lan);
        }
        if tick % 4 == 0 {
            crate::btpair::sweep();
        }
        if tick % 20 == 0 {
            let fresh = local_addrs();
            let changed = *lan.addrs.lock().unwrap_or_else(|e| e.into_inner()) != fresh;
            if changed {
                log!("🌐 这台电脑的局域网地址变了：{}", if fresh.is_empty() { "没有可用的网络".to_string() } else { fresh.join("、") });
                *lan.addrs.lock().unwrap_or_else(|e| e.into_inner()) = fresh;
                refresh_status();
                send_info();
            }
        }
    }
}

fn close_pairing(lan: &'static Lan) {
    crate::btpair::close();
    if lan.pair.lock().unwrap_or_else(|e| e.into_inner()).take().is_some() {
        lan.pairings.cancel_pair_code();
    }
    refresh_status();
}

fn pipe_server(lan: &'static Lan) {
    let pipe_name = HSTRING::from(config::LAN_PIPE);
    let pipe_permits = Arc::new(AtomicUsize::new(0));
    loop {
        let pipe = unsafe {
            CreateNamedPipeW(
                &pipe_name,
                PIPE_ACCESS_DUPLEX | FILE_FLAG_OVERLAPPED,
                PIPE_TYPE_BYTE | PIPE_READMODE_BYTE | PIPE_WAIT | PIPE_REJECT_REMOTE_CLIENTS,
                PIPE_UNLIMITED_INSTANCES,
                64 * 1024,
                64 * 1024,
                PIPE_IO_TIMEOUT_MS,
                None,
            )
        };
        if pipe.is_invalid() {
            log!("⚠ 创建局域网控制管道失败，1 秒后重试");
            std::thread::sleep(Duration::from_secs(1));
            continue;
        }
        if !connect_pipe_overlapped(pipe) {
            unsafe {
                let _ = CloseHandle(pipe);
            }
            continue;
        }
        let Some(permit) = AcceptPermit::try_acquire(&pipe_permits, MAX_PIPE_CLIENTS) else {
            unsafe {
                let _ = DisconnectNamedPipe(pipe);
                let _ = CloseHandle(pipe);
            }
            continue;
        };
        let raw_pipe = pipe.0 as usize;
        std::thread::spawn(move || {
            let _permit = permit;
            let pipe = HANDLE(raw_pipe as *mut _);
            handle_pipe_client(lan, pipe);
            unsafe {
                let _ = DisconnectNamedPipe(pipe);
                let _ = CloseHandle(pipe);
            }
        });
    }
}

fn connect_pipe_overlapped(pipe: HANDLE) -> bool {
    let Ok(event) = (unsafe { CreateEventW(None, true, false, None) }) else {
        return false;
    };
    let mut ov = OVERLAPPED { hEvent: event, ..Default::default() };
    let ok = match unsafe { ConnectNamedPipe(pipe, Some(&mut ov)) } {
        Ok(()) => true,
        Err(_) => match unsafe { GetLastError() } {
            ERROR_PIPE_CONNECTED => true,
            ERROR_IO_PENDING => {
                let waited = unsafe { WaitForSingleObject(event, INFINITE) };
                if waited == WAIT_OBJECT_0 {
                    let mut dummy = 0u32;
                    unsafe { GetOverlappedResult(pipe, &ov, &mut dummy, false) }.is_ok()
                } else {
                    false
                }
            }
            _ => false,
        },
    };
    unsafe {
        let _ = CloseHandle(event);
    }
    ok
}

fn read_pipe_timeout(pipe: HANDLE, buf: &mut [u8], timeout_ms: u32) -> Option<usize> {
    let event = unsafe { CreateEventW(None, true, false, None) }.ok()?;
    let mut ov = OVERLAPPED { hEvent: event, ..Default::default() };
    let mut read = 0u32;
    let res = match unsafe { ReadFile(pipe, Some(buf), None, Some(&mut ov)) } {
        Ok(()) => unsafe { GetOverlappedResult(pipe, &ov, &mut read, false) }.ok().map(|()| read as usize),
        Err(_) if unsafe { GetLastError() } == ERROR_IO_PENDING => {
            if unsafe { WaitForSingleObject(event, timeout_ms) } == WAIT_OBJECT_0 {
                unsafe { GetOverlappedResult(pipe, &ov, &mut read, false) }.ok().map(|()| read as usize)
            } else {
                unsafe {
                    let _ = CancelIoEx(pipe, Some(&ov));
                    let _ = GetOverlappedResult(pipe, &ov, &mut read, true);
                }
                None
            }
        }
        Err(_) => None,
    };
    unsafe {
        let _ = CloseHandle(event);
    }
    res
}

fn write_pipe_timeout(pipe: HANDLE, data: &[u8], timeout_ms: u32) -> bool {
    let Ok(event) = (unsafe { CreateEventW(None, true, false, None) }) else {
        return false;
    };
    let mut ov = OVERLAPPED { hEvent: event, ..Default::default() };
    let mut written = 0u32;
    let ok = match unsafe { WriteFile(pipe, Some(data), None, Some(&mut ov)) } {
        Ok(()) => unsafe { GetOverlappedResult(pipe, &ov, &mut written, false) }.is_ok() && written as usize == data.len(),
        Err(_) if unsafe { GetLastError() } == ERROR_IO_PENDING => {
            if unsafe { WaitForSingleObject(event, timeout_ms) } == WAIT_OBJECT_0 {
                unsafe { GetOverlappedResult(pipe, &ov, &mut written, false) }.is_ok() && written as usize == data.len()
            } else {
                unsafe {
                    let _ = CancelIoEx(pipe, Some(&ov));
                    let _ = GetOverlappedResult(pipe, &ov, &mut written, true);
                }
                false
            }
        }
        Err(_) => false,
    };
    unsafe {
        let _ = CloseHandle(event);
    }
    ok
}

fn handle_pipe_client(lan: &'static Lan, pipe: HANDLE) {
    let deadline = Instant::now() + Duration::from_millis(PIPE_IO_TIMEOUT_MS as u64);
    let mut buf = Vec::with_capacity(1024);
    let mut chunk = [0u8; 4096];
    let mut got_line = false;
    while buf.len() < 64 * 1024 {
        let rem = deadline.saturating_duration_since(Instant::now()).as_millis() as u32;
        if rem == 0 {
            return;
        }
        let Some(read) = read_pipe_timeout(pipe, &mut chunk, rem) else {
            return;
        };
        if read == 0 {
            break;
        }
        buf.extend_from_slice(&chunk[..read]);
        if let Some(pos) = buf.iter().position(|&b| b == b'\n') {
            buf.truncate(pos);
            got_line = true;
            break;
        }
    }
    if !got_line && buf.is_empty() {
        return;
    }
    let resp = match serde_json::from_slice::<LanPipeReq>(&buf) {
        Ok(req) => handle_pipe_req(lan, req),
        Err(_) => LanPipeResp { ok: false, error: "指令格式不对".into(), ..Default::default() },
    };
    if let Ok(mut out) = serde_json::to_vec(&resp) {
        out.push(b'\n');
        if write_pipe_timeout(pipe, &out, PIPE_IO_TIMEOUT_MS) {
            // 正常客户端读完响应后会立刻关闭句柄（<1ms 返回 EOF/BrokenPipe）；卡死的客户端最多等 500ms 后强拆，
            // 避免阻塞式 FlushFileBuffers 永久占死管道与工作线程
            let mut drain = [0u8; 1];
            let _ = read_pipe_timeout(pipe, &mut drain, 500);
        }
    }
}

#[cfg(test)]
pub fn handle_pipe_req_bytes(req_bytes: &[u8]) -> Option<LanPipeReq> {
    serde_json::from_slice::<LanPipeReq>(req_bytes).ok()
}

fn handle_pipe_req(lan: &'static Lan, req: LanPipeReq) -> LanPipeResp {
    match req {
        LanPipeReq::OpenPair => {
            listen(lan);
            *lan.pair_alive_at.lock().unwrap_or_else(|e| e.into_inner()) = config::now_secs();
            let fresh = lan
                .pair
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .is_none_or(|(_, exp)| *exp <= config::now_secs() + PAIR_RENEW_SECS);
            if fresh {
                new_code(lan);
            }
            pipe_snapshot(lan, true)
        }
        LanPipeReq::RenewPair => {
            listen(lan);
            *lan.pair_alive_at.lock().unwrap_or_else(|e| e.into_inner()) = config::now_secs();
            let renew = lan
                .pair
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .as_ref()
                .is_none_or(|(_, exp)| exp.saturating_sub(config::now_secs()) < PAIR_RENEW_SECS);
            if renew {
                new_code(lan);
            }
            pipe_snapshot(lan, true)
        }
        LanPipeReq::ClosePair => {
            close_pairing(lan);
            pipe_snapshot(lan, false)
        }
        LanPipeReq::RemovePhone { id } => {
            remove_phones(lan, &[id]);
            refresh_status();
            pipe_snapshot(lan, false)
        }
    }
}

fn pipe_snapshot(lan: &Lan, with_pair: bool) -> LanPipeResp {
    let (pair_code, pair_expires) = if with_pair {
        lan.pair.lock().unwrap_or_else(|e| e.into_inner()).clone().unwrap_or_default()
    } else {
        (String::new(), 0)
    };
    let error = state::status().lan.error;
    LanPipeResp {
        ok: true,
        pc_id: lan.identity.pc_id().to_string(),
        fingerprint: lan.identity.fingerprint(),
        port: *lan.port.lock().unwrap_or_else(|e| e.into_inner()),
        addrs: lan.addrs.lock().unwrap_or_else(|e| e.into_inner()).clone(),
        bt_addr: crate::btpair::qr_addr(),
        pair_code,
        pair_expires,
        error,
    }
}

/// 解除绑定这些手机；已经删掉的跳过（界面每次都把没确认删掉的写上）
fn remove_phones(lan: &Lan, ids: &[String]) {
    let phones = lan.pairings.phones();
    for id in ids {
        let Some(phone) = phones.iter().find(|p| &p.id == id) else { continue };
        match lan.pairings.remove(id) {
            Ok(()) => {
                log!("✂ 解除绑定了手机：{}", phone.name);
                link::drop_lan_phone(id);
            }
            Err(e) => log!("⚠ 解除绑定没成功：{e}"),
        }
    }
}

fn new_code(lan: &Lan) {
    let code = lan.pairings.new_pair_code();
    // 蓝牙扫码配对用同一个码当口令（二维码里的 bc）
    crate::btpair::open(&code);
    *lan.pair.lock().unwrap() = Some((code, config::now_secs() + PAIR_SECS));
    refresh_status();
}

/// 把局域网的情况写进 status.json
pub fn refresh_status() {
    let Some(lan) = LAN.get() else { return };
    let online = link::lan_phone();
    let phones: Vec<LanPhone> = lan
        .pairings
        .phones()
        .into_iter()
        .map(|p| LanPhone {
            online: online.as_deref() == Some(p.id.as_str()),
            id: p.id,
            name: p.name,
            model: p.model,
            paired_at: p.paired_at,
            last_seen: p.last_seen,
        })
        .collect();
    let just = lan.just_paired.lock().unwrap_or_else(|e| e.into_inner()).clone();
    let listening = lan.listening.load(Ordering::SeqCst);
    let port = *lan.port.lock().unwrap_or_else(|e| e.into_inner());
    let addrs = lan.addrs.lock().unwrap_or_else(|e| e.into_inner()).clone();
    let bt_addr = crate::btpair::qr_addr();
    state::update_status(|s| {
        s.lan.listening = listening;
        s.lan.port = port;
        s.lan.addrs = addrs;
        s.lan.pc_id = lan.identity.pc_id().to_string();
        s.lan.fingerprint = lan.identity.fingerprint();
        // 一次性配对码绝不以明文落盘到 status.json（只经命名管道内存传给界面）
        s.lan.pair_code.clear();
        s.lan.pair_expires = 0;
        s.lan.just_paired = just.0;
        s.lan.just_paired_at = just.1;
        s.lan.just_paired_via = just.2.to_string();
        s.lan.bt_addr = bt_addr;
        s.lan.phones = phones;
    });
}

/// 手机扫码用蓝牙配对上了（btpair 核对过口令）：主界面关掉二维码、提示一声
pub fn bt_paired(name: &str) {
    let Some(lan) = LAN.get() else { return };
    *lan.just_paired.lock().unwrap() = (name.to_string(), config::now_secs(), "bt");
    refresh_status();
}

/// 这部手机还绑定着（解除了、重新扫码换了编号就是 false）
pub fn known_phone(id: &str) -> bool {
    LAN.get().is_some_and(|l| l.pairings.phones().iter().any(|p| p.id == id))
}

/// 这台电脑的局域网编号（还没读出来是空的）
pub fn pc_id() -> String {
    LAN.get().map(|l| l.identity.pc_id().to_string()).unwrap_or_default()
}

/// 告诉连着的手机现在的地址（蓝牙连着也发：手机靠它更新记着的局域网地址，IP 变了也不用重新扫码）
pub fn send_info() {
    if let Some(info) = info() {
        link::send_to_phone(&info);
    }
}

/// 发给手机的地址消息；没在监听是 None
pub fn info() -> Option<serde_json::Value> {
    let lan = LAN.get()?;
    if !lan.listening.load(Ordering::SeqCst) {
        return None;
    }
    Some(json!({
        "t": "lan",
        "pc": lan.identity.pc_id(),
        "addrs": *lan.addrs.lock().unwrap(),
        "port": *lan.port.lock().unwrap(),
        "fp": lan.identity.fingerprint(),
    }))
}

/// 有线、无线网卡上的 IPv4 地址：跳过虚拟网卡（代理软件的 TUN、Hyper-V、VMware、VPN），有网关的排前面
pub fn local_addrs() -> Vec<String> {
    use windows::Win32::NetworkManagement::IpHelper::{
        GetAdaptersAddresses, GAA_FLAG_INCLUDE_GATEWAYS, GAA_FLAG_SKIP_ANYCAST, GAA_FLAG_SKIP_DNS_SERVER, GAA_FLAG_SKIP_MULTICAST,
        IP_ADAPTER_ADDRESSES_LH,
    };
    use windows::Win32::NetworkManagement::Ndis::IfOperStatusUp;
    use windows::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};

    const IF_TYPE_ETHERNET: u32 = 6;
    const IF_TYPE_WIFI: u32 = 71;
    let flags = GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_MULTICAST | GAA_FLAG_SKIP_DNS_SERVER;
    let mut size: u32 = 32 * 1024;
    let mut buf: Vec<u64> = Vec::new();
    for _ in 0..3 {
        buf = vec![0u64; (size as usize).div_ceil(8)];
        let rc = unsafe { GetAdaptersAddresses(AF_INET.0 as u32, flags, None, Some(buf.as_mut_ptr() as *mut IP_ADAPTER_ADDRESSES_LH), &mut size) };
        if rc == 0 {
            break;
        }
        if rc != 111 {
            // 111 = ERROR_BUFFER_OVERFLOW：size 已经改成要的大小，再来一次
            return Vec::new();
        }
    }
    let mut found: Vec<(bool, String)> = Vec::new();
    let mut p = buf.as_ptr() as *const IP_ADAPTER_ADDRESSES_LH;
    unsafe {
        while !p.is_null() {
            let a = &*p;
            p = a.Next;
            if a.OperStatus != IfOperStatusUp || (a.IfType != IF_TYPE_ETHERNET && a.IfType != IF_TYPE_WIFI) {
                continue;
            }
            let desc = a.Description.to_string().unwrap_or_default().to_lowercase();
            let has_gateway = !a.FirstGatewayAddress.is_null();
            // 用了 Hyper-V「外部虚拟交换机」的电脑，真正的地址在这块虚拟网卡上（有网关）；
            // 没网关的那种是 Default Switch 之类的内部网络，照样跳过
            let external_switch = has_gateway && desc.contains("hyper-v virtual ethernet adapter");
            if !external_switch
                && ["virtual", "vmware", "hyper-v", "tap-", "tap ", "wireguard", "tunnel", "vpn", "loopback", "wintun", "meta"]
                    .iter()
                    .any(|w| desc.contains(w))
            {
                continue;
            }
            let mut u = a.FirstUnicastAddress;
            while !u.is_null() {
                let sa = (*u).Address.lpSockaddr;
                if !sa.is_null() && (*sa).sa_family == AF_INET {
                    let sin = &*(sa as *const SOCKADDR_IN);
                    let ip = Ipv4Addr::from(u32::from_be(sin.sin_addr.S_un.S_addr));
                    if !ip.is_loopback() && !ip.is_link_local() && !ip.is_unspecified() {
                        found.push((has_gateway, ip.to_string()));
                    }
                }
                u = (*u).Next;
            }
        }
    }
    found.sort_by_key(|(gw, _)| !*gw);
    let mut out: Vec<String> = Vec::new();
    for (_, ip) in found {
        if !out.contains(&ip) {
            out.push(ip);
        }
    }
    out.truncate(4);
    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::Ipv4Addr;

    #[test]
    fn auth_limiter_bans_and_expires() {
        let mut limiter = AuthLimiter::default();
        let ip = IpAddr::V4(Ipv4Addr::new(192, 168, 1, 50));
        let t0 = Instant::now();
        for _ in 0..=AUTH_FAIL_LIMIT {
            assert!(limiter.allow(ip, t0));
            limiter.record_failure(ip, t0);
        }
        assert!(!limiter.allow(ip, t0 + Duration::from_secs(10)));
        assert!(limiter.allow(ip, t0 + AUTH_BAN_DURATION + Duration::from_secs(1)));
        limiter.record_success(ip);
        assert!(limiter.allow(ip, t0));
    }

    #[test]
    fn accept_permit_enforces_limit_and_releases() {
        let counter = Arc::new(AtomicUsize::new(0));
        let p1 = AcceptPermit::try_acquire(&counter, 2).unwrap();
        let p2 = AcceptPermit::try_acquire(&counter, 2).unwrap();
        assert!(AcceptPermit::try_acquire(&counter, 2).is_none());
        drop(p1);
        assert!(AcceptPermit::try_acquire(&counter, 2).is_some());
        drop(p2);
        assert_eq!(counter.load(Ordering::Relaxed), 0);
    }

    #[test]
    fn pipe_request_round_trip() {
        let json = serde_json::to_vec(&LanPipeReq::RemovePhone { id: "abc".into() }).unwrap();
        assert_eq!(handle_pipe_req_bytes(&json), Some(LanPipeReq::RemovePhone { id: "abc".into() }));
        assert!(handle_pipe_req_bytes(b"not-json").is_none());
    }
}
