//! 局域网连接的界面：设置页里绑定过的手机、扫码绑定的二维码弹窗、首页显示现在走哪种连接。
//!
//! 一次性配对码由后台（SuanNIAO-core.exe）通过本地命名管道直接传给主界面（不落盘 status.json），
//! 主界面据此画二维码；手机扫码绑定上以后，后台在状态里记下 justPaired，界面看到就关掉二维码、提示一声。

use std::collections::HashSet;
use std::sync::{mpsc, OnceLock};
use std::time::{Duration, Instant};

use slint::{Image, ModelRc, Rgba8Pixel, SharedPixelBuffer, VecModel};
use suanniao_config::{self as config, LanPipeReq, LanPipeResp, Status};
use windows::core::HSTRING;
use windows::Win32::Foundation::{
    CloseHandle, GetLastError, ERROR_IO_PENDING, ERROR_PIPE_BUSY, GENERIC_READ, GENERIC_WRITE, HANDLE, WAIT_OBJECT_0,
};
use windows::Win32::Storage::FileSystem::{
    CreateFileW, ReadFile, WriteFile, FILE_ATTRIBUTE_NORMAL, FILE_FLAG_OVERLAPPED, FILE_SHARE_NONE, OPEN_EXISTING,
};
use windows::Win32::System::IO::{CancelIoEx, GetOverlappedResult, OVERLAPPED};
use windows::Win32::System::Pipes::WaitNamedPipeW;
use windows::Win32::System::Threading::{CreateEventW, WaitForSingleObject};

use crate::{AppWindow, LanPhoneRow};

const PIPE_TIMEOUT_MS: u32 = 3000;

#[derive(Default)]
pub struct LanUi {
    /// 二维码开着，打开的时刻（Unix 秒）：这之后的 justPaired 才算这次扫的
    open_at: Option<u64>,
    /// 打开/关闭二维码的代数：旧后台请求回来时若代数不匹配则丢弃
    pair_gen: u64,
    /// 是否正有 OpenPair / RenewPair 请求在后台线程执行
    pair_inflight: bool,
    /// 从命名管道拿到的最新配对信息（含一次性 pair_code）
    pair: Option<LanPipeResp>,
    /// 画着的二维码里的内容，没变就不重画
    payload: String,
    /// 设置页的手机列表，没变就不换模型
    phones: Vec<LanPhoneRow>,
    /// 点了「解除绑定」、后台还没删掉的手机：从视图中先拿掉并重试请求
    removing: Vec<String>,
    /// 正有 RemovePhone 请求在后台线程执行的手机 id
    remove_inflight: HashSet<String>,
    /// 上次和后台通信的时刻（用于 30 秒续期或重试）
    sent_at: u64,
}

/// 二维码里的内容：手机扫到以后认这个格式
/// `suanniao://pair?v=1&pc=电脑编号&n=电脑名&a=地址1,地址2&p=端口&fp=证书指纹&c=配对码&bt=蓝牙地址`
fn payload(status: &Status, pair: &LanPipeResp) -> Option<String> {
    let pc_id = if pair.pc_id.is_empty() { &status.lan.pc_id } else { &pair.pc_id };
    let fp = if pair.fingerprint.is_empty() { &status.lan.fingerprint } else { &pair.fingerprint };
    let port = if pair.port != 0 { pair.port } else { status.lan.port };
    let addrs = if pair.addrs.is_empty() { &status.lan.addrs } else { &pair.addrs };
    let bt_addr = if pair.bt_addr.is_empty() { &status.lan.bt_addr } else { &pair.bt_addr };
    if pair.pair_code.is_empty() || port == 0 || fp.is_empty() || (addrs.is_empty() && bt_addr.is_empty()) {
        return None;
    }
    let host = std::env::var("COMPUTERNAME").unwrap_or_default();
    let mut text = format!(
        "suanniao://pair?v=1&pc={}&n={}&a={}&p={}&fp={}&c={}",
        encode(pc_id),
        encode(host.trim()),
        encode(&addrs.join(",")),
        port,
        encode(fp),
        encode(&pair.pair_code)
    );
    if !bt_addr.is_empty() {
        text.push_str(&format!("&bt={}", encode(bt_addr)));
    }
    Some(text)
}

