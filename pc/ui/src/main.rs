//! 蒜鸟主界面（SuanNIAO.exe）：编辑手机布局、按键映射和设置。
//!
//! 改动 300 毫秒后自动保存到 config.json，后台发现文件变了就同步给手机。
//! 配置文件也可能被别处改（在手机上调布局时由后台写回）：每半秒看一次，被改了就重新载入；
//! 界面里还有没保存的改动时三方合并，保存前也先看一眼，不会把手机上调的布局盖掉。
//! 配置文件读不出来时不自动改它：坏文件另存一份带时间的，界面用最近一份能读的备份，顶上横幅让你选怎么办。
//! 首页每秒读一次后台写的 status.json，显示手机连接状态、同步回执。
//! 设置页可以导入遥控器映射（读本机的数据或它导出的文件，只读不写），先预览勾选，再新建一页「遥控器」。
//! 多套方案、撤销重做、复制粘贴动作、预设、已保存的序列、录按键、导出导入在 tools.rs；撤销的记录在 history.rs。
//! 检查更新在 update.rs；安装、卸载（`--setup` / `--uninstall`，安装包运行的）在 setup.rs。

#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod history;
mod layout_ui;
mod mapping_ui;
mod lan;
mod setup;

use mapping_ui::{button_refs, kind_index, steps_tile, tile};
mod tools;
mod update;
mod win;

use std::cell::{Cell, RefCell};
use std::collections::{BTreeMap, HashSet};
use std::path::{Path, PathBuf};
use std::rc::Rc;
use std::time::{Duration, Instant, SystemTime};

use suanniao_config::actions::{app_path_problem, key_list, normalize_url, split_shortcut, MAX_CURSOR_DISTANCE, MAX_DELAY_MS};
use suanniao_config::axonkey::{self, Import};
use suanniao_config::geometry::{self, show};
use suanniao_config::profiles::IMPORTED_PROFILE_NAME;
use suanniao_config::{
    self as config, any_active, Action, Config, ConfigError, HoldMode, Module, ModuleKind, Page, PasteMode, Rect, Settings, Step,
    Trigger, ACTION_KINDS, DIRECTIONS, KEY_GROUPS, MEDIA_KEYS, MIN_SIZE, MOUSE_BUTTONS, PASTE_MODES, PROFILE_DIRECTIONS,
};
use slint::{ComponentHandle, Model, ModelRc, SharedString, Timer, TimerMode, VecModel};
use windows::Win32::System::SystemInformation::GetLocalTime;

slint::include_modules!();

/// 使用教程的页编号（和 app.slint 的 TutorialDialog 一样，不管走蓝牙还是局域网都固定）：
/// 10 是托盘、开机自启那页，11 是最后一页「准备好了」
const TUTORIAL_TRAY_PAGE: i32 = 10;
const TUTORIAL_LAST_PAGE: i32 = 11;

/// 界面上的编辑状态。
struct App {
    config: Config,
    /// 布局页正在看第几页
    page: usize,
    /// 布局页选中的模块（当前页里的下标）
    selected: Option<usize>,
    /// 映射页选中的按键（在所有按键里的下标）
    map_index: usize,
    map_trigger: Trigger,
}

/// 和配置文件同步到哪了：上次读到或写进去的内容。用来分辨文件是不是被别处改了，以及三方合并的「原样」。
struct Synced {
    text: String,
    base: Config,
    mtime: Option<SystemTime>,
}

fn config_mtime() -> Option<SystemTime> {
    std::fs::metadata(config::config_path()).and_then(|m| m.modified()).ok()
}

/// 读出来、等用户在预览里勾选的遥控器映射
struct Pending {
    import: Import,
    checked: Vec<bool>,
    /// 从哪读的（预览标题旁边显示）
    source: String,
}

/// 提示条上的按钮点了做什么
enum ToastAction {
    Undo,
    /// 在资源管理器里打开文件所在的文件夹
    Reveal(String),
}

struct Ctx {
    ui: slint::Weak<AppWindow>,
    app: RefCell<App>,
    synced: RefCell<Synced>,
    save_timer: Timer,
    dirty: Cell<bool>,
    toast_timer: Timer,
    toast_action: RefCell<Option<ToastAction>>,
    /// 今天每个按键（模块 id）按了几次，从后台的 status.json 读
    today: RefCell<BTreeMap<String, u32>>,
    /// 首页「最近动作」：新的一条插在最前面，界面上只有它淡入
    recent: Rc<VecModel<RecentItem>>,
    /// 布局画布上的模块：一直是同一个模型、只按行更新。整个换掉的话 Slint 会重建所有模块，
    /// 正按着的那个 TouchArea 也没了，按下去（顺带选中）之后就拖不动
    modules: Rc<VecModel<ModuleItem>>,
    /// 导入遥控器映射：预览开着时是读出来的映射
    pending: RefCell<Option<Pending>>,
    /// 导入遥控器映射时新建一个方案（默认）还是写进当前方案
    import_as_profile: Cell<bool>,
    /// 撤销、重做
    history: RefCell<history::History>,
    /// 确认框、起名字的对话框开着时，确定以后要做什么
    confirm: RefCell<Option<tools::Confirm>>,
    naming: RefCell<Option<tools::Naming>>,
    /// 正在录按键
    record: RefCell<tools::Record>,
    /// 映射页左边列表：搜索的字、收起来的页（页面 id）
    map_query: RefCell<String>,
    collapsed: RefCell<HashSet<String>>,
    /// 界面自己发现配置文件读不出来（顶上的横幅）
    broken: RefCell<Option<ConfigError>>,
    /// 横幅上「从最近的备份恢复」：最近一份能读的备份的名字（外层 None = 还没找过）
    backup_name: RefCell<Option<Option<String>>>,
    /// 最后一次写配置文件的时刻（Unix 秒）：算「等手机确认」用
    saved_at: Cell<u64>,
    /// 蓝牙自检：结果、上次检查的时刻、是不是正在查
    bluetooth: RefCell<Option<win::Bluetooth>>,
    bluetooth_at: Cell<Option<Instant>>,
    bluetooth_busy: Cell<bool>,
    /// 问过开机自启没有（ui.json）
    autostart_asked: Cell<bool>,
    /// 局域网连接：二维码弹窗、绑定过的手机
    lan: RefCell<lan::LanUi>,
}

thread_local! {
    /// 文件对话框在别的线程里开，选完回到界面线程时靠这个找到 Ctx
    static CTX: RefCell<Option<Rc<Ctx>>> = const { RefCell::new(None) };
}

/// 在界面线程里拿到 Ctx（文件对话框、蓝牙自检选完以后用）
fn with_ctx(f: impl FnOnce(&Rc<Ctx>)) {
    let ctx = CTX.with(|c| c.borrow().clone());
    if let Some(ctx) = ctx {
        f(&ctx);
    }
}

/// 界面自己的小状态，存在 ui.json（不放进配置：不进撤销记录，也不用同步给手机）：
/// autostartAsked 问过开机自启没有，tutorialSeen 看过（或跳过）使用教程没有，lastVersion 上次打开的版本（更新以后提示一声）
fn ui_state_path() -> std::path::PathBuf {
    config::data_dir().join("ui.json")
}

