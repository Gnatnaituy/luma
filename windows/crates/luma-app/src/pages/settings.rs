use cpui::{Font, IconName, Rect, Sizing, Style, Ui};
use luma_core::settings::Theme as ThemeSetting;

use crate::app::LumaApp;
use crate::theme::Palette;
use crate::ui::palette;

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let theme_choice = match app.data.settings.theme {
        ThemeSetting::System => 0,
        ThemeSetting::Light => 1,
        ThemeSetting::Dark => 2,
    };
    let data_dir = luma_platform_windows::data_dir();
    let preview = luma_platform_windows::is_windows_preview();
    let non_favorite = app
        .data
        .clipboard
        .iter()
        .filter(|entry| !entry.is_favorite)
        .count();
    let clipboard_total = app.data.clipboard.len();
    let data_path = data_dir.to_string_lossy().to_string();

    ui.column().w_fill().gap(14).children(|ui| {
        ui.row().w_fill().items_start().gap(14).children(|ui| {
            // 左列：外观、个人信息、快捷键
            ui.column().w(Sizing::Grow(1.0)).gap(12).children(|ui| {
                settings_card(
                    ui,
                    &pal,
                    IconName::Palette,
                    "外观",
                    "跟随系统，或固定为你喜欢的明暗风格。",
                    |ui| {
                        let mut choice = theme_choice;
                        let changed = ui.segmented(&mut choice).w_fill().children(|group| {
                            group.item(0, "跟随系统").icon(IconName::Contrast);
                            group.item(1, "浅色").icon(IconName::Sun);
                            group.item(2, "深色").icon(IconName::Moon);
                        });
                        if changed {
                            app.data.settings.theme = match choice {
                                1 => ThemeSetting::Light,
                                2 => ThemeSetting::Dark,
                                _ => ThemeSetting::System,
                            };
                            app.persist();
                        }
                    },
                );

                settings_card(
                    ui,
                    &pal,
                    IconName::User,
                    "个人信息",
                    "只用于首页问候与界面展示，不会离开这台电脑。",
                    |ui| {
                        ui.column().w_fill().gap(5).children(|ui| {
                            ui.text("怎么称呼你")
                                .text_size(11.5)
                                .text_color(pal.text_muted);
                            let response = ui
                                .text_input(&mut app.data.settings.display_name)
                                .placeholder("输入昵称")
                                .icon(IconName::User)
                                .max_length(32)
                                .response();
                            if response.lost_focus() || response.submitted() {
                                let trimmed = app.data.settings.display_name.trim().to_owned();
                                app.data.settings.display_name = if trimmed.is_empty() {
                                    "朋友".into()
                                } else {
                                    trimmed
                                };
                                app.persist();
                            }
                        });
                    },
                );

                settings_card(
                    ui,
                    &pal,
                    IconName::Keyboard,
                    "快捷键",
                    "全局快捷键在任意应用中都能唤出或隐藏 Luma。",
                    |ui| {
                        ui.row().w_fill().items_center().gap(10).children(|ui| {
                            ui.column().gap(2).children(|ui| {
                                ui.text("唤出 / 隐藏 Luma")
                                    .text_size(12.5)
                                    .font_weight(cpui::FontWeight::SEMIBOLD)
                                    .text_color(pal.text);
                                ui.text("应用内搜索：Ctrl + K")
                                    .text_size(11.0)
                                    .text_color(pal.text_muted);
                            });
                            ui.spacer();
                            keycap(ui, &pal, "Ctrl");
                            keycap(ui, &pal, "Shift");
                            keycap(ui, &pal, "Space");
                        });
                        ui.container(Style::row().w_fill().h(1).bg(pal.border_soft));
                        ui.row().w_fill().items_center().gap(10).children(|ui| {
                            ui.column().gap(2).children(|ui| {
                                ui.text("登录时自动启动")
                                    .text_size(12.5)
                                    .font_weight(cpui::FontWeight::SEMIBOLD)
                                    .text_color(pal.text);
                                ui.text(if luma_platform_windows::is_native_windows() {
                                    "登录后在后台静静待命，随时可以唤出。"
                                } else {
                                    "仅在 Windows 原生环境生效；当前预览不会写入启动项。"
                                })
                                .text_size(11.0)
                                .text_color(pal.text_muted);
                            });
                            ui.spacer();
                            let native = luma_platform_windows::is_native_windows();
                            let response = ui
                                .switch(&mut app.data.settings.launch_at_login, "")
                                .aria_label("登录时自动启动")
                                .disabled(!native)
                                .response();
                            if response.changed() {
                                let enabled = app.data.settings.launch_at_login;
                                match luma_platform_windows::launch_at_login(enabled) {
                                    Ok(()) => {
                                        app.persist();
                                        ui.toast(if enabled {
                                            "已开启登录时启动"
                                        } else {
                                            "已关闭登录时启动"
                                        })
                                        .success();
                                    }
                                    Err(error) => {
                                        app.data.settings.launch_at_login = !enabled;
                                        ui.toast(format!("无法修改启动项：{error}")).danger();
                                    }
                                }
                            }
                        });
                        if let Some(error) = &app.shortcut_error {
                            ui.container(
                                Style::row()
                                    .w_fill()
                                    .p(9)
                                    .rounded(10.0)
                                    .bg(pal.amber.alpha(0.1)),
                            )
                            .children(|ui| {
                                ui.text(error).text_size(11.0).text_color(pal.amber);
                            });
                        } else {
                            ui.text(
                                "快捷键需要重新绑定或修改，可直接编辑数据文件中的 hotkey 字段。",
                            )
                            .text_size(11.0)
                            .text_color(pal.text_muted);
                        }
                    },
                );
            });

            // 右列：数据、同步、关于
            ui.column().w(Sizing::Grow(1.0)).gap(12).children(|ui| {
                settings_card(
                    ui,
                    &pal,
                    IconName::HardDrive,
                    "本地数据",
                    "所有设置与记录都保存在本机，不经过任何云端。",
                    |ui| {
                        ui.column().w_fill().gap(5).children(|ui| {
                            ui.text("数据目录")
                                .text_size(11.0)
                                .text_color(pal.text_muted);
                            ui.container(
                                Style::row()
                                    .w_fill()
                                    .p(9)
                                    .px(11)
                                    .bg(pal.surface_alt)
                                    .rounded(10.0)
                                    .border(1.0, pal.border),
                            )
                            .children(|ui| {
                                ui.text(fit_path(&data_path, 44))
                                    .mono()
                                    .text_size(11.0)
                                    .text_color(pal.text_secondary);
                            });
                        });
                        ui.row()
                            .w_fill()
                            .items_center()
                            .gap(8)
                            .flex_wrap()
                            .children(|ui| {
                                if ui
                                    .button("打开数据目录")
                                    .outline()
                                    .small()
                                    .icon(IconName::FolderOpen)
                                    .clicked()
                                {
                                    let _ = std::fs::create_dir_all(&data_dir);
                                    if let Err(error) = luma_platform_windows::open_path(&data_dir)
                                    {
                                        ui.toast(format!("无法打开目录：{error}")).danger();
                                    }
                                }
                                let label = if app.settings_clear_armed {
                                    "再点一次确认清空"
                                } else {
                                    "清空未收藏记录"
                                };
                                if ui
                                    .button(label)
                                    .ghost()
                                    .small()
                                    .icon(IconName::Trash)
                                    .disabled(non_favorite == 0)
                                    .clicked()
                                {
                                    if app.settings_clear_armed {
                                        app.data.clipboard.retain(|entry| entry.is_favorite);
                                        app.persist();
                                        app.settings_clear_armed = false;
                                        ui.toast(format!("已清空 {} 条未收藏记录", non_favorite))
                                            .success();
                                    } else {
                                        app.settings_clear_armed = true;
                                    }
                                }
                            });
                        ui.text(format!(
                            "剪贴板共 {clipboard_total} 条，其中收藏会一直保留。"
                        ))
                        .text_size(11.0)
                        .text_color(pal.text_muted);
                    },
                );

                settings_card(
                    ui,
                    &pal,
                    IconName::Sync,
                    "局域网同步与传输",
                    "三端直连采用成对配对的 v2 协议，数据不经过云端。",
                    |ui| {
                        ui.row().w_fill().items_center().gap(10).children(|ui| {
                            ui.container(
                                Style::row()
                                    .px(9)
                                    .py(4)
                                    .rounded(10.0)
                                    .bg(pal.amber.alpha(0.12)),
                            )
                            .children(|ui| {
                                ui.text("本地模式")
                                    .text_size(11.0)
                                    .font_weight(cpui::FontWeight::SEMIBOLD)
                                    .text_color(pal.amber);
                            });
                            ui.text(format!(
                                "v{} 协议核心与共享测试已就绪；配对、发现与传输界面正在接入。",
                                luma_sync::SYNC_PROTOCOL_VERSION
                            ))
                            .text_size(11.5)
                            .text_color(pal.text_secondary);
                        });
                        ui.text("设备 ID")
                            .text_size(11.0)
                            .text_color(pal.text_muted);
                        ui.container(
                            Style::row()
                                .w_fill()
                                .p(9)
                                .px(11)
                                .bg(pal.surface_alt)
                                .rounded(10.0)
                                .border(1.0, pal.border),
                        )
                        .children(|ui| {
                            ui.text(&app.data.device_id)
                                .mono()
                                .text_size(11.0)
                                .text_color(pal.text_secondary);
                        });
                    },
                );

                settings_card(
                    ui,
                    &pal,
                    IconName::Info,
                    "关于 Luma",
                    "轻盈、原生、本地优先的个人效率启动器。",
                    |ui| {
                        ui.row().w_fill().items_center().gap(10).children(|ui| {
                            ui.column().gap(2).children(|ui| {
                                ui.text("Luma for Windows")
                                    .text_size(13.0)
                                    .font_weight(cpui::FontWeight::BOLD)
                                    .text_color(pal.text);
                                ui.text("版本 0.1.0 · Rust + CPUI")
                                    .text_size(11.5)
                                    .text_color(pal.text_muted);
                            });
                            ui.spacer();
                            ui.badge(if preview {
                                "macOS 界面预览"
                            } else {
                                "Windows 原生"
                            })
                            .icon(if preview {
                                IconName::Monitor
                            } else {
                                IconName::Monitor
                            });
                        });
                        ui.container(Style::row().w_fill().h(1).bg(pal.border_soft));
                        about_row(
                            ui,
                            &pal,
                            "密钥保护",
                            if app.demo {
                                "演示模式（不落盘）".into()
                            } else if app.secrets.is_secure() {
                                "Windows DPAPI · 当前用户".into()
                            } else {
                                "预览降级（未加密，仅调试）".into()
                            },
                        );
                        about_row(
                            ui,
                            &pal,
                            "运行环境",
                            luma_platform_windows::platform_name().into(),
                        );
                        about_row(ui, &pal, "界面渲染", "CPUI · 纯 CPU 渲染".into());
                    },
                );
            });
        });
    });
}

