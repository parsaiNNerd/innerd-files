//! Zip and unzip. Everything is first written under a temporary name next to
//! the destination and put in place only when complete, so a failure leaves
//! nothing half-done and nothing is ever overwritten.

use std::{
    collections::HashSet,
    ffi::OsStr,
    fs,
    io::{self, Read, Write},
    path::{Path, PathBuf},
};

use zip::{result::ZipError, write::SimpleFileOptions, CompressionMethod, ZipArchive, ZipWriter};

use crate::{exists, temp_path, text, FileError, TRASH_NAME};

/// Files from this size on need the Zip64 format. Below 4 GiB, as data that
/// does not compress grows a little.
const LARGE_FILE: u64 = 0xF000_0000;

/// "a.zip" -> "a (1).zip", "a (2).zip", ... if the name is taken. `taken`
/// decides what counts as used.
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

/// An unused path for `name` in `dir`.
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
        other => FileError::BadZip(other.to_string()),
    }
}

// ---- Compress ----

/// Zips files and folders into the folder of the first one and returns the
/// path of the new zip. Links are not followed and the trash is left out.
#[uniffi::export]
pub fn compress_items(sources: Vec<String>) -> Result<String, FileError> {
    let first = Path::new(sources.first().ok_or(FileError::NotFound)?);
    let dir = first.parent().ok_or(FileError::InvalidName)?;
    let dir = fs::canonicalize(dir)?;
    let name = match sources.as_slice() {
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
    let result = write_zip(&sources, &temp).and_then(|()| {
        let target = free_path(&dir, &name, false)?;
        fs::rename(&temp, &target)?;
        Ok(text(&target))
    });
    if result.is_err() {
        let _ = fs::remove_file(&temp);
    }
    result
}

fn write_zip(sources: &[String], output: &Path) -> Result<(), FileError> {
    let file = fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(output)?;
    let mut zip = ZipWriter::new(file);
    // Items chosen from different folders may share a name.
    let mut used = HashSet::new();
    for source in sources.iter().map(Path::new) {
        let name = source.file_name().ok_or(FileError::InvalidName)?;
        if name == OsStr::new(TRASH_NAME) {
            continue;
        }
        let parent = source.parent().ok_or(FileError::InvalidName)?;
        // Resolved parents, so the zip being written is always recognised.
        let real = fs::canonicalize(parent)?.join(name);
        let meta = fs::symlink_metadata(&real)?;
        let entry = numbered(&name.to_string_lossy(), meta.is_dir(), |c| used.contains(c));
        used.insert(entry.clone());
        add(&mut zip, &real, &entry, output)?;
    }
    if used.is_empty() {
        return Err(FileError::NotFound);
    }
    zip.finish().map_err(zip_error)?;
    Ok(())
}

/// Adds `path`, and everything inside it, under the relative name `entry`.
fn add(
    zip: &mut ZipWriter<fs::File>,
    path: &Path,
    entry: &str,
    output: &Path,
) -> Result<(), FileError> {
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
            add(zip, &item.path(), &child, output)?;
        }
    } else if meta.is_file() {
        let mut input = fs::File::open(path)?;
        zip.start_file(entry, options).map_err(zip_error)?;
        io::copy(&mut input, zip)?;
    }
    Ok(())
}

// ---- Extract ----

