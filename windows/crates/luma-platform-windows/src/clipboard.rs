//! 系统剪贴板读写。
//!
//! 使用 [`arboard`] 访问 Windows / macOS 的系统剪贴板；图片在 RGBA8 像素与 PNG 字节之间转换
//! （[`image`] 仅启用 PNG 编解码）。读取失败、剪贴板为空或内容既不是图片也不是文本时
//! [`read_clipboard`] 返回 `None`，不向上抛出错误；写入失败返回 [`PlatformError::Clipboard`]。
//!
//! 注意：读写系统剪贴板是有全局副作用的操作，单元测试只覆盖 PNG 编解码等纯逻辑；
//! 真实剪贴板往返在 Windows 真机 / macOS 上手动验证（见 `clipboard_roundtrip_smoke`
//! 忽略测试，运行：`cargo test -p luma-platform-windows -- --ignored`）。

use std::borrow::Cow;
use std::time::Duration;

use image::codecs::png::PngEncoder;
use image::{ExtendedColorType, ImageEncoder};

use crate::PlatformError;

/// 读取/写入剪贴板时，遇到“被其他程序占用”时的重试次数与间隔。
const CLIPBOARD_ATTEMPTS: usize = 3;
const CLIPBOARD_RETRY_DELAY: Duration = Duration::from_millis(20);

/// 从剪贴板读出的数据。
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ClipboardData {
    /// UTF-8 文本（非空）。
    Text(String),
    /// 图片：PNG 编码字节（RGBA8 源像素编码）以及原始像素宽高。
    Image {
        /// 完整 PNG 文件字节，可直接写入 `.png` 文件或交给图片解码器。
        png: Vec<u8>,
        /// 图片宽度（像素）。
        width: u32,
        /// 图片高度（像素）。
        height: u32,
    },
}

/// 读取当前系统剪贴板。
///
/// * 剪贴板不可用、为空、被其他程序长时间占用，或内容既不是图片也不是文本时返回 `None`；
/// * 同时存在图片和文本时优先返回图片（例如浏览器的“复制图片”可能同时附带文本/HTML）；
/// * 文本为空串时返回 `None`；
/// * 图片会被编码为 PNG（RGBA8），宽高与 `png` 一起返回。
///
/// 该函数不 panic；失败只会得到 `None`。
pub fn read_clipboard() -> Option<ClipboardData> {
    for attempt in 0..CLIPBOARD_ATTEMPTS {
        let mut clipboard = match arboard::Clipboard::new() {
            Ok(clipboard) => clipboard,
            Err(arboard::Error::ClipboardNotSupported) => return None,
            Err(_) => {
                retry_delay(attempt);
                continue;
            }
        };

        let mut occupied = false;

        // Prefer image data: an image copied from a browser often also exposes a text/HTML
        // alternative, and the image is the richer payload for clipboard history.
        match clipboard.get_image() {
            Ok(image) => {
                if let Some(data) = image_to_clipboard_data(&image) {
                    return Some(data);
                }
            }
            Err(arboard::Error::ClipboardOccupied) => occupied = true,
            Err(_) => {}
        }

        match clipboard.get_text() {
            Ok(text) if !text.is_empty() => return Some(ClipboardData::Text(text)),
            Ok(_) => return None,
            Err(arboard::Error::ClipboardOccupied) => occupied = true,
            Err(_) => {}
        }

        if !occupied {
            return None;
        }
        retry_delay(attempt);
    }
    None
}

/// 把 `text` 写入系统剪贴板（纯文本，UTF-8；空串也会覆盖剪贴板）。
///
/// 剪贴板被占用时会在短时间内重试几次；仍失败则返回 [`PlatformError::Clipboard`]。
pub fn write_clipboard_text(text: &str) -> Result<(), PlatformError> {
    let owned = text.to_owned();
    set_clipboard_with_retry(move |clipboard| clipboard.set_text(owned.clone()))
}

/// 把 PNG 图片写入系统剪贴板。
///
/// 入参必须是合法 PNG（会被解码为 RGBA8 后交给系统剪贴板）；解码失败返回
/// [`PlatformError::InvalidInput`]，剪贴板写入失败返回 [`PlatformError::Clipboard`]。
pub fn write_clipboard_image(png: &[u8]) -> Result<(), PlatformError> {
    let (width, height, rgba) = decode_png_rgba(png)?;
    let width = width as usize;
    let height = height as usize;
    set_clipboard_with_retry(move |clipboard| {
        let image = arboard::ImageData {
            width,
            height,
            bytes: Cow::Owned(rgba.clone()),
        };
        clipboard.set_image(image)
    })
}

