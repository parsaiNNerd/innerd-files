use std::{
    ffi::OsStr,
    fs, io,
    path::{Path, PathBuf},
    sync::atomic::{AtomicU64, Ordering},
    time::UNIX_EPOCH,
};

uniffi::setup_scaffolding!();

#[derive(Debug, uniffi::Record)]
pub struct FileEntry {
    pub name: String,
    pub path: String,
    pub is_dir: bool,
    pub size_bytes: u64,
    pub modified_unix_seconds: i64,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum FileError {
    #[error("File or folder not found")]
    NotFound,
    #[error("Permission denied")]
    PermissionDenied,
    #[error("An item with this name already exists")]
    AlreadyExists,
    #[error("Invalid name. It cannot be empty, \".\", \"..\" or contain /")]
    InvalidName,
    #[error("A folder cannot be copied or moved into itself")]
    IntoItself,
    #[error("It is already in this folder")]
    SameFolder,
    #[error("Cannot overwrite a folder that contains the item itself")]
    ReplacesSource,
    #[error("File error: {0}")]
    Io(io::Error),
}

impl From<io::Error> for FileError {
    fn from(e: io::Error) -> Self {
        match e.kind() {
            io::ErrorKind::NotFound => Self::NotFound,
            io::ErrorKind::PermissionDenied => Self::PermissionDenied,
            _ => Self::Io(e),
        }
    }
}

/// Folders first, then files, each sorted by name ignoring case.
#[uniffi::export]
pub fn list_dir(path: String) -> Result<Vec<FileEntry>, FileError> {
    let mut entries = Vec::new();
    for item in fs::read_dir(Path::new(&path))? {
        let item = item?;
        let full = item.path();
        // Follow symlinks; keep broken ones. Skip items that vanished.
        let Ok(meta) = fs::metadata(&full).or_else(|_| item.metadata()) else {
            continue;
        };
        let modified = meta
            .modified()
            .ok()
            .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
            .map_or(0, |d| d.as_secs() as i64);
        entries.push(FileEntry {
            name: item.file_name().to_string_lossy().into_owned(),
            path: full.to_string_lossy().into_owned(),
            is_dir: meta.is_dir(),
            size_bytes: meta.len(),
            modified_unix_seconds: modified,
        });
    }
    entries.sort_by_cached_key(|e| (!e.is_dir, e.name.to_lowercase()));
    Ok(entries)
}

/// What to do when the destination already has an item with the same name.
#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum ConflictPolicy {
    Fail,
    Overwrite,
    KeepBoth,
}

/// Renames a file or folder inside its parent. Never overwrites.
#[uniffi::export]
pub fn rename_item(path: String, new_name: String) -> Result<(), FileError> {
    if new_name.trim().is_empty()
        || new_name == "."
        || new_name == ".."
        || new_name.contains(['/', '\0'])
    {
        return Err(FileError::InvalidName);
    }
    let source = Path::new(&path);
    fs::symlink_metadata(source)?;
    let parent = source.parent().ok_or(FileError::InvalidName)?;
    let old_name = source.file_name().ok_or(FileError::InvalidName)?;
    if old_name == OsStr::new(&new_name) {
        return Ok(());
    }
    let target = parent.join(&new_name);
    if exists(&target)? {
        // On case-insensitive storage "a" -> "A" finds the item itself.
        let case_only = old_name.to_string_lossy().to_lowercase() == new_name.to_lowercase();
        if !case_only || has_exact_name(parent, &new_name)? {
            return Err(FileError::AlreadyExists);
        }
        let temp = temp_path(parent)?;
        fs::rename(source, &temp)?;
        if let Err(e) = fs::rename(&temp, &target) {
            fs::rename(&temp, source)?;
            return Err(e.into());
        }
        return Ok(());
    }
    fs::rename(source, target)?;
    Ok(())
}

/// Permanently deletes a file, or a folder with everything inside.
/// Symbolic links are removed, never followed.
#[uniffi::export]
pub fn delete_item(path: String) -> Result<(), FileError> {
    remove_any(Path::new(&path))?;
    Ok(())
}

/// Copies a file or folder into `dest_dir`. Copying into the item's own
/// folder always creates a "name (copy)" duplicate.
#[uniffi::export]
pub fn copy_item(source: String, dest_dir: String, policy: ConflictPolicy) -> Result<(), FileError> {
    transfer(Path::new(&source), Path::new(&dest_dir), policy, false, true)
}

/// Moves a file or folder into `dest_dir`: instant rename when possible,
/// otherwise copy and then delete the original.
#[uniffi::export]
pub fn move_item(source: String, dest_dir: String, policy: ConflictPolicy) -> Result<(), FileError> {
    transfer(Path::new(&source), Path::new(&dest_dir), policy, true, true)
}

