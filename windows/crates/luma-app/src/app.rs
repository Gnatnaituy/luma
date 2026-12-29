use std::collections::HashMap;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};
use std::sync::mpsc::{Receiver, Sender, channel};
use std::thread;
use std::time::Duration;

use chrono::{Datelike, Local};
use cpui::{
    App, AppControl, Appearance, Bitmap, Color, Font, IconName, Key, Rect, Shortcut, Sizing, Style,
    ToastPosition, Ui, Window,
};
use cpui_desktop::{
    Event as ShortcutEvent, GlobalShortcuts, SingleInstance, Tray, TrayEvent, TrayItem, TrayMenu,
};
use luma_core::calendar::CalendarEvent;
use luma_core::clipboard::{ClipboardEntry, record_clipboard_entry};
use luma_core::code_tools::sha256_hex;
use luma_core::now_unix_ms;
use luma_core::settings::{Language, Theme as ThemeSetting};
use luma_platform_windows::{ClipboardData, SecretStore, read_clipboard};

use crate::page::Page;
use crate::pages::calendar::CalendarState;
use crate::pages::clipboard::ClipboardState;
use crate::pages::code::CodeState;
use crate::pages::password::PasswordState;
use crate::pages::twofactor::TwoFactorState;
use crate::pages::{self, search};
use crate::state::AppData;
use crate::theme::Palette;
use crate::ui::{brand, fit_text, icon_button, nav_caption, nav_item, palette, search_bar};

pub const APP_ID: &str = "com.luma.windows";

pub struct LumaApp {
    pub demo: bool,
    pub persist: bool,
    pub data: AppData,
    pub page: Page,
    pub query: String,
    pub focus_search: bool,
    pub clipboard: ClipboardState,
    pub calendar: CalendarState,
    pub twofactor: TwoFactorState,
    pub code: CodeState,
    pub password: PasswordState,
    pub secrets: SecretStore,
    pub demo_secrets: HashMap<String, String>,
    pub pending_toast: Option<String>,
    pub clipboard_rx: Receiver<ClipboardData>,
    clipboard_tx: Sender<ClipboardData>,
    clipboard_monitor_started: bool,
    suppress_clipboard_key: Option<u64>,
    pub instance: Option<SingleInstance>,
    pub shortcuts: Option<GlobalShortcuts>,
    pub shortcut_error: Option<String>,
    pub tray: Option<Tray>,
    tray_tried: bool,
    pub tray_enabled: bool,
    pub runtime_note: Option<String>,
    pub settings_clear_armed: bool,
    applied_theme: Option<ThemeSetting>,
}

impl LumaApp {
    pub fn new(
        data: AppData,
        demo: bool,
        persist: bool,
        instance: Option<SingleInstance>,
        tray_enabled: bool,
        initial_page: Option<Page>,
    ) -> Self {
        let now = Local::now();
        let today = now.format("%Y-%m-%d").to_string();
        let mut calendar = CalendarState::new(now.year(), now.month(), today);
        if let Some(first) = data.events.iter().min_by(|a, b| {
            (a.date.as_str(), a.time.as_deref().unwrap_or(""))
                .cmp(&(b.date.as_str(), b.time.as_deref().unwrap_or("")))
        }) {
            calendar.year = chrono::NaiveDate::parse_from_str(&first.date, "%Y-%m-%d")
                .map(|d| d.year())
                .unwrap_or(now.year());
            calendar.month = chrono::NaiveDate::parse_from_str(&first.date, "%Y-%m-%d")
                .map(|d| d.month())
                .unwrap_or(now.month());
            calendar.selected = first.date.clone();
        }
        let demo_secrets = if demo {
            data.demo_secrets()
        } else {
            HashMap::new()
        };
        let (tx, rx) = channel();

        let mut shortcuts = None;
        let mut shortcut_error = None;
        if !demo || tray_enabled {
            match GlobalShortcuts::new(APP_ID) {
                Ok(global) => match Shortcut::parse("mod-shift-space") {
                    Some(shortcut) => {
                        if let Err(error) = global.register(shortcut, "唤出或隐藏 Luma") {
                            shortcut_error = Some(format!("无法注册全局快捷键：{error}"));
                        } else {
                            shortcuts = Some(global);
                        }
                    }
                    None => shortcut_error = Some("快捷键格式无效".into()),
                },
                Err(error) => shortcut_error = Some(format!("全局快捷键不可用：{error}")),
            }
        }

        Self {
            demo,
            persist,
            data,
            page: initial_page.unwrap_or(Page::Home),
            query: String::new(),
            focus_search: false,
            clipboard: ClipboardState::default(),
            calendar,
            twofactor: TwoFactorState::default(),
            code: CodeState::new(demo),
            password: PasswordState::default(),
            secrets: SecretStore::new(),
            demo_secrets,
            pending_toast: None,
            clipboard_rx: rx,
            clipboard_tx: tx,
            clipboard_monitor_started: false,
            suppress_clipboard_key: None,
            instance,
            shortcuts,
            shortcut_error,
            tray: None,
            tray_tried: false,
            tray_enabled,
            runtime_note: None,
            settings_clear_armed: false,
            applied_theme: None,
        }
    }