/// The folders and file name of an entry. Refuses anything that could end up
/// outside the destination.
fn safe_parts(name: &str) -> Result<Vec<&str>, FileError> {
    // Some Windows tools write "\" as the separator.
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

/// Extracts a zip next to itself and returns the new top-level paths. With
/// `to_folder`, everything goes into one new folder named after the zip.
/// Taken names get a number; nothing is overwritten.
#[uniffi::export]
pub fn extract_zip(path: String, to_folder: bool) -> Result<Vec<String>, FileError> {
    let source = Path::new(&path);
    let file = fs::File::open(source)?;
    let mut archive = ZipArchive::new(file).map_err(zip_error)?;
    // Check every name before writing anything.
    for name in archive.file_names() {
        safe_parts(&name.map_err(zip_error)?)?;
    }
    let dir = source.parent().ok_or(FileError::InvalidName)?;
    let dir = fs::canonicalize(dir)?;

    let staging = temp_path(&dir)?;
    fs::create_dir(&staging)?;
    let result = unpack(&mut archive, &staging).and_then(|()| {
        if to_folder {
            let name = source.file_name().ok_or(FileError::InvalidName)?;
            let target = free_path(&dir, &folder_name(&name.to_string_lossy()), true)?;
            fs::rename(&staging, &target)?;
            Ok(vec![text(&target)])
        } else {
            move_out(&staging, &dir)
        }
    });
    // Gone already after "extract to folder".
    let _ = fs::remove_dir_all(&staging);
    result
}

fn folder_name(zip_name: &str) -> String {
    let stem = match zip_name.rfind('.') {
        Some(dot) => &zip_name[..dot],
        None => zip_name,
    };
    if stem.is_empty() || stem == "." || stem == ".." {
        "archive".to_string()
    } else {
        stem.to_string()
    }
}

fn unpack(archive: &mut ZipArchive<fs::File>, staging: &Path) -> Result<(), FileError> {
    let mut buffer = vec![0; 128 * 1024];
    for index in 0..archive.len() {
        let mut entry = archive.by_index(index).map_err(zip_error)?;
        let name = entry.name().map_err(zip_error)?.into_owned();
        let is_dir = name.ends_with(['/', '\\']);
        let mut parts = safe_parts(&name)?;
        // A zip must not be able to put things into the trash.
        if parts.contains(&TRASH_NAME) {
            continue;
        }
        let file_name = if is_dir { None } else { parts.pop() };
        let mut folder = staging.to_path_buf();
        folder.extend(parts);
        fs::create_dir_all(&folder)?;
        let Some(file_name) = file_name else { continue };
        // Storage that ignores case can see "a" and "A" as the same name.
        let target = free_path(&folder, file_name, false)?;
        let mut output = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(target)?;
        loop {
            // A failed read means a damaged zip; a failed write does not.
            let count = match entry.read(&mut buffer) {
                Ok(0) => break,
                Ok(count) => count,
                Err(e) if e.kind() == io::ErrorKind::Interrupted => continue,
                Err(e) => return Err(FileError::BadZip(e.to_string())),
            };
            output.write_all(&buffer[..count])?;
        }
    }
    Ok(())
}

/// Moves what was extracted from `staging` into `dir`.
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

    /// Temporary folder that is removed when the test ends.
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
        /// A zip with exactly these entry names, however unsafe.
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

        fs::create_dir(t.path("out")).unwrap();
        fs::rename(single, t.path("out/dir.zip")).unwrap();
        extract_zip(t.path("out/dir.zip"), false).unwrap();
        assert_eq!(t.read("out/dir/sub/a.txt"), "hello ".repeat(1000));
        assert_eq!(t.names("out/dir"), [".hidden", "empty", "sub"]);
        assert_eq!(t.names("out"), ["dir", "dir.zip"]);
    }

    #[test]
    fn several_items_make_an_archive_that_never_contains_itself() {
        let t = Temp::new();
        let a = t.file("in/a.txt", "a");
        let b = t.file("in/d/a.txt", "b");
        // The zip is written inside "in", which is being compressed too.
        let zip = compress_items(vec![a, b, t.path("in")]).unwrap();
        assert!(zip.ends_with("archive.zip"));
        let archive = ZipArchive::new(fs::File::open(&zip).unwrap()).unwrap();
        let mut names: Vec<_> = archive
            .file_names()
            .map(|n| n.unwrap().into_owned())
            .collect();
        names.sort();
        assert_eq!(
            names,
            ["a (1).txt", "a.txt", "in/", "in/a.txt", "in/d/", "in/d/a.txt"]
        );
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
    fn taken_names_get_a_number() {
        let t = Temp::new();
        let a = t.file("a.txt", "old");
        compress_items(vec![a.clone()]).unwrap();
        compress_items(vec![a]).unwrap();
        assert_eq!(t.names(""), ["a (1).zip", "a.txt", "a.zip"]);

        extract_zip(t.path("a.zip"), false).unwrap();
        assert_eq!(t.read("a.txt"), "old");
        assert_eq!(t.read("a (1).txt"), "old");

        fs::create_dir(t.path("a")).unwrap();
        extract_zip(t.path("a.zip"), true).unwrap();
        assert_eq!(t.names("a (1)"), ["a.txt"]);
        assert!(t.names("a").is_empty());
    }

    #[test]
    fn damaged_zips_fail_and_leave_nothing() {
        let t = Temp::new();
        let junk = t.file("junk.zip", "this is not a zip");
        assert!(matches!(extract_zip(junk, false), Err(FileError::BadZip(_))));

        // Valid directory, damaged content.
        let zip = t.zip("broken.zip", &["first", "second"]);
        let mut bytes = fs::read(&zip).unwrap();
        let at = bytes.windows(4).rposition(|w| w == b"data").unwrap();
        bytes[at] = b'X';
        fs::write(&zip, bytes).unwrap();
        assert!(matches!(extract_zip(zip, false), Err(FileError::BadZip(_))));
        assert_eq!(t.names(""), ["broken.zip", "junk.zip"]);
    }
}
