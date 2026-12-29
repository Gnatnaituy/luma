use chrono::{Datelike, Local, NaiveTime};
use cpui::{Color, ColorStop, Font, GradientShape, IconName, Rect, Sizing, Style, Ui};
use luma_core::calendar::{
    CalendarDay, CalendarEvent, events_on_date, month_grid_with_today, shift_month, weekday_labels,
};
use luma_core::settings::Language;

use crate::app::LumaApp;
use crate::theme::{Accent, Palette};
use crate::ui::{fit_text, icon_button, palette, rounded_rect, small_icon_button};

pub struct CalendarState {
    pub year: i32,
    pub month: u32,
    pub selected: String,
    pub title: String,
    pub time: String,
    pub note: String,
    pub adding: bool,
    pub error: Option<String>,
}

impl CalendarState {
    pub fn new(year: i32, month: u32, selected: String) -> Self {
        Self {
            year,
            month,
            selected,
            title: String::new(),
            time: String::new(),
            note: String::new(),
            adding: false,
            error: None,
        }
    }

    pub fn go_month(&mut self, delta: i32) {
        if let Ok((year, month)) = shift_month(self.year, self.month, delta) {
            self.year = year;
            self.month = month;
            let today = Local::now().format("%Y-%m-%d").to_string();
            let prefix = format!("{year:04}-{month:02}");
            self.selected = if today.starts_with(&prefix) {
                today
            } else {
                format!("{prefix}-01")
            };
        }
    }

