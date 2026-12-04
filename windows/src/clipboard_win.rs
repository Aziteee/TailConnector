use crate::protocol::{sha256_hex, sha256_hex_bytes};
use image::ImageFormat;
use std::io::Cursor;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio::sync::mpsc;
use tracing::{debug, warn};
use windows_sys::Win32::Foundation::{GlobalFree, HWND, LPARAM, LRESULT, WPARAM};
use windows_sys::Win32::System::DataExchange::{
    AddClipboardFormatListener, CloseClipboard, EmptyClipboard, GetClipboardData,
    GetClipboardOwner, IsClipboardFormatAvailable, OpenClipboard, RegisterClipboardFormatW,
    RemoveClipboardFormatListener, SetClipboardData,
};
use windows_sys::Win32::System::LibraryLoader::GetModuleHandleW;
use windows_sys::Win32::System::Memory::{
    GlobalAlloc, GlobalLock, GlobalSize, GlobalUnlock, GMEM_MOVEABLE,
};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DestroyWindow, GetWindowLongPtrW, PostMessageW,
    RegisterClassW, SetWindowLongPtrW, GWLP_USERDATA, HWND_MESSAGE, WM_APP, WM_CLIPBOARDUPDATE,
    WM_DESTROY, WNDCLASSW,
};

const CF_DIB: u32 = 8;
const CF_UNICODETEXT: u32 = 13;
const CF_DIBV5: u32 = 17;
pub const WM_APPLY_REMOTE_CLIP: u32 = WM_APP + 1;
const SUPPRESSION_WINDOW: Duration = Duration::from_millis(600);
const MAX_CLIP_READ_BYTES: usize = 64 * 1024 * 1024;

#[derive(Debug, Clone)]
pub enum LocalWinClip {
    Text(String),
    RawPng(Vec<u8>),
    RawDib(Vec<u8>),
}

#[derive(Debug, Clone)]
pub struct PreparedRemoteImage {
    pub sha256: String,
    pub png_bytes: Vec<u8>,
    pub dib_bytes: Vec<u8>,
}

#[derive(Debug, Clone)]
pub enum RemoteClipItem {
    Text(String),
    Image(PreparedRemoteImage),
}

fn to_wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[derive(Clone)]
pub struct RemoteClipApplier {
    inner: Arc<RemoteClipApplierInner>,
}

struct RemoteClipApplierInner {
    hwnd_val: Mutex<isize>,
    pending_item: Mutex<Option<RemoteClipItem>>,
}

impl RemoteClipApplier {
    pub fn new() -> Self {
        Self {
            inner: Arc::new(RemoteClipApplierInner {
                hwnd_val: Mutex::new(0),
                pending_item: Mutex::new(None),
            }),
        }
    }

    fn set_hwnd(&self, hwnd: HWND) {
        if let Ok(mut guard) = self.inner.hwnd_val.lock() {
            *guard = hwnd as isize;
        }
    }

    pub fn apply_text(&self, text: String) {
        self.enqueue_item(RemoteClipItem::Text(text));
    }

    pub fn apply_prepared_image(&self, image: PreparedRemoteImage) {
        self.enqueue_item(RemoteClipItem::Image(image));
    }

    fn enqueue_item(&self, item: RemoteClipItem) {
        if let Ok(mut guard) = self.inner.pending_item.lock() {
            *guard = Some(item);
        }
        let hwnd_raw = self.inner.hwnd_val.lock().map(|g| *g).unwrap_or(0);
        if hwnd_raw != 0 {
            unsafe {
                PostMessageW(hwnd_raw as HWND, WM_APPLY_REMOTE_CLIP, 0, 0);
            }
        }
    }

    fn take_pending(&self) -> Option<RemoteClipItem> {
        self.inner.pending_item.lock().ok().and_then(|mut g| g.take())
    }
}

struct WindowState {
    applier: Arc<RemoteClipApplier>,
    respect_sensitive: Arc<AtomicBool>,
    local_tx: mpsc::UnboundedSender<LocalWinClip>,
    is_writing_remote: bool,
    last_remote_hash: Option<String>,
    last_remote_at: Option<Instant>,
    fmt_exclude_monitor: u32,
    fmt_can_history: u32,
    fmt_png: u32,
}

