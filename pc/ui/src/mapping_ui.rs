//! 按键映射、步骤编辑与总览界面的 UI 逻辑。

use super::*;

pub(crate) fn kind_index(kind: ModuleKind) -> i32 {
    ModuleKind::ALL.iter().position(|k| *k == kind).unwrap_or(0) as i32
}

fn trigger_index(trigger: Trigger) -> i32 {
    Trigger::ALL.iter().position(|t| *t == trigger).unwrap_or(0) as i32
}

/// 所有按键模块的位置：（第几页，页内下标）
pub(crate) fn button_refs(config: &Config) -> Vec<(usize, usize)> {
    config
        .layout
        .pages
        .iter()
        .enumerate()
        .flat_map(|(pi, page)| {
            page.modules.iter().enumerate().filter(|(_, m)| m.kind == ModuleKind::Button).map(move |(mi, _)| (pi, mi))
        })
        .collect()
}

// ───────── 按键的图标 ─────────

/// 按键的图标按动作挑（不看键上写的字）：（图标名，没有合适图标时写的两三个字，颜色）。
/// 颜色：1 青柠（回车）、2 橙（删除）、3 紫（换行、切换方案）、4 绿（^C）、0 中性
pub(crate) fn tile(module: &Module) -> (&'static str, String, i32) {
    match module.kind {
        ModuleKind::Touchpad => ("pad", String::new(), 0),
        ModuleKind::VoiceButton => ("mic", String::new(), 1),
        ModuleKind::Voice => ("text", String::new(), 0),
        ModuleKind::Button => steps_tile(&module.behaviors.click),
    }
}

/// 一串动作的图标：看第一步会做事的
pub(crate) fn steps_tile(steps: &[Step]) -> (&'static str, String, i32) {
    let Some(step) = steps.iter().find(|s| s.active() && !matches!(s.action, Action::Delay { .. })) else {
        return ("btn", String::new(), 0);
    };
    match &step.action {
        Action::Key { key } => key_tile(key),
        Action::Shortcut { keys } => shortcut_tile(keys),
        Action::Mouse { .. } => ("mouse", String::new(), 0),
        Action::Wheel { .. } => ("wheel", String::new(), 0),
        Action::CursorMove { .. } => ("move", String::new(), 0),
        Action::Paste { .. } => ("text", String::new(), 0),
        Action::Delay { .. } => ("clock", String::new(), 0),
        Action::OpenApp { .. } => ("app", String::new(), 0),
        Action::OpenWebsite { .. } => ("globe", String::new(), 0),
        Action::SwitchProfile { .. } => ("layers", String::new(), 3),
        Action::Disabled | Action::Unknown(_) => ("btn", String::new(), 0),
    }
}

fn key_tile(key: &str) -> (&'static str, String, i32) {
    match config::key_code(key) {
        Some(0x0D) => ("enter", String::new(), 1),
        Some(0x08 | 0x2E) => ("del", String::new(), 2),
        Some(0x26) => ("up", String::new(), 0),
        Some(0x28) => ("down", String::new(), 0),
        Some(0x25) => ("left", String::new(), 0),
        Some(0x27) => ("right", String::new(), 0),
        Some(0x09) => ("tab", String::new(), 0),
        Some(0xAD..=0xB3) => ("music", String::new(), 0),
        Some(_) => ("", short_key(key), 0),
        None => ("btn", String::new(), 0),
    }
}

/// 写在图标块上的按键名：两三个字
fn short_key(key: &str) -> String {
    match config::key_code(key) {
        Some(0x1B) => "Esc".into(),
        Some(0x20) => "空格".into(),
        Some(0x21) => "PgUp".into(),
        Some(0x22) => "PgDn".into(),
        Some(0x24) => "Home".into(),
        Some(0x23) => "End".into(),
        Some(0x2D) => "Ins".into(),
        Some(0x5D) => "Menu".into(),
        Some(0xA2 | 0xA3) => "Ctrl".into(),
        Some(0xA0 | 0xA1) => "Shift".into(),
        Some(0xA4 | 0xA5) => "Alt".into(),
        Some(0x5B | 0x5C) => "Win".into(),
        _ => key.trim().to_uppercase().chars().take(3).collect(),
    }
}

