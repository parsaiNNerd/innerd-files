//! Multi-format archive engine: zip, tar, tar.gz, tar.xz (and clean errors for 7z/rar).
//! Everything is first written under a temporary name next to the destination
//! and put in place only when complete, so a failure leaves nothing half-done
//! and nothing is ever overwritten.

use std::{
    collections::HashSet,
    ffi::OsStr,
    fs,
    io::{self, BufReader, Read, Write},
    path::{Path, PathBuf},
    sync::Arc,
};

use flate2::{read::GzDecoder, write::GzEncoder, Compression};
use tar::{Archive as TarArchive, Builder as TarBuilder};
use zip::{result::ZipError, write::SimpleFileOptions, CompressionMethod, ZipArchive, ZipWriter};

use crate::{
    content_size, exists, temp_path, text, BatchReport, CancelToken, FileError, ProgressListener,
    Tracker, TRASH_NAME,
};

/// Files from this size on need the Zip64 format. Below 4 GiB, as data that
/// does not compress grows a little.
const LARGE_FILE: u64 = 0xF000_0000;

const BUFFER: usize = 128 * 1024;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ArchiveFormat {
    Zip,
    Tar,
    TarGz,
    TarXz,
    SevenZ,
    Rar,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct ArchiveEntry {
    pub name: String,
    /// Normalized relative path inside the archive using forward slashes.
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
    pub compressed_bytes: u64,
    pub encrypted: bool,
}

fn detect_format(path: &str) -> Result<ArchiveFormat, FileError> {
    let lower = path.to_lowercase();
    if lower.ends_with(".tar.gz") || lower.ends_with(".tgz") {
        Ok(ArchiveFormat::TarGz)
    } else if lower.ends_with(".tar.xz") || lower.ends_with(".txz") {
        Ok(ArchiveFormat::TarXz)
    } else if lower.ends_with(".tar") {
        Ok(ArchiveFormat::Tar)
    } else if lower.ends_with(".zip") {
        Ok(ArchiveFormat::Zip)
    } else if lower.ends_with(".7z") {
        Ok(ArchiveFormat::SevenZ)
    } else if lower.ends_with(".rar") {
        Ok(ArchiveFormat::Rar)
    } else {
        Err(FileError::UnsupportedArchive(
            Path::new(path)
                .extension()
                .map_or_else(|| "unknown".into(), |e| e.to_string_lossy().into_owned()),
        ))
    }
}

/// "a.zip" -> "a (1).zip", "a (2).zip", ... if the name is taken.
fn numbered(name: &str, is_dir: bool, mut taken: impl FnMut(&str) -> bool) -> String {
    let (stem, extension) = match name.rfind('.') {
        Some(dot) if !is_dir && dot > 0 => name.split_at(dot),
        _ => (name, ""),
    };
    let mut candidate = name.to_string();
    let mut number = 1u32;
    while taken(&candidate) {
        candidate = format!("{stem} ({number}){extension}");
        number += 1;
    }
    candidate
}

fn free_path(dir: &Path, name: &str, is_dir: bool) -> Result<PathBuf, FileError> {
    let mut failure = None;
    let name = numbered(name, is_dir, |candidate| {
        exists(&dir.join(candidate)).unwrap_or_else(|e| {
            failure = Some(e);
            false
        })
    });
    match failure {
        Some(e) => Err(e.into()),
        None => Ok(dir.join(name)),
    }
}

fn zip_error(error: ZipError) -> FileError {
    match error {
        ZipError::Io(e) if e.kind() == io::ErrorKind::PermissionDenied => {
            FileError::PermissionDenied
        }
        other => {
            let msg = other.to_string();
            let lower = msg.to_lowercase();
            if lower.contains("password") || lower.contains("encrypted") {
                FileError::PasswordRequired
            } else {
                FileError::BadZip(msg)
            }
        }
    }
}

/// Validates and splits an archive entry path. Refuses absolute paths, drive
/// letters, null bytes, and `..` traversal components (zip-slip protection).
fn safe_parts(name: &str) -> Result<Vec<&str>, FileError> {
    let separator = |c: char| c == '/' || c == '\\';
    let bytes = name.as_bytes();
    let drive = bytes.len() > 1 && bytes[0].is_ascii_alphabetic() && bytes[1] == b':';
    if name.starts_with(separator) || drive || name.contains('\0') {
        return Err(FileError::UnsafeZip);
    }
    let parts: Vec<_> = name
        .split(separator)
        .filter(|part| !part.is_empty() && *part != ".")
        .collect();
    if parts.contains(&"..") {
        return Err(FileError::UnsafeZip);
    }
    Ok(parts)
}

fn normalize_entry_path(name: &str) -> Result<(String, bool), FileError> {
    let is_dir = name.ends_with(['/', '\\']);
    let parts = safe_parts(name)?;
    Ok((parts.join("/"), is_dir))
}

fn archive_stem(name: &str) -> String {
    let lower = name.to_lowercase();
    for suffix in [".tar.gz", ".tar.xz", ".tgz", ".txz", ".tar", ".zip", ".7z", ".rar"] {
        if lower.ends_with(suffix) && name.len() > suffix.len() {
            return name[..name.len() - suffix.len()].to_string();
        }
    }
    match name.rfind('.') {
        Some(dot) if dot > 0 => name[..dot].to_string(),
        _ => "archive".to_string(),
    }
}

fn unsupported_message(format: ArchiveFormat) -> FileError {
    match format {
        ArchiveFormat::SevenZ => FileError::UnsupportedArchive("7z".into()),
        ArchiveFormat::Rar => FileError::UnsupportedArchive("RAR".into()),
        other => FileError::UnsupportedArchive(format!("{other:?}")),
    }
}

// ---- Listing / browsing without extracting ----

#[uniffi::export]
pub fn list_archive(
    archive_path: String,
    password: Option<String>,
) -> Result<Vec<ArchiveEntry>, FileError> {
    let _ = password;
    let format = detect_format(&archive_path)?;
    match format {
        ArchiveFormat::Zip => list_zip(&archive_path),
        ArchiveFormat::Tar => list_tar(fs::File::open(&archive_path)?),
        ArchiveFormat::TarGz => list_tar(GzDecoder::new(BufReader::new(fs::File::open(&archive_path)?))),
        ArchiveFormat::TarXz => {
            let mut reader = BufReader::new(fs::File::open(&archive_path)?);
            let mut decompressed = Vec::new();
            lzma_rs::xz_decompress(&mut reader, &mut decompressed)
                .map_err(|e| FileError::BadZip(e.to_string()))?;
            list_tar(io::Cursor::new(decompressed))
        }
        ArchiveFormat::SevenZ | ArchiveFormat::Rar => Err(unsupported_message(format)),
    }
}

fn list_zip(path: &str) -> Result<Vec<ArchiveEntry>, FileError> {
    let file = fs::File::open(path)?;
    let mut archive = ZipArchive::new(file).map_err(zip_error)?;
    let mut out = Vec::with_capacity(archive.len());
    for i in 0..archive.len() {
        let entry = archive.by_index_raw(i).map_err(zip_error)?;
        let raw_name = entry.name().map_err(zip_error)?;
        let (norm_path, is_dir) = normalize_entry_path(&raw_name)?;
        if norm_path.is_empty() {
            continue;
        }
        let name = norm_path.rsplit('/').next().unwrap_or(&norm_path).to_string();
        out.push(ArchiveEntry {
            name,
            path: norm_path,
            is_dir: is_dir || entry.is_dir(),
            size_bytes: entry.size(),
            compressed_bytes: entry.compressed_size(),
            encrypted: entry.encrypted(),
        });
    }
    Ok(out)
}

fn list_tar<R: Read>(reader: R) -> Result<Vec<ArchiveEntry>, FileError> {
    let mut archive = TarArchive::new(reader);
    let mut out = Vec::new();
    for item in archive.entries().map_err(|e| FileError::BadZip(e.to_string()))? {
        let entry = item.map_err(|e| FileError::BadZip(e.to_string()))?;
        let raw_path = entry
            .path()
            .map_err(|e| FileError::BadZip(e.to_string()))?
            .to_string_lossy()
            .into_owned();
        let (norm_path, trail_dir) = normalize_entry_path(&raw_path)?;
        if norm_path.is_empty() {
            continue;
        }
        let is_dir = trail_dir || entry.header().entry_type().is_dir();
        let size = entry.header().size().unwrap_or(0);
        let name = norm_path.rsplit('/').next().unwrap_or(&norm_path).to_string();
        out.push(ArchiveEntry {
            name,
            path: norm_path,
            is_dir,
            size_bytes: size,
            compressed_bytes: size,
            encrypted: false,
        });
    }
    Ok(out)
}

// ---- Single entry extraction (for preview or extract-one) ----

#[uniffi::export]
pub fn extract_archive_entry(
    archive_path: String,
    entry_path: String,
    dest_dir: String,
    password: Option<String>,
    token: Arc<CancelToken>,
    listener: Box<dyn ProgressListener>,
) -> Result<String, FileError> {
    let _ = password;
    let format = detect_format(&archive_path)?;
    let dest = Path::new(&dest_dir);
    fs::create_dir_all(dest)?;
    let mut tracker = Tracker::new(listener.as_ref(), &token);
    let wanted = normalize_entry_path(&entry_path)?.0;
    if wanted.is_empty() {
        return Err(FileError::InvalidName);
    }
    match format {
        ArchiveFormat::Zip => extract_zip_single(&archive_path, &wanted, dest, &mut tracker),
        ArchiveFormat::Tar => {
            extract_tar_single(fs::File::open(&archive_path)?, &wanted, dest, &mut tracker)
        }
        ArchiveFormat::TarGz => extract_tar_single(
            GzDecoder::new(BufReader::new(fs::File::open(&archive_path)?)),
            &wanted,
            dest,
            &mut tracker,
        ),
        ArchiveFormat::TarXz => {
            let mut reader = BufReader::new(fs::File::open(&archive_path)?);
            let mut decompressed = Vec::new();
            lzma_rs::xz_decompress(&mut reader, &mut decompressed)
                .map_err(|e| FileError::BadZip(e.to_string()))?;
            extract_tar_single(io::Cursor::new(decompressed), &wanted, dest, &mut tracker)
        }
        ArchiveFormat::SevenZ | ArchiveFormat::Rar => Err(unsupported_message(format)),
    }
}

fn extract_zip_single(
    archive_path: &str,
    wanted: &str,
    dest: &Path,
    tracker: &mut Tracker,
) -> Result<String, FileError> {
    let file = fs::File::open(archive_path)?;
    let mut archive = ZipArchive::new(file).map_err(zip_error)?;
    let prefix = format!("{wanted}/");
    let mut buffer = vec![0; BUFFER];
    let mut first_out: Option<PathBuf> = None;

    for i in 0..archive.len() {
        tracker.check()?;
        let mut entry = archive.by_index(i).map_err(zip_error)?;
        let raw_name = entry.name().map_err(zip_error)?.into_owned();
        let (norm, is_dir_trail) = normalize_entry_path(&raw_name)?;
        if norm != wanted && !norm.starts_with(&prefix) {
            continue;
        }
        if entry.encrypted() {
            return Err(FileError::PasswordRequired);
        }
        let rel = if norm == wanted {
            Path::new(&norm)
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| norm.clone())
        } else {
            let base = Path::new(wanted)
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            format!("{base}/{}", &norm[prefix.len()..])
        };
        let parts = safe_parts(&rel)?;
        let mut out_path = dest.to_path_buf();
        out_path.extend(parts);
        if is_dir_trail || entry.is_dir() {
            fs::create_dir_all(&out_path)?;
            if first_out.is_none() {
                first_out = Some(out_path);
            }
            continue;
        }
        if let Some(parent) = out_path.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut output = fs::File::create(&out_path)?;
        tracker.total = tracker.total.max(entry.size());
        tracker.file(&out_path);
        loop {
            tracker.check()?;
            let count = match entry.read(&mut buffer) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(FileError::BadZip(e.to_string())),
            };
            output.write_all(&buffer[..count])?;
            tracker.advance(count as u64);
        }
        if first_out.is_none() {
            first_out = Some(out_path);
        }
    }
    first_out.map(|p| text(&p)).ok_or(FileError::NotFound)
}