/// 网址里的百分号编码（字母数字和 -._~ 原样，其余按 UTF-8 字节编码）
fn encode(s: &str) -> String {
    let mut out = String::new();
    for b in s.bytes() {
        if b.is_ascii_alphanumeric() || b"-._~,:".contains(&b) {
            out.push(b as char);
        } else {
            out.push_str(&format!("%{b:02X}"));
        }
    }
    out
}

/// 画二维码：黑块白底，四周留 2 格白边，每格整数个像素
fn qr_image(text: &str) -> Option<Image> {
    let code = qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::M).ok()?;
    let width = code.width();
    let colors = code.to_colors();
    let quiet = 2;
    let cells = width + quiet * 2;
    let scale = (480 / cells).max(2);
    let side = (cells * scale) as u32;
    let mut buffer = SharedPixelBuffer::<Rgba8Pixel>::new(side, side);
    let pixels = buffer.make_mut_slice();
    for (i, pixel) in pixels.iter_mut().enumerate() {
        let (x, y) = (i % side as usize / scale, i / side as usize / scale);
        let dark = x >= quiet
            && y >= quiet
            && x < quiet + width
            && y < quiet + width
            && colors[(y - quiet) * width + (x - quiet)] == qrcode::Color::Dark;
        let v = if dark { 0 } else { 255 };
        *pixel = Rgba8Pixel { r: v, g: v, b: v, a: 255 };
    }
    Some(Image::from_rgba8(buffer))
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

fn pipe_call(req: &LanPipeReq) -> Option<LanPipeResp> {
    let pipe_name = HSTRING::from(config::LAN_PIPE);
    let mut handle: Option<HANDLE> = None;
    for attempt in 0..2 {
        match unsafe {
            CreateFileW(
                &pipe_name,
                GENERIC_READ.0 | GENERIC_WRITE.0,
                FILE_SHARE_NONE,
                None,
                OPEN_EXISTING,
                FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OVERLAPPED,
                None,
            )
        } {
            Ok(h) if !h.is_invalid() => {
                handle = Some(h);
                break;
            }
            _ if attempt == 0 && unsafe { GetLastError() } == ERROR_PIPE_BUSY => {
                let _ = unsafe { WaitNamedPipeW(&pipe_name, 500) };
            }
            _ => return None,
        }
    }
    let pipe = handle?;
    let mut out = serde_json::to_vec(req).ok()?;
    out.push(b'\n');
    let mut resp = None;
    if write_pipe_timeout(pipe, &out, PIPE_TIMEOUT_MS) {
        let deadline = Instant::now() + Duration::from_millis(PIPE_TIMEOUT_MS as u64);
        let mut buf = Vec::with_capacity(1024);
        let mut chunk = [0u8; 4096];
        while buf.len() < 64 * 1024 {
            let rem = deadline.saturating_duration_since(Instant::now()).as_millis() as u32;
            if rem == 0 {
                break;
            }
            let Some(read) = read_pipe_timeout(pipe, &mut chunk, rem) else {
                break;
            };
            if read == 0 {
                break;
            }
            buf.extend_from_slice(&chunk[..read]);
            if let Some(pos) = buf.iter().position(|&b| b == b'\n') {
                buf.truncate(pos);
                break;
            }
        }
        resp = serde_json::from_slice::<LanPipeResp>(&buf).ok();
    }
    unsafe {
        let _ = CloseHandle(pipe);
    }
    resp
}

enum PipeJob {
    Pair { gen: u64, req: LanPipeReq },
    ClosePair,
    RemovePhone { id: String },
}

static PIPE_TX: OnceLock<mpsc::Sender<PipeJob>> = OnceLock::new();

fn pipe_worker() -> &'static mpsc::Sender<PipeJob> {
    PIPE_TX.get_or_init(|| {
        let (tx, rx) = mpsc::channel::<PipeJob>();
        let _ = std::thread::Builder::new().name("lan-pipe-ui".into()).spawn(move || {
            while let Ok(job) = rx.recv() {
                match job {
                    PipeJob::Pair { gen, req } => {
                        let resp = pipe_call(&req);
                        let _ = slint::invoke_from_event_loop(move || {
                            crate::with_ctx(|ctx| ctx.on_lan_pair_resp(gen, resp));
                        });
                    }
                    PipeJob::ClosePair => {
                        let _ = pipe_call(&LanPipeReq::ClosePair);
                    }
                    PipeJob::RemovePhone { id } => {
                        let _ = pipe_call(&LanPipeReq::RemovePhone { id: id.clone() });
                        let _ = slint::invoke_from_event_loop(move || {
                            crate::with_ctx(|ctx| ctx.on_lan_remove_done(id));
                        });
                    }
                }
            }
        });
        tx
    })
}