fn shortcut_tile(keys: &[String]) -> (&'static str, String, i32) {
    let vks: Vec<u16> = keys.iter().filter_map(|k| config::key_code(k)).collect();
    if vks.len() != keys.len() || vks.is_empty() {
        return ("kbd", String::new(), 0);
    }
    let shift = |vk: u16| matches!(vk, 0xA0 | 0xA1 | 0x10);
    let ctrl = |vk: u16| matches!(vk, 0xA2 | 0xA3 | 0x11);
    match vks.as_slice() {
        [_] => key_tile(&keys[0]),
        [s, 0x0D] if shift(*s) => ("wrap", String::new(), 3),
        [s, 0x09] if shift(*s) => ("stab", String::new(), 0),
        [c, 0x08] if ctrl(*c) => ("del", String::new(), 2),
        [c, k] if ctrl(*c) && keys[1].trim().chars().count() == 1 => {
            ("", format!("^{}", keys[1].trim().to_uppercase()), if *k == 0x43 { 4 } else { 0 })
        }
        _ => ("kbd", String::new(), 0),
    }
}

/// 映射页列表右边的小字：按住时不是「长按一次」就写按住时，否则写配了哪些双击、长按
fn button_tag(module: &Module) -> &'static str {
    let b = &module.behaviors;
    match module.hold_mode() {
        HoldMode::RepeatClick => "连发",
        HoldMode::Passthrough => "直通",
        HoldMode::RepeatLongPress => "重复长按",
        HoldMode::LongPress => match (any_active(&b.double_click), any_active(&b.long_press)) {
            (true, true) => "双击 · 长按",
            (true, false) => "双击",
            (false, true) => "长按",
            _ => "",
        },
    }
}

/// 总览、首页表格的一行
fn overview_row(module: &Module, index: usize, today: u32) -> OverviewRow {
    let b = &module.behaviors;
    let hold = module.hold_mode();
    let (icon, glyph, tone) = tile(module);
    OverviewRow {
        label: module.title().into(),
        key: module.title().into(),
        click: config::summarize(&b.click).into(),
        double: config::summarize(&b.double_click).into(),
        long: config::summarize(&b.long_press).into(),
        today: today as i32,
        index: index as i32,
        hold: hold_index(hold),
        hold_name: hold.name().into(),
        icon: icon.into(),
        glyph: glyph.into(),
        tone,
        ignored: !hold.judges_other_triggers() && (any_active(&b.double_click) || any_active(&b.long_press)),
    }
}

