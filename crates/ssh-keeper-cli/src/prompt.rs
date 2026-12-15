use std::process::Command;

use anyhow::{anyhow, Result};

/// Prompt the user for a password using a native OS dialog (for non-TTY callers like VS Code),
/// falling back to a TTY password prompt when running in an interactive terminal.
pub fn prompt_password(title: &str, message: &str) -> Result<Option<String>> {
    #[cfg(target_os = "macos")]
    {
        if let Ok(res) = macos_password_dialog(title, message) {
            return Ok(res);
        }
    }

    #[cfg(target_os = "windows")]
    {
        if let Ok(res) = windows_password_dialog(title, message) {
            return Ok(res);
        }
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        if let Ok(res) = linux_password_dialog(title, message) {
            return Ok(res);
        }
    }

    // Fallback: interactive terminal prompt
    eprint!("[ssh-keeper] {message}: ");
    match rpassword::read_password() {
        Ok(pw) if !pw.is_empty() => Ok(Some(pw)),
        Ok(_) => Ok(None),
        Err(e) => Err(anyhow!("failed to prompt for password: {e}")),
    }
}

/// Prompt the user for a yes/no confirmation (e.g. first-time SSH host key fingerprint).
pub fn prompt_yes_no(title: &str, message: &str) -> Result<bool> {
    #[cfg(target_os = "macos")]
    {
        let script = format!(
            "button returned of (display dialog \"{}\" with title \"{}\" buttons {{\"No\", \"Yes\"}} default button \"No\")",
            escape_applescript(message),
            escape_applescript(title)
        );
        if let Ok(out) = Command::new("osascript").args(["-e", &script]).output() {
            if out.status.success() {
                let text = String::from_utf8_lossy(&out.stdout);
                return Ok(text.trim().eq_ignore_ascii_case("yes"));
            }
            return Ok(false);
        }
    }

    #[cfg(target_os = "windows")]
    {
        let ps = format!(
            "Add-Type -AssemblyName System.Windows.Forms; \
             $r = [System.Windows.Forms.MessageBox]::Show('{}', '{}', 'YesNo', 'Question', 'Button2'); \
             if ($r -eq 'Yes') {{ Write-Output 'yes' }} else {{ Write-Output 'no' }}",
            escape_powershell(message),
            escape_powershell(title)
        );
        if let Ok(out) = Command::new("powershell")
            .args(["-NoProfile", "-Command", &ps])
            .output()
        {
            if out.status.success() {
                return Ok(String::from_utf8_lossy(&out.stdout)
                    .trim()
                    .eq_ignore_ascii_case("yes"));
            }
        }
    }

    #[cfg(all(unix, not(target_os = "macos")))]
    {
        if has_display() {
            if let Ok(status) = Command::new("zenity")
                .args([
                    "--question",
                    "--default-cancel",
                    "--title",
                    title,
                    "--text",
                    message,
                ])
                .status()
            {
                return Ok(status.success());
            }
            if let Ok(status) = Command::new("kdialog")
                .args(["--title", title, "--defaultno", "--yesno", message])
                .status()
            {
                return Ok(status.success());
            }
        }
    }

    Ok(false)
}

#[cfg(target_os = "macos")]
fn macos_password_dialog(title: &str, message: &str) -> Result<Option<String>> {
    let script = format!(
        "text returned of (display dialog \"{}\" with title \"{}\" default answer \"\" with hidden answer)",
        escape_applescript(message),
        escape_applescript(title)
    );
    let out = Command::new("osascript").args(["-e", &script]).output()?;
    if out.status.success() {
        let pw = String::from_utf8_lossy(&out.stdout)
            .trim_end_matches(['\r', '\n'])
            .to_string();
        Ok(Some(pw))
    } else {
        Ok(None)
    }
}

#[cfg(target_os = "macos")]
fn escape_applescript(s: &str) -> String {
    s.replace('\\', "\\\\").replace('"', "\\\"")
}

