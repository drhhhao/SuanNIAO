//! 手机布局网格编辑、翻页与第三方遥控器导入的 UI 逻辑。

use super::*;

/// 拖到别的模块上能不能互换：能的话返回被换走的模块（页内下标）和它们的新位置。
/// - 压到的模块都整个落在目标位置里：它们一起挪到原来的位置（相对位置不变），同尺寸互换就是这种；
/// - 只压到一个、它没有整个在里面：把它挪到原来的左上角，放得下才换。
/// 挪完以后所有模块都要在网格里、互不重叠
fn swap_plan(config: &Config, page: usize, index: usize, target: Rect) -> Option<Vec<(usize, Rect)>> {
    let modules = &config.layout.pages.get(page)?.modules;
    let me = modules.get(index)?.rect();
    let (columns, rows) = config.grid();
    if !target.inside(columns, rows) || ((target.x - me.x).abs() < geometry::EPS && (target.y - me.y).abs() < geometry::EPS) {
        return None;
    }
    let hit: Vec<usize> = modules.iter().enumerate().filter(|(i, m)| *i != index && m.rect().overlaps(&target)).map(|(i, _)| i).collect();
    if hit.is_empty() {
        return None;
    }
    let within = |outer: &Rect, inner: &Rect| {
        inner.x >= outer.x - geometry::EPS
            && inner.y >= outer.y - geometry::EPS
            && inner.right() <= outer.right() + geometry::EPS
            && inner.bottom() <= outer.bottom() + geometry::EPS
    };
    let plan: Vec<(usize, Rect)> = if hit.iter().all(|&i| within(&target, &modules[i].rect())) {
        let (dx, dy) = (me.x - target.x, me.y - target.y);
        hit.iter()
            .map(|&i| {
                let r = modules[i].rect();
                (i, Rect::new(r.x + dx, r.y + dy, r.w, r.h).tidy())
            })
            .collect()
    } else if hit.len() == 1 {
        let r = modules[hit[0]].rect();
        vec![(hit[0], Rect::new(me.x, me.y, r.w, r.h).tidy())]
    } else {
        return None;
    };
    let mut rects: Vec<Rect> = modules.iter().map(Module::rect).collect();
    rects[index] = target;
    for &(i, r) in &plan {
        rects[i] = r;
    }
    for (i, r) in rects.iter().enumerate() {
        if !r.inside(columns, rows) || rects[i + 1..].iter().any(|o| o.overlaps(r)) {
            return None;
        }
    }
    Some(plan)
}

impl Ctx {
    pub(crate) fn module_items(page: &Page) -> Vec<ModuleItem> {
        page.modules
            .iter()
            .map(|m| ModuleItem {
                id: m.id.as_str().into(),
                kind: m.kind.code().into(),
                label: m.title().into(),
                x: m.x as f32,
                y: m.y as f32,
                w: m.w as f32,
                h: m.h as f32,
                repeat: m.repeats(),
            })
            .collect()
    }

    pub(crate) fn refresh_canvas(&self) {
        let (items, home, home_name) = {
            let app = self.app.borrow();
            let pages = &app.config.layout.pages;
            (Self::module_items(&pages[app.page]), Self::module_items(&pages[0]), pages[0].name.clone())
        };
        sync_rows(&self.modules, items);
        // 首页的「手机布局」卡片看第一页（主页），不跟着布局页正在看的那页走
        if let Some(ui) = self.ui() {
            ui.set_home_modules(ModelRc::new(VecModel::from(home)));
            ui.set_home_page_name(home_name.into());
        }
    }

    pub(crate) fn refresh_page_names(&self) {
        let Some(ui) = self.ui() else { return };
        let names: Vec<String> = self.app.borrow().config.layout.pages.iter().map(|p| p.name.clone()).collect();
        ui.set_page_names(strings(names.iter().map(String::as_str)));
    }

