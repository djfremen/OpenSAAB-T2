// SPDX-License-Identifier: MPL-2.0
//! Android FirmwareCatalog/Files/Store port. OS networking and pickers stay outside.
use crate::security::{hash, CARD_SIZE};
use serde_json::{json, Value};
use std::{
    fs,
    io::{Read, Write},
    path::{Path, PathBuf},
};
pub type Result<T> = std::result::Result<T, String>;
pub fn catalog() -> Value {
    serde_json::from_str(include_str!("../ui/firmware-catalog.json")).unwrap()
}
pub fn utc() -> String {
    time::OffsetDateTime::now_utc()
        .format(&time::format_description::well_known::Rfc3339)
        .unwrap()
}
pub fn unique() -> String {
    format!(
        "{}-{}",
        std::process::id(),
        time::OffsetDateTime::now_utc().unix_timestamp_nanos()
    )
}
pub fn atomic(p: &Path, b: &[u8]) -> Result<()> {
    fs::create_dir_all(p.parent().ok_or("Invalid destination")?)
        .map_err(|_| "Cannot create local folder")?;
    let tmp = p.with_extension(format!("{}.tmp", unique()));
    let result = (|| -> Result<()> {
        let mut opts = fs::OpenOptions::new();
        opts.create_new(true).write(true);
        #[cfg(unix)]
        {
            use std::os::unix::fs::OpenOptionsExt;
            opts.mode(0o600);
        }
        let mut f = opts
            .open(&tmp)
            .map_err(|_| "Cannot create temporary file")?;
        f.write_all(b)
            .and_then(|_| f.sync_all())
            .map_err(|_| "Cannot save file")?;
        fs::rename(&tmp, p).map_err(|_| "Cannot commit local file".to_owned())
    })();
    let _ = fs::remove_file(tmp);
    result
}
pub fn write_json(p: &Path, v: &Value) -> Result<()> {
    atomic(
        p,
        &serde_json::to_vec_pretty(v).map_err(|_| "Cannot encode metadata")?,
    )
}
pub fn read(p: &Path, max: usize) -> Result<Vec<u8>> {
    let meta = fs::symlink_metadata(p).map_err(|_| "Local file missing")?;
    if !meta.is_file() || meta.len() > max as u64 {
        return Err("Unexpected local file type or size".into());
    }
    let mut b = Vec::new();
    fs::File::open(p)
        .map_err(|_| "Cannot open file")?
        .take(max as u64 + 1)
        .read_to_end(&mut b)
        .map_err(|_| "Cannot read file")?;
    if b.len() > max {
        return Err("File exceeds limits".into());
    }
    Ok(b)
}
pub fn read_json(p: &Path) -> Result<Value> {
    serde_json::from_slice(&read(p, 16384)?).map_err(|_| "Invalid metadata".into())
}
fn id(s: &str) -> Result<()> {
    if s.is_empty()
        || s == "."
        || s == ".."
        || s.len() > 120
        || !s
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b"_.-".contains(&b))
    {
        Err("Invalid firmware selection".into())
    } else {
        Ok(())
    }
}
fn check_cancel(p: Option<&Path>) -> Result<()> {
    if p.is_some_and(Path::exists) {
        Err("Cancelled; current firmware preserved".into())
    } else {
        Ok(())
    }
}
fn stream<R: Read>(mut input: R, out: &Path, max: usize, cancel: Option<&Path>) -> Result<()> {
    let mut b = Vec::new();
    let mut block = [0u8; 65536];
    loop {
        check_cancel(cancel)?;
        let n = input
            .read(&mut block)
            .map_err(|_| "Invalid or truncated archive")?;
        if n == 0 {
            break;
        }
        if b.len() + n > max {
            return Err("File exceeds expected size".into());
        }
        b.extend_from_slice(&block[..n]);
    }
    check_cancel(cancel)?;
    atomic(out, &b)
}
pub fn extract(input: &Path, out: &Path, cancel: Option<&Path>) -> Result<()> {
    let data = read(input, 40 * 1024 * 1024)?;
    if data.starts_with(b"PK") {
        let mut zip =
            zip::ZipArchive::new(std::io::Cursor::new(data)).map_err(|_| "Invalid ZIP archive")?;
        if zip.len() > 32 {
            return Err("Too many archive entries".into());
        }
        let mut chosen = None;
        let mut expanded = 0u64;
        for i in 0..zip.len() {
            check_cancel(cancel)?;
            let e = zip.by_index(i).map_err(|_| "Invalid ZIP entry")?;
            let n = e.name().replace('\\', "/");
            if n.starts_with('/')
                || n.contains(':')
                || n.split('/').any(|s| s == "..")
                || e.is_symlink()
            {
                return Err("Unsafe archive path".into());
            }
            expanded = expanded.checked_add(e.size()).ok_or("Oversized archive")?;
            if e.size() > CARD_SIZE as u64 || expanded > CARD_SIZE as u64 + 1048576 {
                return Err("Oversized archive".into());
            }
            if !e.is_dir() && n.to_ascii_lowercase().ends_with(".bin") {
                if chosen.is_some() {
                    return Err("Choose a ZIP containing exactly one card BIN".into());
                }
                chosen = Some(i);
            }
        }
        let mut e = zip
            .by_index(chosen.ok_or("No card BIN in ZIP")?)
            .map_err(|_| "Cannot extract image")?;
        if e.size() != CARD_SIZE as u64 {
            return Err("This release requires one 32 MiB Tech 2 card image".into());
        }
        stream(&mut e, out, CARD_SIZE, cancel)?;
    } else {
        stream(std::io::Cursor::new(data), out, CARD_SIZE, cancel)?
    }
    validate_card(&read(out, CARD_SIZE)?)
}
pub fn validate_card(b: &[u8]) -> Result<()> {
    if b.len() != CARD_SIZE || !b.starts_with(b"T2  ") {
        Err("Select a 32 MiB Tech 2 card image (T2 header required)".into())
    } else {
        Ok(())
    }
}
fn entry(ident: &str) -> Result<Value> {
    catalog()["entries"]
        .as_array()
        .unwrap()
        .iter()
        .find(|e| e["id"] == ident)
        .cloned()
        .ok_or("Unknown catalog image".into())
}
pub fn state(root: &Path) -> Result<Value> {
    recover(root)?;
    let active = read_json(&root.join("firmware/active.json")).unwrap_or(
        json!({"id":"existing","label":"Existing card (preserved)","language":"unknown"}),
    );
    let mut library = vec![];
    let dir = root.join("firmware-library");
    if let Ok(list) = fs::read_dir(dir) {
        for e in list.flatten() {
            if let Ok(v) = read_json(&e.path().join("image.json")) {
                library.push(v);
            }
        }
    }
    library.sort_by_key(|v| v["label"].as_str().unwrap_or("").to_owned());
    let present: Vec<_> = ["eprom.bin", "opsys.dwn", "candi.bin", "card.bin"]
        .into_iter()
        .filter(|s| crate::embedded::validate_component(s, &root.join("firmware").join(s)).is_ok())
        .collect();
    Ok(json!({"active":active,"library":library,"present":present,"catalog":catalog()}))
}
fn finish(root: &Path, active: &Value) -> Result<()> {
    write_json(&root.join("firmware/active.json"), active)?;
    let _ = fs::remove_file(root.join("security-status.json"));
    fs::remove_file(root.join("firmware/card-change.json"))
        .map_err(|_| "Cannot finish firmware change")?;
    Ok(())
}
pub fn recover(root: &Path) -> Result<()> {
    let j = root.join("firmware/card-change.json");
    if !j.exists() {
        return Ok(());
    }
    let v = read_json(&j)?;
    let h = hash(&if root.join("firmware/card.bin").exists() {
        read(&root.join("firmware/card.bin"), CARD_SIZE)?
    } else {
        vec![]
    });
    if v["after_sha256"] == h {
        finish(root, &v["active"])
    } else if v["before_sha256"] == h {
        fs::remove_file(j).map_err(|_| "Cannot recover cancelled change".into())
    } else {
        Err("Interrupted image change needs recovery; keep preserved backups".into())
    }
}
pub fn activate(root: &Path, ident: &str, cancel: Option<&Path>) -> Result<Value> {
    id(ident)?;
    recover(root)?;
    require_space(root)?;
    let image_dir = root.join("firmware-library").join(ident);
    let info = read_json(&image_dir.join("image.json"))?;
    if info["runnable"] == false {
        return Err("Russian 140.500 does not boot with the current profile. Download kept; active card preserved.".into());
    }
    let source = read(&image_dir.join("original.bin"), CARD_SIZE)?;
    validate_card(&source)?;
    if info["sha256"] != hash(&source) {
        return Err("Library checksum mismatch; current card preserved".into());
    }
    if read_json(&root.join("firmware/active.json"))
        .ok()
        .is_some_and(|v| v["id"] == ident)
        && crate::embedded::validate_component("card.bin", &root.join("firmware/card.bin")).is_ok()
    {
        return Ok(
            json!({"message":"Selected software already active; working security data preserved"}),
        );
    }
    check_cancel(cancel)?;
    let card = root.join("firmware/card.bin");
    let previous = if card.exists() {
        read(&card, CARD_SIZE)?
    } else {
        vec![]
    };
    if !previous.is_empty() {
        let backup = root.join("firmware-library/backups").join(unique());
        atomic(&backup.join("card.bin"), &previous)?;
        if read(&backup.join("card.bin"), CARD_SIZE)? != previous {
            return Err("Backup verification failed".into());
        }
        if let Ok(v) = read_json(&root.join("firmware/active.json")) {
            write_json(&backup.join("active.json"), &v)?;
        }
    }
    let active = json!({"id":ident,"label":info["label"],"language":info["language"],"sha256_at_activation":hash(&source),"activated_utc":utc()});
    check_cancel(cancel)?;
    write_json(
        &root.join("firmware/card-change.json"),
        &json!({"before_sha256":hash(&previous),"after_sha256":hash(&source),"active":active}),
    )?;
    // Non-cancellable commit after durable intent. Recovery finishes metadata.
    atomic(&card, &source)?;
    finish(root, &active)?;
    Ok(json!({"message":"Diagnostic software selected","active":active}))
}
pub fn require_space(root: &Path) -> Result<()> {
    fs::create_dir_all(root).map_err(|_| "Cannot prepare local storage")?;
    #[cfg(unix)]
    {
        use std::os::unix::ffi::OsStrExt;
        let path = std::ffi::CString::new(root.as_os_str().as_bytes())
            .map_err(|_| "Invalid storage path")?;
        let mut stat: libc::statvfs = unsafe { std::mem::zeroed() };
        if unsafe { libc::statvfs(path.as_ptr(), &mut stat) } != 0 {
            return Err("Cannot check available storage".into());
        }
        if (stat.f_bavail as u64).saturating_mul(stat.f_frsize as u64) < 100 * 1024 * 1024 {
            return Err(
                "At least 100 MiB of free storage is required; existing software is preserved"
                    .into(),
            );
        }
    }
    Ok(())
}
pub fn install(
    root: &Path,
    input: &Path,
    kind: &str,
    selection: Option<&str>,
    cancel: Option<&Path>,
) -> Result<Value> {
    require_space(root)?;
    if kind != "card.bin" {
        check_cancel(cancel)?;
        crate::embedded::validate_component(kind, input)?;
        let b = read(input, 1024 * 1024)?;
        let dest = root.join("firmware").join(kind);
        if dest.exists() {
            atomic(
                &root
                    .join("firmware-library/support-backups")
                    .join(format!("{}-{kind}", unique())),
                &read(&dest, 1024 * 1024)?,
            )?;
        }
        check_cancel(cancel)?;
        atomic(&dest, &b)?;
        return Ok(json!({"message":format!("Imported {kind}")}));
    }
    let stage = root.join("firmware").join(format!(".image-{}", unique()));
    fs::create_dir_all(stage.parent().unwrap()).map_err(|_| "Cannot create setup folder")?;
    let result = (|| {
        let catalog_entry = selection.map(entry).transpose()?;
        if let Some(e) = &catalog_entry {
            let b = read(input, 40 * 1024 * 1024)?;
            if b.len() as u64 != e["download_bytes"].as_u64().unwrap()
                || hash(&b) != e["zip_sha256"].as_str().unwrap()
            {
                return Err("Download checksum mismatch; current card preserved".into());
            }
        }
        extract(input, &stage, cancel)?;
        let image = read(&stage, CARD_SIZE)?;
        let sha = hash(&image);
        if catalog_entry
            .as_ref()
            .is_some_and(|e| e["image_sha256"] != sha)
        {
            return Err("Extracted image checksum mismatch; current card preserved".into());
        }
        let known = catalog_entry.or_else(|| {
            catalog()["entries"]
                .as_array()
                .unwrap()
                .iter()
                .find(|e| e["image_sha256"] == sha)
                .cloned()
        });
        let ident = known
            .as_ref()
            .and_then(|e| e["id"].as_str())
            .map(str::to_owned)
            .unwrap_or(format!("import-{sha}"));
        let info = json!({"id":ident,"label":known.as_ref().map(|e|e["label"].clone()).unwrap_or(json!("Imported diagnostic card")),"language":known.as_ref().map(|e|e["language"].clone()).unwrap_or(json!("unknown")),"runnable":known.as_ref().map(|e|e["runnable"].clone()).unwrap_or(json!(true)),"sha256":sha});
        let original = root
            .join("firmware-library")
            .join(&ident)
            .join("original.bin");
        if original.exists() {
            if read(&original, CARD_SIZE)? != image {
                return Err("Immutable library image changed".into());
            }
        } else {
            check_cancel(cancel)?;
            atomic(&original, &image)?;
        }
        write_json(&original.parent().unwrap().join("image.json"), &info)?;
        activate(root, &ident, cancel)
    })();
    let _ = fs::remove_file(stage);
    result
}
#[cfg(test)]
mod tests;
