use chrono::{Datelike, NaiveDate};
use cpui::{Color, ColorStop, Font, GradientShape, IconName, Rect, Sizing, Ui};
use luma_core::calculator::{evaluate, format_number};
use luma_core::calendar::CalendarEvent;
use luma_core::clipboard::ClipboardEntry;
use luma_core::search::search_score_with_keywords;
use luma_core::totp::TwoFactorAccount;

use crate::app::LumaApp;
use crate::page::Page;
use crate::pages::{clipboard_icon, clipboard_title, event_detail, relative_time};
use crate::theme::Accent;
use crate::ui::{empty_state, fit_text, palette, rounded_rect};

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let query = app.query.trim().to_owned();
    if query.is_empty() {
        return;
    }

    // 页面命令
    let pages = [
        Page::Clipboard,
        Page::Calendar,
        Page::TwoFactor,
        Page::Password,
        Page::Code,
        Page::Settings,
    ];
    let mut page_hits: Vec<(i32, Page)> = pages
        .into_iter()
        .filter_map(|page| {
            let keywords = [page.subtitle(), page.title()];
            search_score_with_keywords(&query, page.title(), &keywords).map(|score| (score, page))
        })
        .collect();
    page_hits.sort_by(|a, b| b.0.cmp(&a.0));

    let calc = evaluate(&query)
        .ok()
        .filter(|_| query.chars().any(|c| c.is_ascii_digit()));
    let calc_text = calc.map(format_number);

    let clipboard_hits: Vec<ClipboardEntry> = app
        .data
        .clipboard
        .iter()
        .filter(|entry| entry.matches_query(&query))
        .take(4)
        .cloned()
        .collect();
    let lower = query.to_lowercase();
    let event_hits: Vec<CalendarEvent> = app
        .data
        .events
        .iter()
        .filter(|event| {
            event.title.to_lowercase().contains(&lower)
                || event.note.to_lowercase().contains(&lower)
                || event.date.contains(&lower)
        })
        .take(3)
        .cloned()
        .collect();
    let account_hits: Vec<TwoFactorAccount> = app
        .data
        .two_factor
        .iter()
        .filter(|account| account.matches(&query))
        .take(2)
        .cloned()
        .collect();

    let total = page_hits.len()
        + clipboard_hits.len()
        + event_hits.len()
        + account_hits.len()
        + usize::from(calc_text.is_some());

    ui.column().w_fill().gap(14).children(|ui| {
        ui.row().w_fill().items_center().children(|ui| {
            ui.text(format!("“{query}”"))
                .text_size(13.0)
                .font_weight(cpui::FontWeight::BOLD)
                .text_color(pal.text);
            ui.text(format!(" 的搜索结果 · {total} 项"))
                .text_size(11.5)
                .text_color(pal.text_muted);
            ui.spacer();
            ui.text("Esc 返回 · 清空搜索框即可退出")
                .text_size(11.0)
                .text_color(pal.text_muted);
        });

        if total == 0 {
            empty_state(
                ui,
                IconName::Search,
                Accent::Indigo,
                "没有找到匹配项",
                "换一个关键词，或者直接输入 12 × 8 这样的算式试试。",
            );
        }

        if let Some(result) = calc_text {
            let result_for_paint = result.clone();
            let card = ui
                .canvas(Sizing::FILL, 92)
                .rounded(20.0)
                .track_pointer()
                .aria_label(format!("计算结果 {result}"))
                .paint(move |p| {
                    let (w, h) = p.size();
                    let (a, b) = pal.for_accent(Accent::Indigo);
                    p.fill_gradient(
                        Rect::new(0.0, 0.0, w, h),
                        20.0,
                        GradientShape::Linear(20.0),
                        &[
                            ColorStop::new(a.alpha(if pal.is_dark { 0.34 } else { 0.14 }), 0.0),
                            ColorStop::new(b.alpha(if pal.is_dark { 0.2 } else { 0.08 }), 1.0),
                        ],
                    );
                    p.rounded(Rect::new(0.0, 0.0, 6.0, h), 3.0, a);
                    p.text(Font::ui(11.0).bold(), (22.0, 16.0), "计算结果", pal.accent);
                    p.text(
                        Font::mono(30.0).bold(),
                        (22.0, 39.0),
                        fit_text(p, &Font::mono(30.0).bold(), &result_for_paint, w - 190.0),
                        pal.text,
                    );
                    let hint = "点击复制";
                    let hw = p.measure(Font::ui(11.5), hint) + 24.0;
                    p.rounded(
                        Rect::new(w - hw - 18.0, h - 39.0, hw, 24.0),
                        12.0,
                        pal.surface.alpha(0.7),
                    );
                    p.text(
                        Font::ui(11.5),
                        (w - hw - 6.0, h - 34.0),
                        hint,
                        pal.text_secondary,
                    );
                });
            if card.clicked() {
                let text = result.clone();
                let message = app.copy_text(&text, "结果已复制", ui);
                let _ = message;
                return;
            }
        }

        if !page_hits.is_empty() {
            section_label(ui, "工具与页面");
            for (_, page) in page_hits {
                if result_row(
                    ui,
                    &pal,
                    page.icon(),
                    page.accent(),
                    page.title(),
                    page.subtitle(),
                    "打开",
                ) {
                    app.navigate(page);
                    return;
                }
            }
        }

        if !clipboard_hits.is_empty() {
            section_label(ui, "剪贴板");
            for entry in &clipboard_hits {
                let (icon, accent) = clipboard_icon(entry.kind);
                let title = clipboard_title(entry);
                let preview = entry.text.replace('\n', " ");
                let trailing = relative_time(entry.copied_at_ms);
                if result_row(ui, &pal, icon, accent, &title, &preview, &trailing) {
                    match entry.kind {
                        luma_core::clipboard::ClipboardKind::Text
                        | luma_core::clipboard::ClipboardKind::Link => {
                            let text = entry.text.clone();
                            app.copy_text(&text, "已复制到剪贴板", ui);
                        }
                        _ => {
                            app.navigate(Page::Clipboard);
                        }
                    }
                    return;
                }
            }
        }

        if !event_hits.is_empty() {
            section_label(ui, "日历");
            for event in &event_hits {
                let detail = format!("{} · {}", event.date, event_detail(event));
                if result_row(
                    ui,
                    &pal,
                    IconName::Calendar,
                    Accent::Rose,
                    &event.title,
                    &detail,
                    "查看",
                ) {
                    if let Ok(date) = NaiveDate::parse_from_str(&event.date, "%Y-%m-%d") {
                        app.calendar.year = date.year();
                        app.calendar.month = date.month();
                        app.calendar.selected = event.date.clone();
                    }
                    app.navigate(Page::Calendar);
                    return;
                }
            }
        }

        if !account_hits.is_empty() {
            section_label(ui, "两步验证");
            for account in &account_hits {
                if result_row(
                    ui,
                    &pal,
                    IconName::ShieldCheck,
                    Accent::Emerald,
                    &account.issuer,
                    &account.subtitle(),
                    "查看验证码",
                ) {
                    app.navigate(Page::TwoFactor);
                    return;
                }
            }
        }
    });
}