    pub fn persist(&mut self) {
        if !self.persist {
            return;
        }
        if let Err(error) = self.data.save() {
            self.pending_toast = Some(format!("保存失败：{}", error.message(Language::Zh)));
        }
    }

    pub fn navigate(&mut self, page: Page) {
        self.page = page;
        self.query.clear();
        self.focus_search = false;
    }

    pub fn upcoming_events(&self, limit: usize) -> Vec<CalendarEvent> {
        let now = Local::now();
        let today = now.format("%Y-%m-%d").to_string();
        let now_hm = now.format("%H:%M").to_string();
        let mut events: Vec<CalendarEvent> = self
            .data
            .events
            .iter()
            .filter(|event| {
                if event.date > today {
                    true
                } else if event.date == today {
                    event
                        .time
                        .as_deref()
                        .map(|t| t.trim().is_empty() || t >= now_hm.as_str())
                        .unwrap_or(true)
                } else {
                    false
                }
            })
            .cloned()
            .collect();
        events.sort_by(|a, b| {
            (a.date.as_str(), a.time.as_deref().unwrap_or(""))
                .cmp(&(b.date.as_str(), b.time.as_deref().unwrap_or("")))
        });
        events.truncate(limit);
        events
    }

    pub fn next_event(&self, _today: &str) -> Option<CalendarEvent> {
        // 首页优先展示尚未开始的安排；如果今天都已过去，则看未来日期。
        let now = Local::now();
        let today = now.format("%Y-%m-%d").to_string();
        let now_hm = now.format("%H:%M").to_string();
        let upcoming = self.upcoming_events(1);
        if let Some(event) = upcoming.first() {
            return Some(event.clone());
        }
        let mut fallback: Vec<&CalendarEvent> = self
            .data
            .events
            .iter()
            .filter(|event| {
                event.date >= today && event.time.as_deref().unwrap_or("") >= now_hm.as_str()
            })
            .collect();
        fallback.sort_by(|a, b| a.date.cmp(&b.date));
        fallback.first().map(|e| (*e).clone())
    }

    pub fn totp_secret(&self, account_id: &str) -> Option<String> {
        if self.demo {
            return self.demo_secrets.get(account_id).cloned();
        }
        match self.secrets.get(&format!("totp:{account_id}")) {
            Ok(value) => value,
            Err(error) => {
                eprintln!("[Luma] 读取两步验证密钥失败: {error}");
                None
            }
        }
    }

