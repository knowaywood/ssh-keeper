use std::fs;
use std::path::{Path, PathBuf};

use anyhow::{anyhow, Context, Result};
use directories::BaseDirs;
use serde_json::{Map, Value};

const REMOTE_SSH_PATH_KEY: &str = "remote.SSH.path";

/// Locate the default VS Code `settings.json` path on Windows, macOS, or Linux.
pub fn default_vscode_settings_path() -> Result<PathBuf> {
    let base = BaseDirs::new().context("unable to determine user home/config directory")?;
    #[cfg(target_os = "macos")]
    {
        Ok(base
            .home_dir()
            .join("Library")
            .join("Application Support")
            .join("Code")
            .join("User")
            .join("settings.json"))
    }
    #[cfg(target_os = "windows")]
    {
        Ok(base
            .config_dir()
            .join("Code")
            .join("User")
            .join("settings.json"))
    }
    #[cfg(all(unix, not(target_os = "macos")))]
    {
        Ok(base
            .config_dir()
            .join("Code")
            .join("User")
            .join("settings.json"))
    }
}

/// Read the current `remote.SSH.path` value from VS Code's `settings.json`.
pub fn get_vscode_ssh_path(settings_path: &Path) -> Result<Option<String>> {
    if !settings_path.exists() {
        return Ok(None);
    }
    let map = load_settings_object(settings_path)?;
    Ok(map
        .get(REMOTE_SSH_PATH_KEY)
        .and_then(|v| v.as_str())
        .map(|s| s.to_string()))
}

/// Set `remote.SSH.path` to `wrapper_path` in VS Code's `settings.json`.
/// Returns the previous value (if any) so callers can persist it for clean restore.
pub fn bind_vscode_ssh(settings_path: &Path, wrapper_path: &Path) -> Result<Option<String>> {
    let mut map = if settings_path.exists() {
        load_settings_object(settings_path)?
    } else {
        Map::new()
    };

    let previous = map
        .get(REMOTE_SSH_PATH_KEY)
        .and_then(|v| v.as_str())
        .map(|s| s.to_string());

    let wrapper_str = wrapper_path
        .to_str()
        .ok_or_else(|| anyhow!("wrapper path is not valid UTF-8"))?;
    map.insert(
        REMOTE_SSH_PATH_KEY.to_string(),
        Value::String(wrapper_str.to_string()),
    );

    save_settings_object(settings_path, &map)?;
    Ok(previous)
}

/// Restore `remote.SSH.path` to `previous` (or remove the key if `None`).
pub fn unbind_vscode_ssh(settings_path: &Path, previous: Option<&str>) -> Result<()> {
    if !settings_path.exists() {
        return Ok(());
    }
    let mut map = load_settings_object(settings_path)?;
    match previous {
        Some(prev) if !prev.trim().is_empty() => {
            map.insert(
                REMOTE_SSH_PATH_KEY.to_string(),
                Value::String(prev.to_string()),
            );
        }
        _ => {
            map.remove(REMOTE_SSH_PATH_KEY);
        }
    }
    save_settings_object(settings_path, &map)
}

fn load_settings_object(path: &Path) -> Result<Map<String, Value>> {
    let raw =
        fs::read_to_string(path).with_context(|| format!("failed to read {}", path.display()))?;
    if raw.trim().is_empty() {
        return Ok(Map::new());
    }
    let cleaned = strip_jsonc(&raw);
    let value: Value = serde_json::from_str(&cleaned)
        .with_context(|| format!("failed to parse JSON in {}", path.display()))?;
    match value {
        Value::Object(map) => Ok(map),
        _ => Err(anyhow!("{} root is not a JSON object", path.display())),
    }
}

fn save_settings_object(path: &Path, map: &Map<String, Value>) -> Result<()> {
    if let Some(parent) = path.parent() {
        if !parent.exists() {
            fs::create_dir_all(parent)?;
        }
    }
    let serialized = serde_json::to_string_pretty(&Value::Object(map.clone()))?;
    fs::write(path, format!("{serialized}\n"))
        .with_context(|| format!("failed to write {}", path.display()))?;
    Ok(())
}