/// 动作序列里的一步 → 映射页的一行（不合法的参数带红字提示）。profiles：一共几个方案（切换方案要两个以上）
fn action_item(step: &Step, profiles: usize) -> ActionItem {
    let position = |table: &[(&str, &str)], value: &str| table.iter().position(|(code, _)| code.eq_ignore_ascii_case(value)).unwrap_or(0) as i32;
    let mut item = ActionItem { kind: step.action.kind_index(), row: -1, enabled: step.enabled, ..Default::default() };
    match &step.action {
        Action::Key { key } if item.kind == 9 => item.choice = position(&MEDIA_KEYS, key),
        // 还没选按键：下拉框标红写「请选择按键」
        Action::Key { key } if key.is_empty() => item.problem = "还没选按键：从下拉框里选一个，或者点「录制」按一下".into(),
        Action::Key { key } => match key_entry(key) {
            Some((index, row, name)) => {
                item.choice = index as i32;
                item.row = row as i32;
                item.shown = name.into();
            }
            None => {
                item.shown = key.as_str().into();
                item.problem = format!("不认识「{key}」这个按键名，从下拉框里重新选一个").into();
            }
        },
        Action::Shortcut { keys } => {
            item.text = keys.join("+").into();
            if keys.is_empty() {
                item.problem = "还没填组合键：用 + 连接，或者点「录制」按一下".into();
            } else if let Some(bad) = keys.iter().find(|k| config::key_code(k).is_none()) {
                item.problem = format!("不认识「{bad}」：键名照「按键」下拉框里的写（Ctrl、Shift、A、F5……），用 + 连接").into();
            }
        }
        Action::Mouse { button } => item.choice = position(&MOUSE_BUTTONS, button),
        Action::Wheel { direction } => item.choice = position(&DIRECTIONS, direction),
        Action::CursorMove { direction, distance } => {
            item.choice = position(&DIRECTIONS, direction);
            item.number = *distance as i32;
        }
        Action::Paste { text, mode } => {
            item.text = text.as_str().into();
            item.choice = match mode {
                None => 0,
                Some(PasteMode::Type) => 1,
                Some(PasteMode::Clipboard) => 2,
            };
            if text.is_empty() {
                item.problem = "还没填要输入的文字".into();
            }
        }
        Action::Delay { ms } => item.number = *ms as i32,
        Action::OpenApp { path, args, activate } => {
            item.text = path.as_str().into();
            item.args = args.as_str().into();
            item.flag = *activate;
            if let Some(problem) = app_path_problem(path) {
                item.problem = problem.into();
            }
        }
        Action::OpenWebsite { url } => {
            item.text = url.as_str().into();
            if url.trim().is_empty() {
                item.problem = "还没填网址".into();
            } else if url.trim().chars().any(char::is_whitespace) {
                item.problem = "网址里不能有空格".into();
            } else if normalize_url(url).is_none() {
                item.problem = "网址不对：只能打开 http、https 的网址".into();
            }
        }
        Action::SwitchProfile { direction, wrap } => {
            item.choice = if direction == "previous" { 1 } else { 0 };
            item.flag = *wrap;
            if profiles < 2 {
                item.problem = "现在只有一个方案，切换不会有效果：先在上面新增一个方案".into();
            }
        }
        Action::Disabled => {}
        Action::Unknown(raw) => {
            let text = raw.to_string();
            let short: String = text.chars().take(160).collect();
            item.text = if short.len() < text.len() { format!("{short}…") } else { short }.into();
        }
    }
    item
}


impl Ctx {
    /// 映射页正在编辑的按键（第几页，页内下标）
    pub(crate) fn map_target(&self) -> Option<(usize, usize)> {
        let app = self.app.borrow();
        button_refs(&app.config).get(app.map_index).copied()
    }

    /// 映射页正在编辑的按键「按住时」是什么、能不能选直通
    pub(crate) fn map_hold(&self) -> (HoldMode, bool) {
        let app = self.app.borrow();
        match button_refs(&app.config).get(app.map_index) {
            Some(&(pi, mi)) => {
                let module = &app.config.layout.pages[pi].modules[mi];
                (module.hold_mode(), module.passthrough_keys().is_some())
            }
            None => (HoldMode::LongPress, false),
        }
    }