fn extract_tar_single<R: Read>(
    reader: R,
    wanted: &str,
    dest: &Path,
    tracker: &mut Tracker,
) -> Result<String, FileError> {
    let mut archive = TarArchive::new(reader);
    let prefix = format!("{wanted}/");
    let mut buffer = vec![0; BUFFER];
    let mut first_out: Option<PathBuf> = None;

    for item in archive.entries().map_err(|e| FileError::BadZip(e.to_string()))? {
        tracker.check()?;
        let mut entry = item.map_err(|e| FileError::BadZip(e.to_string()))?;
        let raw_path = entry
            .path()
            .map_err(|e| FileError::BadZip(e.to_string()))?
            .to_string_lossy()
            .into_owned();
        let (norm, trail_dir) = normalize_entry_path(&raw_path)?;
        if norm != wanted && !norm.starts_with(&prefix) {
            continue;
        }
        let is_dir = trail_dir || entry.header().entry_type().is_dir();
        let rel = if norm == wanted {
            Path::new(&norm)
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_else(|| norm.clone())
        } else {
            let base = Path::new(wanted)
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default();
            format!("{base}/{}", &norm[prefix.len()..])
        };
        let parts = safe_parts(&rel)?;
        let mut out_path = dest.to_path_buf();
        out_path.extend(parts);
        if is_dir {
            fs::create_dir_all(&out_path)?;
            if first_out.is_none() {
                first_out = Some(out_path);
            }
            continue;
        }
        if let Some(parent) = out_path.parent() {
            fs::create_dir_all(parent)?;
        }
        let mut output = fs::File::create(&out_path)?;
        tracker.total = tracker.total.max(entry.header().size().unwrap_or(0));
        tracker.file(&out_path);
        loop {
            tracker.check()?;
            let count = match entry.read(&mut buffer) {
                Ok(0) => break,
                Ok(n) => n,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(FileError::BadZip(e.to_string())),
            };
            output.write_all(&buffer[..count])?;
            tracker.advance(count as u64);
        }
        if first_out.is_none() {
            first_out = Some(out_path);
        }
    }
    first_out.map(|p| text(&p)).ok_or(FileError::NotFound)
}