    pub fn copy_text(&mut self, text: &str, toast: &str, ui: &mut Ui<'_>) {
        if let Err(error) = luma_platform_windows::write_clipboard_text(text) {
            ui.toast(format!("写入剪贴板失败：{error}")).danger();
            return;
        }
        if let Some(entry) = make_clipboard_entry(text, now_unix_ms()) {
            record_clipboard_entry(&mut self.data.clipboard, entry, 200);
            self.persist();
        }
        ui.toast(toast).success();
    }

    /// 复制验证码、密码等敏感内容：不写入剪贴板历史，并让后台监听忽略这次变化。
    pub fn copy_sensitive(&mut self, text: &str, toast: &str, ui: &mut Ui<'_>) {
        if let Err(error) = luma_platform_windows::write_clipboard_text(text) {
            ui.toast(format!("写入剪贴板失败：{error}")).danger();
            return;
        }
        let key = clipboard_key(&ClipboardData::Text(text.to_owned()));
        self.suppress_clipboard_key = Some(key);
        ui.toast(toast).success();
    }

    fn start_clipboard_monitor(&mut self, waker: cpui::Waker) {
        if self.demo || self.clipboard_monitor_started {
            return;
        }
        self.clipboard_monitor_started = true;
        let tx = self.clipboard_tx.clone();
        thread::spawn(move || {
            let mut last_key: Option<u64> = None;
            loop {
                if let Some(data) = read_clipboard() {
                    let key = clipboard_key(&data);
                    if last_key != Some(key) {
                        let non_empty = match &data {
                            ClipboardData::Text(text) => !text.trim().is_empty(),
                            ClipboardData::Image { .. } => true,
                        };
                        if non_empty {
                            last_key = Some(key);
                            if tx.send(data).is_ok() {
                                waker.wake();
                            }
                        }
                    }
                }
                thread::sleep(Duration::from_millis(750));
            }
        });
    }

    fn ingest_clipboard(&mut self) -> bool {
        let mut changed = false;
        while let Ok(data) = self.clipboard_rx.try_recv() {
            if self.suppress_clipboard_key == Some(clipboard_key(&data)) {
                self.suppress_clipboard_key = None;
                continue;
            }
            let entry = match data {
                ClipboardData::Text(text) => make_clipboard_entry(&text, now_unix_ms()),
                ClipboardData::Image { png, .. } => {
                    let digest = sha256_hex(&base64::Engine::encode(
                        &base64::engine::general_purpose::STANDARD,
                        &png,
                    ));
                    let dir = luma_platform_windows::data_dir().join("clipboard/images");
                    if std::fs::create_dir_all(&dir).is_err() {
                        continue;
                    }
                    let path = dir.join(format!("{}.png", &digest[..24.min(digest.len())]));
                    if std::fs::write(&path, &png).is_err() {
                        continue;
                    }
                    Some(ClipboardEntry::new_image(
                        path.to_string_lossy().to_string(),
                        now_unix_ms(),
                    ))
                }
            };
            if let Some(entry) = entry {
                record_clipboard_entry(&mut self.data.clipboard, entry, 200);
                changed = true;
            }
        }
        if changed {
            self.persist();
        }
        changed
    }

    fn init_tray(&mut self, waker: cpui::Waker) {
        if self.tray_tried {
            return;
        }
        self.tray_tried = true;
        if !self.tray_enabled {
            return;
        }
        match Tray::new(APP_ID, &app_icon()) {
            Ok(tray) => {
                tray.wake_with(waker);
                tray.set_tooltip("Luma · 本地优先的效率工具");
                tray.set_menu(
                    &TrayMenu::new()
                        .item(TrayItem::new("open", "打开 Luma"))
                        .separator()
                        .item(TrayItem::new("quit", "退出 Luma")),
                );
                self.tray = Some(tray);
            }
            Err(error) => {
                self.runtime_note = Some(format!("托盘图标不可用：{error}"));
            }
        }
    }
}