    pub(crate) fn refresh_mapping(&self) {
        let Some(ui) = self.ui() else { return };
        let (hold, passthrough_ok) = {
            let mut app = self.app.borrow_mut();
            let count = button_refs(&app.config).len();
            app.map_index = app.map_index.min(count.saturating_sub(1));
            drop(app);
            self.map_hold()
        };
        let (count, index, trigger, title, page, items) = {
            let mut app = self.app.borrow_mut();
            // 连发、直通只看单击（双击、长按不判定）
            if !hold.judges_other_triggers() {
                app.map_trigger = Trigger::Click;
            }
            let refs = button_refs(&app.config);
            let multi = app.config.layout.pages.len() > 1;
            let (title, page, items) = match refs.get(app.map_index) {
                Some(&(pi, mi)) => {
                    let module = &app.config.layout.pages[pi].modules[mi];
                    let profiles = app.config.profiles.len();
                    let items: Vec<ActionItem> = module.behaviors.get(app.map_trigger).iter().map(|s| action_item(s, profiles)).collect();
                    let page = if multi { app.config.layout.pages[pi].name.clone() } else { String::new() };
                    (format!("{} · {}", module.title(), app.map_trigger.name()), page, items)
                }
                None => (String::new(), String::new(), Vec::new()),
            };
            (refs.len(), app.map_index, trigger_index(app.map_trigger), title, page, items)
        };
        ui.set_map_hold(hold_index(hold));
        ui.set_map_passthrough_ok(passthrough_ok);
        ui.set_map_button_count(count as i32);
        ui.set_map_button_index(index as i32);
        ui.set_map_trigger_index(trigger);
        ui.set_map_title(title.into());
        ui.set_map_page(page.into());
        ui.set_map_actions(ModelRc::new(VecModel::from(items)));
        self.refresh_map_list();
    }

    /// 映射页左边的列表：页面多于一页时按页分组（可以收起）；搜索时只列名字或动作里有这几个字的
    pub(crate) fn refresh_map_list(&self) {
        let Some(ui) = self.ui() else { return };
        let rows = {
            let query = self.map_query.borrow().trim().to_lowercase();
            let collapsed = self.collapsed.borrow();
            let app = self.app.borrow();
            let config = &app.config;
            let multi = config.layout.pages.len() > 1;
            let mut rows = Vec::new();
            let mut index = 0i32;
            for (pi, page) in config.layout.pages.iter().enumerate() {
                let mut items = Vec::new();
                for module in page.modules.iter().filter(|m| m.kind == ModuleKind::Button) {
                    let i = index;
                    index += 1;
                    if !query.is_empty() {
                        let b = &module.behaviors;
                        let hay = format!(
                            "{} {} {} {}",
                            module.title(),
                            config::summarize(&b.click),
                            config::summarize(&b.double_click),
                            config::summarize(&b.long_press)
                        )
                        .to_lowercase();
                        if !hay.contains(&query) {
                            continue;
                        }
                    }
                    let (icon, glyph, tone) = tile(module);
                    items.push(MapRow {
                        header: false,
                        text: module.title().into(),
                        tag: button_tag(module).into(),
                        icon: icon.into(),
                        glyph: glyph.into(),
                        tone,
                        index: i,
                        collapsed: false,
                        count: 0,
                    });
                }
                if items.is_empty() {
                    continue;
                }
                let folded = query.is_empty() && collapsed.contains(&page.id);
                if multi || !query.is_empty() {
                    rows.push(MapRow {
                        header: true,
                        text: page.name.as_str().into(),
                        index: pi as i32,
                        collapsed: folded,
                        count: items.len() as i32,
                        ..Default::default()
                    });
                }
                if !folded {
                    rows.extend(items);
                }
            }
            rows
        };
        ui.set_map_list(ModelRc::new(VecModel::from(rows)));
    }

    pub(crate) fn refresh_overview(&self) {
        let Some(ui) = self.ui() else { return };
        let rows: Vec<OverviewRow> = {
            let app = self.app.borrow();
            let today = self.today.borrow();
            button_refs(&app.config)
                .into_iter()
                .enumerate()
                .map(|(index, (pi, mi))| {
                    let module = &app.config.layout.pages[pi].modules[mi];
                    overview_row(module, index, today.get(&module.id).copied().unwrap_or(0))
                })
                .collect()
        };
        // 首页只列今天用得最多的 5 个，次数一样的保持原来的顺序
        let mut home = rows.clone();
        home.sort_by(|a, b| b.today.cmp(&a.today));
        home.truncate(5);
        ui.set_max_today(rows.iter().map(|r| r.today).max().unwrap_or(0));
        ui.set_overview(ModelRc::new(VecModel::from(rows)));
        ui.set_home_rows(ModelRc::new(VecModel::from(home)));
        self.refresh_map_list();
    }