fn read_ui_state() -> serde_json::Map<String, serde_json::Value> {
    std::fs::read_to_string(ui_state_path())
        .ok()
        .and_then(|text| serde_json::from_str::<serde_json::Value>(&text).ok())
        .and_then(|v| match v {
            serde_json::Value::Object(map) => Some(map),
            _ => None,
        })
        .unwrap_or_default()
}

fn ui_flag(key: &str) -> bool {
    read_ui_state().get(key).and_then(|v| v.as_bool()).unwrap_or(false)
}

/// 在 ui.json 里记下一项（别的项原样留着）
fn save_ui_flag(key: &str) {
    save_ui_value(key, serde_json::Value::Bool(true));
}

fn save_ui_value(key: &str, value: serde_json::Value) {
    let mut state = read_ui_state();
    state.insert(key.to_string(), value);
    let _ = std::fs::create_dir_all(config::data_dir());
    if let Ok(text) = serde_json::to_string_pretty(&serde_json::Value::Object(state)) {
        let _ = std::fs::write(ui_state_path(), text + "\n");
    }
}

fn main() -> Result<(), slint::PlatformError> {
    let args: Vec<String> = std::env::args().collect();
    // 安装包运行的 `SuanNIAO.exe --setup`，系统「应用」里卸载运行的 `SuanNIAO.exe --uninstall`：开安装界面，不开主界面
    if args.iter().any(|a| a == "--setup" || a == "--uninstall") {
        std::process::exit(setup::run(&args));
    }
    // 0.7.6 的安装程序覆盖文件、卸载之前运行 `SuanNIAO.exe --quit`：只关掉开着的蒜鸟，自己不打开窗口
    if args.iter().any(|a| a == "--quit") {
        win::quit_running();
        return Ok(());
    }
    // `--show-update`：托盘里点了「更新到 x」。主界面开着就让它打开更新窗口
    let show_update = args.iter().any(|a| a == "--show-update");
    if win::activate_existing_window(show_update) {
        return Ok(());
    }
    // 改名前（0.7.4 以前内部叫 PhonePad）的后台先退出，再把它的数据文件夹、开机自启换成新的
    win::stop_legacy_core();
    config::move_legacy_data_dir();
    win::move_legacy_autostart();
    config::set_local_offset_secs(win::local_offset_secs());
    replace_outdated_core();
    win::ensure_core_running();

    let ui = AppWindow::new()?;
    let lists = ui.global::<Lists>();
    lists.set_action_kinds(strings(ACTION_KINDS));
    lists.set_key_options(ModelRc::new(VecModel::from(key_options())));
    lists.set_mouse_buttons(strings(MOUSE_BUTTONS.map(|(_, name)| name)));
    lists.set_directions(strings(DIRECTIONS.map(|(_, name)| name)));
    lists.set_media_keys(strings(MEDIA_KEYS.map(|(_, name)| name)));
    lists.set_paste_modes(strings(PASTE_MODES));
    lists.set_hold_modes(strings(HoldMode::ALL.map(HoldMode::name)));
    lists.set_hold_notes(strings(HoldMode::ALL.map(HoldMode::note)));
    lists.set_profile_directions(strings(PROFILE_DIRECTIONS.map(|(_, name)| name)));
    lists.set_presets(ModelRc::new(VecModel::from(tools::preset_options())));
    lists.on_filter_keys(|query| ModelRc::new(VecModel::from(filter_keys(&query))));
    ui.set_version(env!("CARGO_PKG_VERSION").into());
    ui.set_folder(config::data_dir().display().to_string().into());
    // `SuanNIAO.exe --dark` 强制深色，方便截图检查深色下的样子
    if std::env::args().any(|a| a == "--dark") {
        ui.set_force_dark(true);
    }
    // `SuanNIAO.exe --page 2` 直接打开第几页（0 首页 … 5 关于），方便截图检查
    let mut args = std::env::args().skip_while(|a| a != "--page").skip(1);
    if let Some(page) = args.next().and_then(|p| p.parse::<i32>().ok()) {
        ui.set_nav(page.clamp(0, 5));
    }

    // 读配置：读不出来时不改文件，坏文件另存一份，先用最近的备份（和后台一样）
    let (loaded, broken, text) = match config::read_config() {
        config::Loaded::Ok(config) => {
            let text = std::fs::read_to_string(config::config_path()).unwrap_or_default();
            config::remember_good(&text);
            (config, None, text)
        }
        config::Loaded::Missing => (Config::fresh(), None, String::new()),
        config::Loaded::Broken { message, text } => {
            let saved = config::preserve_broken(&text).unwrap_or_default();
            let (config, using) = match config::latest_backup() {
                Some((config, name)) => (config, format!("备份 {name}")),
                None => (Config::fresh(), "默认布局".to_string()),
            };
            (config, Some(ConfigError { message, broken: saved, using, at: config::now_secs() }), text)
        }
    };
    let synced = Synced { text, base: loaded.clone(), mtime: config_mtime() };
    let ctx = Rc::new(Ctx {
        ui: ui.as_weak(),
        app: RefCell::new(App { config: loaded, page: 0, selected: None, map_index: 0, map_trigger: Trigger::Click }),
        synced: RefCell::new(synced),
        save_timer: Timer::default(),
        dirty: Cell::new(false),
        toast_timer: Timer::default(),
        toast_action: RefCell::new(None),
        today: RefCell::new(BTreeMap::new()),
        recent: Rc::new(VecModel::default()),
        modules: Rc::new(VecModel::default()),
        pending: RefCell::new(None),
        import_as_profile: Cell::new(true),
        history: RefCell::new(history::History::default()),
        confirm: RefCell::new(None),
        naming: RefCell::new(None),
        record: RefCell::new(tools::Record::default()),
        map_query: RefCell::new(String::new()),
        collapsed: RefCell::new(HashSet::new()),
        broken: RefCell::new(broken),
        backup_name: RefCell::new(None),
        saved_at: Cell::new(0),
        bluetooth: RefCell::new(None),
        bluetooth_at: Cell::new(None),
        bluetooth_busy: Cell::new(false),
        autostart_asked: Cell::new(ui_flag("autostartAsked")),
        lan: RefCell::new(lan::LanUi::default()),
    });
    CTX.with(|c| *c.borrow_mut() = Some(ctx.clone()));
    ui.set_recent(ModelRc::from(ctx.recent.clone()));
    ui.set_modules(ModelRc::from(ctx.modules.clone()));
    // 教程里写的电脑名字：先用计算机名，查到蓝牙以后换成蓝牙里的名字（一般就是计算机名）
    if let Some(name) = std::env::var("COMPUTERNAME").ok().filter(|n| !n.trim().is_empty()) {
        ui.set_computer_name(name.trim().into());
    }
    ctx.refresh_all();
    wire(&ui, &ctx);
    // 第一次用：自动打开使用教程（问过开机自启、开了开机自启的是以前就在用的，不算第一次）。
    // `SuanNIAO.exe --tutorial 3` 打开教程的第几页（像从首页点开的），`--first-run` 是第一次打开时的样子，方便截图检查
    let mut args = std::env::args().skip_while(|a| a != "--tutorial").skip(1);
    if let Some(page) = args.next().and_then(|p| p.parse::<i32>().ok()) {
        ui.set_tutorial_start(page.clamp(0, TUTORIAL_LAST_PAGE));
        ui.set_tutorial_open(true);
    } else if std::env::args().any(|a| a == "--first-run")
        || (!ui_flag("tutorialSeen") && !ctx.autostart_asked.get() && !win::autostart_enabled())
    {
        ui.set_tutorial_first_run(true);
        ui.set_tutorial_open(true);
    }
    // `--lan-qr`：打开设置页、弹出扫码绑定的二维码（截图检查用）
    let lan_qr = Timer::default();
    if std::env::args().any(|a| a == "--lan-qr") {
        ui.set_tutorial_open(false);
        ui.set_nav(4);
        let ctx = ctx.clone();
        lan_qr.start(TimerMode::SingleShot, Duration::from_millis(1500), move || ctx.lan_pair());
    }

    let status_timer = Timer::default();
    {
        let ctx = ctx.clone();
        status_timer.start(TimerMode::Repeated, Duration::from_secs(1), move || ctx.refresh_status());
    }
    // 配置文件被别处改了（手机上调了布局）就重新载入
    let watch_timer = Timer::default();
    {
        let ctx = ctx.clone();
        watch_timer.start(TimerMode::Repeated, Duration::from_millis(500), move || ctx.check_disk(false));
    }
    // 顶栏当标题栏；Windows 要窗口重画时整个重画一遍，不然没变的地方是透明的（见 win::hook_main_window）
    {
        let (repaint, hit, frame, scale) = (ui.as_weak(), ui.as_weak(), ui.as_weak(), ui.as_weak());
        win::hook_main_window(
            ui.as_weak(),
            win::MainWindow {
                main: true,
                show_update: Box::new(update::show_requested),
                redraw_all: Box::new(move || {
                    if let Some(ui) = repaint.upgrade() {
                        ui.set_repaint_all(!ui.get_repaint_all());
                    }
                }),
                title_hit: Box::new(move |x, y| hit.upgrade().map_or(0, |ui| ui.invoke_title_hit(x, y))),
                frame_changed: Box::new(move |f| {
                    if let Some(ui) = frame.upgrade() {
                        ui.set_custom_frame(f.custom);
                        ui.set_window_maximized(f.maximized);
                        ui.set_window_active(f.active);
                        ui.set_max_hover(f.max_hover);
                        ui.set_max_pressed(f.max_pressed);
                    }
                }),
                scale: Box::new(move || scale.upgrade().map_or(1.0, |ui| ui.window().scale_factor())),
            },
        );
    }
    ui.on_minimize_window(|| win::window_command(win::WindowCommand::Minimize));
    ui.on_toggle_maximize(|| win::window_command(win::WindowCommand::ToggleMaximize));
    ui.on_close_window(|| win::window_command(win::WindowCommand::Close));
    update::start(&ui, show_update);
    ui.run()?;
    ctx.flush();
    Ok(())
}