pub struct ClipboardWindow {
    hwnd: HWND,
    state_ptr: *mut WindowState,
}

impl ClipboardWindow {
    pub fn create(
        applier: Arc<RemoteClipApplier>,
        respect_sensitive: Arc<AtomicBool>,
        local_tx: mpsc::UnboundedSender<LocalWinClip>,
    ) -> Result<Self, String> {
        unsafe {
            let hinstance = GetModuleHandleW(std::ptr::null());
            let class_name = to_wide("TailConnectorClipboardWnd");

            let wc = WNDCLASSW {
                style: 0,
                lpfnWndProc: Some(wnd_proc),
                cbClsExtra: 0,
                cbWndExtra: 0,
                hInstance: hinstance,
                hIcon: std::ptr::null_mut(),
                hCursor: std::ptr::null_mut(),
                hbrBackground: std::ptr::null_mut(),
                lpszMenuName: std::ptr::null(),
                lpszClassName: class_name.as_ptr(),
            };
            // Ignore ERROR_CLASS_ALREADY_EXISTS on subsequent creates
            RegisterClassW(&wc);

            let fmt_exclude_monitor =
                RegisterClipboardFormatW(to_wide("ExcludeClipboardContentFromMonitorProcessing").as_ptr());
            let fmt_can_history =
                RegisterClipboardFormatW(to_wide("CanIncludeInClipboardHistory").as_ptr());
            let fmt_png = RegisterClipboardFormatW(to_wide("PNG").as_ptr());

            let state = Box::new(WindowState {
                applier: Arc::clone(&applier),
                respect_sensitive,
                local_tx,
                is_writing_remote: false,
                last_remote_hash: None,
                last_remote_at: None,
                fmt_exclude_monitor,
                fmt_can_history,
                fmt_png,
            });
            let state_ptr = Box::into_raw(state);

            let hwnd = CreateWindowExW(
                0,
                class_name.as_ptr(),
                to_wide("TailConnectorClipboard").as_ptr(),
                0,
                0,
                0,
                0,
                0,
                HWND_MESSAGE,
                std::ptr::null_mut(),
                hinstance,
                std::ptr::null(),
            );
            if hwnd.is_null() {
                drop(Box::from_raw(state_ptr));
                return Err("CreateWindowExW failed for clipboard message window".to_string());
            }

            SetWindowLongPtrW(hwnd, GWLP_USERDATA, state_ptr as isize);
            if AddClipboardFormatListener(hwnd) == 0 {
                DestroyWindow(hwnd);
                drop(Box::from_raw(state_ptr));
                return Err("AddClipboardFormatListener failed".to_string());
            }

            applier.set_hwnd(hwnd);
            Ok(Self { hwnd, state_ptr })
        }
    }
}

impl Drop for ClipboardWindow {
    fn drop(&mut self) {
        unsafe {
            if !self.hwnd.is_null() {
                RemoveClipboardFormatListener(self.hwnd);
                SetWindowLongPtrW(self.hwnd, GWLP_USERDATA, 0);
                DestroyWindow(self.hwnd);
                self.hwnd = std::ptr::null_mut();
            }
            if !self.state_ptr.is_null() {
                drop(Box::from_raw(self.state_ptr));
                self.state_ptr = std::ptr::null_mut();
            }
        }
    }
}

unsafe extern "system" fn wnd_proc(
    hwnd: HWND,
    msg: u32,
    wparam: WPARAM,
    lparam: LPARAM,
) -> LRESULT {
    let state_ptr = GetWindowLongPtrW(hwnd, GWLP_USERDATA) as *mut WindowState;
    if !state_ptr.is_null() {
        let state = &mut *state_ptr;
        match msg {
            WM_CLIPBOARDUPDATE => {
                handle_clipboard_update(hwnd, state);
                return 0;
            }
            WM_APPLY_REMOTE_CLIP => {
                if let Some(item) = state.applier.take_pending() {
                    apply_remote_clipboard(hwnd, state, item);
                }
                return 0;
            }
            WM_DESTROY => {
                return 0;
            }
            _ => {}
        }
    }
    DefWindowProcW(hwnd, msg, wparam, lparam)
}

