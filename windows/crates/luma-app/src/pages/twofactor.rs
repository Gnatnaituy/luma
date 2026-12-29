use std::time::Duration;

use cpui::{Color, ColorStop, Font, GradientShape, IconName, Rect, Sizing, Style, Ui};
use luma_core::now_unix_secs;
use luma_core::settings::Language;
use luma_core::totp::{
    OtpAuthDraft, TotpAlgorithm, TwoFactorAccount, base32_normalize, generate_totp_for_account,
    parse_otpauth, totp_progress, totp_remaining_seconds,
};

use crate::app::LumaApp;
use crate::theme::{Accent, Palette};
use crate::ui::{empty_state, fit_text, palette, rounded_rect, small_icon_button};

pub struct TwoFactorState {
    pub adding: bool,
    pub otpauth: String,
    pub issuer: String,
    pub name: String,
    pub secret: String,
    pub error: Option<String>,
    pub reveal: bool,
}

impl Default for TwoFactorState {
    fn default() -> Self {
        Self {
            adding: false,
            otpauth: String::new(),
            issuer: String::new(),
            name: String::new(),
            secret: String::new(),
            error: None,
            reveal: true,
        }
    }
}

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let now = now_unix_secs().max(0) as u64;
    let accounts: Vec<TwoFactorAccount> = app.data.two_factor.clone();
    let secure = app.demo || app.secrets.is_secure();
    let preview = !app.demo && !app.secrets.is_secure();

    // 验证码随时间变化：页面显示时以较短间隔重绘，空闲时不重绘。
    ui.request_repaint_after(Duration::from_millis(250));

    ui.column().w_fill().gap(14).children(|ui| {
        ui.row().w_fill().items_center().gap(8).children(|ui| {
            ui.text(format!("{} 个账户", accounts.len()))
                .text_size(12.5)
                .text_color(pal.text_secondary);
            ui.badge(if secure {
                "离线生成"
            } else {
                "预览密钥库"
            })
            .icon(IconName::ShieldCheck);
            ui.spacer();
            if ui
                .button(if app.twofactor.reveal {
                    "隐藏验证码"
                } else {
                    "显示验证码"
                })
                .ghost()
                .icon(if app.twofactor.reveal {
                    IconName::EyeOff
                } else {
                    IconName::Eye
                })
                .clicked()
            {
                app.twofactor.reveal = !app.twofactor.reveal;
            }
            if ui
                .button(if app.twofactor.adding {
                    "收起表单"
                } else {
                    "添加账户"
                })
                .primary()
                .icon(if app.twofactor.adding {
                    IconName::Close
                } else {
                    IconName::Plus
                })
                .clicked()
            {
                app.twofactor.adding = !app.twofactor.adding;
                app.twofactor.error = None;
            }
        });

        if preview {
            ui.container(
                Style::row()
                    .w_fill()
                    .p(11)
                    .gap(8)
                    .rounded(12.0)
                    .bg(pal.amber.alpha(0.1))
                    .border(1.0, pal.amber.alpha(0.28)),
            )
            .children(|ui| {
                ui.icon(IconName::Warning).size(15.0).text_color(pal.amber);
                ui.text("当前是界面预览环境：密钥库未使用 Windows DPAPI 加密，仅用于开发调试。")
                    .text_size(11.5)
                    .text_color(pal.text_secondary);
            });
        }

        if app.twofactor.adding {
            add_form(app, ui, &pal);
        }

        if accounts.is_empty() {
            empty_state(
                ui,
                IconName::ShieldCheck,
                Accent::Emerald,
                "还没有两步验证账户",
                "粘贴 otpauth:// 链接，或手动填写服务商提供的 Base32 密钥。",
            );
        } else {
            for pair in accounts.chunks(2) {
                ui.row().w_fill().gap(14).items_start().children(|ui| {
                    for account in pair {
                        account_slot(app, ui, &pal, account, now);
                    }
                    if pair.len() == 1 {
                        ui.column().w(Sizing::Grow(1.0)).children(|_| {});
                    }
                });
            }
        }
    });
}