fn clipboard_key(data: &ClipboardData) -> u64 {
    let mut hasher = DefaultHasher::new();
    match data {
        ClipboardData::Text(text) => {
            0u8.hash(&mut hasher);
            text.hash(&mut hasher);
        }
        ClipboardData::Image { png, width, height } => {
            1u8.hash(&mut hasher);
            width.hash(&mut hasher);
            height.hash(&mut hasher);
            png.hash(&mut hasher);
        }
    }
    hasher.finish()
}

fn make_clipboard_entry(text: &str, ms: i64) -> Option<ClipboardEntry> {
    let trimmed = text.trim();
    if trimmed.is_empty() {
        return None;
    }
    let is_link = !trimmed.contains(char::is_whitespace)
        && (trimmed.starts_with("http://")
            || trimmed.starts_with("https://")
            || trimmed.starts_with("mailto:"));
    Some(if is_link {
        ClipboardEntry::new_link(trimmed, ms)
    } else {
        ClipboardEntry::new_text(text, ms)
    })
}

/// 由主入口在创建窗口前使用，应用已保存的主题偏好。
pub fn appearance_for(theme: ThemeSetting) -> Appearance {
    match theme {
        ThemeSetting::Light => Appearance::Light,
        ThemeSetting::Dark => Appearance::Dark,
        ThemeSetting::System => Appearance::System,
    }
}

impl App for LumaApp {
    fn ui(&mut self, ui: &mut Ui<'_>) {
        if self.applied_theme != Some(self.data.settings.theme) {
            ui.set_appearance(appearance_for(self.data.settings.theme));
            self.applied_theme = Some(self.data.settings.theme);
        }
        ui.set_toast_position(ToastPosition::BottomRight);
        let pal = palette(ui);
        let shortcut_k = ui.shortcut_pressed(Shortcut::parse("mod-k").expect("valid shortcut"));
        if !self.query.is_empty() && ui.key_pressed(Key::Escape) {
            self.query.clear();
        }
        let toast = self.pending_toast.take();

        ui.row().fill().bg(pal.bg).children(|ui| {
            draw_sidebar(self, ui, &pal);
            // 一条柔和的竖向分隔线
            ui.container(Style::column().w(1).h_fill().bg(pal.border_soft));
            ui.column()
                .w_fill()
                .h_fill()
                .bg_gradient(cpui::Gradient::linear(160.0, pal.bg, pal.bg_alt))
                .children(|ui| {
                    draw_topbar(self, ui, &pal, shortcut_k);
                    ui.container(Style::row().w_fill().h(1).bg(pal.border_soft));
                    ui.scroll()
                        .w_fill()
                        .h_fill()
                        .px(30)
                        .pt(22)
                        .pb(28)
                        .children(|ui| {
                            if self.query.trim().is_empty() {
                                match self.page {
                                    Page::Home => pages::home(self, ui),
                                    Page::Clipboard => pages::clipboard::draw(self, ui),
                                    Page::Calendar => pages::calendar::draw(self, ui),
                                    Page::TwoFactor => pages::twofactor::draw(self, ui),
                                    Page::Password => pages::password::draw(self, ui),
                                    Page::Code => pages::code::draw(self, ui),
                                    Page::Settings => pages::settings::draw(self, ui),
                                    _ => pages::placeholder(self, ui),
                                }
                            } else {
                                search::draw(self, ui);
                            }
                        });
                });
        });

        if let Some(message) = toast {
            ui.toast(message).success();
        }
    }

