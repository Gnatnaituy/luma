use cpui::{
    Color, ColorStop, Font, GradientShape, IconName, Painter, Rect, Response, Sizing, Style, Ui,
};

use crate::theme::{Accent, Palette};

pub fn palette(ui: &Ui<'_>) -> Palette {
    Palette::from_theme(&ui.theme())
}

/// 将文字裁到给定宽度内，末尾用省略号。
pub fn fit_text(p: &Painter<'_>, font: &Font, text: &str, max_width: f32) -> String {
    if max_width <= 0.0 {
        return String::new();
    }
    if p.measure(font.clone(), text) <= max_width {
        return text.to_owned();
    }
    let chars: Vec<char> = text.chars().collect();
    let mut low = 0usize;
    let mut high = chars.len();
    while low < high {
        let mid = (low + high + 1) / 2;
        let candidate: String = chars[..mid].iter().collect::<String>() + "…";
        if p.measure(font.clone(), &candidate) <= max_width {
            low = mid;
        } else {
            high = mid - 1;
        }
    }
    chars[..low].iter().collect::<String>() + "…"
}

pub fn rounded_rect(x: f32, y: f32, w: f32, h: f32) -> Rect {
    Rect::new(x, y, w.max(0.0), h.max(0.0))
}

pub fn paint_soft_shadow(p: &mut Painter<'_>, rect: Rect, radius: f32, color: Color) {
    p.rounded(
        Rect::new(rect.x, rect.y + 5.0, rect.w, rect.h),
        radius,
        color.alpha(color.a * 0.35),
    );
    p.rounded(
        Rect::new(rect.x - 1.0, rect.y + 2.5, rect.w + 2.0, rect.h),
        radius,
        color.alpha(color.a * 0.55),
    );
}

pub fn brand(ui: &mut Ui<'_>) {
    let pal = palette(ui);
    ui.canvas(Sizing::FILL, 58).aria_label("Luma").paint(|p| {
        let (w, _) = p.size();
        let (a, b) = pal.for_accent(Accent::Indigo);
        let logo = rounded_rect(16.0, 8.0, 42.0, 42.0);
        p.fill_gradient(
            logo,
            14.0,
            GradientShape::Linear(135.0),
            &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
        );
        p.icon(
            IconName::Sparkle,
            rounded_rect(27.0, 19.0, 20.0, 20.0),
            Color::hex(0xffffff),
        );
        p.text(Font::ui(23.0).bold(), (68.0, 11.0), "Luma", pal.text);
        let badge = rounded_rect(128.0, 17.0, 38.0, 19.0);
        p.rounded(badge, 9.5, pal.accent_soft);
        p.text(Font::ui(10.0).bold(), (136.0, 19.5), "WIN", pal.accent);
        p.text(
            Font::ui(11.0),
            (69.0, 37.0),
            fit_text(p, &Font::ui(11.0), "轻盈、顺手、只属于你", w - 80.0),
            pal.text_muted,
        );
    });
}

pub fn nav_caption(ui: &mut Ui<'_>, text: &str) {
    let pal = palette(ui);
    let label = text.to_owned();
    ui.canvas(Sizing::FILL, 28).paint(move |p| {
        p.text(Font::ui(10.5).bold(), (18.0, 10.0), &label, pal.text_muted);
    });
}

