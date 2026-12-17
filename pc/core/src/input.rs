//! 模拟鼠标键盘。指针用 SetCursorPos 按物理像素精确移动，点击、滚轮、按键、文字用 SendInput。
//!
//! 蓝牙送消息时快时慢，直接照着走指针会一顿一跳。所以触控板的移动按手机上手指移动的时间匀速回放
//! （见 playout.rs），由回放线程每 1 ms 走一步。
//!
//! 按键「直通」（手机上按住、电脑上就一直按着）：每个键按引用计数管理，两个手机按键共用同一个修饰键时
//! 最后一个松开才抬起；非修饰键像实体键盘一样 400 ms 后每 80 ms 补发一次按下（修饰键、媒体键不补发，音量加减补发）。
//! 断线、息屏、看门狗超时、改配置、暂停、退出时 release_all 把按着的鼠标键和键盘键都松开。

use std::collections::HashMap;
use std::mem::size_of;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Condvar, LazyLock, Mutex, OnceLock};
use std::time::{Duration, Instant};

use windows::core::PCWSTR;
use windows::Win32::Foundation::{CloseHandle, HANDLE, POINT, RECT};
use windows::Win32::Graphics::Gdi::{GetMonitorInfoW, MonitorFromRect, MONITORINFO, MONITOR_DEFAULTTONEAREST};
use windows::Win32::System::Threading::{
    CreateWaitableTimerExW, SetWaitableTimer, WaitForSingleObject, CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS,
};
use windows::Win32::UI::Input::KeyboardAndMouse::*;
use windows::Win32::UI::WindowsAndMessaging::{
    GetClipCursor, GetCursorInfo, GetCursorPos, GetSystemMetrics, SetCursorPos, CURSORINFO, CURSOR_SHOWING, SM_CXVIRTUALSCREEN,
    SM_CYVIRTUALSCREEN,
};

use crate::playout::{Playout, Tuning};

/// 写进 dwExtraInfo，标记本程序注入的输入。
const INJECT_TAG: usize = 0x5050_4144;

/// MapVirtualKey 不一定报得出扩展键，这些键要带 EXTENDEDKEY 标志，否则方向键可能被当成小键盘、
/// 媒体键（包括 MediaStop）可能不起作用。
const EXTENDED_VK: [u16; 22] = [
    0x21, 0x22, 0x23, 0x24, 0x25, 0x26, 0x27, 0x28, 0x2D, 0x2E, 0x5B, 0x5C, 0x5D, 0xA3, 0xA5, 0xAD, 0xAE, 0xAF,
    0xB0, 0xB1, 0xB2, 0xB3,
];

/// 不足 1 像素的移动先攒着。
static FRACTION: Mutex<(f64, f64)> = Mutex::new((0.0, 0.0));
/// 收到了但还没放完的移动，由回放线程匀速走掉。
static PLAYOUT: LazyLock<Mutex<Playout>> = LazyLock::new(|| Mutex::new(Playout::new(Tuning::default())));
static WAKE: Condvar = Condvar::new();
static PLAYER: OnceLock<()> = OnceLock::new();
static SMOOTHING: AtomicBool = AtomicBool::new(true);
/// 比屏幕刷新快得多，每帧走的距离才均匀
const PLAY_TICK: Duration = Duration::from_millis(1);
/// 回放用的时钟（ms）
static EPOCH: LazyLock<Instant> = LazyLock::new(Instant::now);
/// 手机上按住还没松开的鼠标键，断线或退出时替它松开。
static HELD: Mutex<Vec<Button>> = Mutex::new(Vec::new());

#[derive(Clone, Copy, PartialEq, Debug)]
pub enum Button {
    Left,
    Right,
    Middle,
    /// 侧键：后退（XBUTTON1）
    Back,
    /// 侧键：前进（XBUTTON2）
    Forward,
}

impl Button {
    pub fn parse(name: &str) -> Option<Self> {
        match name {
            "left" => Some(Self::Left),
            "right" => Some(Self::Right),
            "middle" => Some(Self::Middle),
            "back" => Some(Self::Back),
            "forward" => Some(Self::Forward),
            _ => None,
        }
    }

    /// （按下标志，松开标志，mouseData）
    fn flags(self) -> (MOUSE_EVENT_FLAGS, MOUSE_EVENT_FLAGS, i32) {
        match self {
            Self::Left => (MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP, 0),
            Self::Right => (MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP, 0),
            Self::Middle => (MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP, 0),
            Self::Back => (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 1),
            Self::Forward => (MOUSEEVENTF_XDOWN, MOUSEEVENTF_XUP, 2),
        }
    }
}

