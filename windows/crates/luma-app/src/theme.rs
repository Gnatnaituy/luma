//! Luma 的视觉语言：柔和的中性色、靛蓝强调色、圆润的卡片与高饱和图标。

use cpui::{BaseColor, Color, Theme};

/// 应用给 CPUI 内置控件的主题。自绘部分使用 [`Palette`]，两者保持一致。
pub fn luma_themes() -> (Theme, Theme) {
    let light = tune(Theme::light(), false);
    let dark = tune(Theme::dark(), true);
    (light, dark)
}

fn tune(theme: Theme, dark: bool) -> Theme {
    let accent = if dark {
        Color::hex(0x8189ff)
    } else {
        Color::hex(0x4f5bd5)
    };
    let mut t = theme
        .with_base_color(if dark {
            BaseColor::Slate
        } else {
            BaseColor::Slate
        })
        .with_accent(accent)
        .with_font_size(14.0)
        .with_radius(10.0);
    t.radius_sm = 7.0;
    t.radius = 11.0;
    t.radius_lg = 20.0;
    t.control_height_sm = 30.0;
    t.control_height = 40.0;
    t.control_height_lg = 46.0;
    t.row_height = 38.0;
    t.spacing = 8.0;
    t.font_size_sm = 12.0;
    t.font_size_heading = 19.0;
    t.font_size_title = 29.0;
    if dark {
        t.background = Color::hex(0x0d1120);
        t.foreground = Color::hex(0xf2f4ff);
        t.surface = Color::hex(0x151b2e);
        t.muted = Color::hex(0x1c2339);
        t.muted_foreground = Color::hex(0x8e97b5);
        t.border = Color::hex(0x262f4a);
        t.border_strong = Color::hex(0x3b4768);
        t.accent = accent;
        t.accent_hover = Color::hex(0x959cff);
        t.accent_active = Color::hex(0x6e77f2);
        t.accent_foreground = Color::hex(0x0c1020);
        t.secondary = Color::hex(0x202840);
        t.secondary_foreground = Color::hex(0xe9edff);
        t.success = Color::hex(0x34d399);
        t.success_foreground = Color::hex(0x052e22);
        t.warning = Color::hex(0xfbbf24);
        t.warning_foreground = Color::hex(0x3b2500);
        t.danger = Color::hex(0xfb7185);
        t.danger_hover = Color::hex(0xfda4af);
        t.danger_active = Color::hex(0xf43f5e);
        t.danger_foreground = Color::hex(0x2b0710);
        t.ring = Color::hex(0x8189ff).alpha(0.32);
        t.shadow = Color::hex(0x000000).alpha(0.34);
        t.tooltip = Color::hex(0x27304a);
        t.tooltip_foreground = Color::hex(0xf2f4ff);
        t.selection = Color::hex(0x8189ff).alpha(0.28);
    } else {
        t.background = Color::hex(0xf3f5fb);
        t.foreground = Color::hex(0x171c33);
        t.surface = Color::hex(0xffffff);
        t.muted = Color::hex(0xf1f3fa);
        t.muted_foreground = Color::hex(0x6e7791);
        t.border = Color::hex(0xe5e8f2);
        t.border_strong = Color::hex(0xcfd5e6);
        t.accent = accent;
        t.accent_hover = Color::hex(0x414dc1);
        t.accent_active = Color::hex(0x3540aa);
        t.accent_foreground = Color::hex(0xffffff);
        t.secondary = Color::hex(0xeceff8);
        t.secondary_foreground = Color::hex(0x1b2240);
        t.success = Color::hex(0x0f9f76);
        t.success_foreground = Color::hex(0xffffff);
        t.warning = Color::hex(0xd8860b);
        t.warning_foreground = Color::hex(0xffffff);
        t.danger = Color::hex(0xe0455f);
        t.danger_hover = Color::hex(0xc93752);
        t.danger_active = Color::hex(0xb22d47);
        t.danger_foreground = Color::hex(0xffffff);
        t.ring = Color::hex(0x4f5bd5).alpha(0.26);
        t.shadow = Color::hex(0x1f2a5a).alpha(0.09);
        t.tooltip = Color::hex(0x1b2240);
        t.tooltip_foreground = Color::hex(0xf7f8ff);
        t.selection = Color::hex(0x4f5bd5).alpha(0.22);
    }
    t
}

/// 自绘界面使用的完整色板。
#[derive(Clone, Copy)]
pub struct Palette {
    pub is_dark: bool,
    pub bg: Color,
    pub bg_alt: Color,
    pub sidebar: Color,
    pub surface: Color,
    pub surface_alt: Color,
    pub border: Color,
    pub border_strong: Color,
    pub border_soft: Color,
    pub text: Color,
    pub text_secondary: Color,
    pub text_muted: Color,
    pub accent: Color,
    pub accent_soft: Color,
    pub emerald: Color,
    pub amber: Color,
    pub rose: Color,
    pub hero_from: Color,
    pub hero_mid: Color,
    pub hero_to: Color,
    pub shadow: Color,
    pub nav_hover: Color,
    pub nav_selected: Color,
    pub nav_selected_text: Color,
    pub danger: Color,
    pub pill: Color,
}

