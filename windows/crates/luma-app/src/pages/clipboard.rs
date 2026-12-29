use cpui::{Color, ColorStop, Font, GradientShape, IconName, Rect, Sizing, Style, Ui};
use luma_core::clipboard::{ClipboardEntry, ClipboardKind};
use luma_platform_windows::open_path;

use crate::app::LumaApp;
use crate::pages::{clipboard_icon, clipboard_title, relative_time};
use crate::theme::Palette;
use crate::ui::{empty_state, fit_text, palette, rounded_rect, small_icon_button};

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum ClipboardFilter {
    All,
    Text,
    Link,
    Image,
    File,
    Favorites,
}

pub struct ClipboardState {
    pub filter: ClipboardFilter,
    pub search: String,
}

impl Default for ClipboardState {
    fn default() -> Self {
        Self {
            filter: ClipboardFilter::All,
            search: String::new(),
        }
    }
}

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    let query = app.clipboard.search.trim().to_lowercase();
    let mut entries: Vec<ClipboardEntry> = app
        .data
        .clipboard
        .iter()
        .filter(|entry| match app.clipboard.filter {
            ClipboardFilter::All => true,
            ClipboardFilter::Text => entry.kind == ClipboardKind::Text,
            ClipboardFilter::Link => entry.kind == ClipboardKind::Link,
            ClipboardFilter::Image => entry.kind == ClipboardKind::Image,
            ClipboardFilter::File => entry.kind == ClipboardKind::File,
            ClipboardFilter::Favorites => entry.is_favorite,
        })
        .filter(|entry| query.is_empty() || entry.matches_query(&query))
        .cloned()
        .collect();
    entries.sort_by_key(|entry| std::cmp::Reverse(entry.copied_at_ms));
    let total = app.data.clipboard.len();
    let favorites = app.data.clipboard.iter().filter(|e| e.is_favorite).count();
    let filtering = app.clipboard.filter != ClipboardFilter::All || !query.is_empty();

    ui.column().w_fill().gap(14).children(|ui| {
        // 工具栏
        ui.row().w_fill().items_center().gap(10).children(|ui| {
            ui.segmented(&mut app.clipboard.filter)
                .aria_label("剪贴板筛选")
                .children(|group| {
                    group
                        .item(ClipboardFilter::All, "全部")
                        .icon(IconName::List);
                    group
                        .item(ClipboardFilter::Text, "文本")
                        .icon(IconName::Text);
                    group
                        .item(ClipboardFilter::Link, "链接")
                        .icon(IconName::Link);
                    group
                        .item(ClipboardFilter::Image, "图片")
                        .icon(IconName::Image);
                    group
                        .item(ClipboardFilter::File, "文件")
                        .icon(IconName::File);
                    group
                        .item(ClipboardFilter::Favorites, "收藏")
                        .icon(IconName::Star);
                });
            ui.spacer();
            ui.column().w(236).children(|ui| {
                ui.text_input(&mut app.clipboard.search)
                    .placeholder("在剪贴板中搜索")
                    .icon(IconName::Search)
                    .clearable()
                    .small();
            });
        });

        // 概览小条
        ui.row().w_fill().items_center().gap(10).children(|ui| {
            metric_chip(
                ui,
                &pal,
                IconName::Clipboard,
                &format!("{total} 条记录"),
                pal.accent,
            );
            metric_chip(
                ui,
                &pal,
                IconName::Star,
                &format!("{favorites} 条收藏"),
                pal.amber,
            );
            metric_chip(
                ui,
                &pal,
                IconName::ShieldCheck,
                "本机保存 · 最多 200 条",
                pal.emerald,
            );
        });

        if entries.is_empty() {
            let (title, detail) = if filtering {
                ("没有匹配的内容", "换一个关键词，或切换到「全部」看看。")
            } else {
                (
                    "剪贴板还是空的",
                    "复制一段文字、链接或图片，Luma 会帮你记住它。",
                )
            };
            empty_state(
                ui,
                IconName::Clipboard,
                crate::theme::Accent::Sky,
                title,
                detail,
            );
        } else {
            ui.column().w_fill().gap(8).children(|ui| {
                for entry in &entries {
                    clipboard_row(app, ui, &pal, entry);
                }
            });
        }
    });
}

fn metric_chip(ui: &mut Ui<'_>, pal: &Palette, icon: IconName, text: &str, color: Color) {
    ui.container(
        Style::row()
            .h(28)
            .px(10)
            .gap(6)
            .items_center()
            .rounded(14.0)
            .bg(pal.pill),
    )
    .children(|ui| {
        ui.icon(icon).size(14.0).text_color(color);
        ui.text(text).text_size(11.0).text_color(pal.text_secondary);
    });
}