/// 按物理像素移动指针，否则 150% 缩放下坐标会被系统换算，移动变粗糙。
pub fn enable_dpi_awareness() {
    use windows::Win32::UI::HiDpi::{SetProcessDpiAwarenessContext, DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2};
    unsafe {
        let _ = SetProcessDpiAwarenessContext(DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2);
    }
}

static LAST_BLOCKED_SECS: AtomicU64 = AtomicU64::new(0);

fn notify_blocked() {
    let now = EPOCH.elapsed().as_secs();
    let prev = LAST_BLOCKED_SECS.load(Ordering::Relaxed);
    if now.saturating_sub(prev) < 5 && prev != 0 {
        return;
    }
    if LAST_BLOCKED_SECS.compare_exchange(prev, now.max(1), Ordering::Relaxed, Ordering::Relaxed).is_ok() {
        std::thread::spawn(|| {
            crate::link::send_to_phone(&serde_json::json!({"t": "blocked", "reason": "admin"}));
        });
    }
}

fn send(inputs: &[INPUT]) {
    if inputs.is_empty() {
        return;
    }
    if crate::trace::dry_run() {
        crate::trace::event("send", &[inputs.len() as f64]);
        return;
    }
    let sent = unsafe { SendInput(inputs, size_of::<INPUT>() as i32) };
    if sent as usize != inputs.len() {
        crate::log!(
            "⚠ 输入被系统拦截（{sent}/{}）：目标窗口可能以管理员身份运行，或电脑在锁屏/UAC 界面",
            inputs.len()
        );
        notify_blocked();
    }
}

fn mouse_input(flags: MOUSE_EVENT_FLAGS, data: i32) -> INPUT {
    INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT { dx: 0, dy: 0, mouseData: data as u32, dwFlags: flags, time: 0, dwExtraInfo: INJECT_TAG },
        },
    }
}

fn key_input(vk: u16, up: bool) -> INPUT {
    let scan = unsafe { MapVirtualKeyW(vk as u32, MAPVK_VK_TO_VSC_EX) };
    let mut flags = if up { KEYEVENTF_KEYUP } else { KEYBD_EVENT_FLAGS(0) };
    if matches!(scan >> 8, 0xE0 | 0xE1) || EXTENDED_VK.contains(&vk) {
        flags |= KEYEVENTF_EXTENDEDKEY;
    }
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT { wVk: VIRTUAL_KEY(vk), wScan: (scan & 0xFF) as u16, dwFlags: flags, time: 0, dwExtraInfo: INJECT_TAG },
        },
    }
}

fn char_input(unit: u16, up: bool) -> INPUT {
    let flags = if up { KEYEVENTF_UNICODE | KEYEVENTF_KEYUP } else { KEYEVENTF_UNICODE };
    INPUT {
        r#type: INPUT_KEYBOARD,
        Anonymous: INPUT_0 {
            ki: KEYBDINPUT { wVk: VIRTUAL_KEY(0), wScan: unit, dwFlags: flags, time: 0, dwExtraInfo: INJECT_TAG },
        },
    }
}

pub fn set_smoothing(on: bool) {
    SMOOTHING.store(on, Ordering::Relaxed);
    if !on {
        flush_motion();
    }
}

pub fn smoothing() -> bool {
    SMOOTHING.load(Ordering::Relaxed)
}

/// 触控板的移动。ts：手机上这段移动最后一个触摸点的时间（ms），按它匀速回放；旧版手机 App 不带
pub fn move_by(dx: f64, dy: f64, ts: Option<f64>) {
    if !smoothing() {
        return apply_move(dx, dy);
    }
    PLAYER.get_or_init(|| {
        std::thread::Builder::new().name("playout".into()).spawn(play_loop).expect("start playout");
    });
    let mut playout = PLAYOUT.lock().unwrap();
    playout.push(now_ms(), ts, dx, dy);
    crate::trace::event("play", &playout.stats());
    WAKE.notify_one();
}

/// 回放现在比最快送到的那条多等了多少（ms）
pub fn motion_wait() -> f64 {
    PLAYOUT.lock().unwrap().stats()[2]
}