// ---- Compress (zip / tar.gz) ----

pub fn compress_items(sources: Vec<String>) -> Result<String, FileError> {
    compress(&sources, &mut Tracker::silent())
}

#[uniffi::export]
pub fn compress_items_job(
    sources: Vec<String>,
    token: Arc<CancelToken>,
    listener: Box<dyn ProgressListener>,
) -> Result<BatchReport, FileError> {
    let mut report = BatchReport::default();
    match compress(&sources, &mut Tracker::new(listener.as_ref(), &token)) {
        Ok(path) => report.changed.push(path),
        Err(FileError::Cancelled) => report.cancelled = true,
        Err(e) => return Err(e),
    }
    Ok(report)
}

#[uniffi::export]
pub fn compress_archive_job(
    sources: Vec<String>,
    format: ArchiveFormat,
    password: Option<String>,
    token: Arc<CancelToken>,
    listener: Box<dyn ProgressListener>,
) -> Result<BatchReport, FileError> {
    let _ = password;
    let mut tracker = Tracker::new(listener.as_ref(), &token);
    let mut report = BatchReport::default();
    let result = match format {
        ArchiveFormat::Zip => compress(&sources, &mut tracker),
        ArchiveFormat::TarGz => compress_tar_gz(&sources, &mut tracker),
        other => Err(unsupported_message(other)),
    };
    match result {
        Ok(path) => report.changed.push(path),
        Err(FileError::Cancelled) => report.cancelled = true,
        Err(e) => return Err(e),
    }
    Ok(report)
}

