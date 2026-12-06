use super::*;
use zip::{write::SimpleFileOptions, CompressionMethod};
struct Temp(PathBuf);
impl Temp {
    fn new() -> Self {
        let p = std::env::temp_dir().join(format!("ios-firmware-{}", unique()));
        fs::create_dir_all(&p).unwrap();
        Self(p)
    }
}
impl Drop for Temp {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}
fn card() -> Vec<u8> {
    let mut b = vec![0; CARD_SIZE];
    b[..4].copy_from_slice(b"T2  ");
    b[crate::security::OFFSET..crate::security::OFFSET + 714].fill(255);
    b
}
fn zip_file(p: &Path, names: &[&str], bytes: &[u8]) {
    let mut z = zip::ZipWriter::new(fs::File::create(p).unwrap());
    for name in names {
        z.start_file(
            *name,
            SimpleFileOptions::default().compression_method(CompressionMethod::Deflated),
        )
        .unwrap();
        z.write_all(bytes).unwrap();
    }
    z.finish().unwrap();
}
#[test]
fn catalog_matches_android_languages_and_blocked_image() {
    let c = catalog();
    assert_eq!(c["languages"].as_array().unwrap().len(), 9);
    assert_eq!(c["entries"].as_array().unwrap().len(), 11);
    for l in c["languages"].as_array().unwrap() {
        assert!(c["entries"]
            .as_array()
            .unwrap()
            .iter()
            .any(|e| e["language"] == l["code"] && e["runnable"] == true));
    }
    assert!(
        !entry("tech2win_card_saab_v140.500_ru").unwrap()["runnable"]
            .as_bool()
            .unwrap()
    );
}
#[test]
fn zip_raw_and_cancelled_switch_preserve_original_and_working_card() {
    let d = Temp::new();
    let input = d.0.join("card.zip");
    let out = d.0.join("out.bin");
    let b = card();
    zip_file(&input, &["folder/card.bin"], &b);
    extract(&input, &out, None).unwrap();
    assert_eq!(read(&out, CARD_SIZE).unwrap(), b);
    let result = install(&d.0, &input, "card.bin", None, None).unwrap();
    let ident = result["active"]["id"].as_str().unwrap();
    let original =
        d.0.join("firmware-library")
            .join(ident)
            .join("original.bin");
    assert_eq!(read(&original, CARD_SIZE).unwrap(), b);
    let mut working = b.clone();
    working[crate::security::OFFSET] = 0xb1;
    atomic(&d.0.join("firmware/card.bin"), &working).unwrap();
    activate(&d.0, ident, None).unwrap();
    assert_eq!(
        read(&d.0.join("firmware/card.bin"), CARD_SIZE).unwrap(),
        working
    );
    let cancel = d.0.join("cancel");
    fs::write(&cancel, b"").unwrap();
    assert!(install(&d.0, &out, "card.bin", None, Some(&cancel)).is_err());
    assert_eq!(
        read(&d.0.join("firmware/card.bin"), CARD_SIZE).unwrap(),
        working
    );
    assert_eq!(read(&original, CARD_SIZE).unwrap(), b);
}
#[test]
fn unsafe_multiple_and_truncated_archives_rejected() {
    let d = Temp::new();
    let p = d.0.join("bad.zip");
    let out = d.0.join("out.bin");
    let b = card();
    for name in [
        "../escape.bin",
        "/escape.bin",
        "C:/escape.bin",
        "a\\..\\escape.bin",
    ] {
        zip_file(&p, &[name], &b);
        assert!(extract(&p, &out, None).is_err());
    }
    zip_file(&p, &["one.bin", "two.bin"], &b[..4]);
    assert!(extract(&p, &out, None).is_err());
    zip_file(&p, &["one.bin"], &b[..64]);
    assert!(extract(&p, &out, None).is_err());
    assert!(!d.0.join("escape.bin").exists());
}
#[test]
fn journal_finishes_metadata_after_card_commit() {
    let d = Temp::new();
    let b = card();
    atomic(&d.0.join("firmware/card.bin"), &b).unwrap();
    write_json(&d.0.join("firmware/card-change.json"),&json!({"before_sha256":"different","after_sha256":hash(&b),"active":{"id":"recovered","label":"Recovered","language":"en"}})).unwrap();
    recover(&d.0).unwrap();
    assert_eq!(
        read_json(&d.0.join("firmware/active.json")).unwrap()["id"],
        "recovered"
    );
    assert!(!d.0.join("firmware/card-change.json").exists());
}
#[test]
fn downloaded_checksum_failure_does_not_activate() {
    let d = Temp::new();
    let b = card();
    atomic(&d.0.join("firmware/card.bin"), &b).unwrap();
    let input = d.0.join("download.zip");
    fs::write(&input, b"wrong response").unwrap();
    assert!(install(
        &d.0,
        &input,
        "card.bin",
        Some("tech2win_card_saab_nao_v9.250_en"),
        None
    )
    .is_err());
    assert_eq!(read(&d.0.join("firmware/card.bin"), CARD_SIZE).unwrap(), b);
}

#[test]
fn corrupt_zip_crc_is_rejected_without_changing_active_card() {
    let d = Temp::new();
    let p = d.0.join("bad.zip");
    let b = card();
    atomic(&d.0.join("firmware/card.bin"), &b).unwrap();
    zip_file(&p, &["card.bin"], &b);
    let mut archive = fs::read(&p).unwrap();
    for (signature, offset) in [(b"PK\x03\x04", 14usize), (b"PK\x01\x02", 16usize)] {
        let position = archive.windows(4).position(|w| w == signature).unwrap();
        archive[position + offset] ^= 1;
    }
    fs::write(&p, &archive).unwrap();
    assert!(install(&d.0, &p, "card.bin", None, None).is_err());
    assert_eq!(read(&d.0.join("firmware/card.bin"), CARD_SIZE).unwrap(), b);
}