unsafe fn open_clipboard_with_retry(hwnd: HWND) -> bool {
    for _ in 0..5 {
        if OpenClipboard(hwnd) != 0 {
            return true;
        }
        std::thread::sleep(Duration::from_millis(30));
    }
    false
}

unsafe fn set_clipboard_bytes(format: u32, bytes: &[u8]) -> bool {
    let hmem = GlobalAlloc(GMEM_MOVEABLE, bytes.len());
    if hmem.is_null() {
        return false;
    }
    let dst = GlobalLock(hmem) as *mut u8;
    if dst.is_null() {
        GlobalFree(hmem);
        return false;
    }
    std::ptr::copy_nonoverlapping(bytes.as_ptr(), dst, bytes.len());
    GlobalUnlock(hmem);
    if SetClipboardData(format, hmem).is_null() {
        GlobalFree(hmem);
        return false;
    }
    true
}

unsafe fn apply_remote_clipboard(hwnd: HWND, state: &mut WindowState, item: RemoteClipItem) {
    state.is_writing_remote = true;
    state.last_remote_at = Some(Instant::now());

    match item {
        RemoteClipItem::Text(text) => {
            state.last_remote_hash = Some(sha256_hex(&text));
            if !open_clipboard_with_retry(hwnd) {
                state.is_writing_remote = false;
                warn!("failed to open clipboard to apply remote text update");
                return;
            }
            let wide = to_wide(&text);
            let byte_len = wide.len() * std::mem::size_of::<u16>();
            let bytes = std::slice::from_raw_parts(wide.as_ptr() as *const u8, byte_len);
            EmptyClipboard();
            if set_clipboard_bytes(CF_UNICODETEXT, bytes) {
                debug!("applied remote clipboard text ({} bytes)", text.len());
            } else {
                warn!("SetClipboardData(CF_UNICODETEXT) failed");
            }
            CloseClipboard();
        }
        RemoteClipItem::Image(img) => {
            state.last_remote_hash = Some(img.sha256.clone());
            if !open_clipboard_with_retry(hwnd) {
                state.is_writing_remote = false;
                warn!("failed to open clipboard to apply remote image update");
                return;
            }
            EmptyClipboard();
            let dib_ok = set_clipboard_bytes(CF_DIB, &img.dib_bytes);
            let png_ok = if state.fmt_png != 0 {
                set_clipboard_bytes(state.fmt_png, &img.png_bytes)
            } else {
                false
            };
            CloseClipboard();
            if dib_ok || png_ok {
                debug!(
                    "applied remote clipboard image (dib={}, png={}, {} bytes)",
                    dib_ok,
                    png_ok,
                    img.png_bytes.len()
                );
            } else {
                warn!("SetClipboardData failed for both CF_DIB and PNG");
            }
        }
    }

    state.is_writing_remote = false;
}