    pub(crate) fn refresh_layout(&self) {
        let Some(ui) = self.ui() else { return };
        let (page, page_name, columns, rows, selected) = {
            let mut app = self.app.borrow_mut();
            app.page = app.page.min(app.config.layout.pages.len() - 1);
            let page = &app.config.layout.pages[app.page];
            let selected = app.selected.and_then(|i| page.modules.get(i).map(|m| (i, m.clone())));
            let result = (app.page, page.name.clone(), app.config.layout.columns, app.config.layout.rows, selected.clone());
            if selected.is_none() {
                app.selected = None;
            }
            result
        };
        self.refresh_page_names();
        ui.set_page_index(page as i32);
        ui.set_page_name(page_name.into());
        ui.set_columns(columns as i32);
        ui.set_rows(rows as i32);
        self.refresh_canvas();
        match selected {
            Some((i, m)) => {
                ui.set_sel_kind(kind_index(m.kind));
                ui.set_sel_label(m.label.as_str().into());
                ui.set_sel_x(m.x as f32);
                ui.set_sel_y(m.y as f32);
                ui.set_sel_w(m.w as f32);
                ui.set_sel_h(m.h as f32);
                ui.set_sel_hold(hold_index(m.hold_mode()));
                ui.set_sel_passthrough_ok(m.passthrough_keys().is_some());
                ui.set_selected_module(i as i32);
            }
            None => ui.set_selected_module(-1),
        }
    }

    // ───────── 布局 ─────────

    pub(crate) fn select_page(self: &Rc<Self>, index: i32) {
        {
            let mut app = self.app.borrow_mut();
            app.page = (index.max(0) as usize).min(app.config.layout.pages.len() - 1);
            app.selected = None;
        }
        self.refresh_layout();
    }

    /// 新页面的名字：「第 N 页」，重名就往后数
    pub(crate) fn new_page_name(config: &Config) -> String {
        (config.layout.pages.len() + 1..).map(|n| format!("第 {n} 页")).find(|n| !config.layout.pages.iter().any(|p| &p.name == n)).unwrap()
    }

    pub(crate) fn add_page(self: &Rc<Self>) {
        let name = Self::new_page_name(&self.app.borrow().config);
        self.checkpoint(None, &format!("新建页面「{name}」"));
        {
            let mut app = self.app.borrow_mut();
            let id = app.config.new_id("page");
            app.config.layout.pages.push(Page { id, name, modules: Vec::new() });
            app.page = app.config.layout.pages.len() - 1;
            app.selected = None;
        }
        self.changed();
    }

    pub(crate) fn rename_page(self: &Rc<Self>, name: SharedString) {
        let page = self.app.borrow().page;
        self.checkpoint(Some(format!("page-name:{page}")), "给页面改名");
        {
            let mut app = self.app.borrow_mut();
            let page = app.page;
            app.config.layout.pages[page].name = name.to_string();
        }
        self.refresh_page_names();
        self.refresh_mapping();
        self.refresh_overview();
        self.refresh_canvas();
        self.schedule_save();
    }

    /// 删除这一页：有模块时先确认（写明有几个模块、几个方案里的映射会一起删），删完可以撤销
    pub(crate) fn delete_page(self: &Rc<Self>) {
        let (page_id, name, count, buttons, pages) = {
            let app = self.app.borrow();
            let page = &app.config.layout.pages[app.page];
            let buttons: Vec<String> = page.modules.iter().filter(|m| m.kind == ModuleKind::Button).map(|m| m.id.clone()).collect();
            (page.id.clone(), page.name.clone(), page.modules.len(), buttons, app.config.layout.pages.len())
        };
        if pages <= 1 {
            self.toast("至少要留一页");
            return;
        }
        if count == 0 {
            self.do_delete_page(&page_id);
            return;
        }
        let (mapped, profiles) = self.app.borrow().config.mapping_impact(&buttons);
        let mapping = if mapped > 0 {
            if profiles > 1 {
                format!("，其中 {mapped} 个按键在 {profiles} 个方案里配的动作也会一起删")
            } else {
                format!("，其中 {mapped} 个按键配的动作也会一起删")
            }
        } else {
            String::new()
        };
        self.open_confirm(
            "删除页面",
            &format!("删除「{name}」？这一页的 {count} 个模块会一起删掉{mapping}。删完可以撤销。"),
            "删除",
            true,
            tools::Confirm::DeletePage(page_id),
        );
    }

    pub(crate) fn do_delete_page(self: &Rc<Self>, page_id: &str) {
        let Some(name) = self.app.borrow().config.layout.pages.iter().find(|p| p.id == page_id).map(|p| p.name.clone()) else { return };
        self.checkpoint(None, &format!("删除页面「{name}」"));
        {
            let mut app = self.app.borrow_mut();
            if app.config.layout.pages.len() <= 1 {
                return;
            }
            if let Some(index) = app.config.layout.pages.iter().position(|p| p.id == page_id) {
                app.config.layout.pages.remove(index);
                app.page = index.min(app.config.layout.pages.len() - 1);
            }
            app.selected = None;
        }
        self.changed();
        self.toast_undo(&format!("已删除页面「{name}」"));
    }

