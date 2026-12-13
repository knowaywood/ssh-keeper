#[cfg(not(target_os = "windows"))]
use std::process::Command;

use anyhow::{anyhow, Result};

/// Verify the current OS login user's identity (Windows Hello / Windows account password,
/// macOS login password via `dscl -authonly`, or Linux polkit `pkexec` dialog) before
/// revealing sensitive stored passwords in the UI or CLI.
///
/// Note: This is ONLY called when the user explicitly requests to view a stored password.
/// Automated SSH connections via `ssh-keeper-wrap` do NOT invoke this check.
pub fn verify_os_user(reason: &str) -> Result<()> {
    #[cfg(target_os = "windows")]
    {
        verify_windows_user(reason)
    }

    #[cfg(target_os = "macos")]
    {
        verify_macos_user(reason)
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        verify_linux_user(reason)
    }
}

#[cfg(target_os = "windows")]
fn verify_windows_user(reason: &str) -> Result<()> {
    let reason_owned = reason.to_string();
    // Run on a dedicated worker thread so WinRT `.join()` never blocks or deadlocks a UI STA thread.
    std::thread::spawn(move || verify_windows_user_impl(&reason_owned))
        .join()
        .map_err(|_| anyhow!("Windows authentication thread terminated unexpectedly"))?
}

#[cfg(target_os = "windows")]
fn verify_windows_user_impl(reason: &str) -> Result<()> {
    use windows::core::{factory, HSTRING, PCWSTR, PWSTR};
    use windows::Foundation::IAsyncOperation;
    use windows::Security::Credentials::UI::{
        UserConsentVerificationResult, UserConsentVerifier, UserConsentVerifierAvailability,
    };
    use windows::Win32::Foundation::{CloseHandle, ERROR_CANCELLED, HANDLE, HWND};
    use windows::Win32::Security::Credentials::{
        CredUIPromptForWindowsCredentialsW, CredUnPackAuthenticationBufferW, CREDUI_INFOW,
        CREDUIWIN_ENUMERATE_CURRENT_USER,
    };
    use windows::Win32::Security::{
        LogonUserW, LOGON32_LOGON_INTERACTIVE, LOGON32_LOGON_UNLOCK, LOGON32_PROVIDER_DEFAULT,
    };
    use windows::Win32::System::Com::CoTaskMemFree;
    use windows::Win32::System::WinRT::{
        IUserConsentVerifierInterop, RoInitialize, RO_INIT_MULTITHREADED,
    };
    use windows::Win32::UI::WindowsAndMessaging::GetForegroundWindow;

    unsafe {
        let _ = RoInitialize(RO_INIT_MULTITHREADED);
    }

    let hwnd: HWND = unsafe { GetForegroundWindow() };

    // 1. Preferred: Windows Hello / PIN / Fingerprint / Face / Account Password via WinRT Interop
    if let Ok(avail_op) = UserConsentVerifier::CheckAvailabilityAsync() {
        if let Ok(UserConsentVerifierAvailability::Available) = avail_op.get() {
            if let Ok(interop) = factory::<UserConsentVerifier, IUserConsentVerifierInterop>() {
                let msg = HSTRING::from(reason);
                let op_res: windows::core::Result<IAsyncOperation<UserConsentVerificationResult>> =
                    unsafe { interop.RequestVerificationForWindowAsync(hwnd, &msg) };
                if let Ok(op) = op_res {
                    match op.get() {
                        Ok(UserConsentVerificationResult::Verified) => return Ok(()),
                        Ok(UserConsentVerificationResult::Canceled) => {
                            return Err(anyhow!("Windows authentication was canceled"))
                        }
                        Ok(other) => {
                            return Err(anyhow!("Windows authentication failed ({other:?})"))
                        }
                        Err(_) => {
                            // Fall through to Win32 CredUI fallback
                        }
                    }
                }
            }
        }
    }

    // 2. Fallback: Native Win32 Windows Security credential prompt + LogonUserW verification
    let title_w: Vec<u16> = "SSH Keeper Authentication\0".encode_utf16().collect();
    let msg_w: Vec<u16> = format!("{reason}\0").encode_utf16().collect();

    let mut ui_info = CREDUI_INFOW {
        cbSize: std::mem::size_of::<CREDUI_INFOW>() as u32,
        hwndParent: hwnd,
        pszMessageText: PCWSTR(msg_w.as_ptr()),
        pszCaptionText: PCWSTR(title_w.as_ptr()),
        hbmBanner: Default::default(),
    };

    let mut auth_pkg: u32 = 0;
    let mut out_buf: *mut std::ffi::c_void = std::ptr::null_mut();
    let mut out_size: u32 = 0;

    let err = unsafe {
        CredUIPromptForWindowsCredentialsW(
            Some(&mut ui_info),
            0,
            &mut auth_pkg,
            None,
            0,
            &mut out_buf,
            &mut out_size,
            None,
            CREDUIWIN_ENUMERATE_CURRENT_USER,
        )
    };

    if err == ERROR_CANCELLED.0 {
        return Err(anyhow!("System authentication was canceled"));
    }
    if err != 0 || out_buf.is_null() {
        return Err(anyhow!(
            "Failed to display Windows credential dialog (error code: {err})"
        ));
    }

    let mut user_buf = vec![0u16; 256];
    let mut user_len = user_buf.len() as u32;
    let mut domain_buf = vec![0u16; 256];
    let mut domain_len = domain_buf.len() as u32;
    let mut pass_buf = vec![0u16; 256];
    let mut pass_len = pass_buf.len() as u32;

    let unpack_res = unsafe {
        let slice = std::slice::from_raw_parts(out_buf as *const u8, out_size as usize);
        CredUnPackAuthenticationBufferW(
            Default::default(),
            slice.as_ptr() as *const std::ffi::c_void,
            slice.len() as u32,
            PWSTR(user_buf.as_mut_ptr()),
            &mut user_len,
            PWSTR(domain_buf.as_mut_ptr()),
            Some(&mut domain_len),
            PWSTR(pass_buf.as_mut_ptr()),
            &mut pass_len,
        )
    };

    unsafe {
        CoTaskMemFree(Some(out_buf));
    }

    if unpack_res.is_err() {
        return Err(anyhow!("Failed to unpack Windows credentials"));
    }

    let raw_user = utf16_cstr_to_string(&user_buf);
    let raw_domain = utf16_cstr_to_string(&domain_buf);
    let raw_pass = utf16_cstr_to_string(&pass_buf);

    // Zeroize raw password buffer immediately
    for c in &mut pass_buf {
        *c = 0;
    }

    // Split `DOMAIN\username` if CredUnPackAuthenticationBufferW returned combined format
    let (final_domain, final_user) = if let Some((d, u)) = raw_user.split_once('\\') {
        (d.to_string(), u.to_string())
    } else if !raw_domain.is_empty() {
        (raw_domain, raw_user)
    } else if raw_user.contains('@') {
        // UPN / Microsoft account format requires NULL domain
        (String::new(), raw_user)
    } else {
        (".".to_string(), raw_user)
    };

    let user_w: Vec<u16> = format!("{final_user}\0").encode_utf16().collect();
    let domain_w: Vec<u16> = format!("{final_domain}\0").encode_utf16().collect();
    let mut pass_w: Vec<u16> = format!("{raw_pass}\0").encode_utf16().collect();
    let domain_ptr = if final_domain.is_empty() {
        PCWSTR::null()
    } else {
        PCWSTR(domain_w.as_ptr())
    };

    let mut token = HANDLE::default();
    let mut logon_res = unsafe {
        LogonUserW(
            PCWSTR(user_w.as_ptr()),
            domain_ptr,
            PCWSTR(pass_w.as_ptr()),
            LOGON32_LOGON_INTERACTIVE,
            LOGON32_PROVIDER_DEFAULT,
            &mut token,
        )
    };

    // Fallback to LOGON32_LOGON_UNLOCK (works for cached Microsoft accounts & unlock credentials)
    if logon_res.is_err() {
        logon_res = unsafe {
            LogonUserW(
                PCWSTR(user_w.as_ptr()),
                domain_ptr,
                PCWSTR(pass_w.as_ptr()),
                LOGON32_LOGON_UNLOCK,
                LOGON32_PROVIDER_DEFAULT,
                &mut token,
            )
        };
    }

    for c in &mut pass_w {
        *c = 0;
    }

    match logon_res {
        Ok(()) => {
            unsafe {
                let _ = CloseHandle(token);
            }
            Ok(())
        }
        Err(e) => Err(anyhow!(
            "Windows account password verification failed ({})",
            e.code()
        )),
    }
}