/// 对写入操作做有限重试（仅剪贴板被占用时）；闭包会被调用多次，因此接收可克隆的数据。
fn set_clipboard_with_retry(
    mut write: impl FnMut(&mut arboard::Clipboard) -> Result<(), arboard::Error>,
) -> Result<(), PlatformError> {
    let mut last_error: Option<String> = None;
    for attempt in 0..CLIPBOARD_ATTEMPTS {
        let mut clipboard = match arboard::Clipboard::new() {
            Ok(clipboard) => clipboard,
            Err(error) => {
                last_error = Some(error.to_string());
                retry_delay(attempt);
                continue;
            }
        };
        match write(&mut clipboard) {
            Ok(()) => return Ok(()),
            Err(arboard::Error::ClipboardOccupied) => {
                last_error = Some("clipboard is occupied by another application".to_owned());
                retry_delay(attempt);
            }
            Err(error) => return Err(PlatformError::Clipboard(error.to_string())),
        }
    }
    Err(PlatformError::Clipboard(
        last_error.unwrap_or_else(|| "clipboard is unavailable".to_owned()),
    ))
}

fn retry_delay(attempt: usize) {
    if attempt + 1 < CLIPBOARD_ATTEMPTS {
        std::thread::sleep(CLIPBOARD_RETRY_DELAY);
    }
}

/// 把 `arboard` 的 RGBA8 图像转换为 [`ClipboardData::Image`]。
fn image_to_clipboard_data(image: &arboard::ImageData<'_>) -> Option<ClipboardData> {
    let width = u32::try_from(image.width).ok()?;
    let height = u32::try_from(image.height).ok()?;
    let png = encode_png_rgba(width, height, &image.bytes).ok()?;
    Some(ClipboardData::Image { png, width, height })
}

/// 把 RGBA8 像素编码为 PNG。
fn encode_png_rgba(width: u32, height: u32, rgba: &[u8]) -> Result<Vec<u8>, PlatformError> {
    if width == 0 || height == 0 {
        return Err(PlatformError::InvalidInput(format!(
            "image dimensions must be non-zero (got {width}x{height})"
        )));
    }
    let expected = (width as usize)
        .checked_mul(height as usize)
        .and_then(|pixels| pixels.checked_mul(4))
        .ok_or_else(|| PlatformError::InvalidInput("image dimensions overflow".to_owned()))?;
    if rgba.len() != expected {
        return Err(PlatformError::InvalidInput(format!(
            "RGBA buffer has {} bytes, expected {expected} for {width}x{height}",
            rgba.len()
        )));
    }
    let mut png = Vec::new();
    PngEncoder::new(&mut png)
        .write_image(rgba, width, height, ExtendedColorType::Rgba8)
        .map_err(|error| {
            PlatformError::Clipboard(format!("failed to encode clipboard image as PNG: {error}"))
        })?;
    Ok(png)
}