    // ───────── 网格 ─────────

    pub(crate) fn grid_open_request(self: &Rc<Self>) {
        if let Some(ui) = self.ui() {
            ui.set_grid_open(true);
        }
    }

    /// 改成 columns × rows 有什么问题（空的就是没问题）
    pub(crate) fn grid_problem(self: &Rc<Self>, columns: i32, rows: i32) -> SharedString {
        let app = self.app.borrow();
        let (c, r) = (columns.clamp(2, 8) as f64, rows.clamp(3, 16) as f64);
        let outside = app.config.layout.pages.iter().flat_map(|p| p.modules.iter()).find(|m| {
            m.rect().right() > c + geometry::EPS || m.rect().bottom() > r + geometry::EPS
        });
        match outside {
            Some(m) => format!("「{}」会超出 {columns} 列 × {rows} 行：先把它挪进来或改小", m.title()).into(),
            None => SharedString::new(),
        }
    }

    pub(crate) fn grid_apply(self: &Rc<Self>, columns: i32, rows: i32) {
        if !self.grid_problem(columns, rows).is_empty() {
            return;
        }
        let (columns, rows) = (columns.clamp(2, 8) as u32, rows.clamp(3, 16) as u32);
        self.checkpoint(None, &format!("网格改成 {columns} 列 × {rows} 行"));
        {
            let mut app = self.app.borrow_mut();
            app.config.layout.columns = columns;
            app.config.layout.rows = rows;
        }
        self.grid_close();
        self.changed();
        self.toast_undo(&format!("网格改成了 {columns} 列 × {rows} 行"));
    }

    pub(crate) fn grid_close(self: &Rc<Self>) {
        if let Some(ui) = self.ui() {
            ui.set_grid_open(false);
        }
        self.restore_focus();
    }

    // ───────── 模块 ─────────

    pub(crate) fn select_module(self: &Rc<Self>, index: i32) {
        self.app.borrow_mut().selected = (index >= 0).then_some(index as usize);
        self.refresh_layout();
    }

    /// 把第 index 个模块放到 rect（单位是格）。放不下时试试和那里的模块互换；还不行就提示并还原。
    pub(crate) fn place(self: &Rc<Self>, index: usize, rect: Rect) {
        let rect = rect.tidy();
        let (page, title, plan, fits) = {
            let app = self.app.borrow();
            let page = app.page;
            let Some(module) = app.config.layout.pages[page].modules.get(index) else { return };
            let fits = app.config.fits(page, Some(index), rect);
            let plan = if fits { None } else { swap_plan(&app.config, page, index, rect) };
            (page, module.title(), plan, fits)
        };
        if !fits && plan.is_none() {
            self.toast(&format!("那里放不下：会和别的模块重叠、超出屏幕，或者小于 {} 格", show(MIN_SIZE)));
            self.refresh_layout();
            return;
        }
        match &plan {
            Some(plan) => {
                let other = plan.first().map(|&(i, _)| self.app.borrow().config.layout.pages[page].modules[i].title()).unwrap_or_default();
                self.checkpoint(None, &format!("把「{title}」和「{other}」互换位置"));
            }
            None => self.checkpoint(Some(format!("rect:{page}:{index}")), &format!("调整「{title}」的位置和大小")),
        }
        {
            let mut app = self.app.borrow_mut();
            let modules = &mut app.config.layout.pages[page].modules;
            modules[index].set_rect(rect);
            for &(i, r) in plan.iter().flatten() {
                modules[i].set_rect(r);
            }
            app.selected = Some(index);
        }
        self.refresh_layout();
        self.schedule_save();
        if let Some(plan) = plan {
            let names: Vec<String> = plan.iter().map(|&(i, _)| self.app.borrow().config.layout.pages[page].modules[i].title()).collect();
            self.toast_undo(&format!("「{title}」和「{}」互换了位置", names.join("」「")));
        }
    }

    pub(crate) fn current_rect(&self, index: usize) -> Option<Rect> {
        let app = self.app.borrow();
        app.config.layout.pages[app.page].modules.get(index).map(Module::rect)
    }