    /// 布局页「设置它的映射」：去映射页，从单击开始
    pub(crate) fn edit_mapping(self: &Rc<Self>) {
        let target = {
            let app = self.app.borrow();
            app.selected.and_then(|i| button_refs(&app.config).iter().position(|&r| r == (app.page, i)))
        };
        if let Some(index) = target {
            let mut app = self.app.borrow_mut();
            app.map_index = index;
            app.map_trigger = Trigger::Click;
        }
        self.refresh_mapping();
        if let Some(ui) = self.ui() {
            ui.set_nav(2);
        }
    }

    // ───────── 映射 ─────────

    /// 换了按键：按法回到「单击」
    pub(crate) fn select_button(self: &Rc<Self>, index: i32) {
        {
            let mut app = self.app.borrow_mut();
            app.map_index = index.max(0) as usize;
            app.map_trigger = Trigger::Click;
        }
        self.refresh_mapping();
    }

    /// 映射页列表：收起 / 展开一页
    pub(crate) fn toggle_page(self: &Rc<Self>, page: i32) {
        let id = self.app.borrow().config.layout.pages.get(page.max(0) as usize).map(|p| p.id.clone());
        if let Some(id) = id {
            let mut collapsed = self.collapsed.borrow_mut();
            if !collapsed.remove(&id) {
                collapsed.insert(id);
            }
        }
        self.refresh_map_list();
    }

    pub(crate) fn search_buttons(self: &Rc<Self>, text: SharedString) {
        *self.map_query.borrow_mut() = text.to_string();
        self.refresh_map_list();
    }

    pub(crate) fn select_trigger(self: &Rc<Self>, index: i32) {
        self.app.borrow_mut().map_trigger = Trigger::ALL[index.clamp(0, 2) as usize];
        self.refresh_mapping(); // 连发、直通的按键会改回单击
    }

    /// 点了灰掉的双击、长按：说明为什么用不了
    pub(crate) fn trigger_blocked(self: &Rc<Self>, index: i32) {
        let trigger = Trigger::ALL[index.clamp(0, 2) as usize];
        let (hold, title) = {
            let app = self.app.borrow();
            match button_refs(&app.config).get(app.map_index) {
                Some(&(pi, mi)) => {
                    let module = &app.config.layout.pages[pi].modules[mi];
                    (module.hold_mode(), module.title())
                }
                None => return,
            }
        };
        self.toast(&format!("「{title}」按住时是「{}」，{}不生效；要用就改成「长按一次」或「重复长按」", hold.name(), trigger.name()));
    }

    /// 映射页里的「按住时」
    pub(crate) fn map_hold_changed(self: &Rc<Self>, index: i32) {
        let target = self.map_target();
        self.set_hold(target, index);
    }

    /// 改当前按键、当前按法的动作序列。
    pub(crate) fn edit_steps(self: &Rc<Self>, change: impl FnOnce(&mut Vec<Step>)) -> bool {
        let mut app = self.app.borrow_mut();
        let Some(&(pi, mi)) = button_refs(&app.config).get(app.map_index) else { return false };
        let trigger = app.map_trigger;
        change(app.config.layout.pages[pi].modules[mi].behaviors.get_mut(trigger));
        true
    }

    /// 改第 index 步
    pub(crate) fn edit_step(self: &Rc<Self>, index: i32, change: impl FnOnce(&mut Step)) -> bool {
        let index = index.max(0) as usize;
        let mut found = false;
        self.edit_steps(|steps| {
            if let Some(step) = steps.get_mut(index) {
                change(step);
                found = true;
            }
        });
        found
    }

    /// 动作列表结构变了（增删、换顺序、换类型）：重建列表。「按住时」的默认值、能不能直通可能跟着变。
    /// 重建以后行里原来有焦点的输入框没了，焦点还给主窗口
    pub(crate) fn actions_restructured(self: &Rc<Self>) {
        self.refresh_mapping();
        self.restore_focus();
        self.refresh_selected_hold();
        self.refresh_canvas();
        self.refresh_overview();
        self.schedule_save();
    }