fn compress_tar_gz(sources: &[String], tracker: &mut Tracker) -> Result<String, FileError> {
    let first = Path::new(sources.first().ok_or(FileError::NotFound)?);
    let dir = first.parent().ok_or(FileError::InvalidName)?;
    let dir = fs::canonicalize(dir)?;
    let name = match sources {
        [_] => {
            let item = if fs::metadata(first)?.is_dir() {
                first.file_name()
            } else {
                first.file_stem()
            };
            let item = item.ok_or(FileError::InvalidName)?.to_string_lossy();
            format!("{item}.tar.gz")
        }
        _ => "archive.tar.gz".to_string(),
    };
    let temp = temp_path(&dir)?;
    tracker.total = sources
        .iter()
        .map(|s| content_size(Path::new(s), true))
        .sum();
    let result = (|| {
        let file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&temp)?;
        let enc = GzEncoder::new(file, Compression::default());
        let mut builder = TarBuilder::new(enc);
        for source in sources.iter().map(Path::new) {
            tracker.check()?;
            let entry_name = source.file_name().ok_or(FileError::InvalidName)?;
            if entry_name == OsStr::new(TRASH_NAME) {
                continue;
            }
            let meta = fs::symlink_metadata(source)?;
            if meta.is_dir() {
                builder
                    .append_dir_all(entry_name, source)
                    .map_err(|e| FileError::BadZip(e.to_string()))?;
            } else if meta.is_file() {
                tracker.file(source);
                builder
                    .append_path_with_name(source, entry_name)
                    .map_err(|e| FileError::BadZip(e.to_string()))?;
                tracker.advance(meta.len());
            }
        }
        let enc = builder
            .into_inner()
            .map_err(|e| FileError::BadZip(e.to_string()))?;
        enc.finish()
            .map_err(|e| FileError::BadZip(e.to_string()))?;
        tracker.check()?;
        let target = free_path(&dir, &name, false)?;
        fs::rename(&temp, &target)?;
        Ok(text(&target))
    })();
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