/// 立即移动指针（按键映射里的"光标移动"用，不走平滑）。
pub fn move_now(dx: f64, dy: f64) {
    flush_motion();
    apply_move(dx, dy);
}

/// 点击、滚轮之前先把还没走完的位移一次走完，免得点在半路上。
pub fn flush_motion() {
    let mut playout = PLAYOUT.lock().unwrap();
    let (dx, dy) = playout.flush();
    apply_move(dx, dy);
}

/// 断线、重连或切换链路时重置触控板回放基线（先走完未放完的位移）。
pub fn reset_playout() {
    let mut playout = PLAYOUT.lock().unwrap();
    let (dx, dy) = playout.flush();
    playout.reset();
    drop(playout);
    apply_move(dx, dy);
    *FRACTION.lock().unwrap() = (0.0, 0.0);
}

fn now_ms() -> f64 {
    EPOCH.elapsed().as_secs_f64() * 1000.0
}

struct HiResTimer(HANDLE);

impl HiResTimer {
    fn new() -> Option<Self> {
        let handle = unsafe {
            CreateWaitableTimerExW(None, PCWSTR::null(), CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, TIMER_ALL_ACCESS.0)
        }
        .ok()?;
        if handle.is_invalid() { None } else { Some(Self(handle)) }
    }

    fn sleep_tick(&self) -> bool {
        let due: i64 = -(PLAY_TICK.as_nanos() as i64 / 100).max(1);
        unsafe {
            if SetWaitableTimer(self.0, &due, 0, None, None, false).is_ok() {
                let _ = WaitForSingleObject(self.0, 100);
                return true;
            }
        }
        false
    }
}

impl Drop for HiResTimer {
    fn drop(&mut self) {
        unsafe {
            let _ = CloseHandle(self.0);
        }
    }
}

fn play_loop() {
    let timer = HiResTimer::new();
    let mut playout = PLAYOUT.lock().unwrap();
    loop {
        while playout.is_empty() {
            playout = WAKE.wait(playout).unwrap();
        }
        let (dx, dy) = playout.take(now_ms());
        // 拿着锁走：flush_motion 插不进来，指针不会先走后面的、再走前面的
        apply_move(dx, dy);
        drop(playout);
        if !timer.as_ref().is_some_and(HiResTimer::sleep_tick) {
            std::thread::sleep(PLAY_TICK);
        }
        playout = PLAYOUT.lock().unwrap();
    }
}

/// 判断 GetClipCursor 返回的裁剪框是否是真正的游戏鼠标锁定（而不是多屏单屏裁剪或普通窗口裁剪）。
fn is_clip_mouse_lock(clip: RECT, monitor: Option<RECT>, vw: i64, vh: i64) -> bool {
    let cw = (clip.right - clip.left).max(0) as i64;
    let ch = (clip.bottom - clip.top).max(0) as i64;
    if cw <= 0 || ch <= 0 {
        return false;
    }
    if (cw * ch) * 10 >= (vw * vh) * 9 {
        return false;
    }
    if let Some(m) = monitor {
        let mw = (m.right - m.left).max(1) as i64;
        let mh = (m.bottom - m.top).max(1) as i64;
        if (cw * ch) * 10 >= (mw * mh) * 9 {
            return false;
        }
    }
    cw <= 64 && ch <= 64
}

fn relative_mode_active() -> bool {
    unsafe {
        let mut ci = CURSORINFO { cbSize: size_of::<CURSORINFO>() as u32, ..Default::default() };
        if GetCursorInfo(&mut ci).is_ok() && (ci.flags.0 & CURSOR_SHOWING.0) == 0 {
            return true;
        }
        let mut clip = RECT::default();
        if GetClipCursor(&mut clip).is_ok() {
            let vw = GetSystemMetrics(SM_CXVIRTUALSCREEN).max(1) as i64;
            let vh = GetSystemMetrics(SM_CYVIRTUALSCREEN).max(1) as i64;
            let hmon = MonitorFromRect(&clip, MONITOR_DEFAULTTONEAREST);
            let mut mi = MONITORINFO { cbSize: size_of::<MONITORINFO>() as u32, ..Default::default() };
            let monitor = (!hmon.is_invalid() && GetMonitorInfoW(hmon, &mut mi).as_bool()).then_some(mi.rcMonitor);
            if is_clip_mouse_lock(clip, monitor, vw, vh) {
                return true;
            }
        }
    }
    false
}

