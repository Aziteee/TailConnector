use windows_sys::Win32::Foundation::ERROR_SUCCESS;
use windows_sys::Win32::System::Registry::{
    RegCloseKey, RegDeleteValueW, RegOpenKeyExW, RegQueryValueExW, RegSetValueExW, HKEY,
    HKEY_CURRENT_USER, KEY_READ, KEY_WRITE, REG_SZ,
};

const RUN_KEY_PATH: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
const VALUE_NAME: &str = "TailConnector";

fn to_wide(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

pub fn is_enabled() -> bool {
    let subkey = to_wide(RUN_KEY_PATH);
    let val = to_wide(VALUE_NAME);
    let mut hkey: HKEY = std::ptr::null_mut();
    unsafe {
        if RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_READ, &mut hkey) != ERROR_SUCCESS {
            return false;
        }
        let res = RegQueryValueExW(
            hkey,
            val.as_ptr(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
            std::ptr::null_mut(),
        );
        RegCloseKey(hkey);
        res == ERROR_SUCCESS
    }
}

pub fn set_enabled(enable: bool) -> Result<(), String> {
    let subkey = to_wide(RUN_KEY_PATH);
    let val = to_wide(VALUE_NAME);
    let mut hkey: HKEY = std::ptr::null_mut();
    unsafe {
        let open_res = RegOpenKeyExW(HKEY_CURRENT_USER, subkey.as_ptr(), 0, KEY_WRITE, &mut hkey);
        if open_res != ERROR_SUCCESS {
            return Err(format!("RegOpenKeyExW failed with code {open_res}"));
        }

        let res = if enable {
            let exe = std::env::current_exe()
                .map_err(|e| format!("current_exe failed: {e}"))?;
            let quoted = format!("\"{}\"", exe.display());
            let wide = to_wide(&quoted);
            let bytes_len = (wide.len() * 2) as u32;
            RegSetValueExW(
                hkey,
                val.as_ptr(),
                0,
                REG_SZ,
                wide.as_ptr() as *const u8,
                bytes_len,
            )
        } else {
            RegDeleteValueW(hkey, val.as_ptr())
        };
        RegCloseKey(hkey);

        if res != ERROR_SUCCESS && enable {
            return Err(format!("RegSetValueExW failed with code {res}"));
        }
        Ok(())
    }
}