fn strings<'a>(items: impl IntoIterator<Item = &'a str>) -> ModelRc<SharedString> {
    ModelRc::new(VecModel::from(items.into_iter().map(SharedString::from).collect::<Vec<_>>()))
}

/// "0.4.0" → (0, 4, 0)；没写版本（0.3.0 以前的后台）当作 0.0.0
fn version_tuple(text: &str) -> (u32, u32, u32) {
    let mut parts = text.trim().split('.').map(|p| p.parse::<u32>().unwrap_or(0));
    (parts.next().unwrap_or(0), parts.next().unwrap_or(0), parts.next().unwrap_or(0))
}

/// 开着的后台比主界面旧（刚更新完，旧的后台还在跑）：让它退出，再启动同一个文件夹里新的。
/// 旧后台看不懂新格式的配置，一定要先换掉。后台比界面新（比如还开着旧版的窗口）就不动它
fn replace_outdated_core() {
    if !win::core_running() {
        return;
    }
    let Some(status) = config::read_status() else { return };
    // status.json 属于当前活着的后台进程（PID 仍存活，或兼容旧后台最近 15 秒内写过）才判断版本
    let alive = status.updated > 0
        && (win::pid_alive(status.pid) || config::now_secs().saturating_sub(status.updated) <= 15);
    if alive && version_tuple(&status.version) < version_tuple(env!("CARGO_PKG_VERSION")) && win::stop_core() {
        win::start_core();
    }
}

/// 按键下拉框的行：分组标题，后面是这一组的按键（key 是在 key_list 里的位置）
fn key_options() -> Vec<KeyOption> {
    filter_keys("")
}

/// 按键下拉框里搜索：名字或按键名里有这几个字的（不分大小写），分组标题只留有结果的
fn filter_keys(query: &str) -> Vec<KeyOption> {
    let query = query.trim().to_lowercase();
    let mut rows = Vec::new();
    let mut index = 0;
    for (group, keys) in KEY_GROUPS {
        let mut hits = Vec::new();
        for (code, name) in keys {
            if query.is_empty() || code.to_lowercase().contains(&query) || name.to_lowercase().contains(&query) {
                hits.push(KeyOption { text: (*name).into(), header: false, key: index });
            }
            index += 1;
        }
        if !hits.is_empty() {
            rows.push(KeyOption { text: group.into(), header: true, key: -1 });
            rows.extend(hits);
        }
    }
    rows
}

/// 按键名在下拉框里是哪一项：（在 key_list 里的位置，在列表里第几行（含分组标题），显示名）。
/// 先按名字找；别名（Escape、LCtrl、PlayPause、中文标点……）找同一个键
fn key_entry(name: &str) -> Option<(usize, usize, &'static str)> {
    let find = |matches: &dyn Fn(&str) -> bool| {
        let mut index = 0;
        for (g, (_, keys)) in KEY_GROUPS.iter().enumerate() {
            if let Some(i) = keys.iter().position(|(code, _)| matches(code)) {
                return Some((index + i, index + i + g + 1, keys[i].1));
            }
            index += keys.len();
        }
        None
    };
    find(&|code| code.eq_ignore_ascii_case(name.trim())).or_else(|| {
        let vk = config::key_code(name)?;
        find(&|code| config::key_code(code) == Some(vk))
    })
}

/// 「按住时」在 HoldMode::ALL 里的位置（界面上的分段按钮按这个顺序）
fn hold_index(mode: HoldMode) -> i32 {
    HoldMode::ALL.iter().position(|m| *m == mode).unwrap_or(0) as i32
}

/// 把模型改成 items：只动变了的行，多了删、少了补（不整个换掉，界面上对应的元素就不会被重建）
fn sync_rows<T: Clone + PartialEq + 'static>(model: &VecModel<T>, items: Vec<T>) {
    for (i, item) in items.iter().enumerate() {
        if i >= model.row_count() {
            model.push(item.clone());
        } else if model.row_data(i).as_ref() != Some(item) {
            model.set_row_data(i, item.clone());
        }
    }
    while model.row_count() > items.len() {
        model.remove(model.row_count() - 1);
    }
}