fn send_relative_move(ix: i32, iy: i32) {
    let input = INPUT {
        r#type: INPUT_MOUSE,
        Anonymous: INPUT_0 {
            mi: MOUSEINPUT { dx: ix, dy: iy, mouseData: 0, dwFlags: MOUSEEVENTF_MOVE, time: 0, dwExtraInfo: INJECT_TAG },
        },
    };
    send(&[input]);
}

fn apply_move(dx: f64, dy: f64) {
    let (ix, iy) = {
        let mut fraction = FRACTION.lock().unwrap();
        fraction.0 += dx;
        fraction.1 += dy;
        let (ix, iy) = (fraction.0.trunc(), fraction.1.trunc());
        fraction.0 -= ix;
        fraction.1 -= iy;
        (ix as i32, iy as i32)
    };
    if ix == 0 && iy == 0 {
        return;
    }
    crate::trace::event("cursor", &[ix as f64, iy as f64]);
    if crate::trace::dry_run() {
        return;
    }
    if relative_mode_active() {
        send_relative_move(ix, iy);
        return;
    }
    let mut point = POINT::default();
    unsafe {
        if GetCursorPos(&mut point).is_ok() {
            if SetCursorPos(point.x + ix, point.y + iy).is_err() {
                notify_blocked();
                return;
            }
            // 异形多屏拐角时对角 SetCursorPos 可能被夹紧：分别尝试单轴移动兜底
            if ix != 0 && iy != 0 {
                let mut after = POINT::default();
                if GetCursorPos(&mut after).is_ok() && after.x == point.x && after.y == point.y {
                    let _ = SetCursorPos(point.x + ix, point.y);
                    let _ = SetCursorPos(point.x, point.y + iy);
                }
            }
        }
    }
}

pub fn button(button: Button, action: &str) {
    flush_motion();
    let (down, up, data) = button.flags();
    let mut held = HELD.lock().unwrap();
    match action {
        "down" => {
            if !held.contains(&button) {
                held.push(button);
            }
            send(&[mouse_input(down, data)]);
        }
        "up" => {
            held.retain(|b| *b != button);
            send(&[mouse_input(up, data)]);
        }
        _ => send(&[mouse_input(down, data), mouse_input(up, data)]),
    }
}

/// 有没有按着的鼠标键或键盘键（看门狗用）
pub fn any_held() -> bool {
    !HELD.lock().unwrap().is_empty() || !KEYS.lock().unwrap().order.is_empty()
}

/// 松开所有按着的鼠标键和键盘键（断线、息屏、看门狗、退出）
pub fn release_all() {
    let held = std::mem::take(&mut *HELD.lock().unwrap());
    for button in held {
        let (_, up, data) = button.flags();
        send(&[mouse_input(up, data)]);
    }
    release_keys_all();
}

pub fn scroll(dx: i32, dy: i32) {
    flush_motion();
    let mut inputs = Vec::new();
    if dy != 0 {
        inputs.push(mouse_input(MOUSEEVENTF_WHEEL, dy));
    }
    if dx != 0 {
        inputs.push(mouse_input(MOUSEEVENTF_HWHEEL, dx));
    }
    send(&inputs);
}

/// 按键名换成虚拟键码（名字表在 suanniao_config::key_code，和 axonkey 一样）；有一个不认识就返回 None
pub fn key_codes(names: &[String]) -> Option<Vec<u16>> {
    let mut vks: Vec<u16> = Vec::new();
    for name in names {
        let vk = suanniao_config::key_code(name)?;
        if !vks.contains(&vk) {
            vks.push(vk);
        }
    }
    (!vks.is_empty()).then_some(vks)
}

/// 按一次键（可带修饰键）。按键名不认识时返回 false。
pub fn key(name: &str, mods: &[String]) -> bool {
    let mut names = mods.to_vec();
    names.push(name.to_string());
    match key_codes(&names) {
        Some(vks) => {
            tap(&vks);
            true
        }
        None => false,
    }
}

/// 依次按下、倒序松开。已经被「直通」按着的键不再按、也不松开（不然会把用户正按着的修饰键抬起来）
pub fn tap(vks: &[u16]) {
    let held: Vec<u16> = KEYS.lock().unwrap().order.clone();
    let pressed: Vec<u16> = vks.iter().copied().filter(|vk| !held.contains(vk)).collect();
    let mut seq: Vec<INPUT> = pressed.iter().map(|&vk| key_input(vk, false)).collect();
    seq.extend(pressed.iter().rev().map(|&vk| key_input(vk, true)));
    send(&seq);
}