pub fn nav_item(
    ui: &mut Ui<'_>,
    icon: IconName,
    label: &str,
    selected: bool,
    badge: Option<&str>,
) -> bool {
    let pal = palette(ui);
    let label = label.to_owned();
    let badge = badge.map(str::to_owned);
    ui.canvas(Sizing::FILL, 40)
        .rounded(12.0)
        .track_pointer()
        .aria_label(label.clone())
        .paint(move |p| {
            let (w, h) = p.size();
            let hovered = p.response().hovered();
            if selected {
                p.rounded(Rect::new(0.0, 0.0, w, h), 12.0, pal.nav_selected);
                p.rounded(Rect::new(0.0, (h - 18.0) / 2.0, 3.0, 18.0), 1.5, pal.accent);
            } else if hovered {
                p.rounded(Rect::new(0.0, 0.0, w, h), 12.0, pal.nav_hover);
            }
            let fg = if selected {
                pal.nav_selected_text
            } else {
                pal.text_secondary
            };
            p.icon(icon, Rect::new(17.0, (h - 18.0) / 2.0, 18.0, 18.0), fg);
            let font = if selected {
                Font::ui(13.5).bold()
            } else {
                Font::ui(13.5)
            };
            let max_w = w - 44.0 - if badge.is_some() { 42.0 } else { 8.0 };
            p.text(
                font.clone(),
                (44.0, (h - 19.0) / 2.0),
                fit_text(p, &font, &label, max_w),
                fg,
            );
            if let Some(badge) = badge {
                let bw = p.measure(Font::ui(10.5).bold(), &badge) + 14.0;
                let bx = w - bw - 12.0;
                p.rounded(Rect::new(bx, (h - 19.0) / 2.0, bw, 19.0), 9.5, pal.pill);
                p.text(
                    Font::ui(10.5).bold(),
                    (bx + 7.0, (h - 14.0) / 2.0),
                    &badge,
                    pal.text_secondary,
                );
            }
        })
        .clicked()
}

pub fn icon_button(ui: &mut Ui<'_>, icon: IconName, tooltip: &str, active: bool) -> bool {
    let pal = palette(ui);
    let response = ui
        .canvas(38, 38)
        .rounded(11.0)
        .track_pointer()
        .aria_label(tooltip)
        .paint(move |p| {
            let (w, h) = p.size();
            if active || p.response().hovered() {
                p.rounded(
                    Rect::new(0.0, 0.0, w, h),
                    11.0,
                    if active {
                        pal.accent_soft
                    } else {
                        pal.nav_hover
                    },
                );
            }
            p.icon(
                icon,
                Rect::new((w - 18.0) / 2.0, (h - 18.0) / 2.0, 18.0, 18.0),
                if active {
                    pal.accent
                } else {
                    pal.text_secondary
                },
            );
        });
    ui.tooltip(&response, tooltip);
    response.clicked()
}

pub fn search_bar(ui: &mut Ui<'_>, query: &mut String, placeholder: &str) -> Response {
    let pal = palette(ui);
    let mut response = None;
    ui.container(
        Style::row()
            .w_fill()
            .h(46)
            .items_center()
            .gap(6)
            .pl(8)
            .pr(8)
            .bg(pal.surface)
            .rounded(14.0)
            .border(1.0, pal.border)
            .shadow(14.0, 3.0, pal.shadow),
    )
    .children(|ui| {
        response = Some(
            ui.text_input(query)
                .placeholder(placeholder)
                .icon(IconName::Search)
                .unframed()
                .large()
                .clearable()
                .response(),
        );
    });
    response.expect("search field is always placed")
}

pub fn icon_tile(
    ui: &mut Ui<'_>,
    icon: IconName,
    accent: Accent,
    size: f32,
    radius: f32,
) -> Response {
    let pal = palette(ui);
    let glyph = (size * 0.48).round();
    ui.canvas(size, size).paint(move |p| {
        let (w, h) = p.size();
        let (a, b) = pal.for_accent(accent);
        p.fill_gradient(
            Rect::new(0.0, 0.0, w, h),
            radius,
            GradientShape::Linear(135.0),
            &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
        );
        p.icon(
            icon,
            Rect::new((w - glyph) / 2.0, (h - glyph) / 2.0, glyph, glyph),
            Color::hex(0xffffff),
        );
    })
}