fn add_form(app: &mut LumaApp, ui: &mut Ui<'_>, pal: &Palette) {
    let pal = *pal;
    ui.container(
        Style::column()
            .w_fill()
            .p(18)
            .gap(10)
            .bg(pal.surface)
            .rounded(20.0)
            .border(1.0, pal.border)
            .shadow(16.0, 4.0, pal.shadow),
    )
    .children(|ui| {
        ui.row().w_fill().items_center().children(|ui| {
            ui.column().gap(2).children(|ui| {
                ui.text("添加两步验证账户")
                    .text_size(15.0)
                    .font_weight(cpui::FontWeight::BOLD)
                    .text_color(pal.text);
                ui.text("推荐粘贴 otpauth:// 链接；也可以手动输入服务商给出的 Base32 密钥。")
                    .text_size(11.5)
                    .text_color(pal.text_muted);
            });
        });
        ui.text_input(&mut app.twofactor.otpauth)
            .placeholder("粘贴 otpauth://totp/… 链接")
            .icon(IconName::Link)
            .autofocus();
        ui.row().w_fill().items_center().gap(10).children(|ui| {
            ui.container(Style::row().w(Sizing::Grow(1.0)).h(1).bg(pal.border_soft));
            ui.text("或手动填写")
                .text_size(10.5)
                .text_color(pal.text_muted);
            ui.container(Style::row().w(Sizing::Grow(1.0)).h(1).bg(pal.border_soft));
        });
        ui.row().w_fill().gap(10).children(|ui| {
            ui.column().w(Sizing::Grow(1.0)).gap(4).children(|ui| {
                ui.text("服务商").text_size(11.0).text_color(pal.text_muted);
                ui.text_input(&mut app.twofactor.issuer)
                    .placeholder("例如 GitHub");
            });
            ui.column().w(Sizing::Grow(1.0)).gap(4).children(|ui| {
                ui.text("账户名").text_size(11.0).text_color(pal.text_muted);
                ui.text_input(&mut app.twofactor.name)
                    .placeholder("例如 ravooo");
            });
            ui.column().w(Sizing::Grow(1.3)).gap(4).children(|ui| {
                ui.text("Base32 密钥")
                    .text_size(11.0)
                    .text_color(pal.text_muted);
                ui.text_input(&mut app.twofactor.secret)
                    .placeholder("例如 JBSWY3DPEHPK3PXP")
                    .mono();
            });
        });
        if let Some(error) = &app.twofactor.error {
            ui.text(error).text_size(11.5).text_color(pal.danger);
        }
        ui.row().w_fill().items_center().gap(8).children(|ui| {
            ui.text("默认使用 SHA-1、6 位验证码与 30 秒周期。")
                .text_size(11.0)
                .text_color(pal.text_muted);
            ui.spacer();
            if ui.button("取消").ghost().clicked() {
                app.twofactor.adding = false;
                app.twofactor.error = None;
            }
            if ui
                .button("保存账户")
                .primary()
                .icon(IconName::Check)
                .clicked()
            {
                save_account(app, ui);
            }
        });
    });
}

fn save_account(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let result: Result<(), String> = (|| {
        let uri = app.twofactor.otpauth.trim();
        let draft = if !uri.is_empty() {
            parse_otpauth(uri).map_err(|e| e.message(Language::Zh))?
        } else {
            let draft = OtpAuthDraft {
                issuer: app.twofactor.issuer.trim().to_owned(),
                name: app.twofactor.name.trim().to_owned(),
                secret: app.twofactor.secret.trim().to_owned(),
                algorithm: TotpAlgorithm::Sha1,
                digits: 6,
                period: 30,
            };
            draft.validated().map_err(|e| e.message(Language::Zh))?;
            draft
        };
        let account = draft.to_account().map_err(|e| e.message(Language::Zh))?;
        let secret = base32_normalize(&draft.secret);
        if app.demo {
            app.demo_secrets.insert(account.id.to_string(), secret);
        } else {
            app.secrets
                .set(&format!("totp:{}", account.id), &secret)
                .map_err(|e| e.to_string())?;
        }
        app.data.two_factor.push(account);
        Ok(())
    })();
    match result {
        Ok(()) => {
            app.persist();
            app.twofactor.adding = false;
            app.twofactor.otpauth.clear();
            app.twofactor.issuer.clear();
            app.twofactor.name.clear();
            app.twofactor.secret.clear();
            app.twofactor.error = None;
            ui.toast("两步验证账户已添加").success();
        }
        Err(error) => {
            app.twofactor.error = Some(error);
        }
    }
}