/// 把界面上的回调接到 Ctx 的方法上。
fn wire(ui: &AppWindow, ctx: &Rc<Ctx>) {
    macro_rules! bind {
        ($on:ident, |$($arg:ident),*| $method:ident) => {{
            let ctx = ctx.clone();
            ui.$on(move |$($arg),*| ctx.$method($($arg),*));
        }};
    }
    bind!(on_start_core, | | start_core);
    bind!(on_open_folder, | | open_folder);
    bind!(on_toast_clicked, | | toast_clicked);
    bind!(on_autostart_answer, |on| autostart_answer);
    bind!(on_recheck, | | recheck);
    bind!(on_lan_pair, | | lan_pair);
    bind!(on_lan_close, | | lan_close);
    bind!(on_lan_remove, |id| lan_remove);
    bind!(on_open_bluetooth_settings, | | open_bluetooth_settings);
    bind!(on_tutorial_recheck, | | tutorial_recheck);
    bind!(on_tutorial_closed, |furthest| tutorial_closed);
    bind!(on_broken_restore, | | broken_restore);
    bind!(on_broken_default, | | broken_default);
    bind!(on_select_page, |i| select_page);
    bind!(on_add_page, | | add_page);
    bind!(on_rename_page, |name| rename_page);
    bind!(on_delete_page, | | delete_page);
    bind!(on_grid_open_request, | | grid_open_request);
    bind!(on_grid_problem, |c, r| grid_problem);
    bind!(on_grid_apply, |c, r| grid_apply);
    bind!(on_grid_close, | | grid_close);
    bind!(on_select_module, |i| select_module);
    bind!(on_drag_preview, |i, e, dx, dy, free| drag_preview);
    bind!(on_place_module, |i, x, y, w, h| place_module);
    bind!(on_drag_failed, | | drag_failed);
    bind!(on_add_module, |k| add_module);
    bind!(on_delete_module, | | delete_module);
    bind!(on_kind_changed, |k| kind_changed);
    bind!(on_label_changed, |t| label_changed);
    bind!(on_rect_changed, |x, y, w, h| rect_changed);
    bind!(on_nudge, |f, d| nudge);
    bind!(on_sel_hold_changed, |i| sel_hold_changed);
    bind!(on_hold_blocked, | | hold_blocked);
    bind!(on_edit_mapping, | | edit_mapping);
    bind!(on_map_hold_changed, |i| map_hold_changed);
    bind!(on_select_button, |i| select_button);
    bind!(on_toggle_page, |i| toggle_page);
    bind!(on_search_buttons, |t| search_buttons);
    bind!(on_select_trigger, |t| select_trigger);
    bind!(on_trigger_blocked, |t| trigger_blocked);
    bind!(on_add_action, | | add_action);
    bind!(on_remove_action, |i| remove_action);
    bind!(on_move_action, |i, d| move_action);
    bind!(on_action_kind, |i, k| action_kind);
    bind!(on_action_choice, |i, c| action_choice);
    bind!(on_action_text, |i, t| action_text);
    bind!(on_action_args, |i, t| action_args);
    bind!(on_action_number, |i, n| action_number);
    bind!(on_action_flag, |i, on| action_flag);
    bind!(on_action_enabled, |i, on| action_enabled);
    bind!(on_browse, |i| browse);
    bind!(on_import_remote, |k| import_remote);
    bind!(on_import_toggle, |i| import_toggle);
    bind!(on_import_confirm, | | import_confirm);
    bind!(on_import_cancel, | | import_cancel);
    bind!(on_import_as_profile_changed, |on| import_as_profile_changed);
    bind!(on_mapping_enabled_changed, |on| mapping_enabled_changed);
    bind!(on_settings_changed, | | settings_changed);
    bind!(on_reset_settings, |i| reset_settings);
    bind!(on_autostart_changed, |on| autostart_changed);
    bind!(on_undo, | | undo);
    bind!(on_redo, | | redo);
    bind!(on_profile_selected, |i| profile_selected);
    bind!(on_profile_new, | | profile_new);
    bind!(on_profile_copy, | | profile_copy);
    bind!(on_profile_rename, | | profile_rename);
    bind!(on_profile_delete, | | profile_delete);
    bind!(on_apply_preset, |k| apply_preset);
    bind!(on_copy_actions, | | copy_actions);
    bind!(on_paste_actions, | | paste_actions);
    bind!(on_save_sequence, | | save_sequence);
    bind!(on_open_sequences, | | open_sequences);
    bind!(on_record_key, |i, t, c, a, s, m, p| record_key);
    bind!(on_sequence_save, | | save_sequence);
    bind!(on_sequence_insert, |i| sequence_insert);
    bind!(on_sequence_replace, |i| sequence_replace);
    bind!(on_sequence_rename, |i| sequence_rename);
    bind!(on_sequence_delete, |i| sequence_delete);
    bind!(on_sequences_close, | | sequences_close);
    bind!(on_confirm_accept, | | confirm_accept);
    bind!(on_confirm_cancel, | | confirm_cancel);
    bind!(on_name_accept, |t| name_accept);
    bind!(on_name_cancel, | | name_cancel);
    bind!(on_export_backup, | | export_backup);
    bind!(on_import_config, | | import_config);
    bind!(on_open_logs, | | open_logs);
    bind!(on_open_receive_folder, | | open_receive_folder);
    bind!(on_pick_receive_folder, | | pick_receive_folder);
}

/// 本地日期，和后台记「今天」用量的格式一样
fn local_day() -> String {
    let t = unsafe { GetLocalTime() };
    format!("{:04}-{:02}-{:02}", t.wYear, t.wMonth, t.wDay)
}

/// 首页的问候和日期，例如（"晚上好", "10月29日 星期四"）
fn greeting() -> (&'static str, String) {
    let t = unsafe { GetLocalTime() };
    let hello = match t.wHour {
        0..=4 => "夜深了",
        5..=10 => "早上好",
        11..=12 => "中午好",
        13..=17 => "下午好",
        _ => "晚上好",
    };
    let weekday = ["日", "一", "二", "三", "四", "五", "六"][t.wDayOfWeek as usize % 7];
    (hello, format!("{}月{}日 星期{weekday}", t.wMonth, t.wDay))
}

/// 「刚刚」「3 分钟前」……
fn ago(now: u64, at: u64) -> String {
    match now.saturating_sub(at) {
        0..=59 => "刚刚".into(),
        s @ 60..=3599 => format!("{} 分钟前", s / 60),
        s @ 3600..=86399 => format!("{} 小时前", s / 3600),
        s => format!("{} 天前", s / 86400),
    }
}

fn since_text(since: u64) -> String {
    let minutes = config::now_secs().saturating_sub(since) / 60;
    match minutes {
        0 => "刚刚连上".into(),
        m if m < 60 => format!("已连接 {m} 分钟"),
        m => format!("已连接 {} 小时 {} 分钟", m / 60, m % 60),
    }
}