/// 首页主视觉卡片。整卡可点击，返回是否被点击。
pub fn hero_card(ui: &mut Ui<'_>, eyebrow: &str, title: &str, subtitle: &str) -> bool {
    let pal = palette(ui);
    let eyebrow = eyebrow.to_owned();
    let title = title.to_owned();
    let subtitle = subtitle.to_owned();
    ui.canvas(Sizing::FILL, 196)
        .rounded(24.0)
        .track_pointer()
        .aria_label(title.clone())
        .paint(move |p| {
            let (w, h) = p.size();
            let rect = Rect::new(0.0, 0.0, w, h);
            // 柔和的层叠阴影
            p.rounded(
                Rect::new(2.0, 7.0, w - 4.0, h),
                24.0,
                pal.shadow.alpha(pal.shadow.a * 0.65),
            );
            p.rounded(
                Rect::new(4.0, 9.0, w - 8.0, h),
                24.0,
                pal.shadow.alpha(pal.shadow.a * 1.1),
            );
            p.fill_gradient(
                rect,
                24.0,
                GradientShape::Linear(18.0),
                &[
                    ColorStop::new(pal.hero_from, 0.0),
                    ColorStop::new(pal.hero_mid, 0.55),
                    ColorStop::new(pal.hero_to, 1.0),
                ],
            );
            // 装饰性光斑和同心圆
            let white = Color::hex(0xffffff);
            p.rounded(
                Rect::new(w - 185.0, -78.0, 250.0, 250.0),
                125.0,
                white.alpha(0.075),
            );
            p.rounded(
                Rect::new(w - 116.0, -24.0, 172.0, 172.0),
                86.0,
                white.alpha(0.06),
            );
            p.rounded(
                Rect::new(w - 60.0, 28.0, 58.0, 58.0),
                19.0,
                white.alpha(0.13),
            );
            p.icon(
                IconName::Sparkle,
                Rect::new(w - 50.0, 38.0, 38.0, 38.0),
                white.alpha(0.92),
            );
            p.rounded(
                Rect::new(w - 172.0, 132.0, 12.0, 12.0),
                6.0,
                white.alpha(0.4),
            );
            p.rounded(Rect::new(w - 205.0, 48.0, 7.0, 7.0), 3.5, white.alpha(0.34));
            // 文案
            let pill_w = p.measure(Font::ui(10.5).bold(), &eyebrow) + 22.0;
            p.rounded(Rect::new(26.0, 24.0, pill_w, 22.0), 11.0, white.alpha(0.16));
            p.text(
                Font::ui(10.5).bold(),
                (37.0, 29.0),
                &eyebrow,
                white.alpha(0.96),
            );
            let title_font = Font::ui(27.0).bold();
            p.text(
                title_font.clone(),
                (26.0, 60.0),
                fit_text(p, &title_font, &title, w - 230.0),
                white,
            );
            let sub_font = Font::ui(13.0);
            p.text(
                sub_font.clone(),
                (27.0, 104.0),
                fit_text(p, &sub_font, &subtitle, w - 230.0),
                white.alpha(0.8),
            );
            // 底部快捷键提示
            let hint = "按下 Ctrl + K 快速搜索";
            let hw = p.measure(Font::ui(12.0), hint) + 26.0;
            p.rounded(
                Rect::new(26.0, h - 48.0, hw, 28.0),
                14.0,
                white.alpha(if p.response().hovered() { 0.24 } else { 0.16 }),
            );
            p.text(Font::ui(12.0), (39.0, h - 42.0), hint, white.alpha(0.96));
            p.icon(
                IconName::ArrowRight,
                Rect::new(32.0 + hw, h - 44.0, 16.0, 16.0),
                white.alpha(0.82),
            );
        })
        .clicked()
}