unsafe fn handle_clipboard_update(hwnd: HWND, state: &mut WindowState) {
    if state.is_writing_remote {
        return;
    }
    if GetClipboardOwner() == hwnd {
        debug!("ignoring WM_CLIPBOARDUPDATE owned by TailConnector");
        return;
    }

    let has_text = IsClipboardFormatAvailable(CF_UNICODETEXT) != 0;
    let has_png = state.fmt_png != 0 && IsClipboardFormatAvailable(state.fmt_png) != 0;
    let has_dibv5 = IsClipboardFormatAvailable(CF_DIBV5) != 0;
    let has_dib = IsClipboardFormatAvailable(CF_DIB) != 0;
    if !has_text && !has_png && !has_dibv5 && !has_dib {
        return;
    }

    if !open_clipboard_with_retry(hwnd) {
        debug!("clipboard locked by another app during WM_CLIPBOARDUPDATE");
        return;
    }

    let sensitive = state.respect_sensitive.load(Ordering::Relaxed) && is_clipboard_sensitive(state);
    let captured = if sensitive {
        debug!("skipping sensitive clipboard content");
        None
    } else if has_text {
        if let Some(text) = read_unicode_text_locked().filter(|t| !t.is_empty()) {
            Some(LocalWinClip::Text(text))
        } else {
            read_image_locked(state, has_png, has_dibv5, has_dib)
        }
    } else {
        read_image_locked(state, has_png, has_dibv5, has_dib)
    };

    CloseClipboard();

    let Some(clip) = captured else {
        return;
    };

    if let LocalWinClip::Text(ref text) = clip {
        if let (Some(last_hash), Some(last_at)) = (&state.last_remote_hash, state.last_remote_at) {
            if last_at.elapsed() <= SUPPRESSION_WINDOW && *last_hash == sha256_hex(text) {
                debug!("ignoring text echo within suppression window");
                return;
            }
        }
    }

    let _ = state.local_tx.send(clip);
}

unsafe fn read_image_locked(
    state: &WindowState,
    has_png: bool,
    has_dibv5: bool,
    has_dib: bool,
) -> Option<LocalWinClip> {
    if has_png {
        if let Some(bytes) = read_bytes_locked(state.fmt_png) {
            return Some(LocalWinClip::RawPng(bytes));
        }
    }
    if has_dibv5 {
        if let Some(bytes) = read_bytes_locked(CF_DIBV5) {
            return Some(LocalWinClip::RawDib(bytes));
        }
    }
    if has_dib {
        if let Some(bytes) = read_bytes_locked(CF_DIB) {
            return Some(LocalWinClip::RawDib(bytes));
        }
    }
    None
}

unsafe fn read_bytes_locked(format: u32) -> Option<Vec<u8>> {
    let handle = GetClipboardData(format);
    if handle.is_null() {
        return None;
    }
    let size = GlobalSize(handle);
    if size == 0 || size > MAX_CLIP_READ_BYTES {
        return None;
    }
    let ptr = GlobalLock(handle) as *const u8;
    if ptr.is_null() {
        return None;
    }
    let slice = std::slice::from_raw_parts(ptr, size);
    let out = slice.to_vec();
    GlobalUnlock(handle);
    Some(out)
}

unsafe fn is_clipboard_sensitive(state: &WindowState) -> bool {
    if state.fmt_exclude_monitor != 0 && IsClipboardFormatAvailable(state.fmt_exclude_monitor) != 0 {
        return true;
    }
    if state.fmt_can_history != 0 && IsClipboardFormatAvailable(state.fmt_can_history) != 0 {
        let handle = GetClipboardData(state.fmt_can_history);
        if !handle.is_null() {
            let ptr = GlobalLock(handle) as *const u32;
            if !ptr.is_null() {
                let val = *ptr;
                GlobalUnlock(handle);
                if val == 0 {
                    return true;
                }
            }
        }
    }
    false
}

unsafe fn read_unicode_text_locked() -> Option<String> {
    let handle = GetClipboardData(CF_UNICODETEXT);
    if handle.is_null() {
        return None;
    }
    let ptr = GlobalLock(handle) as *const u16;
    if ptr.is_null() {
        return None;
    }
    let mut len = 0usize;
    // Bound search defensively (64M UTF-16 code units)
    while len < 64 * 1024 * 1024 && *ptr.add(len) != 0 {
        len += 1;
    }
    let slice = std::slice::from_raw_parts(ptr, len);
    let text = String::from_utf16_lossy(slice);
    GlobalUnlock(handle);
    Some(text)
}