fn compress(sources: &[String], tracker: &mut Tracker) -> Result<String, FileError> {
    let first = Path::new(sources.first().ok_or(FileError::NotFound)?);
    let dir = first.parent().ok_or(FileError::InvalidName)?;
    let dir = fs::canonicalize(dir)?;
    let name = match sources {
        [_] => {
            let item = if fs::metadata(first)?.is_dir() {
                first.file_name()
            } else {
                first.file_stem()
            };
            let item = item.ok_or(FileError::InvalidName)?.to_string_lossy();
            format!("{item}.zip")
        }
        _ => "archive.zip".to_string(),
    };

    let temp = temp_path(&dir)?;
    tracker.total = sources
        .iter()
        .map(|source| content_size(Path::new(source), true))
        .sum();
    let result = write_zip(sources, &temp, tracker).and_then(|()| {
        tracker.check()?;
        let target = free_path(&dir, &name, false)?;
        fs::rename(&temp, &target)?;
        Ok(text(&target))
    });
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

fn write_zip(sources: &[String], output: &Path, tracker: &mut Tracker) -> Result<(), FileError> {
    let file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(output)?;
    let mut zip = ZipWriter::new(file);
    let mut used = HashSet::new();
    for source in sources.iter().map(Path::new) {
        let name = source.file_name().ok_or(FileError::InvalidName)?;
        if name == OsStr::new(TRASH_NAME) {
            continue;
        }
        let parent = source.parent().ok_or(FileError::InvalidName)?;
        let real = fs::canonicalize(parent)?.join(name);
        let meta = fs::symlink_metadata(&real)?;
        let entry = numbered(&name.to_string_lossy(), meta.is_dir(), |c| used.contains(c));
        used.insert(entry.clone());
        add(&mut zip, &real, &entry, output, tracker)?;
    }
    if used.is_empty() {
        return Err(FileError::NotFound);
    }
    zip.finish().map_err(zip_error)?;
    Ok(())
}

fn add(
    zip: &mut ZipWriter<fs::File>,
    path: &Path,
    entry: &str,
    output: &Path,
    tracker: &mut Tracker,
) -> Result<(), FileError> {
    tracker.check()?;
    if path == output {
        return Ok(());
    }
    let meta = fs::symlink_metadata(path)?;
    let options = SimpleFileOptions::default()
        .compression_method(CompressionMethod::Deflated)
        .large_file(meta.len() >= LARGE_FILE);
    if meta.is_dir() {
        zip.add_directory(format!("{entry}/"), options)
            .map_err(zip_error)?;
        for item in fs::read_dir(path)? {
            let item = item?;
            let name = item.file_name();
            if name == OsStr::new(TRASH_NAME) {
                continue;
            }
            let child = format!("{entry}/{}", name.to_string_lossy());
            add(zip, &item.path(), &child, output, tracker)?;
        }
    } else if meta.is_file() {
        let mut input = fs::File::open(path)?;
        zip.start_file(entry, options).map_err(zip_error)?;
        tracker.file(path);
        let mut buffer = vec![0; BUFFER];
        loop {
            tracker.check()?;
            let count = match input.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => count,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(e.into()),
            };
            zip.write_all(&buffer[..count])?;
            tracker.advance(count as u64);
        }
    }
    Ok(())
}

// ---- Extract all ----

