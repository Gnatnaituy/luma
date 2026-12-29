use cpui::IconName;

use crate::theme::Accent;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Page {
    Home,
    Clipboard,
    Calendar,
    TwoFactor,
    Password,
    Code,
    Stocks,
    Weather,
    Translate,
    Transfer,
    Settings,
}

impl Page {
    pub fn title(self) -> &'static str {
        match self {
            Page::Home => "工作台",
            Page::Clipboard => "剪贴板",
            Page::Calendar => "日历",
            Page::TwoFactor => "两步验证",
            Page::Password => "密码生成",
            Page::Code => "编码小助手",
            Page::Stocks => "股票盯盘",
            Page::Weather => "天气",
            Page::Translate => "翻译",
            Page::Transfer => "文件传输",
            Page::Settings => "设置",
        }
    }

    pub fn subtitle(self) -> &'static str {
        match self {
            Page::Home => "今天也保持轻盈。",
            Page::Clipboard => "最近复制过的文字、链接与图片，都在这里。",
            Page::Calendar => "安排重要的日子，不错过每一件小事。",
            Page::TwoFactor => "离线生成两步验证码，密钥只保存在本机。",
            Page::Password => "用系统安全随机数生成强密码，随用随生成。",
            Page::Code => "JSON、编码、哈希与生成工具，一个页面搞定。",
            Page::Stocks => "关注你关心的市场，行情延迟仅供参考。",
            Page::Weather => "逐小时与未来几天的天气，一眼看清。",
            Page::Translate => "在中文和英文之间快速切换。",
            Page::Transfer => "与已配对的手机直接收发文件与文本。",
            Page::Settings => "让 Luma 更符合你的习惯。",
        }
    }

    pub fn icon(self) -> IconName {
        match self {
            Page::Home => IconName::Home,
            Page::Clipboard => IconName::Clipboard,
            Page::Calendar => IconName::Calendar,
            Page::TwoFactor => IconName::ShieldCheck,
            Page::Password => IconName::Key,
            Page::Code => IconName::Braces,
            Page::Stocks => IconName::ArrowUpRight,
            Page::Weather => IconName::Cloud,
            Page::Translate => IconName::Globe,
            Page::Transfer => IconName::ArrowLeftRight,
            Page::Settings => IconName::Settings,
        }
    }

    pub fn accent(self) -> Accent {
        match self {
            Page::Home => Accent::Indigo,
            Page::Clipboard => Accent::Sky,
            Page::Calendar => Accent::Rose,
            Page::TwoFactor => Accent::Emerald,
            Page::Password => Accent::Amber,
            Page::Code => Accent::Violet,
            Page::Stocks => Accent::Amber,
            Page::Weather => Accent::Sky,
            Page::Translate => Accent::Indigo,
            Page::Transfer => Accent::Emerald,
            Page::Settings => Accent::Slate,
        }
    }
}