    /// 拖动中：算出松手后模块会在哪（对齐、不重叠、不出界），画布上画成虚影；拖到别的模块上能互换就画出它会去哪
    pub(crate) fn drag_preview(self: &Rc<Self>, index: i32, edges: i32, dx: f32, dy: f32, free: bool) -> Ghost {
        let app = self.app.borrow();
        let page = app.page;
        let Some(module) = usize::try_from(index).ok().and_then(|i| app.config.layout.pages[page].modules.get(i)) else {
            return Ghost::default();
        };
        let (columns, rows) = app.config.grid();
        let others = app.config.others(page, Some(index as usize));
        let edges = edges.clamp(0, 15) as u8;
        let (rect, ok) = geometry::drag(module.rect(), edges, dx as f64, dy as f64, !free, &others, columns, rows);
        if edges == 0 && !ok {
            if let Some(plan) = swap_plan(&app.config, page, index as usize, rect) {
                let modules = &app.config.layout.pages[page].modules;
                let moved: Vec<Area> = plan.iter().map(|(_, r)| Area { x: r.x as f32, y: r.y as f32, w: r.w as f32, h: r.h as f32 }).collect();
                let label = if plan.len() == 1 { format!("和「{}」互换", modules[plan[0].0].title()) } else { format!("和 {} 个模块互换", plan.len()) };
                return Ghost {
                    x: rect.x as f32,
                    y: rect.y as f32,
                    w: rect.w as f32,
                    h: rect.h as f32,
                    ok: true,
                    label: label.into(),
                    moved: ModelRc::new(VecModel::from(moved)),
                };
            }
        }
        let label = if edges == 0 { format!("左 {} · 上 {}", show(rect.x), show(rect.y)) } else { format!("宽 {} × 高 {}", show(rect.w), show(rect.h)) };
        Ghost { x: rect.x as f32, y: rect.y as f32, w: rect.w as f32, h: rect.h as f32, ok, label: label.into(), moved: ModelRc::default() }
    }

    pub(crate) fn place_module(self: &Rc<Self>, index: i32, x: f32, y: f32, w: f32, h: f32) {
        if index >= 0 {
            self.place(index as usize, Rect::new(x as f64, y as f64, w as f64, h as f64));
        }
    }

    pub(crate) fn drag_failed(self: &Rc<Self>) {
        self.toast("那里放不下：会重叠或超出屏幕（拖到一样大的模块上能互换）");
    }

    /// 属性面板里直接输入的数
    pub(crate) fn rect_changed(self: &Rc<Self>, x: f32, y: f32, w: f32, h: f32) {
        let selected = self.app.borrow().selected;
        if let Some(index) = selected {
            self.place(index, Rect::new(x as f64, y as f64, w as f64, h as f64));
        }
    }

    /// 属性面板里的加减：走到下一个 1/4 格。field 0 左、1 上、2 宽、3 高
    pub(crate) fn nudge(self: &Rc<Self>, field: i32, dir: i32) {
        let selected = self.app.borrow().selected;
        let Some((index, mut rect)) = selected.and_then(|i| self.current_rect(i).map(|r| (i, r))) else { return };
        match field {
            0 => rect.x = geometry::step(rect.x, dir),
            1 => rect.y = geometry::step(rect.y, dir),
            2 => rect.w = geometry::step(rect.w, dir).max(MIN_SIZE),
            _ => rect.h = geometry::step(rect.h, dir).max(MIN_SIZE),
        }
        self.place(index, rect);
    }