/// 两份设置哪里不一样：（撤销合并用的记号，提示里的名字）。只看设置页上能改的
fn settings_diff(a: &Settings, b: &Settings) -> Option<(&'static str, &'static str)> {
    let (t1, t2) = (&a.touchpad, &b.touchpad);
    let (v1, v2) = (&a.voice, &b.voice);
    let (k1, k2) = (&a.triggers, &b.triggers);
    let fields: [(bool, &str, &str); 18] = [
        (t1.sensitivity != t2.sensitivity, "sensitivity", "指针速度"),
        (t1.acceleration != t2.acceleration, "acceleration", "指针加速"),
        (t1.scroll_speed != t2.scroll_speed, "scroll", "滚动速度"),
        (t1.natural_scroll != t2.natural_scroll, "natural", "自然滚动"),
        (t1.smoothing != t2.smoothing, "smoothing", "指针平滑"),
        (v1.auto_send != v2.auto_send, "auto-send", "说完自动发送"),
        (v1.delay_ms != v2.delay_ms, "delay", "停多久算说完"),
        (v1.enter_after != v2.enter_after, "enter-after", "发送后自动按回车"),
        (v1.paste != v2.paste, "paste", "文字上屏方式"),
        (a.clipboard_sync != b.clipboard_sync, "clip-sync", "和手机同步剪贴板"),
        (a.receive.clipboard != b.receive.clipboard, "receive-clip", "收到后放进剪贴板"),
        (k1.double_click_ms != k2.double_click_ms, "double", "双击间隔"),
        (k1.long_press_ms != k2.long_press_ms, "long", "长按时间"),
        (k1.repeat_delay_ms != k2.repeat_delay_ms, "repeat-delay", "连发延迟"),
        (k1.repeat_interval_ms != k2.repeat_interval_ms, "repeat-interval", "连发间隔"),
        (k1.long_press_repeat_delay_ms != k2.long_press_repeat_delay_ms, "long-repeat-delay", "重复长按：第二次"),
        (k1.long_press_repeat_interval_ms != k2.long_press_repeat_interval_ms, "long-repeat-interval", "重复长按：之后"),
        (k1.cursor_acceleration != k2.cursor_acceleration, "cursor", "光标加速度"),
    ];
    fields.iter().find(|(changed, ..)| *changed).map(|&(_, key, name)| (key, name))
}


impl Ctx {
    fn ui(&self) -> Option<AppWindow> {
        self.ui.upgrade()
    }

    // ───────── 保存与提示 ─────────

    /// 改动后 300 毫秒保存（拖滑块时不会频繁写文件）。
    fn schedule_save(self: &Rc<Self>) {
        self.dirty.set(true);
        let ctx = Rc::downgrade(self);
        self.save_timer.start(TimerMode::SingleShot, Duration::from_millis(300), move || {
            if let Some(ctx) = ctx.upgrade() {
                ctx.flush();
            }
        });
    }

    fn flush(&self) {
        if !self.dirty.get() {
            return;
        }
        // 先看文件是不是被别处改了（比如手机上刚调了布局）：改了就先合并，别把它盖掉
        self.check_disk(true);
        if !self.dirty.replace(false) {
            return;
        }
        // 新加的步骤补 id、repeat 跟着「按住时」写（旧版也读得懂连发）
        self.app.borrow_mut().config.normalize();
        let config = self.app.borrow().config.clone();
        let text = config::to_text(&config);
        match config::write_json(&config::config_path(), &text) {
            Ok(()) => {
                *self.synced.borrow_mut() = Synced { text, base: config, mtime: config_mtime() };
                self.saved_at.set(config::now_secs());
                // 读不出来的文件被现在的配置盖掉了（坏文件早就另存过）
                if let Some(error) = self.broken.borrow_mut().take() {
                    self.toast(&format!("已经用现在的配置写回去了，读不出来的那份留在 {}", error.broken));
                }
            }
            Err(e) => self.toast(&format!("保存配置失败：{e}")),
        }
    }

    /// 配置文件被别处改了（手机上调了布局、手动改了文件）就重新载入，选中的页、模块、按键都不变。
    /// 界面里还有没保存的改动时三方合并，两边的改动都留下。自己刚写进去的不算（内容一样）。
    /// 读不出来时不动界面里的配置，坏文件另存一份，顶上显示横幅。force：不看修改时间，直接比内容（保存前用）。
    fn check_disk(&self, force: bool) {
        let mtime = config_mtime();
        if !force && mtime == self.synced.borrow().mtime {
            return;
        }
        let Ok(bytes) = std::fs::read(config::config_path()) else { return };
        let text = String::from_utf8_lossy(&bytes).into_owned();
        if text == self.synced.borrow().text {
            self.synced.borrow_mut().mtime = mtime;
            return;
        }
        let theirs = match config::parse_checked(&text) {
            Ok(theirs) => theirs,
            Err(message) => {
                let broken = config::preserve_broken(&text).unwrap_or_default();
                *self.broken.borrow_mut() = Some(ConfigError { message, broken, using: "界面里现在的配置".into(), at: config::now_secs() });
                *self.backup_name.borrow_mut() = None;
                let mut synced = self.synced.borrow_mut();
                synced.text = text;
                synced.mtime = mtime;
                drop(synced);
                self.refresh_status();
                return;
            }
        };
        // 文件又能读了：横幅收起来
        if self.broken.borrow_mut().take().is_some() {
            *self.backup_name.borrow_mut() = None;
        }
        let (first, base) = {
            let synced = self.synced.borrow();
            (synced.text.is_empty(), synced.base.clone())
        };
        let mut lost = false;
        let next = if self.dirty.get() {
            let mine = self.app.borrow().config.clone();
            config::merge_configs(&base, &mine, &theirs).unwrap_or_else(|| {
                lost = true;
                theirs.clone()
            })
        } else {
            theirs.clone()
        };
        // 合并完和文件里的一样就不用再存
        self.dirty.set(self.dirty.get() && !lost && config::to_text(&next) != config::to_text(&theirs));
        let geometry_only = theirs.same_except_geometry(&base);
        self.history.borrow_mut().rebase(&base, &theirs);
        self.app.borrow_mut().config = next;
        *self.synced.borrow_mut() = Synced { text, base: theirs, mtime };
        self.refresh_all();
        if !first {
            self.toast(if lost {
                "布局在两边同时改了、对不上：以文件里的为准，刚才那一下没保存"
            } else if geometry_only {
                "手机上调整了布局，已经同步过来"
            } else {
                "配置文件在别处改过了，已重新载入"
            });
        }
    }

    fn toast(&self, message: &str) {
        self.show_toast(message, None, "");
    }

    /// 带「撤销」按钮的提示（删页面、删模块、自动新建页面……之后）
    fn toast_undo(&self, message: &str) {
        self.show_toast(message, Some(ToastAction::Undo), "撤销");
    }

    fn show_toast(&self, message: &str, action: Option<ToastAction>, label: &str) {
        let Some(ui) = self.ui() else { return };
        let long = action.is_some();
        *self.toast_action.borrow_mut() = action;
        ui.set_toast(message.into());
        ui.set_toast_action(label.into());
        let weak = self.ui.clone();
        // 带按钮的多留一会儿
        let shown = if long { Duration::from_secs(7) } else { Duration::from_secs(4) };
        self.toast_timer.start(TimerMode::SingleShot, shown, move || {
            if let Some(ui) = weak.upgrade() {
                ui.set_toast("".into());
                ui.set_toast_action("".into());
            }
        });
    }