/// 批量发送 count 次退格键（边说边打原子退格用），分批调用 SendInput 避免一次塞太多
pub fn backspaces(count: usize) {
    if count == 0 {
        return;
    }
    let held = KEYS.lock().unwrap().order.contains(&0x08);
    if held {
        return;
    }
    let mut left = count;
    while left > 0 {
        let batch = left.min(50);
        let mut seq = Vec::with_capacity(batch * 2);
        for _ in 0..batch {
            seq.push(key_input(0x08, false));
            seq.push(key_input(0x08, true));
        }
        send(&seq);
        left -= batch;
    }
}

/// 「直通」按着的键：引用计数、按下的先后、下一次补发按下的时间
#[derive(Default)]
struct HeldKeys {
    counts: HashMap<u16, usize>,
    order: Vec<u16>,
    repeat_due: HashMap<u16, Instant>,
    /// 全部松开（断开、暂停、改配置……）一次加一：之前按下的那些，手机再说松开时不能把之后新按下的键也松掉
    generation: u64,
}

static KEYS: LazyLock<Mutex<HeldKeys>> = LazyLock::new(Default::default);
static KEYS_WAKE: Condvar = Condvar::new();
static REPEATER: OnceLock<()> = OnceLock::new();
const KEY_REPEAT_DELAY: Duration = Duration::from_millis(400);
const KEY_REPEAT_INTERVAL: Duration = Duration::from_millis(80);

/// 按住时要不要像实体键盘一样补发按下：修饰键、媒体键不补发，音量加减补发（和 axonkey 一样）
fn auto_repeats(vk: u16) -> bool {
    matches!(vk, 0xAE | 0xAF) || !(suanniao_config::actions::is_modifier(vk) || (0xAD..=0xB3).contains(&vk))
}

/// 按下并一直按着（直通）。同一个键被两个手机按键按着时只按一次，见 release_keys
pub fn hold_keys(vks: &[u16]) -> u64 {
    REPEATER.get_or_init(|| {
        std::thread::Builder::new().name("key-repeat".into()).spawn(repeat_loop).ok();
    });
    let mut keys = KEYS.lock().unwrap();
    let mut downs = Vec::new();
    for &vk in vks {
        let count = keys.counts.entry(vk).or_default();
        *count += 1;
        if *count == 1 {
            keys.order.push(vk);
            downs.push(key_input(vk, false));
            if auto_repeats(vk) {
                keys.repeat_due.insert(vk, Instant::now() + KEY_REPEAT_DELAY);
            }
        }
    }
    send(&downs);
    KEYS_WAKE.notify_all();
    keys.generation
}

/// 松开 hold_keys 按着的键（倒序）；最后一个引用松开时才真的抬起。
/// generation 是按下时 hold_keys 返回的：中间已经全部松开过的话，这些键早就抬起了，什么都不做
pub fn release_keys(vks: &[u16], generation: u64) {
    let mut keys = KEYS.lock().unwrap();
    if keys.generation != generation {
        return;
    }
    let mut ups = Vec::new();
    for &vk in vks.iter().rev() {
        let Some(count) = keys.counts.get_mut(&vk) else { continue };
        *count -= 1;
        if *count == 0 {
            keys.counts.remove(&vk);
            keys.order.retain(|k| *k != vk);
            keys.repeat_due.remove(&vk);
            ups.push(key_input(vk, true));
        }
    }
    send(&ups);
}

/// 现在的直通代数：全部松开过一次就加一（hold_keys 返回的旧代数作废）
pub fn hold_generation() -> u64 {
    KEYS.lock().unwrap().generation
}

/// 松开所有直通按着的键（倒序）
pub fn release_keys_all() {
    let mut keys = KEYS.lock().unwrap();
    let ups: Vec<INPUT> = keys.order.iter().rev().map(|&vk| key_input(vk, true)).collect();
    *keys = HeldKeys { generation: keys.generation + 1, ..Default::default() };
    send(&ups);
}