impl Palette {
    pub fn from_theme(theme: &Theme) -> Self {
        if theme.is_dark() {
            Self::dark()
        } else {
            Self::light()
        }
    }

    pub fn light() -> Self {
        Self {
            is_dark: false,
            bg: Color::hex(0xf3f5fb),
            bg_alt: Color::hex(0xeef1fa),
            sidebar: Color::hex(0xfbfcff),
            surface: Color::hex(0xffffff),
            surface_alt: Color::hex(0xf7f8fd),
            border: Color::hex(0xe5e8f2),
            border_strong: Color::hex(0xcfd5e6),
            border_soft: Color::hex(0xeff1f7),
            text: Color::hex(0x161b33),
            text_secondary: Color::hex(0x4d5774),
            text_muted: Color::hex(0x8a93ab),
            accent: Color::hex(0x4f5bd5),
            accent_soft: Color::hex(0xeef0ff),
            emerald: Color::hex(0x11a67f),
            amber: Color::hex(0xe9920c),
            rose: Color::hex(0xe84b72),
            hero_from: Color::hex(0x4854d6),
            hero_mid: Color::hex(0x6358e8),
            hero_to: Color::hex(0x7a5cf5),
            shadow: Color::hex(0x1e2958).alpha(0.10),
            nav_hover: Color::hex(0xf0f2fa),
            nav_selected: Color::hex(0xe9ecff),
            nav_selected_text: Color::hex(0x3f49bf),
            danger: Color::hex(0xe0455f),
            pill: Color::hex(0xf0f3fb),
        }
    }

    pub fn dark() -> Self {
        Self {
            is_dark: true,
            bg: Color::hex(0x0d1120),
            bg_alt: Color::hex(0x0a0e1b),
            sidebar: Color::hex(0x111627),
            surface: Color::hex(0x151b2e),
            surface_alt: Color::hex(0x1a2137),
            border: Color::hex(0x262f4a),
            border_strong: Color::hex(0x3b4768),
            border_soft: Color::hex(0x1d253c),
            text: Color::hex(0xf1f3ff),
            text_secondary: Color::hex(0xb2bad5),
            text_muted: Color::hex(0x7e88a6),
            accent: Color::hex(0x8189ff),
            accent_soft: Color::hex(0x222a50),
            emerald: Color::hex(0x34d399),
            amber: Color::hex(0xfbbf24),
            rose: Color::hex(0xfb7185),
            hero_from: Color::hex(0x303caa),
            hero_mid: Color::hex(0x4a40b8),
            hero_to: Color::hex(0x5b40b5),
            shadow: Color::hex(0x000000).alpha(0.32),
            nav_hover: Color::hex(0x1a2136),
            nav_selected: Color::hex(0x222a4f),
            nav_selected_text: Color::hex(0xa5abff),
            danger: Color::hex(0xfb7185),
            pill: Color::hex(0x1b2238),
        }
    }

    /// 图标块的渐变色。每种插件固定一种颜色，帮助形成空间记忆。
    pub fn for_accent(&self, accent: Accent) -> (Color, Color) {
        match accent {
            Accent::Indigo => (
                if self.is_dark {
                    Color::hex(0x6f7bff)
                } else {
                    Color::hex(0x5b67e8)
                },
                if self.is_dark {
                    Color::hex(0x5b4ce0)
                } else {
                    Color::hex(0x4652c9)
                },
            ),
            Accent::Violet => (
                if self.is_dark {
                    Color::hex(0xa78bfa)
                } else {
                    Color::hex(0x8b6cf6)
                },
                if self.is_dark {
                    Color::hex(0x7c5cfc)
                } else {
                    Color::hex(0x6e55e3)
                },
            ),
            Accent::Sky => (
                if self.is_dark {
                    Color::hex(0x38bdf8)
                } else {
                    Color::hex(0x38a9e8)
                },
                if self.is_dark {
                    Color::hex(0x0b8fd1)
                } else {
                    Color::hex(0x1e8bd6)
                },
            ),
            Accent::Emerald => (
                if self.is_dark {
                    Color::hex(0x34d399)
                } else {
                    Color::hex(0x2bc49a)
                },
                if self.is_dark {
                    Color::hex(0x0f9f76)
                } else {
                    Color::hex(0x139b82)
                },
            ),
            Accent::Amber => (
                if self.is_dark {
                    Color::hex(0xfbbf24)
                } else {
                    Color::hex(0xf7aa2b)
                },
                if self.is_dark {
                    Color::hex(0xf08a12)
                } else {
                    Color::hex(0xe6840f)
                },
            ),
            Accent::Rose => (
                if self.is_dark {
                    Color::hex(0xfb7185)
                } else {
                    Color::hex(0xf26387)
                },
                if self.is_dark {
                    Color::hex(0xe8486b)
                } else {
                    Color::hex(0xe04570)
                },
            ),
            Accent::Slate => (
                if self.is_dark {
                    Color::hex(0x64708f)
                } else {
                    Color::hex(0x77839f)
                },
                if self.is_dark {
                    Color::hex(0x47526e)
                } else {
                    Color::hex(0x5f6b87)
                },
            ),
        }
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Accent {
    Indigo,
    Violet,
    Sky,
    Emerald,
    Amber,
    Rose,
    Slate,
}