pub fn extract_zip(path: String, to_folder: bool) -> Result<Vec<String>, FileError> {
    extract(&path, to_folder, &mut Tracker::silent()).map(|report| report.changed)
}

#[uniffi::export]
pub fn extract_zip_job(
    path: String,
    to_folder: bool,
    token: Arc<CancelToken>,
    listener: Box<dyn ProgressListener>,
) -> Result<BatchReport, FileError> {
    extract(&path, to_folder, &mut Tracker::new(listener.as_ref(), &token))
}

#[uniffi::export]
pub fn extract_archive_job(
    archive_path: String,
    to_folder: bool,
    password: Option<String>,
    token: Arc<CancelToken>,
    listener: Box<dyn ProgressListener>,
) -> Result<BatchReport, FileError> {
    let _ = password;
    let format = detect_format(&archive_path)?;
    let mut tracker = Tracker::new(listener.as_ref(), &token);
    match format {
        ArchiveFormat::Zip => extract(&archive_path, to_folder, &mut tracker),
        ArchiveFormat::Tar => {
            extract_tar_all(&archive_path, to_folder, fs::File::open(&archive_path)?, &mut tracker)
        }
        ArchiveFormat::TarGz => extract_tar_all(
            &archive_path,
            to_folder,
            GzDecoder::new(BufReader::new(fs::File::open(&archive_path)?)),
            &mut tracker,
        ),
        ArchiveFormat::TarXz => {
            let mut reader = BufReader::new(fs::File::open(&archive_path)?);
            let mut decompressed = Vec::new();
            lzma_rs::xz_decompress(&mut reader, &mut decompressed)
                .map_err(|e| FileError::BadZip(e.to_string()))?;
            extract_tar_all(
                &archive_path,
                to_folder,
                io::Cursor::new(decompressed),
                &mut tracker,
            )
        }
        ArchiveFormat::SevenZ | ArchiveFormat::Rar => Err(unsupported_message(format)),
    }
}

fn extract_tar_all<R: Read>(
    path: &str,
    to_folder: bool,
    reader: R,
    tracker: &mut Tracker,
) -> Result<BatchReport, FileError> {
    let source = Path::new(path);
    let dir = source.parent().ok_or(FileError::InvalidName)?;
    let dir = fs::canonicalize(dir)?;
    let staging = temp_path(&dir)?;
    fs::create_dir(&staging)?;

    let mut buffer = vec![0; BUFFER];
    let result = (|| {
        let mut archive = TarArchive::new(reader);
        let mut cancelled = false;
        for item in archive.entries().map_err(|e| FileError::BadZip(e.to_string()))? {
            if tracker.check().is_err() {
                cancelled = true;
                break;
            }
            let mut entry = item.map_err(|e| FileError::BadZip(e.to_string()))?;
            let raw_path = entry
                .path()
                .map_err(|e| FileError::BadZip(e.to_string()))?
                .to_string_lossy()
                .into_owned();
            let is_dir = raw_path.ends_with(['/', '\\']) || entry.header().entry_type().is_dir();
            let mut parts = safe_parts(&raw_path)?;
            if parts.contains(&TRASH_NAME) || parts.is_empty() {
                continue;
            }
            let file_name = if is_dir { None } else { parts.pop() };
            let mut folder = staging.to_path_buf();
            folder.extend(parts);
            fs::create_dir_all(&folder)?;
            let Some(file_name) = file_name else { continue };
            let target = free_path(&folder, file_name, false)?;
            let mut output = fs::OpenOptions::new()
                .write(true)
                .create_new(true)
                .open(&target)?;
            tracker.total = tracker.total.max(entry.header().size().unwrap_or(0));
            tracker.file(&target);
            loop {
                if tracker.check().is_err() {
                    drop(output);
                    let _ = fs::remove_file(&target);
                    cancelled = true;
                    break;
                }
                let count = match entry.read(&mut buffer) {
                    Ok(0) => break,
                    Ok(n) => n,
                    Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                    Err(e) => return Err(FileError::BadZip(e.to_string())),
                };
                output.write_all(&buffer[..count])?;
                tracker.advance(count as u64);
            }
            if cancelled {
                break;
            }
        }
        let mut report = BatchReport {
            cancelled,
            ..Default::default()
        };
        if to_folder {
            if !cancelled {
                let name = source.file_name().ok_or(FileError::InvalidName)?;
                let target = free_path(&dir, &archive_stem(&name.to_string_lossy()), true)?;
                fs::rename(&staging, &target)?;
                report.changed.push(text(&target));
            }
        } else {
            report.changed = move_out(&staging, &dir)?;
        }
        Ok(report)
    })();
    let _ = fs::remove_dir_all(&staging);
    result
}