#[cfg(target_os = "windows")]
fn windows_password_dialog(title: &str, message: &str) -> Result<Option<String>> {
    let ps = format!(
        r#"
Add-Type -AssemblyName System.Windows.Forms
Add-Type -AssemblyName System.Drawing
$form = New-Object System.Windows.Forms.Form
$form.Text = '{}'
$form.Size = New-Object System.Drawing.Size(420,175)
$form.StartPosition = 'CenterScreen'
$form.TopMost = $true
$label = New-Object System.Windows.Forms.Label
$label.Location = New-Object System.Drawing.Point(14,16)
$label.Size = New-Object System.Drawing.Size(380,40)
$label.Text = '{}'
$form.Controls.Add($label)
$tb = New-Object System.Windows.Forms.TextBox
$tb.Location = New-Object System.Drawing.Point(14,62)
$tb.Size = New-Object System.Drawing.Size(376,24)
$tb.UseSystemPasswordChar = $true
$form.Controls.Add($tb)
$ok = New-Object System.Windows.Forms.Button
$ok.Location = New-Object System.Drawing.Point(224,100)
$ok.Size = New-Object System.Drawing.Size(80,28)
$ok.Text = 'OK'
$ok.DialogResult = [System.Windows.Forms.DialogResult]::OK
$form.AcceptButton = $ok
$form.Controls.Add($ok)
$cancel = New-Object System.Windows.Forms.Button
$cancel.Location = New-Object System.Drawing.Point(310,100)
$cancel.Size = New-Object System.Drawing.Size(80,28)
$cancel.Text = 'Cancel'
$cancel.DialogResult = [System.Windows.Forms.DialogResult]::Cancel
$form.CancelButton = $cancel
$form.Controls.Add($cancel)
$form.Add_Shown({{ $tb.Select() }})
if ($form.ShowDialog() -eq [System.Windows.Forms.DialogResult]::OK) {{
    [Console]::Out.Write($tb.Text)
    exit 0
}} else {{
    exit 1
}}
"#,
        escape_powershell(title),
        escape_powershell(message)
    );

    let out = Command::new("powershell")
        .args(["-NoProfile", "-STA", "-Command", &ps])
        .output()?;
    if out.status.success() {
        Ok(Some(String::from_utf8_lossy(&out.stdout).to_string()))
    } else {
        Ok(None)
    }
}

#[cfg(target_os = "windows")]
fn escape_powershell(s: &str) -> String {
    s.replace('\'', "''")
}

#[cfg(all(unix, not(target_os = "macos")))]
fn has_display() -> bool {
    std::env::var("DISPLAY")
        .ok()
        .is_some_and(|v| !v.is_empty() && v != "ssh-keeper:0")
        || std::env::var("WAYLAND_DISPLAY")
            .ok()
            .is_some_and(|v| !v.is_empty())
}

#[cfg(all(unix, not(target_os = "macos")))]
fn linux_password_dialog(title: &str, message: &str) -> Result<Option<String>> {
    if !has_display() {
        return Err(anyhow!("no graphical display"));
    }

    if let Ok(out) = Command::new("zenity")
        .args([
            "--entry",
            "--hide-text",
            "--title",
            title,
            "--text",
            message,
        ])
        .output()
    {
        if out.status.success() {
            let pw = String::from_utf8_lossy(&out.stdout)
                .trim_end_matches(['\r', '\n'])
                .to_string();
            return Ok(Some(pw));
        }
        return Ok(None);
    }

    if let Ok(out) = Command::new("kdialog")
        .args(["--title", title, "--password", message])
        .output()
    {
        if out.status.success() {
            let pw = String::from_utf8_lossy(&out.stdout)
                .trim_end_matches(['\r', '\n'])
                .to_string();
            return Ok(Some(pw));
        }
        return Ok(None);
    }

    Err(anyhow!("no supported Linux dialog helper (zenity/kdialog)"))
}