    /// 添加模块：放在这一页第一个空位（放不下原来的大小就试小一点的）；这一页满了就新建一页放进去
    pub(crate) fn add_module(self: &Rc<Self>, kind: i32) {
        let kind = ModuleKind::ALL[kind.clamp(0, 3) as usize];
        self.checkpoint(None, &format!("添加{}", kind.name()));
        let new_page = {
            let mut app = self.app.borrow_mut();
            let columns = app.config.layout.columns;
            let (w, h) = match kind {
                ModuleKind::Button => (1.0, 1.0),
                ModuleKind::Touchpad => (2.0, 2.0),
                ModuleKind::Voice => (columns.min(4) as f64, 2.0),
                ModuleKind::VoiceButton => (columns.min(2) as f64, 1.0),
            };
            let page = app.page;
            let spot = [(w, h), (1.0, 1.0), (MIN_SIZE, MIN_SIZE)].into_iter().find_map(|(w, h)| app.config.free_spot(page, w, h).map(|(x, y)| (x, y, w, h)));
            let (page, (x, y, w, h), new_page) = match spot {
                Some(spot) => (page, spot, None),
                None => {
                    let name = Self::new_page_name(&app.config);
                    let id = app.config.new_id("page");
                    app.config.layout.pages.push(Page { id, name: name.clone(), modules: Vec::new() });
                    (app.config.layout.pages.len() - 1, (0.0, 0.0, w, h), Some(name))
                }
            };
            let id = app.config.new_id(kind.code());
            let label = if kind == ModuleKind::Button { "新按键".to_string() } else { kind.name().to_string() };
            app.config.layout.pages[page].modules.push(Module { id, kind, label, x, y, w, h, ..Default::default() });
            app.page = page;
            app.selected = Some(app.config.layout.pages[page].modules.len() - 1);
            new_page
        };
        self.changed();
        if let Some(name) = new_page {
            self.toast_undo(&format!("这一页满了，放到了新页面「{name}」"));
        }
    }

    /// 删除选中的模块：按键在哪个方案里配了动作就先确认，删完可以撤销
    pub(crate) fn delete_module(self: &Rc<Self>) {
        let target = {
            let app = self.app.borrow();
            let page = &app.config.layout.pages[app.page];
            app.selected.and_then(|i| page.modules.get(i)).map(|m| (page.id.clone(), m.id.clone(), m.title(), m.kind))
        };
        let Some((page_id, module_id, title, kind)) = target else { return };
        if kind == ModuleKind::Button {
            let (mapped, profiles) = self.app.borrow().config.mapping_impact(std::slice::from_ref(&module_id));
            if mapped > 0 {
                let place = if profiles > 1 { format!("它在 {profiles} 个方案里配的动作") } else { "它配的动作".to_string() };
                self.open_confirm(
                    "删除按键",
                    &format!("删除「{title}」？{place}也会一起删。删完可以撤销。"),
                    "删除",
                    true,
                    tools::Confirm::DeleteModule(page_id, module_id),
                );
                return;
            }
        }
        self.do_delete_module(&page_id, &module_id);
    }

    pub(crate) fn do_delete_module(self: &Rc<Self>, page_id: &str, module_id: &str) {
        let title = {
            let app = self.app.borrow();
            app.config.layout.pages.iter().find(|p| p.id == page_id).and_then(|p| p.modules.iter().find(|m| m.id == module_id)).map(Module::title)
        };
        let Some(title) = title else { return };
        self.checkpoint(None, &format!("删除「{title}」"));
        {
            let mut app = self.app.borrow_mut();
            if let Some(page) = app.config.layout.pages.iter_mut().find(|p| p.id == page_id) {
                page.modules.retain(|m| m.id != module_id);
            }
            app.selected = None;
        }
        self.changed();
        self.toast_undo(&format!("已删除「{title}」"));
    }

    /// 改模块类型：名字留着（按键改成触控板再改回来，还是原来的名字）
    pub(crate) fn kind_changed(self: &Rc<Self>, kind: i32) {
        let kind = ModuleKind::ALL[kind.clamp(0, 3) as usize];
        let title = {
            let app = self.app.borrow();
            app.selected.and_then(|i| app.config.layout.pages[app.page].modules.get(i)).map(Module::title)
        };
        let Some(title) = title else { return };
        self.checkpoint(None, &format!("把「{title}」改成{}", kind.name()));
        {
            let mut app = self.app.borrow_mut();
            let page = app.page;
            let Some(index) = app.selected else { return };
            let module = &mut app.config.layout.pages[page].modules[index];
            module.kind = kind;
            // 原来是触控板这些（名字就是类型名）改成按键：起个新名字
            if kind == ModuleKind::Button && (module.label.trim().is_empty() || ModuleKind::ALL.iter().any(|k| k.name() == module.label)) {
                module.label = "新按键".into();
            }
        }
        self.changed();
    }

    pub(crate) fn label_changed(self: &Rc<Self>, label: SharedString) {
        let target = {
            let app = self.app.borrow();
            (app.page, app.selected)
        };
        self.checkpoint(Some(format!("label:{}:{:?}", target.0, target.1)), "改按键上的字");
        {
            let mut app = self.app.borrow_mut();
            let page = app.page;
            let Some(index) = app.selected else { return };
            app.config.layout.pages[page].modules[index].label = label.to_string();
        }
        // 只刷新画布和列表，不动正在输入的文本框
        self.refresh_canvas();
        self.refresh_mapping();
        self.refresh_overview();
        self.schedule_save();
    }