/// 首页右侧的日期 / 下一件事卡片。
#[allow(clippy::too_many_arguments)]
pub fn today_card(
    ui: &mut Ui<'_>,
    day: &str,
    month_weekday: &str,
    next_label: &str,
    next_title: &str,
    next_detail: &str,
) -> bool {
    let pal = palette(ui);
    let day = day.to_owned();
    let month_weekday = month_weekday.to_owned();
    let next_label = next_label.to_owned();
    let next_title = next_title.to_owned();
    let next_detail = next_detail.to_owned();
    ui.canvas(Sizing::FILL, 196)
        .rounded(22.0)
        .track_pointer()
        .aria_label(format!("{next_label}：{next_title}"))
        .paint(move |p| {
            let (w, h) = p.size();
            let rect = Rect::new(0.0, 0.0, w, h);
            paint_soft_shadow(p, rect, 22.0, pal.shadow);
            p.rounded(
                rect,
                22.0,
                if p.response().hovered() {
                    pal.accent.alpha(0.45)
                } else {
                    pal.border
                },
            );
            p.rounded(Rect::new(1.0, 1.0, w - 2.0, h - 2.0), 21.0, pal.surface);
            // 日期
            p.text(Font::ui(50.0).bold(), (20.0, 14.0), &day, pal.text);
            p.text(
                Font::ui(12.5),
                (20.0, 83.0),
                fit_text(p, &Font::ui(12.5), &month_weekday, w - 40.0),
                pal.text_secondary,
            );
            // 小标签
            let chip = "接下来";
            let cw = p.measure(Font::ui(10.5).bold(), chip) + 18.0;
            p.rounded(
                Rect::new(w - cw - 18.0, 22.0, cw, 22.0),
                11.0,
                pal.accent_soft,
            );
            p.text(
                Font::ui(10.5).bold(),
                (w - cw - 9.0, 27.0),
                chip,
                pal.accent,
            );
            // 分隔
            p.line((20.0, 112.0), (w - 20.0, 112.0), 1.0, pal.border_soft);
            p.rounded(Rect::new(20.0, 128.0, 4.0, 30.0), 2.0, pal.accent);
            p.text(
                Font::ui(13.0).bold(),
                (34.0, 126.0),
                fit_text(p, &Font::ui(13.0).bold(), &next_title, w - 54.0),
                pal.text,
            );
            p.text(
                Font::ui(11.5),
                (34.0, 147.0),
                fit_text(p, &Font::ui(11.5), &next_detail, w - 54.0),
                pal.text_muted,
            );
            if p.response().hovered() {
                p.icon(
                    IconName::ArrowUpRight,
                    Rect::new(w - 34.0, h - 34.0, 16.0, 16.0),
                    pal.accent,
                );
            }
        })
        .clicked()
}

/// 紧凑的插件入口卡片。
pub fn plugin_card(
    ui: &mut Ui<'_>,
    icon: IconName,
    accent: Accent,
    title: &str,
    subtitle: &str,
    badge: Option<&str>,
) -> bool {
    let pal = palette(ui);
    let title = title.to_owned();
    let subtitle = subtitle.to_owned();
    let badge = badge.map(str::to_owned);
    ui.canvas(Sizing::Grow(1.0), 112)
        .rounded(18.0)
        .track_pointer()
        .aria_label(title.clone())
        .paint(move |p| {
            let (w, h) = p.size();
            let rect = Rect::new(0.0, 0.0, w, h);
            let hovered = p.response().hovered();
            paint_soft_shadow(
                p,
                rect,
                18.0,
                if hovered {
                    pal.shadow.alpha(pal.shadow.a * 1.2)
                } else {
                    pal.shadow
                },
            );
            p.rounded(rect, 18.0, pal.surface);
            // 细边框：悬停时带一点图标色
            let (a, _) = pal.for_accent(accent);
            p.rounded(
                Rect::new(0.5, 0.5, w - 1.0, h - 1.0),
                17.5,
                if hovered { a.alpha(0.55) } else { pal.border },
            );
            p.rounded(Rect::new(1.5, 1.5, w - 3.0, h - 3.0), 16.5, pal.surface);
            // 图标块
            let size = 36.0;
            let (_, b) = pal.for_accent(accent);
            p.fill_gradient(
                rounded_rect(16.0, 16.0, size, size),
                11.0,
                GradientShape::Linear(135.0),
                &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
            );
            p.icon(
                icon,
                rounded_rect(25.0, 25.0, 18.0, 18.0),
                Color::hex(0xffffff),
            );
            // 右上角箭头
            if hovered {
                p.rounded(Rect::new(w - 36.0, 16.0, 22.0, 22.0), 11.0, pal.pill);
                p.icon(
                    IconName::ArrowUpRight,
                    Rect::new(w - 32.0, 20.0, 14.0, 14.0),
                    pal.accent,
                );
            }
            if let Some(badge) = badge {
                let bw = p.measure(Font::ui(10.0).bold(), &badge) + 14.0;
                p.rounded(
                    Rect::new(w - bw - 16.0, 18.0, bw, 19.0),
                    9.5,
                    pal.accent_soft,
                );
                p.text(
                    Font::ui(10.0).bold(),
                    (w - bw - 9.0, 22.0),
                    &badge,
                    pal.accent,
                );
            }
            // 标题与描述
            let tf = Font::ui(14.0).bold();
            p.text(
                tf.clone(),
                (16.0, 64.0),
                fit_text(p, &tf, &title, w - 32.0),
                pal.text,
            );
            let sf = Font::ui(11.5);
            p.text(
                sf.clone(),
                (16.0, 85.0),
                fit_text(p, &sf, &subtitle, w - 32.0),
                pal.text_muted,
            );
        })
        .clicked()
}

