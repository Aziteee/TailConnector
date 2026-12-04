use crate::protocol::sha256_hex;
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
use windows_sys::Win32::System::Memory::{GlobalAlloc, GlobalLock, GlobalUnlock, GMEM_MOVEABLE};
use windows_sys::Win32::UI::WindowsAndMessaging::{
    CreateWindowExW, DefWindowProcW, DestroyWindow, GetWindowLongPtrW, PostMessageW,
    RegisterClassW, SetWindowLongPtrW, GWLP_USERDATA, HWND_MESSAGE, WM_APP, WM_CLIPBOARDUPDATE,
    WM_DESTROY, WNDCLASSW,
};

const CF_UNICODETEXT: u32 = 13;
pub const WM_APPLY_REMOTE_CLIP: u32 = WM_APP + 1;
const SUPPRESSION_WINDOW: Duration = Duration::from_millis(600);

fn to_wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

pub struct RemoteClipApplier {
    hwnd_val: Mutex<isize>,
    pending_text: Mutex<Option<String>>,
}

impl RemoteClipApplier {
    pub fn new() -> Self {
        Self {
            hwnd_val: Mutex::new(0),
            pending_text: Mutex::new(None),
        }
    }

    fn set_hwnd(&self, hwnd: HWND) {
        if let Ok(mut guard) = self.hwnd_val.lock() {
            *guard = hwnd as isize;
        }
    }

    pub fn apply_text(&self, text: String) {
        if let Ok(mut guard) = self.pending_text.lock() {
            *guard = Some(text);
        }
        let hwnd_raw = self.hwnd_val.lock().map(|g| *g).unwrap_or(0);
        if hwnd_raw != 0 {
            unsafe {
                PostMessageW(hwnd_raw as HWND, WM_APPLY_REMOTE_CLIP, 0, 0);
            }
        }
    }

    fn take_pending(&self) -> Option<String> {
        self.pending_text.lock().ok().and_then(|mut g| g.take())
    }
}

struct WindowState {
    applier: Arc<RemoteClipApplier>,
    respect_sensitive: Arc<AtomicBool>,
    local_tx: mpsc::UnboundedSender<String>,
    is_writing_remote: bool,
    last_remote_hash: Option<String>,
    last_remote_at: Option<Instant>,
    fmt_exclude_monitor: u32,
    fmt_can_history: u32,
}

pub struct ClipboardWindow {
    hwnd: HWND,
    state_ptr: *mut WindowState,
}

impl ClipboardWindow {
    pub fn create(
        applier: Arc<RemoteClipApplier>,
        respect_sensitive: Arc<AtomicBool>,
        local_tx: mpsc::UnboundedSender<String>,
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

            let state = Box::new(WindowState {
                applier: Arc::clone(&applier),
                respect_sensitive,
                local_tx,
                is_writing_remote: false,
                last_remote_hash: None,
                last_remote_at: None,
                fmt_exclude_monitor,
                fmt_can_history,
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
                if let Some(text) = state.applier.take_pending() {
                    apply_remote_clipboard(hwnd, state, &text);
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

unsafe fn apply_remote_clipboard(hwnd: HWND, state: &mut WindowState, text: &str) {
    state.is_writing_remote = true;
    state.last_remote_hash = Some(sha256_hex(text));
    state.last_remote_at = Some(Instant::now());

    if !open_clipboard_with_retry(hwnd) {
        state.is_writing_remote = false;
        warn!("failed to open clipboard to apply remote update");
        return;
    }

    let wide = to_wide(text);
    let byte_len = wide.len() * std::mem::size_of::<u16>();
    let hmem = GlobalAlloc(GMEM_MOVEABLE, byte_len);
    if hmem.is_null() {
        CloseClipboard();
        state.is_writing_remote = false;
        warn!("GlobalAlloc failed while writing remote clipboard");
        return;
    }

    let dst = GlobalLock(hmem) as *mut u16;
    if dst.is_null() {
        GlobalFree(hmem);
        CloseClipboard();
        state.is_writing_remote = false;
        warn!("GlobalLock failed while writing remote clipboard");
        return;
    }

    std::ptr::copy_nonoverlapping(wide.as_ptr(), dst, wide.len());
    GlobalUnlock(hmem);

    EmptyClipboard();
    if SetClipboardData(CF_UNICODETEXT, hmem).is_null() {
        GlobalFree(hmem);
        warn!("SetClipboardData failed");
    } else {
        debug!("applied remote clipboard text ({} bytes)", text.len());
    }
    CloseClipboard();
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
    if IsClipboardFormatAvailable(CF_UNICODETEXT) == 0 {
        return;
    }

    if !open_clipboard_with_retry(hwnd) {
        debug!("clipboard locked by another app during WM_CLIPBOARDUPDATE");
        return;
    }

    let sensitive = state.respect_sensitive.load(Ordering::Relaxed) && is_clipboard_sensitive(state);
    let text_opt = if sensitive {
        debug!("skipping sensitive clipboard content");
        None
    } else {
        read_unicode_text_locked()
    };

    CloseClipboard();

    let Some(text) = text_opt else {
        return;
    };
    if text.is_empty() {
        return;
    }

    if let (Some(last_hash), Some(last_at)) = (&state.last_remote_hash, state.last_remote_at) {
        if last_at.elapsed() <= SUPPRESSION_WINDOW && *last_hash == sha256_hex(&text) {
            debug!("ignoring echo within suppression window");
            return;
        }
    }

    let _ = state.local_tx.send(text);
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