    pub fn go_today(&mut self) {
        let now = Local::now();
        self.year = now.year();
        self.month = now.month();
        self.selected = now.format("%Y-%m-%d").to_string();
    }
}

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let language = Language::Zh;
    let today = Local::now().date_naive();
    let grid = match month_grid_with_today(app.calendar.year, app.calendar.month, today) {
        Ok(grid) => grid,
        Err(error) => {
            ui.text(error.message(language)).text_color(pal.danger);
            return;
        }
    };
    let selected = app.calendar.selected.clone();
    let all_events: Vec<CalendarEvent> = app.data.events.clone();
    let selected_events = events_on_date(&all_events, &selected)
        .into_iter()
        .cloned()
        .collect::<Vec<_>>();
    let selected_label = selected_label(&selected);
    let selected_weekday = weekday_of(&selected);

    ui.column().w_fill().gap(16).children(|ui| {
        // 月份导航
        ui.row().w_fill().items_center().gap(8).children(|ui| {
            ui.text(format!(
                "{} 年 {} 月",
                app.calendar.year, app.calendar.month
            ))
            .text_size(18.0)
            .font_weight(cpui::FontWeight::BOLD)
            .text_color(pal.text);
            ui.spacer();
            if icon_button(ui, IconName::ChevronLeft, "上个月", false) {
                app.calendar.go_month(-1);
            }
            if ui.button("今天").small().outline().clicked() {
                app.calendar.go_today();
            }
            if icon_button(ui, IconName::ChevronRight, "下个月", false) {
                app.calendar.go_month(1);
            }
            if ui
                .button(if app.calendar.adding {
                    "收起表单"
                } else {
                    "新建日程"
                })
                .primary()
                .icon(if app.calendar.adding {
                    IconName::Close
                } else {
                    IconName::Plus
                })
                .clicked()
            {
                app.calendar.adding = !app.calendar.adding;
                app.calendar.error = None;
            }
        });

        ui.row().w_fill().gap(16).items_start().children(|ui| {
            // 月历卡片
            ui.column().w(Sizing::Grow(1.55)).children(|ui| {
                ui.container(
                    Style::column()
                        .w_fill()
                        .p(16)
                        .gap(6)
                        .bg(pal.surface)
                        .rounded(22.0)
                        .border(1.0, pal.border)
                        .shadow(20.0, 5.0, pal.shadow),
                )
                .children(|ui| {
                    let labels = weekday_labels(language);
                    ui.row().w_fill().gap(4).children(|ui| {
                        for label in labels {
                            let label = label.to_owned();
                            ui.canvas(Sizing::Grow(1.0), 28).paint(move |p| {
                                let (w, h) = p.size();
                                let f = Font::ui(11.5).bold();
                                let tw = p.measure(f.clone(), &label);
                                p.text(
                                    f,
                                    ((w - tw) / 2.0, (h - 15.0) / 2.0),
                                    &label,
                                    pal.text_muted,
                                );
                            });
                        }
                    });
                    for week in &grid.weeks {
                        ui.row().w_fill().gap(4).children(|ui| {
                            for day in week {
                                let day_events: Vec<CalendarEvent> =
                                    events_in_month_lookup(&all_events, &day.date);
                                if day_cell(ui, &pal, day, day.date == selected, &day_events) {
                                    app.calendar.selected = day.date.clone();
                                    if !day.in_month {
                                        if let Ok(date) =
                                            chrono::NaiveDate::parse_from_str(&day.date, "%Y-%m-%d")
                                        {
                                            app.calendar.year = date.year();
                                            app.calendar.month = date.month();
                                            app.calendar.selected = day.date.clone();
                                        }
                                    }
                                    app.calendar.adding = false;
                                    app.calendar.error = None;
                                }
                            }
                        });
                    }
                    // 图例
                    ui.row()
                        .w_fill()
                        .items_center()
                        .gap(16)
                        .pt(6)
                        .children(|ui| {
                            legend_item(ui, &pal, pal.accent, "已选中");
                            legend_item(ui, &pal, pal.rose, "有安排");
                            legend_item(ui, &pal, pal.emerald, "今天");
                            ui.spacer();
                            ui.text(format!("共 {} 项安排", all_events.len()))
                                .text_size(11.5)
                                .text_color(pal.text_muted);
                        });
                });
            });

            // 右侧：当天详情与新建表单
            ui.column().w(334).gap(12).children(|ui| {
                ui.container(
                    Style::column()
                        .w_fill()
                        .p(18)
                        .gap(10)
                        .bg(pal.surface)
                        .rounded(22.0)
                        .border(1.0, pal.border)
                        .shadow(20.0, 5.0, pal.shadow),
                )
                .children(|ui| {
                    ui.row().w_fill().items_start().children(|ui| {
                        ui.column().gap(1).children(|ui| {
                            ui.text(selected_label.clone())
                                .text_size(19.0)
                                .font_weight(cpui::FontWeight::BOLD)
                                .text_color(pal.text);
                            ui.text(format!("{selected_weekday} · {}", selected))
                                .text_size(11.5)
                                .text_color(pal.text_muted);
                        });
                        ui.spacer();
                        let (a, _) = pal.for_accent(Accent::Rose);
                        ui.canvas(44, 44).paint(move |p| {
                            let (w, h) = p.size();
                            p.rounded(Rect::new(0.0, 0.0, w, h), 14.0, a.alpha(0.14));
                            p.icon(
                                IconName::Calendar,
                                rounded_rect((w - 20.0) / 2.0, (h - 20.0) / 2.0, 20.0, 20.0),
                                a,
                            );
                        });
                    });
                    ui.container(Style::row().w_fill().h(1).bg(pal.border_soft));
                    if selected_events.is_empty() {
                        ui.column()
                            .w_fill()
                            .items_center()
                            .py(16)
                            .gap(6)
                            .children(|ui| {
                                ui.icon(IconName::Coffee)
                                    .size(24.0)
                                    .text_color(pal.text_muted);
                                ui.text("这一天还没有安排")
                                    .text_size(13.0)
                                    .font_weight(cpui::FontWeight::SEMIBOLD)
                                    .text_color(pal.text_secondary);
                                ui.text("给自己留白，也是一种计划。")
                                    .text_size(11.5)
                                    .text_color(pal.text_muted);
                            });
                    } else {
                        for event in &selected_events {
                            let mut remove = false;
                            ui.row().w_fill().items_center().gap(2).children(|ui| {
                                event_card(ui, &pal, event);
                                if small_icon_button(ui, IconName::Trash, "删除日程", false) {
                                    remove = true;
                                }
                            });
                            if remove {
                                app.data.events.retain(|item| item.id != event.id);
                                app.persist();
                                ui.toast("日程已删除");
                            }
                        }
                    }
                });

                if app.calendar.adding {
                    ui.container(
                        Style::column()
                            .w_fill()
                            .p(18)
                            .gap(10)
                            .bg(pal.surface)
                            .rounded(22.0)
                            .border(1.0, pal.border)
                            .shadow(20.0, 5.0, pal.shadow),
                    )
                    .children(|ui| {
                        ui.row().w_fill().items_center().children(|ui| {
                            ui.text("新建日程")
                                .text_size(15.0)
                                .font_weight(cpui::FontWeight::BOLD)
                                .text_color(pal.text);
                            ui.spacer();
                            ui.badge(format!("{selected_label} · {selected_weekday}"))
                                .icon(IconName::Calendar);
                        });
                        ui.text_input(&mut app.calendar.title)
                            .placeholder("要做什么？")
                            .autofocus();
                        ui.row().w_fill().gap(8).children(|ui| {
                            ui.column().w(Sizing::Grow(1.0)).children(|ui| {
                                ui.text_input(&mut app.calendar.time)
                                    .placeholder("时间（可选）如 09:30")
                                    .icon(IconName::Clock);
                            });
                        });
                        ui.textarea(&mut app.calendar.note)
                            .placeholder("备注（可选）")
                            .multiline(2)
                            .max_rows(4);
                        if let Some(error) = &app.calendar.error {
                            ui.text(error).text_size(11.5).text_color(pal.danger);
                        }
                        ui.row().w_fill().gap(8).justify_end().children(|ui| {
                            if ui.button("取消").ghost().clicked() {
                                app.calendar.adding = false;
                                app.calendar.error = None;
                            }
                            if ui
                                .button("保存日程")
                                .primary()
                                .icon(IconName::Check)
                                .clicked()
                            {
                                save_event(app, ui, &selected);
                            }
                        });
                    });
                }
            });
        });
    });
}