fn settings_card(
    ui: &mut Ui<'_>,
    pal: &Palette,
    icon: IconName,
    title: &str,
    subtitle: &str,
    body: impl FnOnce(&mut Ui<'_>),
) {
    let pal = *pal;
    ui.container(
        Style::column()
            .w_fill()
            .p(16)
            .gap(10)
            .bg(pal.surface)
            .rounded(20.0)
            .border(1.0, pal.border)
            .shadow(18.0, 4.0, pal.shadow),
    )
    .children(|ui| {
        ui.row().w_fill().items_start().gap(10).children(|ui| {
            ui.container(
                Style::row()
                    .w(34)
                    .h(34)
                    .items_center()
                    .justify_center()
                    .rounded(11.0)
                    .bg(pal.accent_soft),
            )
            .children(|ui| {
                ui.icon(icon).size(17.0).text_color(pal.accent);
            });
            ui.column().gap(2).children(|ui| {
                ui.text(title)
                    .text_size(15.0)
                    .font_weight(cpui::FontWeight::BOLD)
                    .text_color(pal.text);
                ui.text(subtitle).text_size(11.5).text_color(pal.text_muted);
            });
        });
        body(ui);
    });
}

fn keycap(ui: &mut Ui<'_>, pal: &Palette, text: &str) {
    let pal = *pal;
    let text = text.to_owned();
    let response = ui.canvas(54, 28).paint(move |p| {
        let (w, h) = p.size();
        p.rounded(Rect::new(0.0, 1.0, w, h - 1.0), 8.0, pal.surface_alt);
        p.rounded(
            Rect::new(0.5, 0.5, w - 1.0, h - 1.0),
            8.0,
            if p.response().hovered() {
                pal.border_strong
            } else {
                pal.border
            },
        );
        p.rounded(Rect::new(1.5, 1.5, w - 3.0, h - 3.0), 7.0, pal.surface_alt);
        let f = Font::ui(11.0);
        let tw = p.measure(f.clone(), &text);
        p.text(
            f,
            ((w - tw) / 2.0, (h - 15.0) / 2.0),
            &text,
            pal.text_secondary,
        );
    });
    let _ = response;
}

fn about_row(ui: &mut Ui<'_>, pal: &Palette, label: &str, value: String) {
    ui.row().w_fill().items_center().gap(8).children(|ui| {
        ui.text(label).text_size(11.5).text_color(pal.text_muted);
        ui.spacer();
        ui.text(value)
            .text_size(11.5)
            .text_color(pal.text_secondary);
    });
}

fn fit_path(path: &str, max_chars: usize) -> String {
    let chars: Vec<char> = path.chars().collect();
    if chars.len() <= max_chars {
        return path.to_owned();
    }
    let tail: String = chars[chars.len() - (max_chars - 1)..].iter().collect();
    format!("…{tail}")
}