    fn toast_clicked(self: &Rc<Self>) {
        let action = self.toast_action.borrow_mut().take();
        if let Some(ui) = self.ui() {
            ui.set_toast("".into());
            ui.set_toast_action("".into());
        }
        match action {
            Some(ToastAction::Undo) => self.undo(),
            Some(ToastAction::Reveal(path)) => win::reveal(&path),
            None => {}
        }
    }

    /// 结构性改动（增删模块、换页面、改网格）之后：全部刷新并保存。
    fn changed(self: &Rc<Self>) {
        self.refresh_all();
        self.schedule_save();
    }

    // ───────── 刷新界面 ─────────

    fn refresh_all(&self) {
        self.refresh_profiles();
        self.refresh_layout();
        self.refresh_mapping();
        self.refresh_overview();
        self.refresh_settings();
        self.refresh_status();
        self.refresh_history();
    }


    /// 「最近动作」：前面多了几条就插进去（只有新的那条淡入），其余的原地更新时间
    fn refresh_recent(&self, recent: &[config::Recent]) {
        let now = config::now_secs();
        let items: Vec<RecentItem> = {
            let app = self.app.borrow();
            recent
                .iter()
                .map(|r| {
                    let (icon, glyph, tone) = app.config.find_module(&r.id).map(tile).unwrap_or(("btn", String::new(), 0));
                    RecentItem {
                        kind: r.kind.as_str().into(),
                        title: r.title.as_str().into(),
                        detail: r.detail.as_str().into(),
                        time: ago(now, r.at).into(),
                        count: r.count as i32,
                        icon: icon.into(),
                        glyph: glyph.into(),
                        tone,
                    }
                })
                .collect()
        };
        let model = &self.recent;
        let old: Vec<RecentItem> = model.iter().collect();
        if old == items {
            return;
        }
        let same = |a: &RecentItem, b: &RecentItem| a.kind == b.kind && a.title == b.title && a.detail == b.detail;
        let update_in_place = |items: &[RecentItem]| {
            for (i, item) in items.iter().enumerate() {
                if model.row_data(i).as_ref() != Some(item) {
                    model.set_row_data(i, item.clone());
                }
            }
        };
        // 条数没变、只有第一条变了（语音还在往后接）或者只是时间变了
        if old.len() == items.len() && old.iter().zip(&items).skip(1).all(|(a, b)| same(a, b)) {
            update_in_place(&items);
            return;
        }
        // 前面多了 k 条
        for k in 1..=items.len() {
            let tail = &items[k..];
            if tail.len() <= old.len() && tail.iter().zip(&old).all(|(a, b)| same(a, b)) {
                for (i, item) in items[..k].iter().enumerate() {
                    model.insert(i, item.clone());
                }
                while model.row_count() > items.len() {
                    model.remove(model.row_count() - 1);
                }
                update_in_place(&items);
                return;
            }
        }
        model.set_vec(items);
    }

    fn refresh_settings(&self) {
        let Some(ui) = self.ui() else { return };
        let (s, has_voice_box) = {
            let app = self.app.borrow();
            let has_voice_box = app.config.layout.pages.iter().flat_map(|p| p.modules.iter()).any(|m| m.kind == ModuleKind::Voice);
            (app.config.settings.clone(), has_voice_box)
        };
        ui.set_sensitivity(s.touchpad.sensitivity as f32);
        ui.set_acceleration(s.touchpad.acceleration as f32);
        ui.set_scroll_speed(s.touchpad.scroll_speed as f32);
        ui.set_natural_scroll(s.touchpad.natural_scroll);
        ui.set_smoothing(s.touchpad.smoothing);
        ui.set_auto_send(s.voice.auto_send);
        ui.set_send_delay(s.voice.delay_ms as f32 / 1000.0);
        ui.set_enter_after(s.voice.enter_after);
        ui.set_input_mode(if s.voice.paste { 1 } else { 0 });
        ui.set_clip_sync(s.clipboard_sync);
        ui.set_receive_folder(s.receive.folder_in(&win::downloads_dir()).display().to_string().into());
        ui.set_receive_clip(s.receive.clipboard);
        ui.set_double_click_ms(s.triggers.double_click_ms as i32);
        ui.set_long_press_ms(s.triggers.long_press_ms as i32);
        ui.set_repeat_delay_ms(s.triggers.repeat_delay_ms as i32);
        ui.set_repeat_interval_ms(s.triggers.repeat_interval_ms as i32);
        ui.set_long_repeat_delay_ms(s.triggers.long_press_repeat_delay_ms as i32);
        ui.set_long_repeat_interval_ms(s.triggers.long_press_repeat_interval_ms as i32);
        ui.set_cursor_acceleration(s.triggers.cursor_acceleration as f32);
        ui.set_mapping_enabled(s.enabled);
        ui.set_has_voice_box(has_voice_box);
        let autostart = win::autostart_enabled();
        ui.set_autostart(autostart);
        ui.set_ask_autostart(!self.autostart_asked.get() && !autostart);
    }

    /// 同步回执：（0 未连接 1 已同步 2 等手机确认 3 手机没有确认，文字）
    fn sync_state(&self, connected: bool, status: &config::Status) -> (i32, &'static str) {
        if !connected {
            return (0, "连上后自动同步");
        }
        let now = config::now_secs();
        let saved = self.saved_at.get();
        // 刚保存、后台还没推（后台半秒看一次文件）
        let waiting_core = saved > status.config_at && now.saturating_sub(saved) <= 5;
        if !waiting_core && status.config_rev > 0 && status.ack_rev == status.config_rev {
            return (1, "已同步");
        }
        let since = if waiting_core { saved } else { status.config_at };
        if now.saturating_sub(since) <= 5 {
            (2, "等手机确认…")
        } else {
            (3, "手机没有确认（可能是旧版 App）")
        }
    }

    fn refresh_status(&self) {
        let Some(ui) = self.ui() else { return };
        let running = win::core_running();
        let status = config::read_status().unwrap_or_default();
        let connected = running && status.connected;
        ui.set_core_running(running);
        ui.set_connected(connected);
        ui.set_device(status.device.as_str().into());
        ui.set_since_text(since_text(status.since).into());
        ui.set_memory_mb(status.memory_mb as f32);
        let battery = status.battery.filter(|_| connected);
        ui.set_battery_level(battery.map_or(-1, |b| b.level as i32));
        ui.set_battery_charging(battery.is_some_and(|b| b.charging));
        ui.set_phone_model(status.phone_model.as_str().into());
        ui.set_phone_app(status.phone_app.as_str().into());
        let (sync, sync_text) = self.sync_state(connected, &status);
        ui.set_sync_state(sync);
        ui.set_sync_text(sync_text.into());
        let (hello, date) = greeting();
        ui.set_greeting(hello.into());
        ui.set_date_text(date.into());
        // 今天的用量：后台记的不是今天（比如昨晚之后还没按过）就当作 0
        let fresh = status.day == local_day();
        ui.set_today_presses(if fresh { status.presses as i32 } else { 0 });
        ui.set_today_voice(if fresh { status.voice_chars as i32 } else { 0 });
        let counts = if fresh { status.per_button.clone() } else { BTreeMap::new() };
        if *self.today.borrow() != counts {
            *self.today.borrow_mut() = counts;
            self.refresh_overview();
        }
        self.refresh_recent(&status.recent);
        let paired = self.lan.borrow_mut().refresh(&ui, running, &status);
        if let Some(message) = paired {
            self.toast(&message);
        }
        self.refresh_banner(running, &status);
        self.refresh_checks(running, connected, &status, false);
    }