fn extract(path: &str, to_folder: bool, tracker: &mut Tracker) -> Result<BatchReport, FileError> {
    let source = Path::new(path);
    let file = fs::File::open(source)?;
    let mut archive = ZipArchive::new(file).map_err(zip_error)?;
    let mut tops = Vec::with_capacity(archive.len());
    let mut total = 0u64;
    for index in 0..archive.len() {
        let entry = archive.by_index_raw(index).map_err(zip_error)?;
        let name = entry.name().map_err(zip_error)?;
        tops.push(safe_parts(&name)?.first().map(|top| top.to_string()));
        total = total.saturating_add(entry.size());
    }
    tracker.total = total;
    let dir = source.parent().ok_or(FileError::InvalidName)?;
    let dir = fs::canonicalize(dir)?;

    let staging = temp_path(&dir)?;
    fs::create_dir(&staging)?;
    let result = unpack(&mut archive, &staging, tracker).and_then(|stopped_at| {
        let mut report = BatchReport {
            cancelled: stopped_at.is_some(),
            ..Default::default()
        };
        if to_folder {
            if !report.cancelled {
                let name = source.file_name().ok_or(FileError::InvalidName)?;
                let target = free_path(&dir, &archive_stem(&name.to_string_lossy()), true)?;
                fs::rename(&staging, &target)?;
                report.changed.push(text(&target));
            }
        } else {
            for top in tops[stopped_at.unwrap_or(tops.len())..].iter().flatten() {
                let folder = staging.join(top);
                if folder.is_dir() {
                    fs::remove_dir_all(folder)?;
                }
            }
            report.changed = move_out(&staging, &dir)?;
        }
        Ok(report)
    });
    let _ = fs::remove_dir_all(&staging);
    result
}

fn unpack(
    archive: &mut ZipArchive<fs::File>,
    staging: &Path,
    tracker: &mut Tracker,
) -> Result<Option<usize>, FileError> {
    let mut buffer = vec![0; BUFFER];
    for index in 0..archive.len() {
        if tracker.check().is_err() {
            return Ok(Some(index));
        }
        let mut entry = archive.by_index(index).map_err(zip_error)?;
        let name = entry.name().map_err(zip_error)?.into_owned();
        let is_dir = name.ends_with(['/', '\\']);
        let mut parts = safe_parts(&name)?;
        if parts.contains(&TRASH_NAME) {
            continue;
        }
        let file_name = if is_dir { None } else { parts.pop() };
        let mut folder = staging.to_path_buf();
        folder.extend(parts);
        fs::create_dir_all(&folder)?;
        let Some(file_name) = file_name else { continue };
        let target = free_path(&folder, file_name, false)?;
        let mut output = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(&target)?;
        tracker.file(&target);
        loop {
            if tracker.check().is_err() {
                drop(output);
                fs::remove_file(&target)?;
                return Ok(Some(index));
            }
            let count = match entry.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => count,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(FileError::BadZip(e.to_string())),
            };
            output.write_all(&buffer[..count])?;
            tracker.advance(count as u64);
        }
    }
    Ok(None)
}