fn account_slot(
    app: &mut LumaApp,
    ui: &mut Ui<'_>,
    pal: &Palette,
    account: &TwoFactorAccount,
    now: u64,
) {
    let pal = *pal;
    let account = account.clone();
    let secret = app.totp_secret(&account.id.to_string());
    let code = secret
        .as_deref()
        .and_then(|secret| generate_totp_for_account(&account, secret, now).ok());
    let paint_code = code.clone();
    let remaining = totp_remaining_seconds(account.period, now);
    let progress = totp_progress(account.period, now) as f32;
    let reveal = app.twofactor.reveal;
    let mut delete = false;

    ui.column().w(Sizing::Grow(1.0)).gap(2).children(|ui| {
        let card = ui
            .canvas(Sizing::FILL, 156)
            .rounded(20.0)
            .track_pointer()
            .aria_label(format!("{} 验证码", account.issuer))
            .paint(move |p| {
                let (w, h) = p.size();
                let hovered = p.response().hovered();
                let (a, b) = pal.for_accent(Accent::Emerald);
                // 卡片阴影与表面
                p.rounded(
                    Rect::new(1.0, 4.0, w - 2.0, h),
                    20.0,
                    pal.shadow.alpha(pal.shadow.a * 0.65),
                );
                p.rounded(Rect::new(0.0, 0.0, w, h), 20.0, pal.surface);
                p.rounded(
                    Rect::new(0.5, 0.5, w - 1.0, h - 1.0),
                    19.5,
                    if hovered { a.alpha(0.55) } else { pal.border },
                );
                p.rounded(Rect::new(1.5, 1.5, w - 3.0, h - 3.0), 18.5, pal.surface);
                // 图标块
                p.fill_gradient(
                    rounded_rect(16.0, 16.0, 36.0, 36.0),
                    11.0,
                    GradientShape::Linear(135.0),
                    &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
                );
                p.icon(
                    IconName::ShieldCheck,
                    rounded_rect(25.0, 25.0, 18.0, 18.0),
                    Color::hex(0xffffff),
                );
                let issuer_font = Font::ui(14.0).bold();
                p.text(
                    issuer_font.clone(),
                    (62.0, 16.0),
                    fit_text(p, &issuer_font, &account.issuer, w - 78.0),
                    pal.text,
                );
                let name_font = Font::ui(11.5);
                p.text(
                    name_font.clone(),
                    (62.0, 37.0),
                    fit_text(p, &name_font, &account.name, w - 78.0),
                    pal.text_muted,
                );
                // 验证码
                let code_font = Font::mono(29.0).bold();
                let display = if reveal {
                    match &paint_code {
                        Some(code) => split_code(code),
                        None => "密钥不可用".to_owned(),
                    }
                } else {
                    "••• •••".to_owned()
                };
                let text_color = if paint_code.is_some() {
                    pal.text
                } else {
                    pal.danger
                };
                let code_font = if paint_code.is_some() {
                    code_font
                } else {
                    Font::ui(15.0).bold()
                };
                p.text(code_font, (18.0, 76.0), display, text_color);
                // 进度
                let track_y = h - 16.0;
                p.rounded(Rect::new(18.0, track_y, w - 36.0, 4.0), 2.0, pal.pill);
                p.rounded(
                    Rect::new(18.0, track_y, (w - 36.0) * progress.clamp(0.0, 1.0), 4.0),
                    2.0,
                    if remaining <= 5 {
                        pal.rose
                    } else {
                        pal.emerald
                    },
                );
                let label = format!("{remaining:02}s");
                let lf = Font::ui(11.0).bold();
                let lw = p.measure(lf.clone(), &label);
                p.text(
                    lf,
                    (w - lw - 18.0, track_y - 20.0),
                    label,
                    if remaining <= 5 {
                        pal.rose
                    } else {
                        pal.text_muted
                    },
                );
                if hovered {
                    p.icon(
                        IconName::Copy,
                        Rect::new(w - 34.0, h - 54.0, 16.0, 16.0),
                        pal.accent,
                    );
                }
            });
        if card.clicked() {
            if let Some(code) = code.as_deref() {
                if reveal {
                    // 一次性验证码不写入剪贴板历史，避免被同步或误留。
                    app.copy_sensitive(code, "验证码已复制，60 秒内有效", ui);
                } else {
                    ui.toast("验证码当前处于隐藏状态");
                }
            } else {
                ui.toast("无法生成验证码：密钥缺失或格式无效").danger();
            }
        }
        ui.row().w_fill().items_center().children(|ui| {
            ui.text("点击卡片复制 · 不写入剪贴板历史")
                .text_size(10.5)
                .text_color(pal.text_muted);
            ui.spacer();
            if small_icon_button(ui, IconName::Trash, "删除账户", false) {
                delete = true;
            }
        });
    });

    if delete {
        app.data.two_factor.retain(|item| item.id != account.id);
        if app.demo {
            app.demo_secrets.remove(&account.id.to_string());
        } else {
            let _ = app.secrets.delete(&format!("totp:{}", account.id));
        }
        app.persist();
        ui.toast("已删除账户及其密钥");
    }
}

fn split_code(code: &str) -> String {
    let chars: Vec<char> = code.chars().collect();
    if chars.len() >= 6 && chars.len() % 2 == 0 {
        let half = chars.len() / 2;
        format!(
            "{} {}",
            chars[..half].iter().collect::<String>(),
            chars[half..].iter().collect::<String>()
        )
    } else {
        code.to_owned()
    }
}