#[cfg(target_os = "windows")]
fn utf16_cstr_to_string(buf: &[u16]) -> String {
    let end = buf.iter().position(|&c| c == 0).unwrap_or(buf.len());
    String::from_utf16_lossy(&buf[..end])
}

#[cfg(target_os = "macos")]
fn verify_macos_user(reason: &str) -> Result<()> {
    let user = std::env::var("USER").map_err(|_| anyhow!("Unable to determine macOS username"))?;
    let escaped_reason = reason.replace('\\', "\\\\").replace('"', "\\\"");
    let script = format!(
        "text returned of (display dialog \"{escaped_reason}\" with title \"SSH Keeper Authentication\" default answer \"\" with hidden answer)"
    );
    let out = Command::new("osascript")
        .args(["-e", &script])
        .output()
        .map_err(|e| anyhow!("Failed to open macOS authentication dialog: {e}"))?;
    if !out.status.success() {
        return Err(anyhow!("System authentication was canceled"));
    }
    let pw = String::from_utf8_lossy(&out.stdout)
        .trim_end_matches(['\r', '\n'])
        .to_string();

    let auth = Command::new("/usr/bin/dscl")
        .args(["/Local/Default", "-authonly", &user, &pw])
        .status()
        .map_err(|e| anyhow!("Failed to invoke macOS authentication service: {e}"))?;

    if auth.success() {
        Ok(())
    } else {
        Err(anyhow!("macOS account password verification failed"))
    }
}

#[cfg(all(unix, not(target_os = "macos")))]
fn verify_linux_user(_reason: &str) -> Result<()> {
    let user = std::env::var("USER").unwrap_or_else(|_| "root".to_string());

    // 1. Desktop environments with Polkit: triggers the native OS login password dialog.
    if has_graphical_session() {
        let status = Command::new("pkexec")
            .args(["--user", &user, "/bin/true"])
            .status();
        if let Ok(st) = status {
            if st.success() {
                return Ok(());
            }
            return Err(anyhow!("Linux system authentication failed or was canceled"));
        }
    }

    // 2. Fallback for terminal/CLI sessions without graphical polkit agent.
    let status = Command::new("sudo")
        .args(["-k", "-v"])
        .status()
        .map_err(|e| anyhow!("Failed to invoke system authenticator (pkexec/sudo): {e}"))?;
    if status.success() {
        Ok(())
    } else {
        Err(anyhow!("Linux account password verification failed"))
    }
}

#[cfg(all(unix, not(target_os = "macos")))]
fn has_graphical_session() -> bool {
    std::env::var("DISPLAY")
        .ok()
        .is_some_and(|v| !v.is_empty())
        || std::env::var("WAYLAND_DISPLAY")
            .ok()
            .is_some_and(|v| !v.is_empty())
}