fn clipboard_row(app: &mut LumaApp, ui: &mut Ui<'_>, pal: &Palette, entry: &ClipboardEntry) {
    let pal = *pal;
    let entry = entry.clone();
    let (icon, accent) = clipboard_icon(entry.kind);
    let title = clipboard_title(&entry);
    let preview_text = match entry.kind {
        ClipboardKind::Link => "链接 · 点击复制".into(),
        ClipboardKind::Image => entry
            .image_path
            .clone()
            .unwrap_or_else(|| "图片".into())
            .replace('\\', "/")
            .split('/')
            .last()
            .unwrap_or("图片")
            .to_owned(),
        ClipboardKind::File => entry.file_paths.join("  ·  "),
        _ => entry.text.replace('\n', " "),
    };
    let time = relative_time(entry.copied_at_ms);
    let is_favorite = entry.is_favorite;
    let mut copy_requested = false;
    let mut star_requested = false;
    let mut delete_requested = false;
    let mut open_requested = false;

    ui.container(
        Style::row()
            .w_fill()
            .items_center()
            .gap(4)
            .p(7.0)
            .bg(pal.surface)
            .rounded(18.0)
            .border(1.0, pal.border),
    )
    .children(|ui| {
        let kind_for_icon = entry.clone();
        let title_for_paint = title.clone();
        let preview_for_paint = preview_text.clone();
        let time_for_paint = time.clone();
        let row = ui
            .canvas(Sizing::FILL, 56)
            .rounded(13.0)
            .track_pointer()
            .aria_label(format!("{title_for_paint}：{preview_for_paint}"))
            .paint(move |p| {
                let (w, h) = p.size();
                let hovered = p.response().hovered();
                if hovered {
                    p.rounded(Rect::new(0.0, 0.0, w, h), 13.0, pal.surface_alt);
                }
                let (a, b) = pal.for_accent(accent);
                p.fill_gradient(
                    rounded_rect(8.0, 10.0, 36.0, 36.0),
                    11.0,
                    GradientShape::Linear(135.0),
                    &[ColorStop::new(a, 0.0), ColorStop::new(b, 1.0)],
                );
                p.icon(
                    icon,
                    rounded_rect(17.0, 19.0, 18.0, 18.0),
                    Color::hex(0xffffff),
                );
                let title_font = Font::ui(13.5).bold();
                let preview_font = Font::ui(11.5);
                let time_w = p.measure(Font::ui(10.5), &time_for_paint);
                p.text(
                    title_font.clone(),
                    (56.0, 8.0),
                    fit_text(p, &title_font, &title_for_paint, w - 56.0 - time_w - 30.0),
                    pal.text,
                );
                p.text(
                    preview_font.clone(),
                    (56.0, 29.0),
                    fit_text(p, &preview_font, &preview_for_paint, w - 72.0),
                    pal.text_muted,
                );
                p.text(
                    Font::ui(10.5),
                    (w - time_w - 12.0, 13.0),
                    &time_for_paint,
                    pal.text_muted,
                );
                if kind_for_icon.is_favorite {
                    // 收藏标识由右侧星标按钮承担；这里保留布局宽度。
                }
            });
        if row.clicked() {
            copy_requested = true;
        }
        if small_icon_button(ui, IconName::Star, "收藏", is_favorite) {
            star_requested = true;
        }
        let copy_icon = if matches!(entry.kind, ClipboardKind::Image | ClipboardKind::File) {
            IconName::ExternalLink
        } else {
            IconName::Copy
        };
        if small_icon_button(
            ui,
            copy_icon,
            if matches!(entry.kind, ClipboardKind::Image | ClipboardKind::File) {
                "打开"
            } else {
                "复制"
            },
            false,
        ) {
            open_requested = true;
        }
        if small_icon_button(ui, IconName::Trash, "删除", false) {
            delete_requested = true;
        }
    });

    if star_requested {
        if let Some(target) = app
            .data
            .clipboard
            .iter_mut()
            .find(|item| item.id == entry.id)
        {
            target.is_favorite = !target.is_favorite;
        }
        app.persist();
        ui.toast(if is_favorite {
            "已取消收藏"
        } else {
            "已收藏"
        });
    }
    if delete_requested {
        app.data.clipboard.retain(|item| item.id != entry.id);
        app.persist();
        ui.toast("已删除该条记录");
    }
    if copy_requested {
        match entry.kind {
            ClipboardKind::Image | ClipboardKind::File => {
                open_requested = true;
            }
            _ => {
                let text = entry.text.clone();
                app.copy_text(&text, "已复制到剪贴板", ui);
            }
        }
    }
    if open_requested {
        let path = match entry.kind {
            ClipboardKind::Image => entry.image_path.clone(),
            ClipboardKind::File => entry.file_paths.first().cloned(),
            _ => None,
        };
        if let Some(path) = path {
            if let Err(error) = open_path(&path) {
                ui.toast(format!("无法打开：{error}")).danger();
            }
        } else if !entry.text.is_empty() {
            app.copy_text(&entry.text, "已复制到剪贴板", ui);
        }
    }
}