fn save_event(app: &mut LumaApp, ui: &mut Ui<'_>, selected: &str) {
    let title = app.calendar.title.trim().to_owned();
    if title.is_empty() {
        app.calendar.error = Some("先给日程起个名字吧。".into());
        return;
    }
    let time = app.calendar.time.trim().to_owned();
    if !time.is_empty() && NaiveTime::parse_from_str(&time, "%H:%M").is_err() {
        app.calendar.error = Some("时间格式应为 24 小时制，例如 09:30。".into());
        return;
    }
    match CalendarEvent::new(&title, selected) {
        Ok(event) => {
            let event = event.with_time(&time).with_note(app.calendar.note.trim());
            app.data.events.push(event);
            app.persist();
            app.calendar.title.clear();
            app.calendar.time.clear();
            app.calendar.note.clear();
            app.calendar.error = None;
            app.calendar.adding = false;
            ui.toast("日程已保存").success();
        }
        Err(error) => {
            app.calendar.error = Some(error.message(Language::Zh));
        }
    }
}

fn event_card(ui: &mut Ui<'_>, pal: &Palette, event: &CalendarEvent) {
    let pal = *pal;
    let event = event.clone();
    ui.canvas(Sizing::FILL, 58).rounded(14.0).paint(move |p| {
        let (w, h) = p.size();
        p.rounded(Rect::new(0.0, 0.0, w, h), 14.0, pal.surface_alt);
        p.rounded(Rect::new(10.0, 11.0, 4.0, h - 22.0), 2.0, pal.accent);
        let tf = Font::ui(13.0).bold();
        let sf = Font::ui(11.0);
        p.text(
            tf.clone(),
            (22.0, 9.0),
            fit_text(p, &tf, &event.title, w - 34.0),
            pal.text,
        );
        let time = event
            .time
            .as_deref()
            .filter(|t| !t.trim().is_empty())
            .unwrap_or("全天");
        let detail = if event.note.trim().is_empty() {
            time.to_owned()
        } else {
            format!("{time} · {}", event.note.trim())
        };
        p.text(
            sf.clone(),
            (22.0, 31.0),
            fit_text(p, &sf, &detail, w - 34.0),
            pal.text_muted,
        );
    });
}