    fn update(&mut self, app: &mut AppControl<'_>) {
        if let Some(instance) = &self.instance {
            instance.wake_with(app.waker());
            for activation in instance.activations() {
                let _ = activation.args();
                app.focus_window_with_token(Window::MAIN, activation.activation_token());
            }
        }
        self.init_tray(app.waker());
        self.start_clipboard_monitor(app.waker());
        self.ingest_clipboard();

        if let Some(shortcuts) = &self.shortcuts {
            shortcuts.wake_with(app.waker());
            let events: Vec<ShortcutEvent> = shortcuts.events().collect();
            for event in events {
                match event {
                    ShortcutEvent::Pressed(_) => {
                        if app.is_window_visible(Window::MAIN) {
                            app.hide_window(Window::MAIN);
                        } else {
                            app.focus_window(Window::MAIN);
                        }
                    }
                    ShortcutEvent::Rejected(_) => {
                        self.shortcut_error = Some("系统拒绝了全局快捷键".into());
                    }
                    _ => {}
                }
            }
        }

        let tray_events: Vec<TrayEvent> = self
            .tray
            .as_ref()
            .map(|tray| tray.events().collect())
            .unwrap_or_default();
        for event in tray_events {
            match event {
                TrayEvent::Menu(id) if id == "open" => {
                    app.focus_window(Window::MAIN);
                }
                TrayEvent::Menu(id) if id == "quit" => {
                    app.quit();
                }
                _ => {
                    app.focus_window(Window::MAIN);
                }
            }
        }
    }
}

fn draw_sidebar(app: &mut LumaApp, ui: &mut Ui<'_>, pal: &Palette) {
    let clipboard_count = app.data.clipboard.len();
    let account_count = app.data.two_factor.len();
    let today = Local::now().format("%Y-%m-%d").to_string();
    let today_events = app
        .data
        .events
        .iter()
        .filter(|event| event.date == today)
        .count();
    let preview = luma_platform_windows::is_windows_preview();
    let display_name = app.data.settings.display_name.clone();
    let clipboard_badge = (clipboard_count > 0).then(|| clipboard_count.to_string());
    let events_badge = (today_events > 0).then(|| today_events.to_string());
    let accounts_badge = (account_count > 0).then(|| account_count.to_string());

    ui.container(
        Style::column()
            .w(238)
            .h_fill()
            .px(14)
            .pt(18)
            .pb(16)
            .gap(3)
            .bg(pal.sidebar),
    )
    .children(|ui| {
        ui.row().w_fill().children(|ui| {
            ui.column().w_fill().children(|ui| {
                brand(ui);
            });
        });
        ui.column().w_fill().pt(12).gap(2).children(|ui| {
            nav_caption(ui, "工作台");
            if nav_item(ui, IconName::Home, "首页", app.page == Page::Home, None) {
                app.navigate(Page::Home);
            }
            nav_caption(ui, "效率工具");
            if nav_item(
                ui,
                IconName::Clipboard,
                "剪贴板",
                app.page == Page::Clipboard,
                clipboard_badge.as_deref(),
            ) {
                app.navigate(Page::Clipboard);
            }
            if nav_item(
                ui,
                IconName::Calendar,
                "日历",
                app.page == Page::Calendar,
                events_badge.as_deref(),
            ) {
                app.navigate(Page::Calendar);
            }
            if nav_item(
                ui,
                IconName::ShieldCheck,
                "两步验证",
                app.page == Page::TwoFactor,
                accounts_badge.as_deref(),
            ) {
                app.navigate(Page::TwoFactor);
            }
            if nav_item(
                ui,
                IconName::Key,
                "密码生成",
                app.page == Page::Password,
                None,
            ) {
                app.navigate(Page::Password);
            }
            if nav_item(
                ui,
                IconName::Braces,
                "编码小助手",
                app.page == Page::Code,
                None,
            ) {
                app.navigate(Page::Code);
            }
            nav_caption(ui, "系统");
            if nav_item(
                ui,
                IconName::Settings,
                "设置",
                app.page == Page::Settings,
                None,
            ) {
                app.navigate(Page::Settings);
            }
        });
        ui.spacer();
        // 底部：本地优先状态卡片
        let status_height = 96.0;
        ui.canvas(Sizing::FILL, status_height)
            .rounded(18.0)
            .paint(|p| {
                let (w, h) = p.size();
                let r = Rect::new(0.0, 0.0, w, h);
                p.rounded(
                    r,
                    18.0,
                    if pal.is_dark {
                        pal.surface
                    } else {
                        Color::hex(0xeef1fb)
                    },
                );
                p.rounded(Rect::new(14.0, 16.0, 8.0, 8.0), 4.0, pal.emerald);
                p.text(Font::ui(12.5).bold(), (28.0, 12.0), "本地优先", pal.text);
                p.text(
                    Font::ui(11.0),
                    (14.0, 37.0),
                    fit_text(p, &Font::ui(11.0), "数据只保存在这台电脑。", w - 28.0),
                    pal.text_muted,
                );
                if preview {
                    p.rounded(
                        Rect::new(14.0, 62.0, 76.0, 20.0),
                        10.0,
                        pal.amber.alpha(0.16),
                    );
                    p.text(Font::ui(10.0).bold(), (23.0, 66.0), "界面预览", pal.amber);
                } else {
                    p.text(
                        Font::ui(10.0),
                        (14.0, 65.0),
                        "v0.1 · Rust + CPUI",
                        pal.text_muted,
                    );
                }
            });
        // 主题快捷切换 + 头像
        ui.row()
            .w_fill()
            .items_center()
            .gap(6)
            .pt(6)
            .children(|ui| {
                let is_dark = ui.theme().is_dark();
                if icon_button(
                    ui,
                    if is_dark {
                        IconName::Sun
                    } else {
                        IconName::Moon
                    },
                    if is_dark {
                        "切换到浅色"
                    } else {
                        "切换到深色"
                    },
                    false,
                ) {
                    app.data.settings.theme = if is_dark {
                        ThemeSetting::Light
                    } else {
                        ThemeSetting::Dark
                    };
                    app.persist();
                }
                ui.spacer();
                let name = display_name.clone();
                ui.canvas(34, 34).paint(move |p| {
                    let (w, h) = p.size();
                    p.fill_gradient(
                        Rect::new(0.0, 0.0, w, h),
                        17.0,
                        cpui::GradientShape::Linear(135.0),
                        &[
                            cpui::ColorStop::new(Color::hex(0x8189ff), 0.0),
                            cpui::ColorStop::new(Color::hex(0x5b4ce0), 1.0),
                        ],
                    );
                    let initial = name
                        .trim()
                        .chars()
                        .next()
                        .map(|c| c.to_uppercase().to_string())
                        .unwrap_or_else(|| "L".into());
                    p.text(
                        Font::ui(14.0).bold(),
                        (
                            w / 2.0 - p.measure(Font::ui(14.0).bold(), &initial) / 2.0,
                            8.0,
                        ),
                        initial,
                        Color::hex(0xffffff),
                    );
                });
                let short_name: String = display_name.chars().take(10).collect();
                ui.text(short_name)
                    .text_size(12.5)
                    .font_weight(cpui::FontWeight::SEMIBOLD)
                    .text_color(pal.text);
            });
    });
}