/// The new item is first built under a temporary name in `dest_dir` and only
/// then put in place, so a failure never leaves a half-written target and
/// never destroys the item that was going to be overwritten.
fn transfer(
    source: &Path,
    dest_dir: &Path,
    policy: ConflictPolicy,
    is_move: bool,
    allow_rename: bool,
) -> Result<(), FileError> {
    let meta = fs::symlink_metadata(source)?;
    let name = source.file_name().ok_or(FileError::InvalidName)?;
    let parent = source.parent().ok_or(FileError::InvalidName)?;
    // Canonical parents only: a link given as `source` is not followed.
    let parent = fs::canonicalize(parent)?;
    let real_source = parent.join(name);
    let dest = fs::canonicalize(dest_dir)?;

    if meta.is_dir() && dest.starts_with(&real_source) {
        return Err(FileError::IntoItself);
    }
    let same_folder = parent == dest;
    if same_folder && is_move {
        return Err(FileError::SameFolder);
    }

    let mut target = dest.join(name);
    if exists(&target)? {
        let policy = if same_folder { ConflictPolicy::KeepBoth } else { policy };
        match policy {
            ConflictPolicy::Fail => return Err(FileError::AlreadyExists),
            ConflictPolicy::KeepBoth => target = unique_path(&dest, name, meta.is_dir())?,
            ConflictPolicy::Overwrite => {
                if real_source.starts_with(&target) {
                    return Err(FileError::ReplacesSource);
                }
            }
        }
    }

    let staged = temp_path(&dest)?;
    let renamed = is_move && allow_rename && fs::rename(&real_source, &staged).is_ok();
    if !renamed {
        if let Err(e) = copy_tree(&real_source, &staged) {
            let _ = remove_any(&staged);
            return Err(e.into());
        }
    }

    if let Err(e) = install(&staged, &target) {
        if renamed {
            fs::rename(&staged, &real_source)?;
        } else {
            let _ = remove_any(&staged);
        }
        return Err(e);
    }

    if is_move && !renamed {
        remove_any(&real_source).map_err(|e| {
            FileError::Io(io::Error::new(
                e.kind(),
                format!("copied, but the original could not be fully deleted ({e})"),
            ))
        })?;
    }
    Ok(())
}

/// Puts `staged` at `target`, replacing whatever is there only on success.
fn install(staged: &Path, target: &Path) -> Result<(), FileError> {
    if !exists(target)? {
        fs::rename(staged, target)?;
        return Ok(());
    }
    let parent = target.parent().ok_or(FileError::InvalidName)?;
    let backup = temp_path(parent)?;
    fs::rename(target, &backup)?;
    if let Err(e) = fs::rename(staged, target) {
        fs::rename(&backup, target)?;
        return Err(e.into());
    }
    remove_any(&backup).map_err(|e| {
        FileError::Io(io::Error::new(
            e.kind(),
            format!("replaced, but the old item was left as {} ({e})", backup.display()),
        ))
    })
}

fn copy_tree(source: &Path, target: &Path) -> io::Result<()> {
    let meta = fs::symlink_metadata(source)?;
    if meta.is_dir() {
        fs::create_dir(target)?;
        for item in fs::read_dir(source)? {
            let item = item?;
            copy_tree(&item.path(), &target.join(item.file_name()))?;
        }
    } else if meta.is_file() {
        let mut input = fs::File::open(source)?;
        let mut output = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(target)?;
        // Uses copy_file_range on Linux/Android. Unlike fs::copy it does not
        // set permissions, which shared storage can refuse.
        io::copy(&mut input, &mut output)?;
        // Keeping the date is nice to have; some storage does not allow it.
        if let Ok(time) = meta.modified() {
            let _ = output.set_modified(time);
        }
    } else if meta.file_type().is_symlink() {
        copy_link(source, target)?;
    } else {
        return Err(io::Error::new(
            io::ErrorKind::Unsupported,
            "special files cannot be copied",
        ));
    }
    Ok(())
}

#[cfg(unix)]
fn copy_link(source: &Path, target: &Path) -> io::Result<()> {
    std::os::unix::fs::symlink(fs::read_link(source)?, target)
}

#[cfg(not(unix))]
fn copy_link(_source: &Path, _target: &Path) -> io::Result<()> {
    Err(io::Error::new(
        io::ErrorKind::Unsupported,
        "links cannot be copied",
    ))
}

fn remove_any(path: &Path) -> io::Result<()> {
    if fs::symlink_metadata(path)?.is_dir() {
        fs::remove_dir_all(path)
    } else {
        fs::remove_file(path)
    }
}

/// True if anything, including a broken link, is at `path`.
fn exists(path: &Path) -> io::Result<bool> {
    match fs::symlink_metadata(path) {
        Ok(_) => Ok(true),
        Err(e) if e.kind() == io::ErrorKind::NotFound => Ok(false),
        Err(e) => Err(e),
    }
}