/// Walks PNG chunks to find the exact end of `IEND`, stripping any trailing GlobalAlloc padding.
pub fn trim_png_trailing_padding(raw: &[u8]) -> Option<Vec<u8>> {
    const PNG_SIG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
    if raw.len() < 8 || &raw[..8] != PNG_SIG {
        return None;
    }
    let mut pos = 8usize;
    while pos + 12 <= raw.len() {
        let len = u32::from_be_bytes([raw[pos], raw[pos + 1], raw[pos + 2], raw[pos + 3]]) as usize;
        let chunk_type = &raw[pos + 4..pos + 8];
        let next = pos.checked_add(12)?.checked_add(len)?;
        if next > raw.len() {
            return None;
        }
        pos = next;
        if chunk_type == b"IEND" {
            return Some(raw[..pos].to_vec());
        }
    }
    None
}

/// Converts a Win32 CF_DIB / CF_DIBV5 memory block into encoded PNG bytes.
pub fn dib_to_png(dib: &[u8]) -> Result<Vec<u8>, String> {
    if dib.len() < 40 {
        return Err("DIB buffer smaller than BITMAPINFOHEADER".to_string());
    }
    let bi_size = u32::from_le_bytes([dib[0], dib[1], dib[2], dib[3]]) as usize;
    if bi_size < 40 || bi_size > dib.len() {
        return Err(format!("invalid DIB header size: {bi_size}"));
    }
    let bi_bit_count = u16::from_le_bytes([dib[14], dib[15]]);
    let bi_compression = u32::from_le_bytes([dib[16], dib[17], dib[18], dib[19]]);
    let bi_clr_used = u32::from_le_bytes([dib[32], dib[33], dib[34], dib[35]]) as usize;

    // For BITMAPINFOHEADER (size 40), bitfield masks follow the header; V2+ headers embed masks.
    let mask_bytes = if bi_size == 40 {
        match bi_compression {
            3 => 12, // BI_BITFIELDS
            6 => 16, // BI_ALPHABITFIELDS
            _ => 0,
        }
    } else {
        0
    };
    let palette_entries = if bi_clr_used > 0 {
        bi_clr_used
    } else if bi_bit_count <= 8 {
        1usize << bi_bit_count
    } else {
        0
    };
    let offset = 14usize
        .checked_add(bi_size)
        .and_then(|v| v.checked_add(mask_bytes))
        .and_then(|v| v.checked_add(palette_entries.saturating_mul(4)))
        .ok_or_else(|| "DIB offset overflow".to_string())?;
    let file_size = 14usize
        .checked_add(dib.len())
        .ok_or_else(|| "DIB size overflow".to_string())?;
    if file_size > u32::MAX as usize || offset > file_size {
        return Err("DIB size exceeds BMP limits".to_string());
    }

    let mut bmp = Vec::with_capacity(file_size);
    bmp.extend_from_slice(b"BM");
    bmp.extend_from_slice(&(file_size as u32).to_le_bytes());
    bmp.extend_from_slice(&0u32.to_le_bytes());
    bmp.extend_from_slice(&(offset as u32).to_le_bytes());
    bmp.extend_from_slice(dib);

    let img = image::load_from_memory_with_format(&bmp, ImageFormat::Bmp)
        .map_err(|e| format!("failed to decode DIB as BMP: {e}"))?;
    let mut png = Vec::new();
    img.write_to(&mut Cursor::new(&mut png), ImageFormat::Png)
        .map_err(|e| format!("failed to encode PNG from DIB: {e}"))?;
    Ok(png)
}