    /// 只改了第 index 步的参数：原地更新这一行，不重建列表（免得打断正在输入的文本框）。
    /// keep 用来把文本框里正在输入的字原样放回去（存进配置的可能去掉了空格、引号）
    pub(crate) fn step_edited(self: &Rc<Self>, index: i32, keep: impl FnOnce(&mut ActionItem)) {
        let Some(ui) = self.ui() else { return };
        let index = index.max(0) as usize;
        let item = {
            let app = self.app.borrow();
            button_refs(&app.config).get(app.map_index).and_then(|&(pi, mi)| {
                let profiles = app.config.profiles.len();
                app.config.layout.pages[pi].modules[mi].behaviors.get(app.map_trigger).get(index).map(|s| action_item(s, profiles))
            })
        };
        let model = ui.get_map_actions();
        if let Some(mut item) = item {
            keep(&mut item);
            if index < model.row_count() {
                model.set_row_data(index, item);
            }
        }
        // 「按住时」可能跟着变：停用了一步、单击不再是一个按键（直通退回长按一次）……
        let (hold, passthrough_ok) = self.map_hold();
        if !hold.judges_other_triggers() && self.app.borrow().map_trigger != Trigger::Click {
            self.refresh_mapping();
        } else {
            ui.set_map_hold(hold_index(hold));
            ui.set_map_passthrough_ok(passthrough_ok);
        }
        self.refresh_selected_hold();
        self.refresh_canvas();
        self.refresh_overview();
        self.schedule_save();
    }

    /// 这一处的名字（撤销提示里用）：「↑ · 单击」
    pub(crate) fn map_place(&self) -> String {
        let app = self.app.borrow();
        button_refs(&app.config)
            .get(app.map_index)
            .map(|&(pi, mi)| format!("{} · {}", app.config.layout.pages[pi].modules[mi].title(), app.map_trigger.name()))
            .unwrap_or_default()
    }

    /// 新加的一步先空着（「请选择按键」，标红），免得忘了改就按出回车
    pub(crate) fn add_action(self: &Rc<Self>) {
        let label = format!("给「{}」添加动作", self.map_place());
        self.change_steps(None, &label, |steps| steps.push(Step::new(Action::default_of_kind(0))));
    }

    pub(crate) fn remove_action(self: &Rc<Self>, index: i32) {
        let index = index.max(0) as usize;
        let label = format!("删除「{}」的第 {} 步", self.map_place(), index + 1);
        self.change_steps(None, &label, |steps| {
            if index < steps.len() {
                steps.remove(index);
            }
        });
    }

    pub(crate) fn move_action(self: &Rc<Self>, index: i32, delta: i32) {
        let (from, to) = (index, index + delta);
        let label = format!("调整「{}」的动作顺序", self.map_place());
        self.change_steps(None, &label, |steps| {
            if from >= 0 && to >= 0 && (from as usize) < steps.len() && (to as usize) < steps.len() {
                steps.swap(from as usize, to as usize);
            }
        });
    }

    /// 编辑参数时的撤销记号：同一个按键、同一种按法、同一步的同一处连着改合成一步
    pub(crate) fn step_key(&self, field: &str, index: i32) -> Option<String> {
        let app = self.app.borrow();
        let &(pi, mi) = button_refs(&app.config).get(app.map_index)?;
        Some(format!("{field}:{}:{}:{index}", app.config.layout.pages[pi].modules[mi].id, app.map_trigger.code()))
    }

