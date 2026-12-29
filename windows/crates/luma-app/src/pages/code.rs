use chrono::Local;
use cpui::{Font, IconName, Rect, Sizing, Style, Ui};
use luma_core::code_tools::{
    base64_decode, base64_encode, datetime_to_timestamp, generate_uuid, hex_decode, hex_encode,
    json_format, json_minify, md5_hex, sha256_hex, timestamp_to_datetime, url_decode, url_encode,
};
use luma_core::settings::Language;

use crate::app::LumaApp;
use crate::theme::Palette;
use crate::ui::palette;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum CodeMode {
    JsonPretty,
    JsonMinify,
    Base64Encode,
    Base64Decode,
    UrlEncode,
    UrlDecode,
    HexEncode,
    HexDecode,
    Sha256,
    Md5,
    Uuid,
    Timestamp,
}

impl CodeMode {
    pub fn label(self) -> &'static str {
        match self {
            CodeMode::JsonPretty => "JSON 美化",
            CodeMode::JsonMinify => "JSON 压缩",
            CodeMode::Base64Encode => "Base64 编码",
            CodeMode::Base64Decode => "Base64 解码",
            CodeMode::UrlEncode => "URL 编码",
            CodeMode::UrlDecode => "URL 解码",
            CodeMode::HexEncode => "Hex 编码",
            CodeMode::HexDecode => "Hex 解码",
            CodeMode::Sha256 => "SHA-256",
            CodeMode::Md5 => "MD5",
            CodeMode::Uuid => "UUID v4",
            CodeMode::Timestamp => "时间戳转换",
        }
    }

    pub fn description(self) -> &'static str {
        match self {
            CodeMode::JsonPretty => "把压缩的 JSON 排成容易阅读的层级。",
            CodeMode::JsonMinify => "去掉 JSON 中多余的空白与换行。",
            CodeMode::Base64Encode => "把 UTF-8 文本编码为 Base64。",
            CodeMode::Base64Decode => "把 Base64 还原为 UTF-8 文本。",
            CodeMode::UrlEncode => "对 URL 组件进行百分号编码。",
            CodeMode::UrlDecode => "还原 URL 中的百分号编码。",
            CodeMode::HexEncode => "把文本转换为 UTF-8 字节的十六进制。",
            CodeMode::HexDecode => "把十六进制还原为 UTF-8 文本。",
            CodeMode::Sha256 => "计算文本的 SHA-256 摘要。",
            CodeMode::Md5 => "兼容旧系统用的 MD5 摘要，不适合安全用途。",
            CodeMode::Uuid => "生成一个随机的 UUID v4。",
            CodeMode::Timestamp => "在 Unix 时间戳与本地时间之间转换。",
        }
    }

    pub fn icon(self) -> IconName {
        match self {
            CodeMode::JsonPretty | CodeMode::JsonMinify => IconName::Braces,
            CodeMode::Base64Encode | CodeMode::Base64Decode => IconName::Code,
            CodeMode::UrlEncode | CodeMode::UrlDecode => IconName::Link,
            CodeMode::HexEncode | CodeMode::HexDecode => IconName::Hash,
            CodeMode::Sha256 | CodeMode::Md5 => IconName::ShieldCheck,
            CodeMode::Uuid => IconName::Sparkle,
            CodeMode::Timestamp => IconName::Clock,
        }
    }

    pub fn placeholder(self) -> &'static str {
        match self {
            CodeMode::JsonPretty | CodeMode::JsonMinify => {
                "在这里粘贴 JSON，例如 {\"name\":\"Luma\",\"local\":true}"
            }
            CodeMode::Base64Encode | CodeMode::Base64Decode => "在这里输入文本或 Base64…",
            CodeMode::UrlEncode | CodeMode::UrlDecode => "在这里输入文本或 URL…",
            CodeMode::HexEncode | CodeMode::HexDecode => "在这里输入文本或十六进制…",
            CodeMode::Sha256 | CodeMode::Md5 => "输入要计算摘要的文本…",
            CodeMode::Uuid => "无需输入，点击执行即可生成新的 UUID v4。",
            CodeMode::Timestamp => "输入秒/毫秒时间戳，或 2026-12-28 09:30:00 这样的时间…",
        }
    }
}

pub struct CodeState {
    pub mode: CodeMode,
    pub input: String,
    pub output: String,
    pub error: Option<String>,
}

