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
    #[error("This is the trash folder or something inside it")]
    IsTrash,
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
    check_name(&new_name)?;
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
    transfer(Path::new(&source), Path::new(&dest_dir), policy, false, true)?;
    Ok(())
}

/// Moves a file or folder into `dest_dir`: instant rename when possible,
/// otherwise copy and then delete the original.
#[uniffi::export]
pub fn move_item(source: String, dest_dir: String, policy: ConflictPolicy) -> Result<(), FileError> {
    transfer(Path::new(&source), Path::new(&dest_dir), policy, true, true)?;
    Ok(())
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
) -> Result<PathBuf, FileError> {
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
    Ok(target)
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

fn check_name(name: &str) -> Result<(), FileError> {
    if name.trim().is_empty() || name == "." || name == ".." || name.contains(['/', '\0']) {
        return Err(FileError::InvalidName);
    }
    Ok(())
}

/// Creates a folder in `parent` and returns its path. Never overwrites.
#[uniffi::export]
pub fn create_folder(parent: String, name: String) -> Result<String, FileError> {
    check_name(&name)?;
    let path = Path::new(&parent).join(&name);
    if exists(&path)? {
        return Err(FileError::AlreadyExists);
    }
    fs::create_dir(&path)?;
    Ok(text(&path))
}

#[derive(Debug, uniffi::Record)]
pub struct BatchFailure {
    pub name: String,
    pub message: String,
}

/// Result of an operation on several items. One failing item does not stop
/// the others.
#[derive(Debug, Default, uniffi::Record)]
pub struct BatchReport {
    /// Paths that appeared or disappeared, for refreshing the media index.
    pub changed: Vec<String>,
    pub failures: Vec<BatchFailure>,
}

impl BatchReport {
    fn fail(&mut self, path: &str, error: impl std::fmt::Display) {
        let name = Path::new(path)
            .file_name()
            .map_or_else(|| path.to_string(), |n| n.to_string_lossy().into_owned());
        self.failures.push(BatchFailure {
            name,
            message: error.to_string(),
        });
    }
}

#[uniffi::export]
pub fn copy_items(
    sources: Vec<String>,
    dest_dir: String,
    policy: ConflictPolicy,
) -> Result<BatchReport, FileError> {
    transfer_all(&sources, Path::new(&dest_dir), policy, false)
}

#[uniffi::export]
pub fn move_items(
    sources: Vec<String>,
    dest_dir: String,
    policy: ConflictPolicy,
) -> Result<BatchReport, FileError> {
    transfer_all(&sources, Path::new(&dest_dir), policy, true)
}

/// With `ConflictPolicy::Fail`, returns `AlreadyExists` before touching
/// anything if any item would collide, so the caller can ask once.
fn transfer_all(
    sources: &[String],
    dest_dir: &Path,
    policy: ConflictPolicy,
    is_move: bool,
) -> Result<BatchReport, FileError> {
    let dest = fs::canonicalize(dest_dir)?;
    if policy == ConflictPolicy::Fail {
        for source in sources.iter().map(Path::new) {
            let (Some(name), Some(parent)) = (source.file_name(), source.parent()) else {
                continue;
            };
            let Ok(parent) = fs::canonicalize(parent) else {
                continue;
            };
            let into_itself = fs::symlink_metadata(source).is_ok_and(|m| m.is_dir())
                && dest.starts_with(parent.join(name));
            if parent != dest && !into_itself && exists(source)? && exists(&dest.join(name))? {
                return Err(FileError::AlreadyExists);
            }
        }
    }

    let mut report = BatchReport::default();
    // Targets written by this batch must never be overwritten by it.
    let mut written: Vec<PathBuf> = Vec::new();
    for (index, path) in sources.iter().enumerate() {
        let source = Path::new(path);
        let target = source.file_name().map(|name| dest.join(name));
        let mut policy = policy;
        if let Some(target) = &target {
            if written.contains(target) {
                policy = ConflictPolicy::KeepBoth;
            } else if policy == ConflictPolicy::Overwrite
                && sources.iter().enumerate().any(|(other, s)| {
                    other != index && real_path(Path::new(s)).is_some_and(|s| s.starts_with(target))
                        && real_path(source).as_ref() != Some(target)
                })
            {
                report.fail(path, FileError::ReplacesSource);
                continue;
            }
        }
        match transfer(source, &dest, policy, is_move, true) {
            Ok(target) => {
                if is_move {
                    report.changed.push(path.clone());
                }
                report.changed.push(text(&target));
                written.push(target);
            }
            Err(e) => report.fail(path, e),
        }
    }
    Ok(report)
}

/// Permanently deletes several items.
#[uniffi::export]
pub fn delete_items(paths: Vec<String>) -> BatchReport {
    let mut report = BatchReport::default();
    for path in paths {
        match delete_item(path.clone()) {
            Ok(()) => report.changed.push(path),
            Err(e) => report.fail(&path, e),
        }
    }
    report
}

// ---- Trash ----
//
// <trash>/<id>/data/<original name>   the item itself
// <trash>/<id>/info                   "<deletion time>\n<original path>"

#[derive(Debug, uniffi::Record)]
pub struct TrashEntry {
    pub id: String,
    pub name: String,
    pub original_path: String,
    pub deleted_unix_seconds: i64,
    /// For folders: the size of everything inside.
    pub size_bytes: u64,
    pub is_dir: bool,
}

fn prepare_trash(trash_dir: &str) -> Result<PathBuf, FileError> {
    let trash = Path::new(trash_dir);
    fs::create_dir_all(trash)?;
    // Keeps gallery and music apps from showing deleted media.
    let marker = trash.join(".nomedia");
    if !exists(&marker)? {
        fs::File::create(marker)?;
    }
    Ok(fs::canonicalize(trash)?)
}

/// Moves items into the trash: an instant rename when possible.
#[uniffi::export]
pub fn trash_items(paths: Vec<String>, trash_dir: String) -> Result<BatchReport, FileError> {
    let trash = prepare_trash(&trash_dir)?;
    let mut report = BatchReport::default();
    for path in paths {
        match trash_one(Path::new(&path), &trash) {
            Ok(()) => report.changed.push(path),
            Err(e) => report.fail(&path, e),
        }
    }
    Ok(report)
}

#[uniffi::export]
pub fn trash_item(path: String, trash_dir: String) -> Result<(), FileError> {
    trash_one(Path::new(&path), &prepare_trash(&trash_dir)?)
}

fn trash_one(source: &Path, trash: &Path) -> Result<(), FileError> {
    fs::symlink_metadata(source)?;
    let name = source.file_name().ok_or(FileError::InvalidName)?;
    let real = real_path(source).ok_or(FileError::NotFound)?;
    if real.starts_with(trash) || trash.starts_with(&real) {
        return Err(FileError::IsTrash);
    }
    let now = std::time::SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default();
    let slot = new_slot(trash, now.as_millis())?;
    let data = slot.join("data");
    let result = fs::create_dir(&data)
        .and_then(|()| {
            fs::write(
                slot.join("info"),
                format!("{}\n{}", now.as_secs(), text(source)),
            )
        })
        .map_err(FileError::from)
        .and_then(|()| transfer(source, &data, ConflictPolicy::Fail, true, true));
    match result {
        Ok(_) => Ok(()),
        Err(e) => {
            // A complete copy may exist if only removing the original failed.
            if !exists(&data.join(name)).unwrap_or(true) {
                let _ = fs::remove_dir_all(&slot);
            }
            Err(e)
        }
    }
}

fn new_slot(trash: &Path, millis: u128) -> io::Result<PathBuf> {
    let mut number = 0u32;
    loop {
        let slot = trash.join(format!("{millis}-{number}"));
        match fs::create_dir(&slot) {
            Ok(()) => return Ok(slot),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => number += 1,
            Err(e) => return Err(e),
        }
    }
}

/// The slot of `id`, refusing anything that would leave the trash folder.
fn slot_of(trash_dir: &str, id: &str) -> Result<PathBuf, FileError> {
    check_name(id)?;
    let slot = Path::new(trash_dir).join(id);
    fs::symlink_metadata(&slot)?;
    Ok(slot)
}

/// The trashed item and its recorded deletion time and original path.
fn read_slot(slot: &Path) -> Result<(PathBuf, i64, String), FileError> {
    let info = fs::read_to_string(slot.join("info"))?;
    let (time, original) = info.split_once('\n').ok_or(FileError::NotFound)?;
    let name = Path::new(original).file_name().ok_or(FileError::NotFound)?;
    let item = slot.join("data").join(name);
    fs::symlink_metadata(&item)?;
    Ok((item, time.parse().unwrap_or(0), original.to_string()))
}

/// Trashed items, most recently deleted first. Damaged entries are skipped.
#[uniffi::export]
pub fn list_trash(trash_dir: String) -> Result<Vec<TrashEntry>, FileError> {
    let mut entries = Vec::new();
    if !exists(Path::new(&trash_dir))? {
        return Ok(entries);
    }
    for slot in fs::read_dir(&trash_dir)? {
        let slot = slot?;
        let Ok((item, deleted, original_path)) = read_slot(&slot.path()) else {
            continue;
        };
        let Ok(meta) = fs::symlink_metadata(&item) else {
            continue;
        };
        entries.push(TrashEntry {
            id: slot.file_name().to_string_lossy().into_owned(),
            name: item
                .file_name()
                .map(|n| n.to_string_lossy().into_owned())
                .unwrap_or_default(),
            original_path,
            deleted_unix_seconds: deleted,
            size_bytes: tree_size(&item),
            is_dir: meta.is_dir(),
        });
    }
    entries.sort_by(|a, b| {
        b.deleted_unix_seconds
            .cmp(&a.deleted_unix_seconds)
            .then_with(|| a.name.cmp(&b.name))
    });
    Ok(entries)
}

fn tree_size(path: &Path) -> u64 {
    let Ok(meta) = fs::symlink_metadata(path) else {
        return 0;
    };
    if !meta.is_dir() {
        return meta.len();
    }
    fs::read_dir(path).map_or(0, |items| {
        items.flatten().map(|item| tree_size(&item.path())).sum()
    })
}

/// Puts an item back in its original folder, recreating the folder if needed.
/// A taken name gets a "(copy)" name; nothing is overwritten.
#[uniffi::export]
pub fn restore_item(id: String, trash_dir: String) -> Result<String, FileError> {
    let slot = slot_of(&trash_dir, &id)?;
    let (item, _, original) = read_slot(&slot)?;
    let parent = Path::new(&original).parent().ok_or(FileError::InvalidName)?;
    fs::create_dir_all(parent)?;
    // The slot is inside another folder than `parent`, so this is a real move.
    let target = transfer(&item, parent, ConflictPolicy::KeepBoth, true, true)?;
    // The item is safely back; a leftover empty slot is not an error.
    let _ = fs::remove_dir_all(&slot);
    Ok(text(&target))
}

#[uniffi::export]
pub fn restore_items(ids: Vec<String>, trash_dir: String) -> BatchReport {
    let mut report = BatchReport::default();
    for id in ids {
        let name = slot_of(&trash_dir, &id)
            .and_then(|slot| read_slot(&slot))
            .map_or_else(|_| id.clone(), |(_, _, original)| original);
        match restore_item(id, trash_dir.clone()) {
            Ok(target) => report.changed.push(target),
            Err(e) => report.fail(&name, e),
        }
    }
    report
}

/// Permanently deletes chosen items from the trash.
#[uniffi::export]
pub fn delete_trash_items(ids: Vec<String>, trash_dir: String) -> BatchReport {
    let mut report = BatchReport::default();
    for id in ids {
        let slot = match slot_of(&trash_dir, &id) {
            Ok(slot) => slot,
            Err(e) => {
                report.fail(&id, e);
                continue;
            }
        };
        let item = read_slot(&slot).map(|(item, _, _)| item);
        match remove_any(&slot) {
            Ok(()) => report.changed.extend(item.ok().map(|p| text(&p))),
            Err(e) => report.fail(&id, e),
        }
    }
    report
}

/// Permanently deletes everything in the trash.
#[uniffi::export]
pub fn empty_trash(trash_dir: String) -> Result<BatchReport, FileError> {
    let mut report = BatchReport::default();
    if !exists(Path::new(&trash_dir))? {
        return Ok(report);
    }
    for slot in fs::read_dir(&trash_dir)? {
        let slot = slot?;
        if slot.file_name() == OsStr::new(".nomedia") {
            continue;
        }
        let item = read_slot(&slot.path()).map(|(item, _, _)| item);
        match remove_any(&slot.path()) {
            Ok(()) => report.changed.extend(item.ok().map(|p| text(&p))),
            Err(e) => report.fail(&text(&slot.path()), e),
        }
    }
    Ok(report)
}

/// `path` with its parent resolved; a link at `path` itself is not followed.
fn real_path(path: &Path) -> Option<PathBuf> {
    Some(fs::canonicalize(path.parent()?).ok()?.join(path.file_name()?))
}

fn text(path: &Path) -> String {
    path.to_string_lossy().into_owned()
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

    fn ids(t: &Temp) -> Vec<String> {
        list_trash(t.path(".trash"))
            .unwrap()
            .into_iter()
            .map(|e| e.id)
            .collect()
    }

    #[test]
    fn creates_folders_without_overwriting() {
        let t = Temp::new();
        create_folder(t.path(""), "new".into()).unwrap();
        assert!(t.has("new"));
        assert!(matches!(
            create_folder(t.path(""), "new".into()),
            Err(FileError::AlreadyExists)
        ));
        for bad in ["", " ", "a/b", ".."] {
            assert!(matches!(
                create_folder(t.path(""), bad.into()),
                Err(FileError::InvalidName)
            ));
        }
    }

    #[test]
    fn batch_asks_before_doing_anything() {
        let t = Temp::new();
        let sources = vec![t.file("a", "1"), t.file("b", "2")];
        t.file("out/b", "old");
        assert!(matches!(
            move_items(sources.clone(), t.path("out"), ConflictPolicy::Fail),
            Err(FileError::AlreadyExists)
        ));
        assert!(t.has("a") && !t.has("out/a"));
        let report = copy_items(sources, t.path("out"), ConflictPolicy::KeepBoth).unwrap();
        assert!(report.failures.is_empty());
        assert_eq!(t.names("out"), ["a", "b", "b (copy)"]);
    }

    #[test]
    fn batch_skips_failures_and_continues() {
        let t = Temp::new();
        let d = t.dir("d");
        let f = t.file("f", "1");
        let report = move_items(
            vec![d, t.path("missing"), f],
            t.dir("d/sub"),
            ConflictPolicy::Fail,
        )
        .unwrap();
        assert_eq!(report.failures.len(), 2);
        assert_eq!(t.read("d/sub/f"), "1");
    }

    #[test]
    fn batch_never_overwrites_its_own_items() {
        let t = Temp::new();
        let sources = vec![t.file("x/same", "x"), t.file("y/same", "y")];
        t.file("out/same", "old");
        move_items(sources, t.path("out"), ConflictPolicy::Overwrite).unwrap();
        assert_eq!(t.read("out/same"), "x");
        assert_eq!(t.read("out/same (copy)"), "y");

        // Overwriting a folder that holds another chosen item is refused.
        let sources = vec![t.file("p/dir", "new"), t.file("q/dir/inner", "keep")];
        let report = move_items(sources, t.path("q"), ConflictPolicy::Overwrite).unwrap();
        assert_eq!(report.failures.len(), 1);
        assert!(t.has("p/dir"));
    }

    #[test]
    fn deletes_several_items() {
        let t = Temp::new();
        let report = delete_items(vec![t.file("a", "1"), t.path("missing")]);
        assert_eq!((report.changed.len(), report.failures.len()), (1, 1));
        assert!(!t.has("a"));
    }

    #[test]
    fn trash_keeps_same_names_apart_and_restores_without_overwriting() {
        let t = Temp::new();
        let trash = t.path(".trash");
        trash_item(t.file("one/a.txt", "1"), trash.clone()).unwrap();
        trash_item(t.file("two/a.txt", "2"), trash.clone()).unwrap();
        let entries = list_trash(trash.clone()).unwrap();
        assert_eq!(entries.len(), 2);
        assert!(entries.iter().all(|e| e.name == "a.txt" && e.size_bytes == 1));

        fs::remove_dir(t.path("one")).unwrap();
        t.file("two/a.txt", "new");
        let report = restore_items(ids(&t), trash);
        assert!(report.failures.is_empty());
        assert_eq!(t.read("one/a.txt"), "1");
        assert_eq!(t.read("two/a.txt"), "new");
        assert_eq!(t.read("two/a (copy).txt"), "2");
        assert!(ids(&t).is_empty());
    }

    #[test]
    fn trash_handles_folders_delete_forever_and_empty() {
        let t = Temp::new();
        let trash = t.path(".trash");
        t.file("d/sub/f", "abc");
        let report = trash_items(vec![t.path("d"), t.file("g", "1")], trash.clone()).unwrap();
        assert_eq!(report.changed.len(), 2);
        let entries = list_trash(trash.clone()).unwrap();
        let folder = entries.iter().find(|e| e.name == "d").unwrap();
        assert!(folder.is_dir && folder.size_bytes == 3);

        delete_trash_items(vec![folder.id.clone()], trash.clone());
        assert_eq!(ids(&t).len(), 1);
        empty_trash(trash).unwrap();
        assert_eq!(t.names(".trash"), [".nomedia"]);
    }

    #[test]
    fn trash_refuses_itself_and_bad_ids() {
        let t = Temp::new();
        let trash = t.path(".trash");
        trash_item(t.file("a", "1"), trash.clone()).unwrap();
        for path in [trash.clone(), t.path(""), t.path(".trash/.nomedia")] {
            assert!(trash_item(path, trash.clone()).is_err());
        }
        let report = delete_trash_items(vec!["..".into(), "x/y".into()], trash);
        assert_eq!(report.failures.len(), 2);
        assert_eq!(ids(&t).len(), 1);
    }
}