fn spawn_pair_call(gen: u64, req: LanPipeReq) {
    let _ = pipe_worker().send(PipeJob::Pair { gen, req });
}

fn spawn_close_call() {
    let _ = pipe_worker().send(PipeJob::ClosePair);
}

fn spawn_remove_call(id: String) {
    let _ = pipe_worker().send(PipeJob::RemovePhone { id });
}

fn ago(secs: u64) -> String {
    let now = config::now_secs();
    let d = now.saturating_sub(secs);
    match d {
        _ if secs == 0 => "没连过".into(),
        0..=59 => "刚刚".into(),
        60..=3599 => format!("{} 分钟前", d / 60),
        3600..=86399 => format!("{} 小时前", d / 3600),
        _ => format!("{} 天前", d / 86400),
    }
}

impl LanUi {
    /// 「显示二维码」（命名管道通信放在后台线程，不阻塞 Slint UI 线程）
    pub fn open(&mut self, ui: &AppWindow) {
        self.open_at = Some(config::now_secs());
        self.pair_gen = self.pair_gen.wrapping_add(1);
        self.pair_inflight = true;
        self.pair = None;
        self.payload.clear();
        ui.set_lan_qr_ready(false);
        ui.set_lan_addr_text("".into());
        ui.set_lan_qr_note("".into());
        ui.set_lan_open(true);
        self.sent_at = config::now_secs();
        spawn_pair_call(self.pair_gen, LanPipeReq::OpenPair);
    }

    /// 关掉二维码：配对码随之作废（后台线程异步通知，不阻塞 UI）
    pub fn close(&mut self, ui: &AppWindow) {
        if self.open_at.take().is_some() {
            self.pair_gen = self.pair_gen.wrapping_add(1);
            self.pair_inflight = false;
            self.pair = None;
            self.sent_at = config::now_secs();
            spawn_close_call();
        }
        ui.set_lan_open(false);
    }

    pub fn remove(&mut self, id: &str) {
        if !self.removing.iter().any(|r| r == id) {
            self.removing.push(id.to_string());
        }
        if self.remove_inflight.insert(id.to_string()) {
            spawn_remove_call(id.to_string());
        }
    }

    pub fn on_pair_resp(&mut self, gen: u64, resp: Option<LanPipeResp>) {
        if gen != self.pair_gen {
            return;
        }
        self.pair_inflight = false;
        if self.open_at.is_some() {
            if let Some(resp) = resp {
                self.pair = Some(resp);
            }
        }
    }

    pub fn on_remove_done(&mut self, id: &str) {
        self.remove_inflight.remove(id);
    }