    /// 配置文件读不出来的横幅：界面自己发现的，或者后台说的
    fn refresh_banner(&self, running: bool, status: &config::Status) {
        let Some(ui) = self.ui() else { return };
        let error = self.broken.borrow().clone().or_else(|| status.config_error.clone().filter(|_| running));
        match error {
            Some(e) => {
                if self.backup_name.borrow().is_none() {
                    let name = config::latest_backup().map(|(_, name)| name);
                    *self.backup_name.borrow_mut() = Some(name);
                }
                let has_backup = self.backup_name.borrow().clone().flatten().is_some();
                let saved = if e.broken.is_empty() { String::new() } else { format!("原文件另存为 {}，没有改它；", e.broken) };
                ui.set_config_broken(true);
                ui.set_has_backup(has_backup);
                ui.set_config_broken_text(format!("配置文件读不出来：{}", e.message).into());
                ui.set_config_broken_note(format!("{saved}现在用的是{}。", e.using).into());
            }
            None => {
                *self.backup_name.borrow_mut() = None;
                ui.set_config_broken(false);
            }
        }
    }

    /// 首页连接自检：没连上时每 5 秒看一次电脑蓝牙（在后台线程里查，查完回到界面线程）
    fn refresh_checks(&self, running: bool, connected: bool, status: &config::Status, force: bool) {
        let Some(ui) = self.ui() else { return };
        if (!connected || force) && !self.bluetooth_busy.get() && (force || self.bluetooth_at.get().is_none_or(|t| t.elapsed() >= Duration::from_secs(5))) {
            self.bluetooth_busy.set(true);
            std::thread::spawn(|| {
                let state = win::bluetooth();
                let _ = slint::invoke_from_event_loop(move || {
                    with_ctx(|ctx| {
                        ctx.bluetooth_busy.set(false);
                        ctx.bluetooth_at.set(Some(Instant::now()));
                        *ctx.bluetooth.borrow_mut() = Some(state);
                        ctx.refresh_status();
                    })
                });
            });
        }
        let state = self.bluetooth.borrow().clone();
        if let Some(name) = state.as_ref().map(|s| s.name.as_str()).filter(|n| !n.is_empty()) {
            ui.set_computer_name(name.into());
        }
        let (bt, bt_note) = match &state {
            _ if running && !status.bluetooth_error.is_empty() => (0, format!("后台开不了蓝牙服务（{}）：确认电脑蓝牙已打开", status.bluetooth_error)),
            Some(s) if s.radio => (1, String::new()),
            Some(_) => (0, "在电脑的「设置 → 蓝牙和其他设备」里打开蓝牙".to_string()),
            None => (-1, String::new()),
        };
        let (paired, paired_note) = match &state {
            Some(s) if !s.phones.is_empty() => (1, format!("配对过的手机：{}", s.phones.join("、"))),
            Some(_) => (0, "可以扫码配对，或在蓝牙设置里添加手机".to_string()),
            None => (-1, String::new()),
        };
        ui.set_check_bluetooth(bt);
        ui.set_bluetooth_note(bt_note.into());
        ui.set_check_paired(paired);
        ui.set_paired_note(paired_note.into());
    }

    fn lan_pair(self: &Rc<Self>) {
        let Some(ui) = self.ui() else { return };
        if !win::core_running() {
            self.toast("蒜鸟后台没在运行，先在首页点「启动后台」");
            return;
        }
        self.lan.borrow_mut().open(&ui);
        self.refresh_status();
    }

    fn lan_close(self: &Rc<Self>) {
        let Some(ui) = self.ui() else { return };
        self.lan.borrow_mut().close(&ui);
    }

    fn lan_remove(self: &Rc<Self>, id: SharedString) {
        self.lan.borrow_mut().remove(&id);
        if win::core_running() {
            self.toast("已解除绑定：这部手机要重新扫码才能用局域网连");
        } else {
            self.toast("蒜鸟后台没在运行：后台启动时会解除这部手机的绑定");
        }
    }

    fn on_lan_pair_resp(self: &Rc<Self>, gen: u64, resp: Option<config::LanPipeResp>) {
        self.lan.borrow_mut().on_pair_resp(gen, resp);
        self.refresh_status();
    }

    fn on_lan_remove_done(self: &Rc<Self>, id: String) {
        self.lan.borrow_mut().on_remove_done(&id);
        self.refresh_status();
    }

    fn recheck(self: &Rc<Self>) {
        let running = win::core_running();
        let status = config::read_status().unwrap_or_default();
        self.refresh_checks(running, running && status.connected, &status, true);
        self.toast("正在重新检查…");
    }

    /// 教程里点「重新检查」：同上，不弹提示条（按钮上写着「检查中…」）
    fn tutorial_recheck(self: &Rc<Self>) {
        let running = win::core_running();
        let status = config::read_status().unwrap_or_default();
        self.refresh_checks(running, running && status.connected, &status, true);
    }

    fn open_bluetooth_settings(self: &Rc<Self>) {
        win::open_path(std::path::Path::new("ms-settings:bluetooth"));
    }

    /// 使用教程关掉了：记下看过，以后不再自动打开。翻到过开机自启那页（托盘页）就算问过开机自启，首页不再问
    fn tutorial_closed(self: &Rc<Self>, furthest: i32) {
        save_ui_flag("tutorialSeen");
        if furthest >= TUTORIAL_TRAY_PAGE && !self.autostart_asked.get() {
            self.autostart_asked.set(true);
            save_ui_flag("autostartAsked");
        }
        self.refresh_settings();
    }

    // ───────── 首页 ─────────

    fn start_core(self: &Rc<Self>) {
        if !win::start_core() {
            self.toast("启动后台失败：SuanNIAO-core.exe 应该和 SuanNIAO.exe 在同一个文件夹");
        }
    }

    fn open_folder(self: &Rc<Self>) {
        let _ = std::fs::create_dir_all(config::data_dir());
        win::open_path(&config::data_dir());
    }

    /// 手机发来的文件存在的文件夹（还没收过文件时先建好）
    fn receive_folder(&self) -> PathBuf {
        self.app.borrow().config.settings.receive.folder_in(&win::downloads_dir())
    }

    fn open_receive_folder(self: &Rc<Self>) {
        let dir = self.receive_folder();
        if std::fs::create_dir_all(&dir).is_err() {
            self.toast(&format!("打不开 {}：建不了这个文件夹", dir.display()));
            return;
        }
        win::open_path(&dir);
    }