/// Update only a previously observed binding. Preserve JSONC comments, key
/// ordering, whitespace and unrelated values, including other copies of the path.
#[cfg(any(windows, test))]
pub(crate) fn migrate_binding(path: &Path, expected: &str, next: &Path) -> Result<()> {
    use std::{collections::HashMap, io::Write};
    let path = path.canonicalize()?;
    let raw = fs::read_to_string(&path)?;
    let clean = strip_jsonc(&raw);
    let fields: HashMap<String, &serde_json::value::RawValue> = serde_json::from_str(&clean)?;
    let value = fields
        .get(REMOTE_SSH_PATH_KEY)
        .context("VS Code binding removed")?
        .get();
    anyhow::ensure!(
        serde_json::from_str::<String>(value)? == expected,
        "VS Code binding changed"
    );
    let start = value.as_ptr() as usize - clean.as_ptr() as usize;
    let mut updated = raw.clone();
    updated.replace_range(start..start + value.len(), &serde_json::to_string(next)?);
    let mut temp =
        tempfile::NamedTempFile::new_in(path.parent().context("Invalid settings path")?)?;
    temp.write_all(updated.as_bytes())?;
    temp.as_file().sync_all()?;
    anyhow::ensure!(
        fs::read_to_string(&path)? == raw,
        "VS Code settings changed during migration"
    );
    temp.persist(&path)?;
    Ok(())
}

/// Keep byte offsets stable for targeted binding updates.
/// Strip `//` line comments, `/* ... */` block comments, and trailing commas from JSONC
/// (commonly found in VS Code `settings.json`).
fn strip_jsonc(input: &str) -> String {
    let chars: Vec<char> = input.chars().collect();
    let len = chars.len();
    let mut out = String::with_capacity(input.len());
    let mut i = 0;
    let mut in_string = false;
    let mut escape = false;

    while i < len {
        let c = chars[i];
        if in_string {
            out.push(c);
            if escape {
                escape = false;
            } else if c == '\\' {
                escape = true;
            } else if c == '"' {
                in_string = false;
            }
            i += 1;
            continue;
        }

        if c == '"' {
            in_string = true;
            out.push(c);
            i += 1;
            continue;
        }

        if c == '/' && i + 1 < len && chars[i + 1] == '/' {
            out.push_str("  ");
            i += 2;
            while i < len && chars[i] != '\n' {
                out.push_str(&"    "[..chars[i].len_utf8()]);
                i += 1;
            }
            continue;
        }

        if c == '/' && i + 1 < len && chars[i + 1] == '*' {
            let start = i;
            i += 2;
            while i + 1 < len && !(chars[i] == '*' && chars[i + 1] == '/') {
                i += 1;
            }
            i = (i + 2).min(len);
            for ch in &chars[start..i] {
                out.push_str(&"    "[..ch.len_utf8()]);
            }
            continue;
        }

        out.push(c);
        i += 1;
    }

    // Remove trailing commas before `}` or `]`.
    let out_chars: Vec<char> = out.chars().collect();
    let mut final_out = String::with_capacity(out.len());
    let mut j = 0;
    in_string = false;
    escape = false;
    while j < out_chars.len() {
        let c = out_chars[j];
        if in_string {
            final_out.push(c);
            if escape {
                escape = false;
            } else if c == '\\' {
                escape = true;
            } else if c == '"' {
                in_string = false;
            }
            j += 1;
            continue;
        }
        if c == '"' {
            in_string = true;
            final_out.push(c);
            j += 1;
            continue;
        }
        if c == ',' {
            let mut k = j + 1;
            while k < out_chars.len() && out_chars[k].is_whitespace() {
                k += 1;
            }
            if k < out_chars.len() && (out_chars[k] == '}' || out_chars[k] == ']') {
                final_out.push(' ');
                j += 1;
                continue;
            }
        }
        final_out.push(c);
        j += 1;
    }

    final_out
}

#[cfg(test)]
mod tests {
    use super::*;
    use tempfile::TempDir;

    #[test]
    fn bind_and_unbind_preserves_other_settings_and_handles_jsonc() {
        let dir = TempDir::new().unwrap();
        let settings = dir.path().join("settings.json");
        fs::write(
            &settings,
            r#"{
    // User comment
    "editor.fontSize": 14,
    "remote.SSH.path": "/usr/bin/ssh",
}
"#,
        )
        .unwrap();

        let prev = bind_vscode_ssh(&settings, Path::new("/opt/ssh-keeper-wrap")).unwrap();
        assert_eq!(prev.as_deref(), Some("/usr/bin/ssh"));
        assert_eq!(
            get_vscode_ssh_path(&settings).unwrap().as_deref(),
            Some("/opt/ssh-keeper-wrap")
        );

        unbind_vscode_ssh(&settings, prev.as_deref()).unwrap();
        assert_eq!(
            get_vscode_ssh_path(&settings).unwrap().as_deref(),
            Some("/usr/bin/ssh")
        );

        unbind_vscode_ssh(&settings, None).unwrap();
        assert_eq!(get_vscode_ssh_path(&settings).unwrap(), None);
    }
}