fn section_label(ui: &mut Ui<'_>, label: &str) {
    let pal = palette(ui);
    let label = label.to_owned();
    ui.canvas(Sizing::FILL, 24).paint(move |p| {
        p.text(Font::ui(11.0).bold(), (2.0, 7.0), &label, pal.text_muted);
    });
}

fn result_row(
    ui: &mut Ui<'_>,
    pal: &crate::theme::Palette,
    icon: IconName,
    accent: Accent,
    title: &str,
    subtitle: &str,
    trailing: &str,
) -> bool {
    let pal = *pal;
    let pal = pal;
    let title = title.to_owned();
    let subtitle = subtitle.to_owned();
    let trailing = trailing.to_owned();
    ui.canvas(Sizing::FILL, 64)
        .rounded(16.0)
        .track_pointer()
        .aria_label(title.clone())
        .paint(move |p| {
            let (w, h) = p.size();
            let hovered = p.response().hovered();
            p.rounded(Rect::new(0.0, 0.0, w, h), 16.0, pal.surface);
            p.rounded(
                Rect::new(0.5, 0.5, w - 1.0, h - 1.0),
                15.5,
                if hovered {
                    pal.border_strong
                } else {
                    pal.border
                },
            );
            p.rounded(Rect::new(1.5, 1.5, w - 3.0, h - 3.0), 14.5, pal.surface);
            let (a, b) = pal.for_accent(accent);
            p.fill_gradient(
                rounded_rect(12.0, 14.0, 36.0, 36.0),
                11.0,
                GradientShape::Linear(135.0),
                &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
            );
            p.icon(
                icon,
                rounded_rect(21.0, 23.0, 18.0, 18.0),
                Color::hex(0xffffff),
            );
            let trailing_font = Font::ui(11.0);
            let trailing_w = p.measure(trailing_font.clone(), &trailing);
            let title_font = Font::ui(13.5).bold();
            p.text(
                title_font.clone(),
                (60.0, 11.0),
                fit_text(p, &title_font, &title, w - 140.0),
                pal.text,
            );
            let sub_font = Font::ui(11.5);
            p.text(
                sub_font.clone(),
                (60.0, 33.0),
                fit_text(p, &sub_font, &subtitle, w - 76.0 - trailing_w - 20.0),
                pal.text_muted,
            );
            p.text(
                trailing_font,
                (w - trailing_w - 16.0, 24.0),
                &trailing,
                if hovered { pal.accent } else { pal.text_muted },
            );
            if hovered {
                p.icon(
                    IconName::ArrowRight,
                    Rect::new(w - 31.0, 25.0, 14.0, 14.0),
                    pal.accent,
                );
            }
            let _ = h;
        })
        .clicked()
}