    /// 每秒读完状态调一次；扫码绑定成功时返回提示语
    pub fn refresh(&mut self, ui: &AppWindow, running: bool, status: &Status) -> Option<String> {
        let lan = &status.lan;
        // 后台删掉了的就不用再说了（后台没运行时状态是旧的，先留着）
        if running && !self.removing.is_empty() {
            self.removing.retain(|id| lan.phones.iter().any(|p| &p.id == id));
            for id in self.removing.clone() {
                if self.remove_inflight.insert(id.clone()) {
                    spawn_remove_call(id);
                }
            }
        }
        let links: Vec<&str> = status.links.iter().map(|k| if k == "lan" { "局域网" } else { "蓝牙" }).collect();
        ui.set_link_kind(if status.connected && running { links.join(" + ").into() } else { "".into() });
        ui.set_lan_online(status.connected && running && status.links.iter().any(|k| k == "lan"));
        ui.set_bt_online(status.connected && running && status.links.iter().any(|k| k == "bt"));
        ui.set_lan_error(if running { lan.error.as_str().into() } else { "".into() });

        let phones: Vec<LanPhoneRow> = lan
            .phones
            .iter()
            .filter(|p| !self.removing.contains(&p.id)) // 点了就先从列表里拿掉，不等后台
            .map(|p| LanPhoneRow {
                id: p.id.as_str().into(),
                name: if p.name.is_empty() { "手机".into() } else { p.name.as_str().into() },
                detail: if p.online && running {
                    format!("{} · 正用局域网连着", p.model).into()
                } else {
                    format!("{} · 局域网 · 上次连接 {}", p.model, ago(p.last_seen.max(p.paired_at))).into()
                },
                online: p.online,
            })
            .collect();
        if phones != self.phones {
            self.phones = phones.clone();
            ui.set_lan_phones(ModelRc::new(VecModel::from(phones)));
        }

        let open_at = self.open_at?;
        if !running {
            ui.set_lan_qr_ready(false);
            ui.set_lan_addr_text("".into());
            ui.set_lan_qr_note("蒜鸟后台没在运行，二维码出不来。".into());
            return None;
        }
        if !lan.just_paired.is_empty() && lan.just_paired_at >= open_at {
            self.close(ui);
            return Some(if lan.just_paired_via == "bt" {
                format!("已用蓝牙配对「{}」，以后会自动连上", lan.just_paired)
            } else {
                format!("已绑定「{}」，同一个网络里会自动连上", lan.just_paired)
            });
        }
        // 还没拿到配对码时每 2 秒重试一次；拿到后每 30 秒续期一次，同时告诉后台界面还开着
        let now = config::now_secs();
        let need_pair = self.pair.as_ref().is_none_or(|p| p.pair_code.is_empty());
        let resend = if need_pair { 2 } else { 30 };
        if !self.pair_inflight && now >= self.sent_at + resend {
            self.sent_at = now;
            self.pair_inflight = true;
            let req = if need_pair { LanPipeReq::OpenPair } else { LanPipeReq::RenewPair };
            spawn_pair_call(self.pair_gen, req);
        }
        let pair_snapshot = self.pair.clone().unwrap_or_default();
        match payload(status, &pair_snapshot) {
            Some(text) => {
                if text != self.payload {
                    match qr_image(&text) {
                        Some(image) => {
                            ui.set_lan_qr(image);
                            ui.set_lan_qr_ready(true);
                        }
                        None => ui.set_lan_qr_ready(false),
                    }
                    self.payload = text;
                }
                let addrs = if pair_snapshot.addrs.is_empty() { &lan.addrs } else { &pair_snapshot.addrs };
                let port = if pair_snapshot.port != 0 { pair_snapshot.port } else { lan.port };
                let bt_addr = if pair_snapshot.bt_addr.is_empty() { &lan.bt_addr } else { &pair_snapshot.bt_addr };
                let bt = !bt_addr.is_empty();
                ui.set_lan_addr_text(
                    match (bt, addrs.is_empty()) {
                        (true, true) => "这台电脑没连网：只能用蓝牙配对".to_string(),
                        (true, false) => format!("蓝牙 · 局域网 {} · 端口 {}", addrs.join("、"), port),
                        _ => format!("局域网 {} · 端口 {}", addrs.join("、"), port),
                    }
                    .into(),
                );
                let left = pair_snapshot.pair_expires.saturating_sub(config::now_secs()).div_ceil(60).max(1);
                ui.set_lan_qr_note(
                    if bt {
                        format!(
                            "蓝牙：手机上点「配对」就好，电脑自动同意。局域网：两边要连同一个网络。{left} 分钟内有效，会自动换新的。"
                        )
                    } else {
                        format!(
                            "两边要连同一个网络。二维码只能用一次，{left} 分钟内有效。连不上：看看防火墙，或 Wi-Fi 是否开了「设备隔离」（访客网络常这样）。"
                        )
                    }
                    .into(),
                );
            }
            None => {
                ui.set_lan_qr_ready(false);
                if !lan.error.is_empty() {
                    ui.set_lan_addr_text("".into());
                    ui.set_lan_qr_note(lan.error.as_str().into());
                } else if !pair_snapshot.error.is_empty() {
                    ui.set_lan_addr_text("".into());
                    ui.set_lan_qr_note(pair_snapshot.error.as_str().into());
                } else if lan.listening && lan.addrs.is_empty() {
                    ui.set_lan_addr_text("".into());
                    ui.set_lan_qr_note("这台电脑没连网，连上后二维码会自动出来。".into());
                }
            }
        }
        None
    }
}