    /// 改某个按键的「按住时」（index 是 HoldMode::ALL 里的位置）。直通要单击正好是一个按键或组合键，不行就提示、不改
    pub(crate) fn set_hold(self: &Rc<Self>, target: Option<(usize, usize)>, index: i32) {
        let mode = HoldMode::ALL[index.clamp(0, 3) as usize];
        let title = target.and_then(|(pi, mi)| self.app.borrow().config.layout.pages.get(pi)?.modules.get(mi).map(Module::title));
        let Some(title) = title else { return };
        self.checkpoint(None, &format!("把「{title}」的按住时改成「{}」", mode.name()));
        let changed = {
            let mut app = self.app.borrow_mut();
            let Some(module) = target.and_then(|(pi, mi)| app.config.layout.pages.get_mut(pi)?.modules.get_mut(mi)) else { return };
            if mode == HoldMode::Passthrough && module.passthrough_keys().is_none() {
                false
            } else {
                module.set_hold(mode);
                true
            }
        };
        if !changed {
            self.hold_blocked();
        }
        // 两个页面上的「按住时」都跟着变
        self.refresh_selected_hold();
        self.refresh_canvas();
        self.refresh_mapping();
        self.refresh_overview();
        if changed {
            self.schedule_save();
        }
    }

    /// 点了用不了的「直通」
    pub(crate) fn hold_blocked(self: &Rc<Self>) {
        self.toast("「直通」要单击只有一个键或组合键：先把单击设好");
    }

    /// 布局页属性面板里的「按住时」（不动别的输入框）
    pub(crate) fn refresh_selected_hold(&self) {
        let Some(ui) = self.ui() else { return };
        let app = self.app.borrow();
        if let Some(module) = app.selected.and_then(|i| app.config.layout.pages.get(app.page)?.modules.get(i)) {
            ui.set_sel_hold(hold_index(module.hold_mode()));
            ui.set_sel_passthrough_ok(module.passthrough_keys().is_some());
        }
    }

    /// 布局页属性面板里的「按住时」
    pub(crate) fn sel_hold_changed(self: &Rc<Self>, index: i32) {
        let target = {
            let app = self.app.borrow();
            app.selected.map(|i| (app.page, i))
        };
        self.set_hold(target, index);
    }

    // ───────── 导入遥控器映射 ─────────

    /// source 0：读本机遥控器映射软件的数据（先复制到临时文件夹再读，不碰它自己的文件）；1：选它导出的文件
    pub(crate) fn import_remote(self: &Rc<Self>, source: i32) {
        if source != 0 {
            win::file_dialog(win::FileDialog::RemoteMapping, |path| {
                with_ctx(|ctx| {
                    if let Some(path) = path {
                        ctx.remote_file_picked(path);
                    }
                })
            });
            return;
        }
        match config::leveldb::read_axonkey_profiles().and_then(|text| axonkey::parse(&text)) {
            Ok(import) => self.open_import(import, "本机数据".into()),
            Err(e) => self.notice("读不了本机的遥控器映射", &format!("{e}\n\n可以在遥控器映射软件里导出映射文件，再用「选择文件…」导入。")),
        }
    }

    pub(crate) fn remote_file_picked(self: &Rc<Self>, path: String) {
        let text = match std::fs::read(&path) {
            Ok(bytes) => String::from_utf8_lossy(&bytes).into_owned(),
            Err(e) => return self.notice("读不了这个文件", &e.to_string()),
        };
        match axonkey::parse(&text) {
            Ok(import) => {
                let name = std::path::Path::new(&path).file_name().map(|n| n.to_string_lossy().into_owned()).unwrap_or(path);
                self.open_import(import, name)
            }
            Err(e) => self.notice("导入不了这个文件", &format!("{e}。\n\n要选遥控器映射软件导出的映射文件或数据备份（.json）。")),
        }
    }

    /// 弹出预览：三种按法都没配的键默认不勾
    pub(crate) fn open_import(self: &Rc<Self>, import: Import, source: String) {
        let checked = import.keys.iter().map(|k| k.configured).collect();
        *self.pending.borrow_mut() = Some(Pending { import, checked, source });
        self.refresh_import();
    }