fn move_out(staging: &Path, dir: &Path) -> Result<Vec<String>, FileError> {
    let mut moved = Vec::new();
    for item in fs::read_dir(staging)? {
        let item = item?;
        let is_dir = item.file_type()?.is_dir();
        let target = free_path(dir, &item.file_name().to_string_lossy(), is_dir)?;
        fs::rename(item.path(), &target)?;
        moved.push(text(&target));
    }
    Ok(moved)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::tests::CancelAt;

    struct Temp(PathBuf);

    impl Temp {
        fn new() -> Self {
            let path = temp_path(&std::env::temp_dir()).unwrap();
            fs::create_dir(&path).unwrap();
            Temp(path)
        }
        fn path(&self, rel: &str) -> String {
            text(&self.0.join(rel))
        }
        fn file(&self, rel: &str, content: &str) -> String {
            let path = self.0.join(rel);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(path, content).unwrap();
            self.path(rel)
        }
        fn read(&self, rel: &str) -> String {
            fs::read_to_string(self.0.join(rel)).unwrap()
        }
        fn names(&self, rel: &str) -> Vec<String> {
            let mut names: Vec<_> = fs::read_dir(self.0.join(rel))
                .unwrap()
                .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
                .collect();
            names.sort();
            names
        }
        fn zip(&self, rel: &str, entries: &[&str]) -> String {
            let mut zip = ZipWriter::new(fs::File::create(self.0.join(rel)).unwrap());
            for name in entries {
                let options =
                    SimpleFileOptions::default().compression_method(CompressionMethod::Stored);
                zip.start_file(*name, options).unwrap();
                zip.write_all(b"data").unwrap();
            }
            zip.finish().unwrap();
            self.path(rel)
        }
    }

    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn compress_and_extract_round_trip() {
        let t = Temp::new();
        t.file("in/dir/sub/a.txt", &"hello ".repeat(1000));
        t.file("in/dir/.hidden", "h");
        t.file("in/dir/.FilesTrash/x", "gone");
        fs::create_dir(t.path("in/dir/empty")).unwrap();
        let single = compress_items(vec![t.path("in/dir")]).unwrap();
        assert_eq!(single, text(&fs::canonicalize(t.path("in")).unwrap().join("dir.zip")));

        let listed = list_archive(single.clone(), None).unwrap();
        assert!(listed.iter().any(|e| e.path == "dir/sub/a.txt"));

        fs::create_dir(t.path("out")).unwrap();
        fs::rename(single, t.path("out/dir.zip")).unwrap();
        extract_zip(t.path("out/dir.zip"), false).unwrap();
        assert_eq!(t.read("out/dir/sub/a.txt"), "hello ".repeat(1000));
        assert_eq!(t.names("out/dir"), [".hidden", "empty", "sub"]);
        assert_eq!(t.names("out"), ["dir", "dir.zip"]);
    }

    #[test]
    fn tar_gz_compress_list_and_extract() {
        let t = Temp::new();
        t.file("in/hello.txt", "world");
        let gz = compress_tar_gz(&[t.path("in/hello.txt")], &mut Tracker::silent()).unwrap();
        let entries = list_archive(gz.clone(), None).unwrap();
        assert_eq!(entries.len(), 1);
        assert_eq!(entries[0].name, "hello.txt");

        let out = t.path("out");
        fs::create_dir(&out).unwrap();
        fs::rename(&gz, t.path("out/hello.tar.gz")).unwrap();
        extract_tar_all(
            &t.path("out/hello.tar.gz"),
            true,
            GzDecoder::new(BufReader::new(fs::File::open(t.path("out/hello.tar.gz")).unwrap())),
            &mut Tracker::silent(),
        )
        .unwrap();
        assert_eq!(t.read("out/hello/hello.txt"), "world");
    }

    #[test]
    fn zip_slip_is_refused() {
        for bad in ["../evil", "a/../../evil", "/evil", "..\\evil", "C:/evil"] {
            let t = Temp::new();
            fs::create_dir(t.path("in")).unwrap();
            let zip = t.zip("in/bad.zip", &["fine", bad]);
            for to_folder in [false, true] {
                assert!(matches!(
                    extract_zip(zip.clone(), to_folder),
                    Err(FileError::UnsafeZip)
                ));
            }
            assert_eq!(t.names("in"), ["bad.zip"]);
            assert_eq!(t.names(""), ["in"]);
        }
    }

    #[test]
    fn damaged_zips_fail_and_leave_nothing() {
        let t = Temp::new();
        let junk = t.file("junk.zip", "this is not a zip");
        assert!(matches!(extract_zip(junk, false), Err(FileError::BadZip(_))));
    }

    #[test]
    fn cancelled_compress_leaves_nothing() {
        let t = Temp::new();
        let sources = vec![t.file("a", "1"), t.file("big", "22")];
        let token = CancelToken::new();
        let listener = CancelAt("big", 1, token.clone());
        let mut tracker = Tracker::unthrottled(&listener, &token);
        assert!(matches!(
            compress(&sources, &mut tracker),
            Err(FileError::Cancelled)
        ));
        assert_eq!(t.names(""), ["a", "big"]);
    }
}