/// Decodes incoming image bytes (PNG/JPEG/WebP/GIF) into Windows clipboard PNG + bottom-up 32bpp CF_DIB.
pub fn image_bytes_to_win_formats(mime: &str, raw: &[u8]) -> Result<PreparedRemoteImage, String> {
    let dyn_img = image::load_from_memory(raw)
        .map_err(|e| format!("failed to decode incoming image: {e}"))?;

    let png_bytes = if mime.eq_ignore_ascii_case("image/png") {
        if let Some(trimmed) = trim_png_trailing_padding(raw) {
            trimmed
        } else {
            let mut out = Vec::new();
            dyn_img
                .write_to(&mut Cursor::new(&mut out), ImageFormat::Png)
                .map_err(|e| format!("failed to encode PNG: {e}"))?;
            out
        }
    } else {
        let mut out = Vec::new();
        dyn_img
            .write_to(&mut Cursor::new(&mut out), ImageFormat::Png)
            .map_err(|e| format!("failed to encode PNG: {e}"))?;
        out
    };

    let rgba = dyn_img.to_rgba8();
    let width = rgba.width() as usize;
    let height = rgba.height() as usize;
    let pixel_bytes = width
        .checked_mul(height)
        .and_then(|px| px.checked_mul(4))
        .ok_or_else(|| "image dimensions overflow DIB buffer".to_string())?;

    let mut dib = Vec::with_capacity(40 + pixel_bytes);
    dib.extend_from_slice(&40u32.to_le_bytes()); // biSize
    dib.extend_from_slice(&(rgba.width() as i32).to_le_bytes()); // biWidth
    dib.extend_from_slice(&(rgba.height() as i32).to_le_bytes()); // biHeight (positive = bottom-up)
    dib.extend_from_slice(&1u16.to_le_bytes()); // biPlanes
    dib.extend_from_slice(&32u16.to_le_bytes()); // biBitCount
    dib.extend_from_slice(&0u32.to_le_bytes()); // biCompression = BI_RGB
    dib.extend_from_slice(&(pixel_bytes as u32).to_le_bytes()); // biSizeImage
    dib.extend_from_slice(&0i32.to_le_bytes()); // biXPelsPerMeter
    dib.extend_from_slice(&0i32.to_le_bytes()); // biYPelsPerMeter
    dib.extend_from_slice(&0u32.to_le_bytes()); // biClrUsed
    dib.extend_from_slice(&0u32.to_le_bytes()); // biClrImportant

    let raw_rgba = rgba.as_raw();
    let row_stride = width * 4;
    for y in (0..height).rev() {
        let row = &raw_rgba[y * row_stride..(y + 1) * row_stride];
        for px in row.chunks_exact(4) {
            dib.push(px[2]); // B
            dib.push(px[1]); // G
            dib.push(px[0]); // R
            dib.push(px[3]); // A
        }
    }

    Ok(PreparedRemoteImage {
        sha256: sha256_hex_bytes(raw),
        png_bytes,
        dib_bytes: dib,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use image::{ImageBuffer, Rgba};

    #[test]
    fn trim_png_strips_trailing_padding() {
        let img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::from_fn(2, 2, |x, y| {
            Rgba([(x * 100) as u8, (y * 100) as u8, 50, 255])
        });
        let mut png = Vec::new();
        image::DynamicImage::ImageRgba8(img)
            .write_to(&mut Cursor::new(&mut png), ImageFormat::Png)
            .unwrap();

        let mut padded = png.clone();
        padded.extend_from_slice(&[0u8; 64]);

        let trimmed = trim_png_trailing_padding(&padded).expect("valid PNG");
        assert_eq!(trimmed, png);
        assert!(trim_png_trailing_padding(b"not a png").is_none());
    }

    #[test]
    fn png_dib_roundtrip_preserves_dimensions_and_pixels() {
        let img: ImageBuffer<Rgba<u8>, Vec<u8>> = ImageBuffer::from_fn(3, 2, |x, y| {
            if x == 0 && y == 0 {
                Rgba([255, 10, 20, 255])
            } else {
                Rgba([10, 128, 240, 255])
            }
        });
        let mut png = Vec::new();
        image::DynamicImage::ImageRgba8(img)
            .write_to(&mut Cursor::new(&mut png), ImageFormat::Png)
            .unwrap();

        let prepared = image_bytes_to_win_formats("image/png", &png).expect("prepare win formats");
        assert_eq!(prepared.png_bytes, png);

        let roundtrip_png = dib_to_png(&prepared.dib_bytes).expect("dib_to_png");
        let decoded = image::load_from_memory(&roundtrip_png).unwrap().to_rgba8();
        assert_eq!(decoded.dimensions(), (3, 2));
        assert_eq!(decoded.get_pixel(0, 0).0, [255, 10, 20, 255]);
        assert_eq!(decoded.get_pixel(2, 1).0, [10, 128, 240, 255]);
    }
}
