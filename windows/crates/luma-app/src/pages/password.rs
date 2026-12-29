use cpui::{Color, IconName, Rect, Sizing, Style, Ui};
use luma_core::password::{PasswordOptions, generate_password};
use luma_core::settings::Language;

use crate::app::LumaApp;
use crate::theme::Palette;
use crate::ui::palette;

pub struct PasswordState {
    pub options: PasswordOptions,
    pub output: String,
    pub error: Option<String>,
}

impl Default for PasswordState {
    fn default() -> Self {
        let mut state = Self {
            options: PasswordOptions::default(),
            output: String::new(),
            error: None,
        };
        state.generate();
        state
    }
}

impl PasswordState {
    pub fn generate(&mut self) {
        match generate_password(&self.options) {
            Ok(password) => {
                self.output = password;
                self.error = None;
            }
            Err(error) => {
                self.output.clear();
                self.error = Some(error.message(Language::Zh));
            }
        }
    }
}

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let (strength_label, strength_color, strength_fraction) = strength(&app.password.options, &pal);

    ui.row().w_fill().gap(16).items_start().children(|ui| {
        // 结果卡片
        ui.column().w(Sizing::Grow(1.35)).children(|ui| {
            ui.container(
                Style::column()
                    .w_fill()
                    .p(22)
                    .gap(16)
                    .bg(pal.surface)
                    .rounded(24.0)
                    .border(1.0, pal.border)
                    .shadow(22.0, 5.0, pal.shadow),
            )
            .children(|ui| {
                ui.row().w_fill().items_center().gap(10).children(|ui| {
                    ui.container(
                        Style::row()
                            .w(38)
                            .h(38)
                            .items_center()
                            .justify_center()
                            .rounded(12.0)
                            .bg(pal.accent_soft),
                    )
                    .children(|ui| {
                        ui.icon(IconName::Key).size(19.0).text_color(pal.accent);
                    });
                    ui.column().gap(2).children(|ui| {
                        ui.text("生成结果")
                            .text_size(15.0)
                            .font_weight(cpui::FontWeight::BOLD)
                            .text_color(pal.text);
                        ui.text("使用系统安全随机数 · 不保存、不同步")
                            .text_size(11.5)
                            .text_color(pal.text_muted);
                    });
                    ui.spacer();
                    ui.container(
                        Style::row()
                            .px(10)
                            .py(5)
                            .rounded(12.0)
                            .bg(strength_color.alpha(0.13)),
                    )
                    .children(|ui| {
                        ui.text(format!("强度：{strength_label}"))
                            .text_size(11.0)
                            .font_weight(cpui::FontWeight::SEMIBOLD)
                            .text_color(strength_color);
                    });
                });

                ui.container(
                    Style::column()
                        .w_fill()
                        .min_h(104.0)
                        .p(18)
                        .justify_center()
                        .gap(10)
                        .bg(pal.surface_alt)
                        .rounded(18.0)
                        .border(1.0, pal.border_soft),
                )
                .children(|ui| {
                    if let Some(error) = &app.password.error {
                        ui.text(error).text_size(13.0).text_color(pal.danger);
                    } else {
                        ui.text(&app.password.output)
                            .mono()
                            .text_size(27.0)
                            .font_weight(cpui::FontWeight::SEMIBOLD)
                            .text_color(pal.text)
                            .selectable();
                    }
                });

                // 强度条
                let fraction = strength_fraction;
                ui.canvas(Sizing::FILL, 6).paint(move |p| {
                    let (w, h) = p.size();
                    p.rounded(Rect::new(0.0, 0.0, w, h), 3.0, pal.pill);
                    p.rounded(Rect::new(0.0, 0.0, w * fraction, h), 3.0, strength_color);
                });

                ui.row().w_fill().items_center().gap(8).children(|ui| {
                    if ui
                        .button("复制密码")
                        .primary()
                        .icon(IconName::Copy)
                        .disabled(app.password.output.is_empty())
                        .clicked()
                    {
                        let password = app.password.output.clone();
                        app.copy_sensitive(&password, "密码已复制，未写入剪贴板历史", ui);
                    }
                    if ui
                        .button("重新生成")
                        .outline()
                        .icon(IconName::Refresh)
                        .clicked()
                    {
                        app.password.generate();
                    }
                    ui.spacer();
                    ui.text("关闭页面后可在选项中再次生成")
                        .text_size(11.0)
                        .text_color(pal.text_muted);
                });
            });
        });

        // 选项卡片
        ui.column().w(350).children(|ui| {
            ui.container(
                Style::column()
                    .w_fill()
                    .p(18)
                    .gap(12)
                    .bg(pal.surface)
                    .rounded(24.0)
                    .border(1.0, pal.border)
                    .shadow(22.0, 5.0, pal.shadow),
            )
            .children(|ui| {
                ui.text("生成选项")
                    .text_size(15.0)
                    .font_weight(cpui::FontWeight::BOLD)
                    .text_color(pal.text);

                // 长度
                let mut length = app.password.options.length as f64;
                ui.row().w_fill().items_center().children(|ui| {
                    ui.text("密码长度")
                        .text_size(12.5)
                        .font_weight(cpui::FontWeight::SEMIBOLD)
                        .text_color(pal.text);
                    ui.spacer();
                    ui.text(format!("{} 位", length.round() as usize))
                        .mono()
                        .text_size(12.5)
                        .font_weight(cpui::FontWeight::BOLD)
                        .text_color(pal.accent);
                });
                let changed = ui.slider(&mut length, 8.0..=64.0).changed();
                if changed {
                    let new_length = length.round() as usize;
                    if new_length != app.password.options.length {
                        app.password.options.length = new_length;
                        app.password.generate();
                    }
                }
                ui.row().w_fill().gap(6).children(|ui| {
                    for (label, len) in [
                        ("清爽 12", 12usize),
                        ("推荐 16", 16),
                        ("更强 24", 24),
                        ("超长 32", 32),
                    ] {
                        let active = app.password.options.length == len;
                        if ui
                            .button(label)
                            .small()
                            .outline()
                            .w(Sizing::Grow(1.0))
                            .clicked()
                        {
                            let _ = active;
                            app.password.options.length = len;
                            app.password.generate();
                        }
                    }
                });

                ui.container(Style::row().w_fill().h(1).bg(pal.border_soft));
                ui.text("包含的字符")
                    .text_size(11.5)
                    .text_color(pal.text_muted);
                let mut options_changed = false;
                options_changed |= ui
                    .switch(&mut app.password.options.lowercase, "小写字母 a–z")
                    .changed();
                options_changed |= ui
                    .switch(&mut app.password.options.uppercase, "大写字母 A–Z")
                    .changed();
                options_changed |= ui
                    .switch(&mut app.password.options.digits, "数字 0–9")
                    .changed();
                options_changed |= ui
                    .switch(&mut app.password.options.symbols, "符号 !@#$%…")
                    .changed();
                ui.container(Style::row().w_fill().h(1).bg(pal.border_soft));
                options_changed |= ui
                    .switch(
                        &mut app.password.options.exclude_ambiguous,
                        "排除易混淆字符（0 O o 1 l I）",
                    )
                    .changed();
                if options_changed {
                    app.password.generate();
                }

                ui.container(
                    Style::row()
                        .w_fill()
                        .p(10)
                        .gap(8)
                        .rounded(12.0)
                        .bg(pal.emerald.alpha(0.09)),
                )
                .children(|ui| {
                    ui.icon(IconName::ShieldCheck)
                        .size(15.0)
                        .text_color(pal.emerald);
                    ui.text("生成与复制都只在本机完成；密码不会写入数据文件。")
                        .text_size(11.0)
                        .text_color(pal.text_secondary);
                });
            });
        });
    });
}

fn strength(options: &PasswordOptions, pal: &Palette) -> (&'static str, Color, f32) {
    if options.length == 0 {
        return ("弱", pal.rose, 0.08);
    }
    let mut pool = 0usize;
    if options.lowercase {
        pool += if options.exclude_ambiguous { 24 } else { 26 };
    }
    if options.uppercase {
        pool += if options.exclude_ambiguous { 24 } else { 26 };
    }
    if options.digits {
        pool += if options.exclude_ambiguous { 8 } else { 10 };
    }
    if options.symbols {
        pool += 15;
    }
    if pool == 0 {
        return ("弱", pal.rose, 0.08);
    }
    let bits = options.length as f32 * (pool as f32).log2();
    let fraction = (bits / 128.0).clamp(0.1, 1.0);
    if bits >= 90.0 {
        ("强", pal.emerald, fraction)
    } else if bits >= 60.0 {
        ("中", pal.amber, fraction)
    } else {
        ("弱", pal.rose, fraction)
    }
}