fn draw_topbar(app: &mut LumaApp, ui: &mut Ui<'_>, pal: &Palette, shortcut_k: bool) {
    let page = app.page;
    let is_searching = !app.query.trim().is_empty();
    let title = if is_searching { "搜索" } else { page.title() };
    let subtitle = if is_searching {
        "搜索工具、剪贴板、日程，也可以直接输入算式。".to_owned()
    } else {
        page.subtitle().to_owned()
    };
    let mut should_focus = shortcut_k || app.focus_search;

    ui.container(Style::row().w_fill().h(82).px(30).items_center().gap(14))
        .children(|ui| {
            ui.column().gap(2).children(|ui| {
                ui.text(title)
                    .text_size(22.0)
                    .font_weight(cpui::FontWeight::BOLD)
                    .text_color(pal.text);
                ui.text(subtitle).text_size(12.0).text_color(pal.text_muted);
            });
            ui.spacer();
            ui.column().w(366).children(|ui| {
                let response =
                    search_bar(ui, &mut app.query, "搜索工具、剪贴板、日程，或输入算式…");
                if should_focus {
                    ui.focus(&response);
                    should_focus = false;
                }
            });
            let is_dark = ui.theme().is_dark();
            if icon_button(
                ui,
                if is_dark {
                    IconName::Sun
                } else {
                    IconName::Moon
                },
                if is_dark {
                    "浅色外观"
                } else {
                    "深色外观"
                },
                false,
            ) {
                app.data.settings.theme = if is_dark {
                    ThemeSetting::Light
                } else {
                    ThemeSetting::Dark
                };
                app.persist();
            }
        });
    if shortcut_k || app.focus_search {
        app.focus_search = false;
    }
}