impl CodeState {
    pub fn new(demo: bool) -> Self {
        let mut state = Self {
            mode: CodeMode::JsonPretty,
            input: String::new(),
            output: String::new(),
            error: None,
        };
        if demo {
            state.input = "{\"app\":\"Luma\",\"platform\":\"Windows\",\"stack\":[\"Rust\",\"CPUI\"],\"localFirst\":true,\"sync\":{\"protocol\":2,\"mode\":\"pairwise\"}}".into();
            state.run();
        }
        state
    }

    pub fn run(&mut self) {
        let input = self.input.clone();
        let result = match self.mode {
            CodeMode::JsonPretty => json_format(&input),
            CodeMode::JsonMinify => json_minify(&input),
            CodeMode::Base64Encode => Ok(base64_encode(&input)),
            CodeMode::Base64Decode => base64_decode(&input),
            CodeMode::UrlEncode => Ok(url_encode(&input)),
            CodeMode::UrlDecode => url_decode(&input),
            CodeMode::HexEncode => Ok(hex_encode(&input)),
            CodeMode::HexDecode => hex_decode(&input),
            CodeMode::Sha256 => Ok(sha256_hex(&input)),
            CodeMode::Md5 => Ok(md5_hex(&input)),
            CodeMode::Uuid => Ok(generate_uuid()),
            CodeMode::Timestamp => timestamp_tool(&input),
        };
        match result {
            Ok(output) => {
                self.output = output;
                self.error = None;
            }
            Err(error) => {
                self.output.clear();
                self.error = Some(error.message(Language::Zh));
            }
        }
    }
}

fn timestamp_tool(input: &str) -> Result<String, luma_core::code_tools::CodeToolError> {
    let trimmed = input.trim();
    if trimmed.is_empty() {
        let now = Local::now().timestamp().to_string();
        return timestamp_to_datetime(&now);
    }
    if trimmed.chars().all(|c| c.is_ascii_digit()) {
        timestamp_to_datetime(trimmed)
    } else {
        datetime_to_timestamp(trimmed).map(|secs| secs.to_string())
    }
}

pub fn draw(app: &mut LumaApp, ui: &mut Ui<'_>) {
    let pal = palette(ui);
    ui.column().w_fill().gap(14).children(|ui| {
        ui.row().w_fill().gap(16).items_start().children(|ui| {
            // 工具列表
            ui.container(
                Style::column()
                    .w(214)
                    .p(8)
                    .gap(1)
                    .bg(pal.surface)
                    .rounded(20.0)
                    .border(1.0, pal.border)
                    .shadow(16.0, 4.0, pal.shadow),
            )
            .children(|ui| {
                tool_group(
                    ui,
                    &pal,
                    "格式化",
                    &[CodeMode::JsonPretty, CodeMode::JsonMinify],
                    app,
                );
                tool_group(
                    ui,
                    &pal,
                    "编解码",
                    &[
                        CodeMode::Base64Encode,
                        CodeMode::Base64Decode,
                        CodeMode::UrlEncode,
                        CodeMode::UrlDecode,
                        CodeMode::HexEncode,
                        CodeMode::HexDecode,
                    ],
                    app,
                );
                tool_group(ui, &pal, "摘要", &[CodeMode::Sha256, CodeMode::Md5], app);
                tool_group(
                    ui,
                    &pal,
                    "生成与转换",
                    &[CodeMode::Uuid, CodeMode::Timestamp],
                    app,
                );
            });

            // 右侧工作区
            ui.column().w(Sizing::Grow(1.0)).gap(12).children(|ui| {
                ui.row().w_fill().items_center().gap(8).children(|ui| {
                    ui.column().gap(2).children(|ui| {
                        ui.text(app.code.mode.label())
                            .text_size(16.0)
                            .font_weight(cpui::FontWeight::BOLD)
                            .text_color(pal.text);
                        ui.text(app.code.mode.description())
                            .text_size(11.5)
                            .text_color(pal.text_muted);
                    });
                    ui.spacer();
                    if ui.button("执行").primary().icon(IconName::Play).clicked() {
                        app.code.run();
                    }
                    if ui
                        .button("清空")
                        .outline()
                        .icon(IconName::Eraser)
                        .disabled(app.code.input.is_empty() && app.code.output.is_empty())
                        .clicked()
                    {
                        app.code.input.clear();
                        app.code.output.clear();
                        app.code.error = None;
                    }
                });

                let input_title = "输入";
                let output_title = "输出";
                ui.row().w_fill().gap(12).items_start().children(|ui| {
                    editor_card(ui, &pal, IconName::Edit, input_title, |ui| {
                        ui.textarea(&mut app.code.input)
                            .placeholder(app.code.mode.placeholder())
                            .mono()
                            .h(340.0);
                    });
                    editor_card(ui, &pal, IconName::FileText, output_title, |ui| {
                        ui.textarea(&mut app.code.output)
                            .placeholder("结果会出现在这里")
                            .mono()
                            .read_only()
                            .h(340.0);
                    });
                });

                if let Some(error) = &app.code.error {
                    ui.container(
                        Style::row()
                            .w_fill()
                            .p(12)
                            .gap(8)
                            .rounded(12.0)
                            .bg(pal.danger.alpha(0.1))
                            .border(1.0, pal.danger.alpha(0.3)),
                    )
                    .children(|ui| {
                        ui.icon(IconName::Warning).size(16.0).text_color(pal.danger);
                        ui.text(error).text_size(12.0).text_color(pal.danger);
                    });
                }

                ui.row().w_fill().gap(8).items_center().children(|ui| {
                    let disabled = app.code.output.trim().is_empty();
                    if ui
                        .button("复制结果")
                        .outline()
                        .icon(IconName::Copy)
                        .disabled(disabled)
                        .clicked()
                    {
                        let output = app.code.output.clone();
                        app.copy_text(&output, "结果已复制", ui);
                    }
                    if ui
                        .button("交换到输入")
                        .ghost()
                        .icon(IconName::ArrowLeftRight)
                        .disabled(disabled)
                        .clicked()
                    {
                        std::mem::swap(&mut app.code.input, &mut app.code.output);
                        app.code.error = None;
                    }
                    ui.spacer();
                    ui.text("数据只在本机处理，不会上传。")
                        .text_size(11.0)
                        .text_color(pal.text_muted);
                });
            });
        });
    });
}