fn has_exact_name(dir: &Path, name: &str) -> io::Result<bool> {
    for item in fs::read_dir(dir)? {
        if item?.file_name() == OsStr::new(name) {
            return Ok(true);
        }
    }
    Ok(false)
}

/// "a.txt" -> "a (copy).txt", "a (copy 2).txt", ...
fn unique_path(dir: &Path, name: &OsStr, is_dir: bool) -> io::Result<PathBuf> {
    let name_path = Path::new(name);
    let (stem, extension) = match (name_path.file_stem(), name_path.extension()) {
        (Some(stem), Some(ext)) if !is_dir => (stem, Some(ext)),
        _ => (name, None),
    };
    let mut number = 1u32;
    loop {
        let mut candidate = stem.to_os_string();
        if number == 1 {
            candidate.push(" (copy)");
        } else {
            candidate.push(format!(" (copy {number})"));
        }
        if let Some(ext) = extension {
            candidate.push(".");
            candidate.push(ext);
        }
        let path = dir.join(candidate);
        if !exists(&path)? {
            return Ok(path);
        }
        number += 1;
    }
}

/// An unused temporary name in `dir`.
fn temp_path(dir: &Path) -> io::Result<PathBuf> {
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    loop {
        let number = COUNTER.fetch_add(1, Ordering::Relaxed);
        let path = dir.join(format!(".files-temp-{}-{number}", std::process::id()));
        if !exists(&path)? {
            return Ok(path);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lists_folders_first_ignoring_case() {
        let dir = std::env::temp_dir().join(format!("filecore-test-{}", std::process::id()));
        fs::create_dir_all(dir.join("zeta")).unwrap();
        fs::write(dir.join("b.txt"), "12").unwrap();
        fs::write(dir.join("A.txt"), "1").unwrap();

        let list = list_dir(dir.to_string_lossy().into_owned()).unwrap();
        let names: Vec<_> = list.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, ["zeta", "A.txt", "b.txt"]);
        assert_eq!(list[2].size_bytes, 2);
        fs::remove_dir_all(dir).unwrap();
    }

    #[test]
    fn missing_folder_is_not_found() {
        let result = list_dir("/no/such/folder/here".into());
        assert!(matches!(result, Err(FileError::NotFound)));
    }

    /// Temporary folder that is removed when the test ends.
    struct Temp(PathBuf);

    impl Temp {
        fn new() -> Self {
            let path = temp_path(&std::env::temp_dir()).unwrap();
            fs::create_dir(&path).unwrap();
            Temp(path)
        }
        fn path(&self, rel: &str) -> String {
            self.0.join(rel).to_string_lossy().into_owned()
        }
        fn file(&self, rel: &str, text: &str) -> String {
            let path = self.0.join(rel);
            fs::create_dir_all(path.parent().unwrap()).unwrap();
            fs::write(path, text).unwrap();
            self.path(rel)
        }
        fn dir(&self, rel: &str) -> String {
            fs::create_dir_all(self.0.join(rel)).unwrap();
            self.path(rel)
        }
        fn read(&self, rel: &str) -> String {
            fs::read_to_string(self.0.join(rel)).unwrap()
        }
        fn has(&self, rel: &str) -> bool {
            exists(&self.0.join(rel)).unwrap()
        }
        /// No temporary items may be left behind.
        fn names(&self, rel: &str) -> Vec<String> {
            let mut names: Vec<_> = fs::read_dir(self.0.join(rel))
                .unwrap()
                .map(|e| e.unwrap().file_name().to_string_lossy().into_owned())
                .collect();
            names.sort();
            names
        }
    }

    impl Drop for Temp {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    #[test]
    fn rename_works_and_never_overwrites() {
        let t = Temp::new();
        let a = t.file("a.txt", "a");
        t.file("b.txt", "b");
        assert!(matches!(
            rename_item(a.clone(), "b.txt".into()),
            Err(FileError::AlreadyExists)
        ));
        assert_eq!(t.read("b.txt"), "b");
        rename_item(a, "c.txt".into()).unwrap();
        assert_eq!(t.names(""), ["b.txt", "c.txt"]);
        rename_item(t.path("c.txt"), "C.txt".into()).unwrap();
        assert_eq!(t.names(""), ["C.txt", "b.txt"]);
    }

    #[test]
    fn rename_rejects_bad_names() {
        let t = Temp::new();
        let a = t.file("a", "a");
        for bad in ["", "   ", ".", "..", "x/y", "/"] {
            assert!(matches!(
                rename_item(a.clone(), bad.into()),
                Err(FileError::InvalidName)
            ));
        }
        assert!(t.has("a"));
    }

    #[test]
    fn delete_removes_files_and_full_folders() {
        let t = Temp::new();
        delete_item(t.file("f", "1")).unwrap();
        t.file("d/e/f", "1");
        delete_item(t.path("d")).unwrap();
        assert!(t.names("").is_empty());
        assert!(matches!(delete_item(t.path("d")), Err(FileError::NotFound)));
    }

    #[test]
    fn copies_folders_recursively() {
        let t = Temp::new();
        t.file("src/sub/f.txt", "hello");
        t.dir("src/empty");
        copy_item(t.path("src"), t.dir("out"), ConflictPolicy::Fail).unwrap();
        assert_eq!(t.read("out/src/sub/f.txt"), "hello");
        assert!(t.has("out/src/empty") && t.has("src/sub/f.txt"));
        assert_eq!(t.names("out"), ["src"]);
    }

    #[test]
    fn copy_in_same_folder_makes_unique_names() {
        let t = Temp::new();
        let f = t.file("a.txt", "a");
        copy_item(f.clone(), t.path(""), ConflictPolicy::Fail).unwrap();
        copy_item(f, t.path(""), ConflictPolicy::Overwrite).unwrap();
        let d = t.dir("my.dir");
        copy_item(d, t.path(""), ConflictPolicy::Fail).unwrap();
        assert_eq!(
            t.names(""),
            ["a (copy 2).txt", "a (copy).txt", "a.txt", "my.dir", "my.dir (copy)"]
        );
    }

    #[test]
    fn conflicts_follow_the_policy() {
        let t = Temp::new();
        let f = t.file("a", "new");
        t.file("out/a", "old");
        let out = t.path("out");
        assert!(matches!(
            copy_item(f.clone(), out.clone(), ConflictPolicy::Fail),
            Err(FileError::AlreadyExists)
        ));
        assert_eq!(t.read("out/a"), "old");
        copy_item(f.clone(), out.clone(), ConflictPolicy::KeepBoth).unwrap();
        assert_eq!(t.read("out/a (copy)"), "new");
        copy_item(f, out, ConflictPolicy::Overwrite).unwrap();
        assert_eq!(t.read("out/a"), "new");
        assert_eq!(t.names("out"), ["a", "a (copy)"]);
    }

    #[test]
    fn refuses_folder_into_itself() {
        let t = Temp::new();
        let d = t.dir("d");
        let sub = t.dir("d/sub");
        for dest in [d.clone(), sub] {
            assert!(matches!(
                copy_item(d.clone(), dest.clone(), ConflictPolicy::Fail),
                Err(FileError::IntoItself)
            ));
            assert!(matches!(
                move_item(d.clone(), dest, ConflictPolicy::Overwrite),
                Err(FileError::IntoItself)
            ));
        }
        // A sibling that only shares the name prefix is fine.
        copy_item(d, t.dir("d2"), ConflictPolicy::Fail).unwrap();
        assert!(t.has("d2/d/sub"));
    }

    #[test]
    fn never_overwrites_a_parent_of_the_source() {
        let t = Temp::new();
        let inner = t.file("x/x", "keep");
        for result in [
            copy_item(inner.clone(), t.path(""), ConflictPolicy::Overwrite),
            move_item(inner, t.path(""), ConflictPolicy::Overwrite),
        ] {
            assert!(matches!(result, Err(FileError::ReplacesSource)));
        }
        assert_eq!(t.read("x/x"), "keep");
    }

    #[test]
    fn moves_by_rename_and_by_copy() {
        for allow_rename in [true, false] {
            let t = Temp::new();
            t.file("d/f", "new");
            t.file("out/d/old", "old");
            transfer(
                Path::new(&t.path("d")),
                Path::new(&t.path("out")),
                ConflictPolicy::Overwrite,
                true,
                allow_rename,
            )
            .unwrap();
            assert!(!t.has("d"));
            assert_eq!(t.names("out"), ["d"]);
            assert_eq!(t.names("out/d"), ["f"]);
        }
    }

    #[test]
    fn move_into_same_folder_does_nothing() {
        let t = Temp::new();
        let f = t.file("a", "a");
        assert!(matches!(
            move_item(f, t.path(""), ConflictPolicy::Fail),
            Err(FileError::SameFolder)
        ));
        assert_eq!(t.names(""), ["a"]);
    }

    #[cfg(unix)]
    #[test]
    fn links_are_not_followed() {
        let t = Temp::new();
        t.file("real/f", "keep");
        t.dir("d");
        std::os::unix::fs::symlink(t.path("real"), t.path("d/link")).unwrap();
        copy_item(t.path("d"), t.dir("out"), ConflictPolicy::Fail).unwrap();
        assert!(fs::symlink_metadata(t.path("out/d/link"))
            .unwrap()
            .file_type()
            .is_symlink());
        delete_item(t.path("d")).unwrap();
        assert_eq!(t.read("real/f"), "keep");
    }
}