/// 按着的非修饰键：400 ms 后每 80 ms 补发一次按下（Windows 不会替注入的按键自动连发）
fn repeat_loop() {
    let mut keys = KEYS.lock().unwrap();
    loop {
        let now = Instant::now();
        let mut downs = Vec::new();
        let mut next: Option<Instant> = None;
        for (vk, due) in keys.repeat_due.iter_mut() {
            if *due <= now {
                downs.push(key_input(*vk, false));
                *due = now + KEY_REPEAT_INTERVAL;
            }
            next = Some(next.map_or(*due, |n: Instant| n.min(*due)));
        }
        if !downs.is_empty() {
            send(&downs);
        }
        keys = match next {
            Some(due) => KEYS_WAKE.wait_timeout(keys, due.saturating_duration_since(Instant::now())).unwrap().0,
            None => KEYS_WAKE.wait(keys).unwrap(),
        };
    }
}

/// 按字符切分 UTF-16 单元批次：每批次至多 max_units 个单元，且绝不拆散高位/低位代理对
pub fn build_type_batches(line: &str, max_units: usize) -> Vec<Vec<u16>> {
    let mut batches = Vec::new();
    let mut cur = Vec::new();
    let mut buf = [0u16; 2];
    for ch in line.chars() {
        let encoded = ch.encode_utf16(&mut buf);
        if !cur.is_empty() && cur.len() + encoded.len() > max_units {
            batches.push(cur);
            cur = Vec::new();
        }
        cur.extend_from_slice(encoded);
    }
    if !cur.is_empty() {
        batches.push(cur);
    }
    batches
}

/// 逐字发 Unicode 字符：不经过电脑输入法，也不动剪贴板。换行发 Shift+Enter。
pub fn type_text(text: &str) {
    let normalized = text.replace("\r\n", "\n").replace('\r', "\n");
    for (i, line) in normalized.split('\n').enumerate() {
        if i > 0 {
            key("enter", &["shift".to_string()]);
        }
        for units in build_type_batches(line, 100) {
            let seq: Vec<INPUT> = units.into_iter().flat_map(|u| [char_input(u, false), char_input(u, true)]).collect();
            send(&seq);
        }
    }
}

/// 放进剪贴板再按 Ctrl+V；过一秒把原来的剪贴板内容（图片、文件等全部格式）原样放回去，见 clipboard.rs。
/// 剪贴板借不了（里面有存不下来的东西、被别的程序占着）时改成逐字输入
pub fn paste_text(text: &str) {
    let pasted = crate::clipboard::paste_with(text, crate::clipboard::RESTORE_AFTER, || {
        key("v", &["ctrl".to_string()]);
    });
    if !pasted {
        type_text(text);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn type_batches_never_split_surrogate_pair() {
        let s = format!("{}😀a", "a".repeat(99));
        let batches = build_type_batches(&s, 100);
        assert_eq!(batches.len(), 2);
        assert_eq!(batches[0].len(), 99);
        assert_eq!(batches[1].len(), 3); // 2 UTF-16 units for 😀 + 1 for 'a'
        assert!(String::from_utf16(&batches[0]).is_ok());
        assert_eq!(String::from_utf16(&batches[1]).unwrap(), "😀a");
    }

    #[test]
    fn clip_mouse_lock_ignores_single_monitor_on_multimonitor() {
        let mon1 = RECT { left: 0, top: 0, right: 1920, bottom: 1080 };
        let full_virtual_w = 3840;
        let full_virtual_h = 1080;
        // 双屏下裁剪到主屏（占虚拟桌面 50%）：不是游戏锁鼠标
        assert!(!is_clip_mouse_lock(mon1, Some(mon1), full_virtual_w, full_virtual_h));
        // 裁剪到整个虚拟桌面：不是锁鼠标
        let virtual_rect = RECT { left: 0, top: 0, right: 3840, bottom: 1080 };
        assert!(!is_clip_mouse_lock(virtual_rect, Some(mon1), full_virtual_w, full_virtual_h));
        // 裁剪到普通窗口（1280×720）且光标可见：不是锁鼠标
        let win_rect = RECT { left: 100, top: 100, right: 1380, bottom: 820 };
        assert!(!is_clip_mouse_lock(win_rect, Some(mon1), full_virtual_w, full_virtual_h));
        // 裁剪到 1×1 像素或 16×16 中心锁定框：是游戏锁鼠标
        let tiny1 = RECT { left: 960, top: 540, right: 961, bottom: 541 };
        let tiny16 = RECT { left: 952, top: 532, right: 968, bottom: 548 };
        assert!(is_clip_mouse_lock(tiny1, Some(mon1), full_virtual_w, full_virtual_h));
        assert!(is_clip_mouse_lock(tiny16, Some(mon1), full_virtual_w, full_virtual_h));
    }
}