    /// 改了「切换方案」的方向、回不回绕：所有方案里这个位置的跟着改
    pub(crate) fn sync_shared_switch(self: &Rc<Self>, index: i32) {
        let target = {
            let app = self.app.borrow();
            button_refs(&app.config).get(app.map_index).and_then(|&(pi, mi)| {
                let module = &app.config.layout.pages[pi].modules[mi];
                let step = module.behaviors.get(app.map_trigger).get(index.max(0) as usize)?;
                matches!(step.action, Action::SwitchProfile { .. }).then(|| (module.id.clone(), app.map_trigger, step.action.clone()))
            })
        };
        if let Some((module, trigger, action)) = target {
            self.app.borrow_mut().config.update_shared_switch(&module, trigger, &action);
        }
    }

    /// 换动作类型：参数换成新类型的默认值（按键和组合键之间互换时留着键），id、启用不变
    pub(crate) fn action_kind(self: &Rc<Self>, index: i32, kind: i32) {
        if kind < 0 {
            return;
        }
        let index = index.max(0) as usize;
        let label = format!("改「{}」第 {} 步的类型", self.map_place(), index + 1);
        let changed = self.change_steps(None, &label, |steps| {
            let Some(step) = steps.get_mut(index) else { return };
            if step.action.kind_index() == kind {
                return;
            }
            step.action = match (&step.action, kind) {
                (Action::Key { key }, 1) if !key.is_empty() => Action::Shortcut { keys: vec![key.clone()] },
                (Action::Shortcut { keys }, 0) if keys.len() == 1 && key_entry(&keys[0]).is_some() => Action::Key { key: keys[0].clone() },
                _ => Action::default_of_kind(kind as usize),
            };
        });
        // 被确认框拦下（切换方案）时下拉框要改回去
        if !changed {
            self.refresh_mapping();
        }
    }

    /// 下拉框：按键（key_list 里的位置）、媒体键、鼠标键、方向、输入方式
    pub(crate) fn action_choice(self: &Rc<Self>, index: i32, choice: i32) {
        let choice = choice.max(0) as usize;
        self.checkpoint(None, &format!("改「{}」第 {} 步", self.map_place(), index + 1));
        if self.edit_step(index, |step| {
            let media = step.action.kind_index() == 9;
            match &mut step.action {
                Action::Key { key } if media => *key = MEDIA_KEYS.get(choice).map_or("MediaPlayPause", |(c, _)| *c).into(),
                Action::Key { key } => *key = key_list().get(choice).map_or("Enter", |(c, _)| *c).into(),
                Action::Mouse { button } => *button = MOUSE_BUTTONS.get(choice).map_or("left", |(c, _)| *c).into(),
                Action::Wheel { direction } | Action::CursorMove { direction, .. } => {
                    *direction = DIRECTIONS.get(choice).map_or("up", |(c, _)| *c).into()
                }
                Action::Paste { mode, .. } => {
                    *mode = match choice {
                        1 => Some(PasteMode::Type),
                        2 => Some(PasteMode::Clipboard),
                        _ => None,
                    }
                }
                Action::SwitchProfile { direction, .. } => *direction = PROFILE_DIRECTIONS.get(choice).map_or("next", |(c, _)| *c).into(),
                _ => {}
            }
        }) {
            self.sync_shared_switch(index);
            self.step_edited(index, |_| {});
        }
    }

    /// 文本框：组合键、要输入的文字、程序路径、网址
    pub(crate) fn action_text(self: &Rc<Self>, index: i32, text: SharedString) {
        self.checkpoint(self.step_key("text", index), &format!("改「{}」第 {} 步", self.map_place(), index + 1));
        if self.edit_step(index, |step| match &mut step.action {
            Action::Shortcut { keys } => *keys = split_shortcut(&text),
            Action::Paste { text: value, .. } => *value = text.to_string(),
            // 资源管理器「复制文件地址」会带引号
            Action::OpenApp { path, .. } => *path = text.trim().trim_matches('"').to_string(),
            Action::OpenWebsite { url } => *url = text.trim().to_string(),
            _ => {}
        }) {
            self.step_edited(index, |item| item.text = text);
        }
    }

