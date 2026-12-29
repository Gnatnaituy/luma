use chrono::{Datelike, Local, Weekday};
use cpui::{ColorStop, Font, GradientShape, IconName, Rect, Sizing, Ui};
use luma_core::calendar::CalendarEvent;
use luma_core::clipboard::ClipboardEntry;

use crate::app::LumaApp;
use crate::page::Page;
use crate::pages::clipboard_icon;
use crate::state::greeting_prefix;
use crate::theme::{Accent, Palette};
use crate::ui::{
    empty_state, fit_text, hero_card, palette, plugin_card, rounded_rect, section_header,
    today_card,
};

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let now = Local::now();
    let today = now.format("%Y-%m-%d").to_string();

    let name = app.data.settings.display_name.trim().to_owned();
    let greeting = greeting_prefix();
    let eyebrow = if name.is_empty() {
        format!("{greeting} · 本地优先")
    } else {
        format!("{greeting}，{name} · 本地优先")
    };

    let next = app.next_event(today.as_str());
    let day = format!("{}", now.day());
    let month_weekday = format!("{} 月 · {}", now.month(), weekday_cn(now.weekday()));
    let (next_title, next_detail) = match next {
        Some(event) => {
            let date = chrono::NaiveDate::parse_from_str(&event.date, "%Y-%m-%d").ok();
            let prefix = if event.date == today {
                "今天".to_owned()
            } else if let Some(date) = date {
                format!("{} 月 {} 日", date.month(), date.day())
            } else {
                event.date.clone()
            };
            let time = event
                .time
                .as_deref()
                .filter(|t| !t.trim().is_empty())
                .unwrap_or("全天");
            let detail = if event.note.trim().is_empty() {
                format!("{prefix} · {time}")
            } else {
                format!("{prefix} · {time} · {}", event.note.trim())
            };
            (event.title, detail)
        }
        None => ("留一点空白".into(), "今天没有安排，给自己泡杯茶。".into()),
    };

    let clipboard_count = app.data.clipboard.len();
    let today_count = app
        .data
        .events
        .iter()
        .filter(|event| event.date == today)
        .count();
    let account_count = app.data.two_factor.len();
    let recent_clipboard: Vec<ClipboardEntry> =
        app.data.clipboard.iter().take(3).cloned().collect();
    let upcoming: Vec<CalendarEvent> = app.upcoming_events(3);
    let clipboard_empty = recent_clipboard.is_empty();
    let events_empty = upcoming.is_empty();
    let clipboard_badge = (clipboard_count > 0).then(|| clipboard_count.to_string());
    let today_badge = (today_count > 0).then(|| today_count.to_string());
    let account_badge = (account_count > 0).then(|| account_count.to_string());

    let hero_subtitle = "搜索、剪贴板、日历与本地小工具，都在这里。";

    ui.column().w_fill().gap(18).children(|ui| {
        ui.row().w_fill().gap(16).children(|ui| {
            if hero_card(ui, &eyebrow, "把常用工具，放在一个入口。", hero_subtitle) {
                app.focus_search = true;
            }
            ui.column().w(300).children(|ui| {
                if today_card(
                    ui,
                    &day,
                    &month_weekday,
                    "接下来",
                    &next_title,
                    &next_detail,
                ) {
                    app.page = Page::Calendar;
                }
            });
        });

        ui.column().w_fill().gap(2).pt(2).children(|ui| {
            let _ = section_header(ui, "常用工具", "把每天都会用到的，放在手边。", None);
        });

        ui.row().w_fill().gap(14).children(|ui| {
            if plugin_card(
                ui,
                IconName::Clipboard,
                Accent::Sky,
                "剪贴板",
                "最近复制的内容，一键找回",
                clipboard_badge.as_deref(),
            ) {
                app.page = Page::Clipboard;
            }
            if plugin_card(
                ui,
                IconName::Calendar,
                Accent::Rose,
                "日历",
                &if today_count > 0 {
                    format!("今天有 {today_count} 项安排")
                } else {
                    "今天没有安排".into()
                },
                today_badge.as_deref(),
            ) {
                app.page = Page::Calendar;
            }
            if plugin_card(
                ui,
                IconName::ShieldCheck,
                Accent::Emerald,
                "两步验证",
                &if account_count > 0 {
                    format!("{account_count} 个账户 · 离线验证码")
                } else {
                    "添加账户，离线生成验证码".into()
                },
                account_badge.as_deref(),
            ) {
                app.page = Page::TwoFactor;
            }
            if plugin_card(
                ui,
                IconName::Key,
                Accent::Amber,
                "密码生成",
                "安全随机，随用随生成",
                None,
            ) {
                app.page = Page::Password;
            }
            if plugin_card(
                ui,
                IconName::Braces,
                Accent::Violet,
                "编码小助手",
                "JSON、编码、哈希与生成",
                None,
            ) {
                app.page = Page::Code;
            }
        });

        ui.row().w_fill().gap(16).items_start().children(|ui| {
            ui.column()
                .w(cpui::Sizing::Grow(1.25))
                .gap(6)
                .children(|ui| {
                    if section_header(
                        ui,
                        "最近剪贴板",
                        "复制过的内容会自动出现在这里",
                        Some("查看全部"),
                    ) {
                        app.page = Page::Clipboard;
                    }
                    if clipboard_empty {
                        empty_state(
                            ui,
                            IconName::Clipboard,
                            Accent::Sky,
                            "还没有剪贴板记录",
                            "复制一段文字或链接，Luma 会帮你记住它。",
                        );
                    } else {
                        for entry in &recent_clipboard {
                            if home_clipboard_row(ui, &pal, entry) {
                                app.page = Page::Clipboard;
                            }
                        }
                    }
                });
            ui.column()
                .w(cpui::Sizing::Grow(1.0))
                .gap(6)
                .children(|ui| {
                    if section_header(ui, "即将到来", "日历里的下一步", Some("打开日历"))
                    {
                        app.page = Page::Calendar;
                    }
                    if events_empty {
                        empty_state(
                            ui,
                            IconName::Calendar,
                            Accent::Rose,
                            "暂无日程",
                            "在日历里添加一件值得期待的事。",
                        );
                    } else {
                        for event in &upcoming {
                            if home_event_row(ui, &pal, event, &today) {
                                app.page = Page::Calendar;
                            }
                        }
                    }
                });
        });
    });
}