    pub(crate) fn refresh_import(&self) {
        let Some(ui) = self.ui() else { return };
        let pending = self.pending.borrow();
        let Some(p) = pending.as_ref() else {
            ui.set_import_open(false);
            return;
        };
        let rows: Vec<ImportRow> = p
            .import
            .keys
            .iter()
            .zip(&p.checked)
            .map(|(key, &checked)| {
                let b = &key.behaviors;
                let unknown = [&b.click, &b.double_click, &b.long_press].iter().flat_map(|s| s.iter()).filter(|s| matches!(s.action, Action::Unknown(_))).count();
                let mut notes = Vec::new();
                if key.filled_click {
                    notes.push("单击补成遥控器原来的键".to_string());
                }
                if unknown > 0 {
                    notes.push(format!("{unknown} 步是蒜鸟还没有的动作，照原样留着、不执行"));
                }
                if !key.configured && unknown == 0 {
                    notes.push("原来没配".into());
                }
                let (icon, glyph, tone) = steps_tile(&b.click);
                ImportRow {
                    label: key.label.into(),
                    icon: icon.into(),
                    glyph: glyph.into(),
                    tone,
                    click: config::summarize(&b.click).into(),
                    double: config::summarize(&b.double_click).into(),
                    long: config::summarize(&b.long_press).into(),
                    hold: key.hold.name().into(),
                    note: notes.join("；").into(),
                    checked,
                    configured: key.configured,
                }
            })
            .collect();
        ui.set_import_source(p.source.as_str().into());
        ui.set_import_page(axonkey::page_name(&self.app.borrow().config).into());
        ui.set_import_as_profile(self.import_as_profile.get());
        ui.set_import_profile_name(self.app.borrow().config.unique_profile_name(IMPORTED_PROFILE_NAME).into());
        ui.set_import_count(p.checked.iter().filter(|c| **c).count() as i32);
        ui.set_import_rows(ModelRc::new(VecModel::from(rows)));
        ui.set_import_open(true);
    }

    pub(crate) fn import_toggle(self: &Rc<Self>, index: i32) {
        if let Some(p) = self.pending.borrow_mut().as_mut() {
            if let Some(c) = p.checked.get_mut(index.max(0) as usize) {
                *c = !*c;
            }
        }
        self.refresh_import();
    }

    pub(crate) fn import_as_profile_changed(self: &Rc<Self>, on: bool) {
        self.import_as_profile.set(on);
        self.refresh_import();
    }

    /// 确认导入：新建一页「遥控器」（布局共用）。勾了「导入成新方案」就把这些键的映射放进新方案「遥控器映射」
    /// 并切过去，不勾就写进当前方案。可以撤销
    pub(crate) fn import_confirm(self: &Rc<Self>) {
        let result = {
            let pending = self.pending.borrow();
            let Some(p) = pending.as_ref() else { return };
            let app = self.app.borrow();
            p.import.build_page(&app.config, &p.checked)
        };
        match result {
            Ok(page) => {
                let (name, count) = (page.name.clone(), page.modules.len());
                self.checkpoint(None, &format!("导入遥控器映射（{count} 个键）"));
                let as_profile = self.import_as_profile.get();
                let switched = {
                    let mut app = self.app.borrow_mut();
                    let switched = if as_profile {
                        let profile = app.config.unique_profile_name(IMPORTED_PROFILE_NAME);
                        Some(app.config.add_page_as_profile(page, &profile).1)
                    } else {
                        app.config.layout.pages.push(page);
                        None
                    };
                    app.page = app.config.layout.pages.len() - 1;
                    app.selected = None;
                    switched
                };
                *self.pending.borrow_mut() = None;
                self.refresh_import();
                self.restore_focus();
                self.changed();
                if let Some(ui) = self.ui() {
                    ui.set_nav(1);
                }
                self.toast_undo(&match switched {
                    Some(profile) => format!("已导入 {count} 个键：新建了一页「{name}」和方案「{profile}」，已切过去"),
                    None => format!("已导入 {count} 个键，新建了一页「{name}」"),
                });
            }
            Err(e) => self.toast(&e),
        }
    }

    pub(crate) fn import_cancel(self: &Rc<Self>) {
        *self.pending.borrow_mut() = None;
        self.refresh_import();
        self.restore_focus();
    }
}