    /// 打开应用的启动参数
    pub(crate) fn action_args(self: &Rc<Self>, index: i32, text: SharedString) {
        self.checkpoint(self.step_key("args", index), &format!("改「{}」第 {} 步的启动参数", self.map_place(), index + 1));
        if self.edit_step(index, |step| {
            if let Action::OpenApp { args, .. } = &mut step.action {
                *args = text.trim().to_string();
            }
        }) {
            self.step_edited(index, |item| item.args = text);
        }
    }

    /// 数字：光标移动的距离、等待的毫秒数
    pub(crate) fn action_number(self: &Rc<Self>, index: i32, number: i32) {
        self.checkpoint(self.step_key("number", index), &format!("改「{}」第 {} 步", self.map_place(), index + 1));
        if self.edit_step(index, |step| match &mut step.action {
            Action::CursorMove { distance, .. } => *distance = number.clamp(1, MAX_CURSOR_DISTANCE as i32) as u32,
            Action::Delay { ms } => *ms = number.clamp(0, MAX_DELAY_MS as i32) as u64,
            _ => {}
        }) {
            self.step_edited(index, |_| {});
        }
    }

    /// 打开应用：已经在运行就切到它的窗口；切换方案：回不回绕
    pub(crate) fn action_flag(self: &Rc<Self>, index: i32, on: bool) {
        self.checkpoint(None, &format!("改「{}」第 {} 步", self.map_place(), index + 1));
        if self.edit_step(index, |step| match &mut step.action {
            Action::OpenApp { activate, .. } => *activate = on,
            Action::SwitchProfile { wrap, .. } => *wrap = on,
            _ => {}
        }) {
            self.sync_shared_switch(index);
            self.step_edited(index, |_| {});
        }
    }

    /// 每一步的启用开关（停用的步骤执行时跳过）
    pub(crate) fn action_enabled(self: &Rc<Self>, index: i32, on: bool) {
        let label = format!("{}「{}」的第 {} 步", if on { "启用" } else { "停用" }, self.map_place(), index + 1);
        self.checkpoint(None, &label);
        if self.edit_step(index, |step| step.enabled = on) {
            self.step_edited(index, |_| {});
        }
    }

    /// 打开应用的「浏览…」：在别的线程里开对话框，选完填进那一步（认 id，中途换了按键也不会填错地方）
    pub(crate) fn browse(self: &Rc<Self>, index: i32) {
        let target = {
            let app = self.app.borrow();
            button_refs(&app.config).get(app.map_index).and_then(|&(pi, mi)| {
                let module = &app.config.layout.pages[pi].modules[mi];
                let step = module.behaviors.get(app.map_trigger).get(index.max(0) as usize)?;
                Some((module.id.clone(), app.map_trigger, step.id.clone()))
            })
        };
        let Some((module_id, trigger, step_id)) = target else { return };
        win::file_dialog(win::FileDialog::App, move |path| {
            with_ctx(|ctx| {
                if let Some(path) = path {
                    ctx.app_picked(&module_id, trigger, &step_id, path);
                }
            })
        });
    }

    pub(crate) fn app_picked(self: &Rc<Self>, module_id: &str, trigger: Trigger, step_id: &str, path: String) {
        let title = self.app.borrow().config.find_module(module_id).map(Module::title).unwrap_or_default();
        self.checkpoint(None, &format!("给「{title} · {}」选程序", trigger.name()));
        let found = {
            let mut app = self.app.borrow_mut();
            let module = app.config.layout.pages.iter_mut().flat_map(|p| p.modules.iter_mut()).find(|m| m.id == module_id);
            match module.and_then(|m| m.behaviors.get_mut(trigger).iter_mut().find(|s| s.id == step_id)) {
                Some(step) => {
                    if let Action::OpenApp { path: p, .. } = &mut step.action {
                        *p = path;
                    }
                    true
                }
                None => false,
            }
        };
        if found {
            self.actions_restructured();
        } else {
            self.toast("那一步已经不在了，没有填进去");
        }
    }

}