/// 把 PNG 解码为 RGBA8 像素，返回 `(width, height, rgba)`。
fn decode_png_rgba(png: &[u8]) -> Result<(u32, u32, Vec<u8>), PlatformError> {
    if png.is_empty() {
        return Err(PlatformError::InvalidInput("PNG data is empty".to_owned()));
    }
    let image = image::load_from_memory_with_format(png, image::ImageFormat::Png)
        .map_err(|error| PlatformError::InvalidInput(format!("invalid PNG image: {error}")))?;
    let rgba = image.to_rgba8();
    let (width, height) = rgba.dimensions();
    Ok((width, height, rgba.into_raw()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_rgba() -> (u32, u32, Vec<u8>) {
        // 3x2 image with distinct pixels (including alpha values).
        (
            3,
            2,
            (0..3u8 * 2 * 4)
                .map(|index| index.wrapping_mul(17))
                .collect(),
        )
    }

    #[test]
    fn png_roundtrip_preserves_rgba_pixels() {
        let (width, height, rgba) = sample_rgba();
        let png = encode_png_rgba(width, height, &rgba).expect("encode PNG");
        assert_eq!(&png[..8], b"\x89PNG\r\n\x1a\n", "PNG signature expected");
        let (decoded_width, decoded_height, decoded_rgba) =
            decode_png_rgba(&png).expect("decode PNG");
        assert_eq!((decoded_width, decoded_height), (width, height));
        assert_eq!(decoded_rgba, rgba);
    }

    #[test]
    fn image_data_is_converted_to_png_payload() {
        let (width, height, rgba) = sample_rgba();
        let image = arboard::ImageData {
            width: width as usize,
            height: height as usize,
            bytes: Cow::Borrowed(&rgba),
        };
        let data = image_to_clipboard_data(&image).expect("convert image");
        match data {
            ClipboardData::Image {
                png,
                width: w,
                height: h,
            } => {
                assert_eq!((w, h), (width, height));
                let (dw, dh, drgba) = decode_png_rgba(&png).unwrap();
                assert_eq!((dw, dh), (width, height));
                assert_eq!(drgba, rgba);
            }
            other => panic!("expected Image, got {other:?}"),
        }
    }

    #[test]
    fn image_data_with_invalid_dimensions_is_rejected() {
        let zero = arboard::ImageData {
            width: 0,
            height: 4,
            bytes: Cow::Borrowed(&[]),
        };
        assert!(image_to_clipboard_data(&zero).is_none());

        let mismatched = arboard::ImageData {
            width: 2,
            height: 2,
            bytes: Cow::Borrowed(&[0u8; 3]),
        };
        assert!(image_to_clipboard_data(&mismatched).is_none());
    }

    #[test]
    fn encode_rejects_bad_buffers() {
        assert!(matches!(
            encode_png_rgba(0, 4, &[]),
            Err(PlatformError::InvalidInput(_))
        ));
        assert!(matches!(
            encode_png_rgba(4, 0, &[]),
            Err(PlatformError::InvalidInput(_))
        ));
        assert!(matches!(
            encode_png_rgba(2, 2, &[0u8; 15]),
            Err(PlatformError::InvalidInput(_))
        ));
        assert!(matches!(
            encode_png_rgba(u32::MAX, u32::MAX, &[]),
            Err(PlatformError::InvalidInput(_))
        ));
    }

    #[test]
    fn decode_rejects_non_png_input() {
        assert!(matches!(
            decode_png_rgba(&[]),
            Err(PlatformError::InvalidInput(_))
        ));
        assert!(matches!(
            decode_png_rgba(b"definitely not a png"),
            Err(PlatformError::InvalidInput(_))
        ));
        // Valid PNG signature followed by garbage.
        assert!(matches!(
            decode_png_rgba(b"\x89PNG\r\n\x1a\nnot-really-png"),
            Err(PlatformError::InvalidInput(_))
        ));
    }

    #[test]
    fn write_image_rejects_invalid_png_before_touching_the_clipboard() {
        let error = write_clipboard_image(b"not a png").expect_err("must reject invalid PNG");
        assert!(
            matches!(error, PlatformError::InvalidInput(_)),
            "got {error}"
        );
    }

    #[test]
    fn clipboard_data_variants_compare_by_value() {
        let text = ClipboardData::Text("hello".to_owned());
        assert_eq!(text.clone(), ClipboardData::Text("hello".to_owned()));
        assert_ne!(text, ClipboardData::Text("world".to_owned()));

        let image = ClipboardData::Image {
            png: vec![1, 2, 3],
            width: 1,
            height: 1,
        };
        assert_eq!(
            image.clone(),
            ClipboardData::Image {
                png: vec![1, 2, 3],
                width: 1,
                height: 1
            }
        );
        assert_ne!(
            image,
            ClipboardData::Image {
                png: vec![1, 2, 3],
                width: 2,
                height: 1
            }
        );
    }

    /// 手动冒烟测试：会读写真实系统剪贴板并覆盖其中原有内容。
    ///
    /// 默认忽略；仅在需要验证真机剪贴板集成时显式运行：
    /// `cargo test -p luma-platform-windows -- --ignored clipboard_roundtrip_smoke`
    #[test]
    #[ignore = "touches the real system clipboard; run explicitly on a desktop session"]
    fn clipboard_roundtrip_smoke() {
        let text = format!("luma-clipboard-smoke-{}", std::process::id());
        write_clipboard_text(&text).expect("write clipboard text");
        match read_clipboard() {
            Some(ClipboardData::Text(read)) => assert_eq!(read, text),
            other => panic!("expected text back from clipboard, got {other:?}"),
        }

        let (width, height, rgba) = sample_rgba();
        let png = encode_png_rgba(width, height, &rgba).unwrap();
        write_clipboard_image(&png).expect("write clipboard image");
        match read_clipboard() {
            Some(ClipboardData::Image {
                png: read_png,
                width: read_width,
                height: read_height,
            }) => {
                assert_eq!((read_width, read_height), (width, height));
                let (_, _, read_rgba) = decode_png_rgba(&read_png).expect("decode clipboard PNG");
                assert_eq!(read_rgba, rgba);
            }
            other => panic!("expected image back from clipboard, got {other:?}"),
        }
    }
}