fn tool_group(ui: &mut Ui<'_>, pal: &Palette, title: &str, modes: &[CodeMode], app: &mut LumaApp) {
    ui.canvas(Sizing::FILL, 24).paint(|p| {
        p.text(Font::ui(10.0).bold(), (10.0, 7.0), title, pal.text_muted);
    });
    for mode in modes {
        if tool_item(ui, pal, *mode, app.code.mode == *mode) {
            app.code.mode = *mode;
            app.code.error = None;
            if matches!(mode, CodeMode::Uuid | CodeMode::Timestamp) {
                app.code.output.clear();
            }
        }
    }
}

fn tool_item(ui: &mut Ui<'_>, pal: &Palette, mode: CodeMode, selected: bool) -> bool {
    let pal = *pal;
    let label = mode.label();
    ui.canvas(Sizing::FILL, 34)
        .rounded(10.0)
        .track_pointer()
        .aria_label(label)
        .paint(move |p| {
            let (w, h) = p.size();
            let hovered = p.response().hovered();
            if selected {
                p.rounded(Rect::new(0.0, 0.0, w, h), 10.0, pal.nav_selected);
            } else if hovered {
                p.rounded(Rect::new(0.0, 0.0, w, h), 10.0, pal.nav_hover);
            }
            let fg = if selected {
                pal.nav_selected_text
            } else {
                pal.text_secondary
            };
            p.icon(
                mode.icon(),
                Rect::new(10.0, (h - 15.0) / 2.0, 15.0, 15.0),
                fg,
            );
            let font = if selected {
                Font::ui(12.0).bold()
            } else {
                Font::ui(12.0)
            };
            p.text(font, (33.0, (h - 16.0) / 2.0), label, fg);
        })
        .clicked()
}

fn editor_card(
    ui: &mut Ui<'_>,
    pal: &Palette,
    icon: IconName,
    title: &str,
    body: impl FnOnce(&mut Ui<'_>),
) {
    let pal = *pal;
    ui.container(
        Style::column()
            .w(Sizing::Grow(1.0))
            .p(12)
            .gap(8)
            .bg(pal.surface)
            .rounded(18.0)
            .border(1.0, pal.border)
            .shadow(14.0, 3.0, pal.shadow),
    )
    .children(|ui| {
        ui.row().w_fill().items_center().gap(6).children(|ui| {
            ui.icon(icon).size(15.0).text_color(pal.text_muted);
            ui.text(title)
                .text_size(12.0)
                .font_weight(cpui::FontWeight::SEMIBOLD)
                .text_color(pal.text_secondary);
        });
        body(ui);
    });
}