fn weekday_cn(day: Weekday) -> &'static str {
    match day {
        Weekday::Mon => "星期一",
        Weekday::Tue => "星期二",
        Weekday::Wed => "星期三",
        Weekday::Thu => "星期四",
        Weekday::Fri => "星期五",
        Weekday::Sat => "星期六",
        Weekday::Sun => "星期日",
    }
}

fn home_clipboard_row(ui: &mut Ui<'_>, pal: &Palette, entry: &ClipboardEntry) -> bool {
    let pal = *pal;
    let entry = entry.clone();
    let (icon, accent) = clipboard_icon(entry.kind);
    let title = crate::pages::clipboard_title(&entry);
    let preview = if entry.kind == luma_core::clipboard::ClipboardKind::Link {
        "链接 · 点击复制".to_owned()
    } else {
        entry.text.replace('\n', " ")
    };
    let time = crate::pages::relative_time(entry.copied_at_ms);
    let favorite = entry.is_favorite;
    ui.canvas(Sizing::FILL, 62)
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
                rounded_rect(12.0, 13.0, 36.0, 36.0),
                11.0,
                GradientShape::Linear(135.0),
                &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
            );
            p.icon(
                icon,
                rounded_rect(21.0, 22.0, 18.0, 18.0),
                cpui::Color::hex(0xffffff),
            );
            let title_font = Font::ui(13.0).bold();
            let body_font = Font::ui(11.5);
            p.text(
                title_font.clone(),
                (60.0, 11.0),
                fit_text(p, &title_font, &title, w - 130.0),
                pal.text,
            );
            p.text(
                body_font.clone(),
                (60.0, 32.0),
                fit_text(p, &body_font, &preview, w - 76.0),
                pal.text_muted,
            );
            if favorite {
                p.icon(
                    IconName::Star,
                    Rect::new(w - 30.0, 11.0, 14.0, 14.0),
                    pal.amber,
                );
            }
            p.text(
                Font::ui(10.5),
                (w - p.measure(Font::ui(10.5), &time) - 14.0, 35.0),
                &time,
                pal.text_muted,
            );
        })
        .clicked()
}

fn home_event_row(ui: &mut Ui<'_>, pal: &Palette, event: &CalendarEvent, today: &str) -> bool {
    let pal = *pal;
    let event = event.clone();
    let (day, month) = crate::pages::parse_month_day(&event.date);
    let time = event
        .time
        .clone()
        .filter(|t| !t.trim().is_empty())
        .unwrap_or_else(|| "全天".into());
    let detail = if event.date == today {
        format!("今天 · {time}")
    } else {
        format!("{month}{day} · {time}")
    };
    let title = event.title.clone();
    let note = event.note.clone();
    ui.canvas(Sizing::FILL, 62)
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
            // 日期块
            p.rounded(
                Rect::new(12.0, 11.0, 40.0, 40.0),
                12.0,
                pal.rose.alpha(0.12),
            );
            let df = Font::ui(16.0).bold();
            let dw = p.measure(df.clone(), &day);
            p.text(df, (12.0 + (40.0 - dw) / 2.0, 15.0), &day, pal.rose);
            let mf = Font::ui(9.0);
            let mw = p.measure(mf.clone(), &month);
            p.text(mf, (12.0 + (40.0 - mw) / 2.0, 36.0), &month, pal.rose);
            let tf = Font::ui(13.0).bold();
            p.text(
                tf.clone(),
                (64.0, 11.0),
                fit_text(p, &tf, &title, w - 82.0),
                pal.text,
            );
            let sf = Font::ui(11.5);
            let second = if note.trim().is_empty() {
                detail.clone()
            } else {
                format!("{detail} · {}", note.trim())
            };
            p.text(
                sf.clone(),
                (64.0, 32.0),
                fit_text(p, &sf, &second, w - 82.0),
                pal.text_muted,
            );
        })
        .clicked()
}