pub fn app_icon() -> Bitmap {
    let size = 64u32;
    let mut rgba = Vec::with_capacity((size * size * 4) as usize);
    for y in 0..size {
        for x in 0..size {
            let fx = x as f32 / (size - 1) as f32;
            let fy = y as f32 / (size - 1) as f32;
            // 圆角方形
            let cx = (fx - 0.5).abs();
            let cy = (fy - 0.5).abs();
            let corner = 0.12f32;
            let dx = (cx - (0.42 - corner)).max(0.0);
            let dy = (cy - (0.42 - corner)).max(0.0);
            let dist = (dx * dx + dy * dy).sqrt();
            let alpha = ((corner - dist) * 28.0).clamp(0.0, 1.0);
            // 渐变靛蓝
            let r = (0.30 + 0.18 * fx) * 255.0;
            let g = (0.34 + 0.08 * fx + 0.06 * fy) * 255.0;
            let b = (0.88 - 0.12 * fy) * 255.0;
            // 四芒星 Sparkle
            let px = (fx - 0.5) * 2.2;
            let py = (fy - 0.5) * 2.2;
            let star = ((px.abs().powf(0.55) + py.abs().powf(0.55)) < 0.58) as u8 as f32;
            let white = star * alpha;
            rgba.extend([
                (r + (255.0 - r) * white) as u8,
                (g + (255.0 - g) * white) as u8,
                (b + (255.0 - b) * white) as u8,
                (alpha * 255.0) as u8,
            ]);
        }
    }
    Bitmap::from_rgba(size, size, rgba).expect("64 × 64 pixels")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn clipboard_text_classification_handles_links_and_blank_text() {
        let link = make_clipboard_entry(" https://example.com/a ", 10).expect("link");
        assert_eq!(link.kind, luma_core::clipboard::ClipboardKind::Link);
        assert_eq!(link.text, "https://example.com/a");

        let mail = make_clipboard_entry("mailto:me@example.com", 11).expect("mail");
        assert_eq!(mail.kind, luma_core::clipboard::ClipboardKind::Link);

        let text = make_clipboard_entry("带空格的 https://example.com", 12).expect("text");
        assert_eq!(text.kind, luma_core::clipboard::ClipboardKind::Text);

        assert!(make_clipboard_entry("   \n\t ", 13).is_none());
    }

    #[test]
    fn clipboard_keys_distinguish_content_and_kind() {
        let a = clipboard_key(&ClipboardData::Text("abc".into()));
        let b = clipboard_key(&ClipboardData::Text("abc".into()));
        let c = clipboard_key(&ClipboardData::Text("abcd".into()));
        let image = clipboard_key(&ClipboardData::Image {
            png: b"abc".to_vec(),
            width: 1,
            height: 1,
        });
        assert_eq!(a, b);
        assert_ne!(a, c);
        assert_ne!(a, image);
    }

    #[test]
    fn appearance_mapping_matches_saved_theme() {
        assert_eq!(appearance_for(ThemeSetting::Light), Appearance::Light);
        assert_eq!(appearance_for(ThemeSetting::Dark), Appearance::Dark);
        assert_eq!(appearance_for(ThemeSetting::System), Appearance::System);
    }
}
