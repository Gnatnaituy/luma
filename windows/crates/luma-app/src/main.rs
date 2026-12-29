#![cfg_attr(windows, windows_subsystem = "windows")]

mod app;
mod page;
mod pages;
mod state;
mod theme;
mod ui;

use app::{APP_ID, LumaApp, app_icon, appearance_for};
use cpui::{Appearance, Context, Offscreen, Options};
use cpui_desktop::{Acquired, SingleInstance};
use luma_core::settings::Theme as ThemeSetting;
use page::Page;
use state::AppData;
use theme::luma_themes;

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let args: Vec<String> = std::env::args().skip(1).collect();
    let demo = args.iter().any(|arg| arg == "--demo");
    let no_tray = args.iter().any(|arg| arg == "--no-tray");
    let no_single_instance = args.iter().any(|arg| arg == "--no-single-instance");
    let background = args.iter().any(|arg| arg == "--background");

    let mut page_override = None;
    let mut theme_override = None;
    let mut initial_query = String::new();
    let mut snapshot_path: Option<String> = None;
    for arg in &args {
        if let Some(value) = arg.strip_prefix("--page=") {
            page_override = parse_page(value);
        } else if let Some(value) = arg.strip_prefix("--query=") {
            initial_query = value.to_owned();
        } else if let Some(value) = arg.strip_prefix("--snapshot=") {
            snapshot_path = Some(value.to_owned());
        } else if arg == "--dark" {
            theme_override = Some(ThemeSetting::Dark);
        } else if arg == "--light" {
            theme_override = Some(ThemeSetting::Light);
        }
    }

    let mut data = if demo {
        AppData::demo()
    } else {
        AppData::load()
    };
    if let Some(theme) = theme_override {
        data.settings.theme = theme;
    }
    let appearance = appearance_for(data.settings.theme);
    let app_id = if demo {
        "com.luma.windows.demo"
    } else {
        APP_ID
    };

    let instance = if no_single_instance {
        None
    } else {
        match SingleInstance::acquire(app_id) {
            Ok(Acquired::Held(instance)) => Some(instance),
            Ok(Acquired::Forwarded) => return Ok(()),
            Err(error) => {
                eprintln!("[Luma] 单实例不可用：{error}");
                None
            }
        }
    };

    let (light, dark) = luma_themes();
    let mut options = Options::new("Luma")
        .app_id(app_id)
        .size(1260, 820)
        .min_size(1080, 720)
        .themes(light, dark)
        .icon(app_icon())
        .appearance(if appearance == Appearance::System {
            Appearance::System
        } else {
            appearance
        });
    if background {
        options = options.visible(false);
    }

    let mut app = LumaApp::new(
        data,
        demo,
        !demo,
        instance,
        !no_tray && !demo,
        page_override,
    );
    if !initial_query.is_empty() {
        app.query = initial_query;
        app.focus_search = true;
    }
    if let Some(path) = snapshot_path {
        return snapshot(theme_of(&app), &mut app, &path);
    }
    cpui::run(options, app)?;
    Ok(())
}

fn theme_of(app: &LumaApp) -> ThemeSetting {
    app.data.settings.theme
}

fn snapshot(
    theme: ThemeSetting,
    app: &mut LumaApp,
    path: &str,
) -> Result<(), Box<dyn std::error::Error>> {
    let (light, dark) = luma_themes();
    let chosen = match theme {
        ThemeSetting::Dark => dark,
        ThemeSetting::Light | ThemeSetting::System => light,
    };
    let mut target = Offscreen::new(1260.0, 820.0, 2.0)?;
    let mut context = Context::new(chosen);
    // 首帧完成测量与布局，再画两帧确保全部依赖尺寸的内容就位。
    let profile = std::env::var_os("LUMA_PROFILE_FRAMES").is_some();
    for index in 0..3 {
        if profile && index > 0 {
            target.invalidate();
        }
        let started = std::time::Instant::now();
        context.frame(&mut target, app);
        if profile {
            eprintln!("frame {index}: {:.2?}", started.elapsed());
        }
    }
    let shot = target.snapshot();
    let mut image = image::RgbaImage::new(shot.width, shot.height);
    for (index, pixel) in shot.pixels.iter().enumerate() {
        let x = index as u32 % shot.width;
        let y = index as u32 / shot.width;
        image.put_pixel(
            x,
            y,
            image::Rgba([
                ((pixel >> 16) & 0xff) as u8,
                ((pixel >> 8) & 0xff) as u8,
                (pixel & 0xff) as u8,
                255,
            ]),
        );
    }
    image.save(path)?;
    Ok(())
}

fn parse_page(value: &str) -> Option<Page> {
    match value.trim().to_lowercase().as_str() {
        "home" => Some(Page::Home),
        "clipboard" => Some(Page::Clipboard),
        "calendar" => Some(Page::Calendar),
        "twofactor" | "2fa" => Some(Page::TwoFactor),
        "password" => Some(Page::Password),
        "code" => Some(Page::Code),
        "stocks" => Some(Page::Stocks),
        "weather" => Some(Page::Weather),
        "translate" => Some(Page::Translate),
        "transfer" => Some(Page::Transfer),
        "settings" => Some(Page::Settings),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn page_aliases_parse_for_cli_and_snapshots() {
        assert_eq!(parse_page("home"), Some(Page::Home));
        assert_eq!(parse_page("2FA"), Some(Page::TwoFactor));
        assert_eq!(parse_page("password"), Some(Page::Password));
        assert_eq!(parse_page("settings"), Some(Page::Settings));
        assert_eq!(parse_page("not-a-page"), None);
    }
}