/// 标题行：左侧标题/副标题，右侧可选操作文案。
pub fn section_header(ui: &mut Ui<'_>, title: &str, subtitle: &str, action: Option<&str>) -> bool {
    let pal = palette(ui);
    let title = title.to_owned();
    let subtitle = subtitle.to_owned();
    let action = action.map(str::to_owned);
    let has_action = action.is_some();
    ui.canvas(Sizing::FILL, 38)
        .track_pointer()
        .aria_label(title.clone())
        .paint(move |p| {
            let (w, h) = p.size();
            p.text(Font::ui(17.0).bold(), (0.0, 1.0), &title, pal.text);
            p.text(
                Font::ui(11.5),
                (0.0, 24.0),
                fit_text(p, &Font::ui(11.5), &subtitle, w - 90.0),
                pal.text_muted,
            );
            if let Some(action) = action {
                let f = Font::ui(11.5);
                let tw = p.measure(f.clone(), &action);
                let x = w - tw - 18.0;
                let y = (h - 20.0) / 2.0;
                if p.response().hovered() {
                    p.rounded(
                        Rect::new(x - 10.0, y - 7.0, tw + 28.0, 30.0),
                        15.0,
                        pal.pill,
                    );
                }
                p.text(f, (x, y), &action, pal.accent);
                p.icon(
                    IconName::ChevronRight,
                    Rect::new(x + tw + 3.0, y + 1.0, 14.0, 14.0),
                    pal.accent,
                );
            }
        })
        .clicked()
        && has_action
}

/// 带图标的小按钮，用于卡片右上角等位置。
pub fn small_icon_button(ui: &mut Ui<'_>, icon: IconName, tooltip: &str, active: bool) -> bool {
    let pal = palette(ui);
    let response = ui
        .canvas(32, 32)
        .rounded(10.0)
        .track_pointer()
        .aria_label(tooltip)
        .paint(move |p| {
            let (w, h) = p.size();
            let hovered = p.response().hovered();
            if hovered || active {
                p.rounded(
                    Rect::new(0.0, 0.0, w, h),
                    10.0,
                    if active {
                        pal.accent_soft
                    } else {
                        pal.nav_hover
                    },
                );
            }
            p.icon(
                icon,
                Rect::new((w - 16.0) / 2.0, (h - 16.0) / 2.0, 16.0, 16.0),
                if active {
                    pal.accent
                } else {
                    pal.text_secondary
                },
            );
        });
    ui.tooltip(&response, tooltip);
    response.clicked()
}

/// 统一的空状态卡片。
pub fn empty_state(ui: &mut Ui<'_>, icon: IconName, accent: Accent, title: &str, detail: &str) {
    let pal = palette(ui);
    ui.container(
        Style::column()
            .w_fill()
            .p(30)
            .gap(10)
            .items_center()
            .center()
            .bg(pal.surface)
            .rounded(20.0)
            .border(1.0, pal.border),
    )
    .children(|ui| {
        icon_tile(ui, icon, accent, 46.0, 14.0);
        ui.text(title)
            .text_size(15.0)
            .font_weight(cpui::FontWeight::BOLD)
            .text_color(pal.text);
        ui.text(detail).text_size(12.5).text_color(pal.text_muted);
    });
}