fn day_cell(
    ui: &mut Ui<'_>,
    pal: &Palette,
    day: &CalendarDay,
    selected: bool,
    events: &[CalendarEvent],
) -> bool {
    let pal = *pal;
    let day = day.clone();
    let titles: Vec<String> = events
        .iter()
        .take(1)
        .map(|event| event.title.clone())
        .collect();
    let has_events = !events.is_empty();
    ui.canvas(Sizing::Grow(1.0), 56)
        .rounded(14.0)
        .track_pointer()
        .aria_label(day.date.clone())
        .paint(move |p| {
            let (w, h) = p.size();
            let hovered = p.response().hovered();
            if selected {
                let (a, b) = pal.for_accent(Accent::Indigo);
                p.fill_gradient(
                    Rect::new(0.0, 0.0, w, h),
                    14.0,
                    GradientShape::Linear(135.0),
                    &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
                );
            } else if day.is_today {
                p.rounded(Rect::new(0.0, 0.0, w, h), 14.0, pal.accent_soft);
                p.rounded(Rect::new(1.0, 1.0, w - 2.0, h - 2.0), 13.0, pal.accent_soft);
            } else if hovered {
                p.rounded(Rect::new(0.0, 0.0, w, h), 14.0, pal.surface_alt);
            }
            let fg = if selected {
                Color::hex(0xffffff)
            } else if !day.in_month {
                pal.text_muted.alpha(0.65)
            } else if day.is_weekend {
                pal.rose
            } else {
                pal.text
            };
            let nf = Font::ui(13.0).bold();
            p.text(nf.clone(), (10.0, 6.0), format!("{:02}", day.day), fg);
            if day.is_today && !selected {
                p.rounded(Rect::new(w - 15.0, 8.0, 6.0, 6.0), 3.0, pal.emerald);
            }
            if has_events {
                if selected {
                    let title = titles.first().cloned().unwrap_or_default();
                    p.rounded(
                        Rect::new(7.0, h - 21.0, w - 14.0, 15.0),
                        7.5,
                        Color::hex(0xffffff).alpha(0.2),
                    );
                    p.text(
                        Font::ui(9.5),
                        (13.0, h - 19.0),
                        fit_text(p, &Font::ui(9.5), &title, w - 26.0),
                        Color::hex(0xffffff).alpha(0.95),
                    );
                } else {
                    p.rounded(
                        Rect::new(7.0, h - 21.0, w - 14.0, 15.0),
                        7.5,
                        pal.accent.alpha(if pal.is_dark { 0.22 } else { 0.11 }),
                    );
                    let title = titles.first().cloned().unwrap_or_default();
                    p.text(
                        Font::ui(9.5),
                        (13.0, h - 19.0),
                        fit_text(p, &Font::ui(9.5), &title, w - 26.0),
                        if day.in_month {
                            pal.accent
                        } else {
                            pal.text_muted
                        },
                    );
                }
            }
        })
        .clicked()
}

fn events_in_month_lookup(events: &[CalendarEvent], date: &str) -> Vec<CalendarEvent> {
    events
        .iter()
        .filter(|event| event.date == date)
        .cloned()
        .collect()
}

fn legend_item(ui: &mut Ui<'_>, pal: &Palette, color: Color, label: &str) {
    let pal = *pal;
    let label = label.to_owned();
    ui.canvas(64, 20).paint(move |p| {
        let (w, h) = p.size();
        p.rounded(Rect::new(0.0, (h - 7.0) / 2.0, 7.0, 7.0), 3.5, color);
        p.text(
            Font::ui(10.5),
            (13.0, (h - 14.0) / 2.0),
            &label,
            pal.text_muted,
        );
        let _ = w;
    });
}

fn selected_label(date: &str) -> String {
    match chrono::NaiveDate::parse_from_str(date, "%Y-%m-%d") {
        Ok(date) => format!("{} 月 {} 日", date.month(), date.day()),
        Err(_) => "选择日期".into(),
    }
}

fn weekday_of(date: &str) -> &'static str {
    match chrono::NaiveDate::parse_from_str(date, "%Y-%m-%d") {
        Ok(date) => match date.weekday() {
            chrono::Weekday::Mon => "星期一",
            chrono::Weekday::Tue => "星期二",
            chrono::Weekday::Wed => "星期三",
            chrono::Weekday::Thu => "星期四",
            chrono::Weekday::Fri => "星期五",
            chrono::Weekday::Sat => "星期六",
            chrono::Weekday::Sun => "星期日",
        },
        Err(_) => "",
    }
}
