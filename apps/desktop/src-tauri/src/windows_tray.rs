//! Windows idle mode. Entered before Tauri, Tokio and WebView2 are initialized.
//! The foreground app takes ownership of the icon by signalling the session
//! event. Its own tray menu stays in charge while the editor/updater is open.
use std::{
    io,
    os::windows::io::{AsRawHandle, FromRawHandle, OwnedHandle},
    process::Command,
    ptr,
    sync::Mutex,
};
use tray_icon::{
    menu::{Menu, MenuEvent, MenuItem},
    Icon, MouseButton, TrayIconBuilder, TrayIconEvent,
};
use windows_sys::{
    core::w,
    Win32::{
        Foundation::{GetLastError, ERROR_ALREADY_EXISTS, WAIT_FAILED, WAIT_OBJECT_0},
        System::Threading::{CreateEventW, SetEvent, INFINITE},
        UI::WindowsAndMessaging::{
            DispatchMessageW, MsgWaitForMultipleObjectsEx, PeekMessageW, TranslateMessage, MSG,
            MWMO_INPUTAVAILABLE, PM_REMOVE, QS_ALLINPUT, WM_QUIT,
        },
    },
};

// The event is scoped to the current interactive Windows session. A second
// --tray invocation sees an existing owner and leaves it alone.
fn ownership() -> io::Result<(OwnedHandle, bool)> {
    #[cfg(not(test))]
    let name = w!("Local\\io.ssh-keeper.desktop.tray");
    #[cfg(test)]
    let name = w!("Local\\io.ssh-keeper.desktop.tray.test");
    // SAFETY: the name is a static NUL-terminated string. CreateEventW returns
    // a new owned handle even when it opens an existing event.
    unsafe {
        let event = CreateEventW(ptr::null(), 1, 0, name);
        if event.is_null() {
            return Err(io::Error::last_os_error());
        }
        let existing = GetLastError() == ERROR_ALREADY_EXISTS;
        Ok((OwnedHandle::from_raw_handle(event), existing))
    }
}

#[derive(Default)]
pub struct Foreground(Mutex<Option<OwnedHandle>>);

impl Foreground {
    pub fn claim() -> io::Result<Self> {
        let (event, existing) = ownership()?;
        // SAFETY: event stays alive until after SetEvent returns.
        if existing && unsafe { SetEvent(event.as_raw_handle()) } == 0 {
            return Err(io::Error::last_os_error());
        }
        Ok(Self(Mutex::new(Some(event))))
    }

    pub fn handoff(&self) -> io::Result<()> {
        let mut handle = self.0.lock().unwrap_or_else(|e| e.into_inner());
        if handle.is_none() {
            return Err(io::Error::other("Native tray unavailable"));
        }
        let exe = std::env::current_exe()?;
        drop(handle.take());
        if let Err(err) = Command::new(exe).arg("--tray").spawn() {
            *handle = Self::claim()?.0.into_inner().unwrap_or_default();
            return Err(err);
        }
        Ok(())
    }
}

pub fn run() -> Result<(), Box<dyn std::error::Error>> {
    let (event, existing) = ownership()?;
    if existing {
        return Ok(());
    }
    let show = MenuItem::new("Open SSH Keeper", true, None);
    let quit = MenuItem::new("Quit", true, None);
    let menu = Menu::with_items(&[&show, &quit])?;
    // Resource ID used by tauri-build for the application icon.
    let icon = Icon::from_resource(32512, Some((32, 32)))?;
    let _tray = TrayIconBuilder::new()
        .with_tooltip("SSH Keeper")
        .with_icon(icon)
        .with_menu(Box::new(menu))
        .with_menu_on_left_click(false)
        .build()?;

    let handle = event.as_raw_handle();
    let mut opening: Option<std::process::Child> = None;
    loop {
        // SAFETY: handle refers to the live event above. The current thread
        // owns the icon and dispatches messages for its own hidden window.
        unsafe {
            match MsgWaitForMultipleObjectsEx(
                1,
                &handle,
                INFINITE,
                QS_ALLINPUT,
                MWMO_INPUTAVAILABLE,
            ) {
                WAIT_OBJECT_0 => return Ok(()),
                WAIT_FAILED => return Err(io::Error::last_os_error().into()),
                _ => {}
            }
            let mut message = MSG::default();
            while PeekMessageW(&mut message, ptr::null_mut(), 0, 0, PM_REMOVE) != 0 {
                if message.message == WM_QUIT {
                    return Ok(());
                }
                TranslateMessage(&message);
                DispatchMessageW(&message);
            }
        }
        let mut open = false;
        for action in MenuEvent::receiver().try_iter() {
            if action.id() == quit.id() {
                return Ok(());
            }
            open |= action.id() == show.id();
        }
        for action in TrayIconEvent::receiver().try_iter() {
            open |= matches!(
                action,
                TrayIconEvent::DoubleClick {
                    button: MouseButton::Left,
                    ..
                }
            );
        }
        if open {
            if let Some(child) = opening.as_mut() {
                if child.try_wait()?.is_none() {
                    continue;
                }
            }
            // Keep the tray alive until the new process actually reaches setup.
            opening = Some(Command::new(std::env::current_exe()?).spawn()?);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use windows_sys::Win32::{Foundation::WAIT_TIMEOUT, System::Threading::WaitForSingleObject};

    #[test]
    fn duplicate_start_is_silent_and_foreground_releases_tray() {
        let (first, exists) = ownership().unwrap();
        assert!(!exists);
        run().unwrap(); // --tray while another tray is present
                        // SAFETY: first stays open during both nonblocking checks.
        assert_eq!(
            unsafe { WaitForSingleObject(first.as_raw_handle(), 0) },
            WAIT_TIMEOUT
        );
        let foreground = Foreground::claim().unwrap();
        assert_eq!(
            unsafe { WaitForSingleObject(first.as_raw_handle(), 0) },
            WAIT_OBJECT_0
        );
        drop(first);
        assert!(ownership().unwrap().1);
        drop(foreground);
        assert!(!ownership().unwrap().1);
    }
}