    /// 换一个文件夹存手机发来的文件（可以撤销）。选的就是默认位置的话记成空：以后「下载」挪了位置也跟着走
    fn pick_receive_folder(self: &Rc<Self>) {
        win::file_dialog(win::FileDialog::Folder(self.receive_folder(), "手机发来的文件存到哪个文件夹"), |path| {
            with_ctx(|ctx| {
                if let Some(path) = path {
                    ctx.receive_folder_picked(path);
                }
            })
        });
    }

    fn receive_folder_picked(self: &Rc<Self>, path: String) {
        let default = config::ReceiveSettings::default().folder_in(&win::downloads_dir());
        let folder = if win::same_dir(Path::new(&path), &default) { String::new() } else { path.clone() };
        if self.app.borrow().config.settings.receive.folder == folder {
            return;
        }
        self.checkpoint(None, "改接收文件的文件夹");
        self.app.borrow_mut().config.settings.receive.folder = folder;
        self.refresh_settings();
        self.schedule_save();
        self.toast(&format!("手机发来的文件以后存到 {path}"));
    }

    /// 首页的问题：开机时自动启动后台？回答过就不再问（存在 ui.json）
    fn autostart_answer(self: &Rc<Self>, on: bool) {
        if on {
            self.autostart_changed(true);
        }
        self.autostart_asked.set(true);
        save_ui_flag("autostartAsked");
        self.refresh_settings();
        if !on {
            self.toast("好的，不开机自启。以后可以在「设置」里改");
        }
    }

    /// 配置文件读不出来：换成最近一份能读的备份（写回 config.json，坏文件早就另存过）
    fn broken_restore(self: &Rc<Self>) {
        let Some((mut backup, name)) = config::latest_backup() else {
            self.toast("没找到能用的备份");
            return;
        };
        backup.settings.autostart = self.app.borrow().config.settings.autostart;
        self.checkpoint(None, "从备份恢复");
        self.app.borrow_mut().config = backup;
        *self.broken.borrow_mut() = None;
        self.changed();
        self.flush();
        self.toast(&format!("已从备份 {name} 恢复（可以撤销）"));
    }

    fn broken_default(self: &Rc<Self>) {
        self.open_confirm(
            "用默认布局",
            "把配置换成默认的布局和「默认方案」（读不出来的文件已经另存，不会丢）。设置也会回到默认，开机自启不变。可以撤销。",
            "用默认布局",
            true,
            tools::Confirm::DefaultConfig,
        );
    }



    // ───────── 总开关 ─────────

    /// 暂停按键 / 恢复按键：写进配置，后台读到后不再执行按键的动作（触控板、语音照常），手机上也会显示
    fn mapping_enabled_changed(self: &Rc<Self>, on: bool) {
        self.app.borrow_mut().config.settings.enabled = on;
        if let Some(ui) = self.ui() {
            ui.set_mapping_enabled(on);
        }
        self.schedule_save();
        self.toast(if on { "已恢复按键" } else { "已暂停按键：手机上的按键不执行，触控板和语音照常" });
    }

    // ───────── 设置 ─────────

    /// 设置页改了一项：记进撤销（拖滑块这类连着的改动合成一步），300 毫秒后保存
    fn settings_changed(self: &Rc<Self>) {
        let Some(ui) = self.ui() else { return };
        let mut next = self.app.borrow().config.settings.clone();
        {
            let s = &mut next;
            s.touchpad.sensitivity = (ui.get_sensitivity() as f64 * 10.0).round() / 10.0;
            s.touchpad.acceleration = (ui.get_acceleration() as f64 * 10.0).round() / 10.0;
            s.touchpad.scroll_speed = (ui.get_scroll_speed() as f64 * 10.0).round() / 10.0;
            s.touchpad.natural_scroll = ui.get_natural_scroll();
            s.touchpad.smoothing = ui.get_smoothing();
            s.voice.auto_send = ui.get_auto_send();
            s.voice.delay_ms = (ui.get_send_delay() * 1000.0).round().max(300.0) as u32;
            s.voice.enter_after = ui.get_enter_after();
            s.voice.paste = ui.get_input_mode() == 1;
            s.clipboard_sync = ui.get_clip_sync();
            s.receive.clipboard = ui.get_receive_clip();
            s.triggers.double_click_ms = ui.get_double_click_ms().max(100) as u32;
            s.triggers.long_press_ms = ui.get_long_press_ms().max(200) as u32;
            s.triggers.repeat_delay_ms = ui.get_repeat_delay_ms().clamp(150, 1000) as u32;
            s.triggers.repeat_interval_ms = ui.get_repeat_interval_ms().clamp(20, 200) as u32;
            s.triggers.long_press_repeat_delay_ms = ui.get_long_repeat_delay_ms().clamp(100, 1000) as u32;
            s.triggers.long_press_repeat_interval_ms = ui.get_long_repeat_interval_ms().clamp(30, 500) as u32;
            s.triggers.cursor_acceleration = ui.get_cursor_acceleration().round().clamp(0.0, 100.0) as u32;
        }
        let diff = settings_diff(&self.app.borrow().config.settings, &next);
        let Some((key, name)) = diff else { return };
        self.checkpoint(Some(format!("settings:{key}")), &format!("改{name}"));
        self.app.borrow_mut().config.settings = next;
        self.schedule_save();
    }

    /// 设置卡片的「恢复默认」：0 触控板、1 语音输入、2 按键判定（可以撤销）
    fn reset_settings(self: &Rc<Self>, section: i32) {
        let name = match section {
            0 => "触控板",
            1 => "语音输入",
            _ => "按键判定",
        };
        let defaults = Settings::default();
        let same = {
            let s = &self.app.borrow().config.settings;
            match section {
                0 => serde_json::to_value(&s.touchpad).ok() == serde_json::to_value(&defaults.touchpad).ok(),
                1 => serde_json::to_value(&s.voice).ok() == serde_json::to_value(&defaults.voice).ok(),
                _ => serde_json::to_value(&s.triggers).ok() == serde_json::to_value(&defaults.triggers).ok(),
            }
        };
        if same {
            self.toast(&format!("「{name}」已经是默认的了"));
            return;
        }
        self.checkpoint(None, &format!("恢复默认：{name}"));
        {
            let mut app = self.app.borrow_mut();
            let s = &mut app.config.settings;
            match section {
                0 => s.touchpad = defaults.touchpad,
                1 => s.voice = defaults.voice,
                _ => s.triggers = defaults.triggers,
            }
        }
        self.refresh_settings();
        self.schedule_save();
        self.toast_undo(&format!("「{name}」恢复默认了"));
    }

    fn autostart_changed(self: &Rc<Self>, on: bool) {
        if win::set_autostart(on) {
            self.app.borrow_mut().config.settings.autostart = on;
            self.schedule_save();
            self.toast(if on { "已设置开机自动启动后台" } else { "已取消开机自启" });
        } else {
            self.toast("修改开机自启失败");
        }
        if let Some(ui) = self.ui() {
            ui.set_autostart(win::autostart_enabled());
        }
    }
}
