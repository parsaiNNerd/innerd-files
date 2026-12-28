use std::{
    cmp::Ordering as Order,
    ffi::OsStr,
    fs,
    io::{self, Read},
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicBool, AtomicU64, Ordering},
        Arc, Condvar, Mutex,
    },
    time::{Duration, Instant, UNIX_EPOCH},
};

uniffi::setup_scaffolding!();

/// Bytes copied between two looks at the cancel flag.
const COPY_CHUNK: u64 = 4 * 1024 * 1024;

mod archive;
mod office;
mod pdf;
mod pdf_text;
mod progress;
mod walk;
pub use archive::{
    compress_archive_job, compress_items, compress_items_job, extract_archive_entry,
    extract_archive_job, extract_zip, extract_zip_job, list_archive, ArchiveEntry,
    ArchiveFormat,
};
pub use office::{open_office, OfficeDoc, OfficeError, OfficeKind, OfficePage};
pub use progress::{CancelToken, Progress, ProgressListener};
use progress::Tracker;

#[derive(Debug, Clone, uniffi::Record)]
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
    #[error("Cannot read this zip file. It may be damaged or unsupported ({0})")]
    BadZip(String),
    #[error("This zip file is unsafe: it contains paths that lead outside the folder")]
    UnsafeZip,
    #[error("This archive needs a password")]
    PasswordRequired,
    #[error("Wrong password")]
    WrongPassword,
    #[error("Unsupported archive format ({0})")]
    UnsupportedArchive(String),
    #[error("Cancelled")]
    Cancelled,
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

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum SortKey {
    Name,
    Date,
    Size,
    Type,
}

#[derive(Debug, Clone, Copy, uniffi::Record)]
pub struct SortOrder {
    pub key: SortKey,
    pub ascending: bool,
    /// Folders stay on top in both directions.
    pub folders_first: bool,
}

const DEFAULT_SORT: SortOrder = SortOrder {
    key: SortKey::Name,
    ascending: true,
    folders_first: true,
};

/// Ignores case and compares runs of digits as numbers: "file2" < "file10".
fn natural_cmp(a: &str, b: &str) -> Order {
    let (a, b) = (a.to_lowercase(), b.to_lowercase());
    let (mut a, mut b) = (a.as_str(), b.as_str());
    loop {
        let (Some(x), Some(y)) = (a.chars().next(), b.chars().next()) else {
            return a.len().cmp(&b.len());
        };
        let order = if x.is_ascii_digit() && y.is_ascii_digit() {
            let digits = |s: &str| s.find(|c: char| !c.is_ascii_digit()).unwrap_or(s.len());
            let (first, rest_a) = a.split_at(digits(a));
            let (second, rest_b) = b.split_at(digits(b));
            (a, b) = (rest_a, rest_b);
            let (first, second) = (
                first.trim_start_matches('0'),
                second.trim_start_matches('0'),
            );
            first.len().cmp(&second.len()).then_with(|| first.cmp(second))
        } else {
            a = &a[x.len_utf8()..];
            b = &b[y.len_utf8()..];
            x.cmp(&y)
        };
        if order != Order::Equal {
            return order;
        }
    }
}

fn extension(name: &str) -> String {
    Path::new(name)
        .extension()
        .map_or_else(String::new, |e| e.to_string_lossy().to_lowercase())
}

/// (name, is folder, size, date)
type SortFields<'a> = (&'a str, bool, u64, i64);

fn compare(a: SortFields, b: SortFields, sort: SortOrder) -> Order {
    if sort.folders_first && a.1 != b.1 {
        return b.1.cmp(&a.1);
    }
    let by_key = match sort.key {
        SortKey::Name => Order::Equal,
        SortKey::Date => a.3.cmp(&b.3),
        // A folder's own size says nothing about its content.
        SortKey::Size => (if a.1 { 0 } else { a.2 }).cmp(&if b.1 { 0 } else { b.2 }),
        SortKey::Type => {
            let kind = |f: SortFields| if f.1 { String::new() } else { extension(f.0) };
            kind(a).cmp(&kind(b))
        }
    };
    let order = by_key.then_with(|| natural_cmp(a.0, b.0));
    if sort.ascending {
        order
    } else {
        order.reverse()
    }
}

fn sort_entries(entries: &mut [FileEntry], sort: SortOrder) {
    fn fields(e: &FileEntry) -> SortFields<'_> {
        (&e.name, e.is_dir, e.size_bytes, e.modified_unix_seconds)
    }
    entries.sort_by(|a, b| {
        compare(fields(a), fields(b), sort).then_with(|| a.path.cmp(&b.path))
    });
}

fn entry_from(path: &Path, meta: &fs::Metadata) -> FileEntry {
    let modified = meta
        .modified()
        .ok()
        .and_then(|t| t.duration_since(UNIX_EPOCH).ok())
        .map_or(0, |d| d.as_secs() as i64);
    FileEntry {
        name: path
            .file_name()
            .map_or_else(String::new, |n| n.to_string_lossy().into_owned()),
        path: path.to_string_lossy().into_owned(),
        is_dir: meta.is_dir(),
        size_bytes: meta.len(),
        modified_unix_seconds: modified,
    }
}

/// Folders first, then files, each sorted by name ignoring case.
#[uniffi::export]
pub fn list_dir(path: String, show_hidden: bool) -> Result<Vec<FileEntry>, FileError> {
    list_dir_sorted(path, DEFAULT_SORT, show_hidden)
}

#[uniffi::export]
pub fn list_dir_sorted(
    path: String,
    sort: SortOrder,
    show_hidden: bool,
) -> Result<Vec<FileEntry>, FileError> {
    let mut entries = Vec::new();
    for item in fs::read_dir(Path::new(&path))? {
        let item = item?;
        if !is_visible(&item.file_name(), show_hidden) {
            continue;
        }
        let full = item.path();
        // Follow symlinks; keep broken ones. Skip items that vanished.
        let Ok(meta) = fs::metadata(&full).or_else(|_| item.metadata()) else {
            continue;
        };
        entries.push(entry_from(&full, &meta));
    }
    sort_entries(&mut entries, sort);
    Ok(entries)
}

#[uniffi::export(callback_interface)]
pub trait ListListener: Send + Sync {
    /// The first items of a large folder, already in their final order.
    fn on_first(&self, entries: Vec<FileEntry>);
}

/// Same result as `list_dir_sorted`. When sorting by name or type, a folder
/// with more than `first` items also hands over its first `first` items before
/// the sizes and dates of the rest are read. Date and size order need every
/// item read first, so they report nothing early.
#[uniffi::export]
pub fn list_dir_chunked(
    path: String,
    sort: SortOrder,
    show_hidden: bool,
    first: u32,
    listener: Box<dyn ListListener>,
) -> Result<Vec<FileEntry>, FileError> {
    let first = first as usize;
    if first == 0 || !matches!(sort.key, SortKey::Name | SortKey::Type) {
        return list_dir_sorted(path, sort, show_hidden);
    }
    // Names and kinds come with the folder listing, without a look at each file.
    let mut items = Vec::new();
    for item in fs::read_dir(Path::new(&path))? {
        let item = item?;
        let name = item.file_name();
        if !is_visible(&name, show_hidden) {
            continue;
        }
        let Ok(kind) = item.file_type() else { continue };
        let is_dir = if kind.is_symlink() {
            fs::metadata(item.path()).is_ok_and(|m| m.is_dir())
        } else {
            kind.is_dir()
        };
        items.push((name.to_string_lossy().into_owned(), is_dir, item));
    }
    items.sort_by(|a, b| {
        compare((&a.0, a.1, 0, 0), (&b.0, b.1, 0, 0), sort).then_with(|| a.0.cmp(&b.0))
    });
    let large = items.len() > first;
    let mut reported = false;
    let mut entries = Vec::with_capacity(items.len());
    for (_, _, item) in items {
        if large && !reported && entries.len() == first {
            listener.on_first(entries.clone());
            reported = true;
        }
        let full = item.path();
        let Ok(meta) = fs::metadata(&full).or_else(|_| item.metadata()) else {
            continue;
        };
        entries.push(entry_from(&full, &meta));
    }
    // Already in order, unless something changed while it was being read.
    sort_entries(&mut entries, sort);
    Ok(entries)
}

/// The trash folder. It never appears in lists, searches or folder totals.
const TRASH_NAME: &str = ".FilesTrash";

/// Names starting with "." are hidden; the trash folder always is.
fn is_visible(name: &OsStr, show_hidden: bool) -> bool {
    name != OsStr::new(TRASH_NAME)
        && (show_hidden || !name.as_encoded_bytes().starts_with(b"."))
}

// ---- Details ----

/// Totals of everything inside a folder, at any depth.
#[derive(Debug, Default, uniffi::Record)]
pub struct FolderInfo {
    pub size_bytes: u64,
    pub files: u64,
    pub folders: u64,
    /// Some folders could not be read, so the totals are too low.
    pub incomplete: bool,
}

/// Counts hidden items too, as they take up space, but not the trash.
/// Links are counted as files and never followed. A cancelled `token` stops
/// the count early.
#[uniffi::export]
pub fn folder_info(path: String, token: Arc<SearchToken>) -> Result<FolderInfo, FileError> {
    fs::read_dir(&path)?;
    let size = AtomicU64::new(0);
    let files = AtomicU64::new(0);
    let folders = AtomicU64::new(0);
    let incomplete = AtomicBool::new(false);
    let stopped = || token.0.load(Ordering::Relaxed);
    walk::walk(Path::new(&path), &stopped, &|folder, found| {
        let Ok(items) = fs::read_dir(folder) else {
            incomplete.store(true, Ordering::Relaxed);
            return;
        };
        for item in items {
            if stopped() {
                return;
            }
            let Ok(item) = item else {
                incomplete.store(true, Ordering::Relaxed);
                continue;
            };
            if !is_visible(&item.file_name(), true) {
                continue;
            }
            // Does not follow links.
            let Ok(meta) = item.metadata() else {
                incomplete.store(true, Ordering::Relaxed);
                continue;
            };
            if meta.is_dir() {
                folders.fetch_add(1, Ordering::Relaxed);
                found.push(item.path());
            } else {
                files.fetch_add(1, Ordering::Relaxed);
                size.fetch_add(meta.len(), Ordering::Relaxed);
            }
        }
    });
    Ok(FolderInfo {
        size_bytes: size.into_inner(),
        files: files.into_inner(),
        folders: folders.into_inner(),
        incomplete: incomplete.into_inner(),
    })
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
    transfer(Path::new(&source), Path::new(&dest_dir), policy, false, true, &mut Tracker::silent())?;
    Ok(())
}

/// Moves a file or folder into `dest_dir`: instant rename when possible,
/// otherwise copy and then delete the original.
#[uniffi::export]
pub fn move_item(source: String, dest_dir: String, policy: ConflictPolicy) -> Result<(), FileError> {
    transfer(Path::new(&source), Path::new(&dest_dir), policy, true, true, &mut Tracker::silent())?;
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
    tracker: &mut Tracker,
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
        if let Err(e) = copy_tree(&real_source, &staged, tracker) {
            // Nothing is there if cancelling came before the first write.
            let _ = remove_any(&staged);
            return Err(e);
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
    /// The user stopped the operation before it was complete.
    pub cancelled: bool,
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

pub fn copy_items(
    sources: Vec<String>,
    dest_dir: String,
    policy: ConflictPolicy,
) -> Result<BatchReport, FileError> {
    let mut tracker = Tracker::silent();
    transfer_all(&sources, Path::new(&dest_dir), policy, false, &mut tracker)
}

pub fn move_items(
    sources: Vec<String>,
    dest_dir: String,
    policy: ConflictPolicy,
) -> Result<BatchReport, FileError> {
    let mut tracker = Tracker::silent();
    transfer_all(&sources, Path::new(&dest_dir), policy, true, &mut tracker)
}

/// Copies or moves with progress reports; `token` stops it. Items finished
/// before cancelling stay, the unfinished one leaves nothing behind.
#[uniffi::export]
pub fn transfer_items_job(
    sources: Vec<String>,
    dest_dir: String,
    policy: ConflictPolicy,
    is_move: bool,
    token: Arc<CancelToken>,
    listener: Box<dyn ProgressListener>,
) -> Result<BatchReport, FileError> {
    let mut tracker = Tracker::new(listener.as_ref(), &token);
    transfer_all(&sources, Path::new(&dest_dir), policy, is_move, &mut tracker)
}

/// Bytes of file content at `path`, links not followed.
fn content_size(path: &Path, skip_trash: bool) -> u64 {
    let skip = skip_trash.then_some(TRASH_NAME);
    walk::size_below(path, skip, fs::Metadata::is_file)
}

/// A move within one storage is a rename and copies nothing.
fn needs_copy(source: &Path, dest: &Path, is_move: bool) -> bool {
    #[cfg(unix)]
    {
        use std::os::unix::fs::MetadataExt;
        if let (true, Ok(a), Ok(b)) = (is_move, fs::symlink_metadata(source), fs::metadata(dest)) {
            return a.dev() != b.dev();
        }
    }
    let _ = (source, dest, is_move);
    true
}

/// With `ConflictPolicy::Fail`, returns `AlreadyExists` before touching
/// anything if any item would collide, so the caller can ask once.
fn transfer_all(
    sources: &[String],
    dest_dir: &Path,
    policy: ConflictPolicy,
    is_move: bool,
    tracker: &mut Tracker,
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

    tracker.total = sources
        .iter()
        .map(Path::new)
        .filter(|source| needs_copy(source, &dest, is_move))
        .map(|source| content_size(source, false))
        .sum();

    let mut report = BatchReport::default();
    // Targets written by this batch must never be overwritten by it.
    let mut written: Vec<PathBuf> = Vec::new();
    for (index, path) in sources.iter().enumerate() {
        if tracker.check().is_err() {
            report.cancelled = true;
            break;
        }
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
        match transfer(source, &dest, policy, is_move, true, tracker) {
            Ok(target) => {
                if is_move {
                    report.changed.push(path.clone());
                }
                report.changed.push(text(&target));
                written.push(target);
            }
            Err(FileError::Cancelled) => {
                report.cancelled = true;
                break;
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

// ---- Search ----

/// Lets the caller stop a search that is no longer wanted.
#[derive(Debug, Default, uniffi::Object)]
pub struct SearchToken(AtomicBool);

#[uniffi::export]
impl SearchToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::default()
    }

    pub fn cancel(&self) {
        self.0.store(true, Ordering::Relaxed);
    }
}

/// Matches are handed over when this many have gathered...
const BATCH_SIZE: usize = 50;
/// ...or this long after the last hand-over.
const BATCH_EVERY: Duration = Duration::from_millis(100);

#[uniffi::export(callback_interface)]
pub trait SearchListener: Send + Sync {
    /// More matches, in the order they were found. Never empty.
    fn on_matches(&self, entries: Vec<FileEntry>);
}

/// Everything a search found, for callers that do not need it piece by piece.
#[derive(Debug)]
pub struct SearchResult {
    pub entries: Vec<FileEntry>,
    /// There were more matches than the limit.
    pub truncated: bool,
}

/// Matches waiting to be handed over.
struct Pending {
    items: Vec<FileEntry>,
    /// All matches accepted so far, handed over or not.
    count: usize,
    /// Threads still searching.
    active: usize,
}

/// Counts a thread out even if it panics, so the search always ends.
struct Active<'a>(&'a Mutex<Pending>, &'a Condvar);

impl Drop for Active<'_> {
    fn drop(&mut self) {
        self.0.lock().unwrap_or_else(|e| e.into_inner()).active -= 1;
        self.1.notify_all();
    }
}

/// Finds files and folders below `root` whose name contains `query`,
/// ignoring case, and reports them in batches while searching. Returns whether
/// there were more than `limit` matches. Unreadable folders and the trash are
/// skipped, and links to folders are not followed. Unless `show_hidden`, hidden
/// items are left out and hidden folders are not entered.
#[uniffi::export]
pub fn search_items_stream(
    root: String,
    query: String,
    limit: u32,
    show_hidden: bool,
    token: Arc<SearchToken>,
    listener: Box<dyn SearchListener>,
) -> Result<bool, FileError> {
    run_search(root, &query, limit, show_hidden, &token, &mut |batch| {
        listener.on_matches(batch)
    })
}

/// Sorts search results once they are complete.
#[uniffi::export]
pub fn sort_found(mut entries: Vec<FileEntry>, sort: SortOrder) -> Vec<FileEntry> {
    sort_entries(&mut entries, sort);
    entries
}

/// The whole search at once, sorted.
pub fn search_items(
    root: String,
    query: String,
    limit: u32,
    sort: SortOrder,
    show_hidden: bool,
    token: Arc<SearchToken>,
) -> Result<SearchResult, FileError> {
    let mut entries = Vec::new();
    let truncated = run_search(root, &query, limit, show_hidden, &token, &mut |batch| {
        entries.extend(batch)
    })?;
    Ok(SearchResult {
        entries: sort_found(entries, sort),
        truncated,
    })
}

/// `emit` is only ever called on the calling thread.
fn run_search(
    root: String,
    query: &str,
    limit: u32,
    show_hidden: bool,
    token: &SearchToken,
    emit: &mut dyn FnMut(Vec<FileEntry>),
) -> Result<bool, FileError> {
    let needle = query.to_lowercase();
    let limit = limit as usize;
    fs::read_dir(&root)?;
    if needle.is_empty() {
        return Ok(false);
    }
    let threads = walk::threads();
    let walk = walk::Walk::new(vec![PathBuf::from(root)]);
    let pending = Mutex::new(Pending {
        items: Vec::new(),
        count: 0,
        active: threads,
    });
    let ready = Condvar::new();
    let full = AtomicBool::new(false);
    let stopped = || full.load(Ordering::Relaxed) || token.0.load(Ordering::Relaxed);
    let visit = |folder: &Path, folders: &mut Vec<PathBuf>| {
        for item in fs::read_dir(folder).into_iter().flatten().flatten() {
            if stopped() {
                break;
            }
            let Ok(kind) = item.file_type() else { continue };
            let name = item.file_name();
            if !is_visible(&name, show_hidden) {
                continue;
            }
            let path = item.path();
            if kind.is_dir() {
                folders.push(path.clone());
            }
            if name.to_string_lossy().to_lowercase().contains(&needle) {
                let Ok(meta) = fs::metadata(&path).or_else(|_| item.metadata()) else {
                    continue;
                };
                let mut pending = pending.lock().unwrap_or_else(|e| e.into_inner());
                if pending.count < limit {
                    pending.count += 1;
                    pending.items.push(entry_from(&path, &meta));
                    if pending.items.len() >= BATCH_SIZE {
                        ready.notify_all();
                    }
                } else {
                    full.store(true, Ordering::Relaxed);
                }
            }
        }
    };
    std::thread::scope(|scope| {
        for _ in 0..threads {
            scope.spawn(|| {
                let _active = Active(&pending, &ready);
                walk.work(&stopped, &visit);
            });
        }
        // This thread hands the matches over while the others search.
        let mut last = Instant::now();
        loop {
            let mut state = pending.lock().unwrap_or_else(|e| e.into_inner());
            while state.items.len() < BATCH_SIZE && state.active > 0 {
                let left = BATCH_EVERY.saturating_sub(last.elapsed());
                if left.is_zero() {
                    break;
                }
                state = ready
                    .wait_timeout(state, left)
                    .unwrap_or_else(|e| e.into_inner())
                    .0;
            }
            let count = state.items.len().min(BATCH_SIZE);
            let batch: Vec<_> = state.items.drain(..count).collect();
            let finished = state.active == 0 && state.items.is_empty();
            drop(state);
            last = Instant::now();
            if !batch.is_empty() && !token.0.load(Ordering::Relaxed) {
                emit(batch);
            }
            if finished {
                break;
            }
        }
    });
    Ok(full.into_inner())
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
        .and_then(|()| transfer(source, &data, ConflictPolicy::Fail, true, true, &mut Tracker::silent()));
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

/// Like `list_trash`, in the chosen order. "Date" is the deletion date.
#[uniffi::export]
pub fn list_trash_sorted(
    trash_dir: String,
    sort: SortOrder,
) -> Result<Vec<TrashEntry>, FileError> {
    fn fields(e: &TrashEntry) -> SortFields<'_> {
        (&e.name, e.is_dir, e.size_bytes, e.deleted_unix_seconds)
    }
    let mut entries = list_trash(trash_dir)?;
    // Folder sizes are known here, so they count when sorting by size.
    entries.sort_by(|a, b| {
        let order = if sort.key == SortKey::Size {
            if sort.folders_first && a.is_dir != b.is_dir {
                b.is_dir.cmp(&a.is_dir)
            } else {
                let order = a
                    .size_bytes
                    .cmp(&b.size_bytes)
                    .then_with(|| natural_cmp(&a.name, &b.name));
                if sort.ascending {
                    order
                } else {
                    order.reverse()
                }
            }
        } else {
            compare(fields(a), fields(b), sort)
        };
        order.then_with(|| a.id.cmp(&b.id))
    });
    Ok(entries)
}

fn tree_size(path: &Path) -> u64 {
    walk::size_below(path, None, |meta| !meta.is_dir())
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
    let target = transfer(&item, parent, ConflictPolicy::KeepBoth, true, true, &mut Tracker::silent())?;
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

/// Deletes forever what has been in the trash for more than `days` days.
/// Items whose deletion date cannot be read are kept.
#[uniffi::export]
pub fn delete_expired_trash(trash_dir: String, days: u32) -> Result<BatchReport, FileError> {
    let now = std::time::SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map_or(0, |time| time.as_secs() as i64);
    delete_older_than(Path::new(&trash_dir), expiry_cutoff(now, days))
}

/// Items deleted before this moment have expired.
fn expiry_cutoff(now: i64, days: u32) -> i64 {
    now.saturating_sub(i64::from(days) * 24 * 60 * 60)
}

fn delete_older_than(trash: &Path, cutoff: i64) -> Result<BatchReport, FileError> {
    let mut report = BatchReport::default();
    if !exists(trash)? {
        return Ok(report);
    }
    for slot in fs::read_dir(trash)? {
        let slot = slot?.path();
        let Ok((item, deleted, _)) = read_slot(&slot) else {
            continue;
        };
        // An unreadable date reads as 0; such items are kept.
        if deleted <= 0 || deleted >= cutoff {
            continue;
        }
        match remove_any(&slot) {
            Ok(()) => report.changed.push(text(&item)),
            Err(e) => report.fail(&text(&slot), e),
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

fn copy_tree(source: &Path, target: &Path, tracker: &mut Tracker) -> Result<(), FileError> {
    tracker.check()?;
    let meta = fs::symlink_metadata(source)?;
    if meta.is_dir() {
        fs::create_dir(target)?;
        for item in fs::read_dir(source)? {
            let item = item?;
            copy_tree(&item.path(), &target.join(item.file_name()), tracker)?;
        }
    } else if meta.is_file() {
        tracker.file(source);
        let mut input = fs::File::open(source)?;
        let mut output = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .open(target)?;
        loop {
            tracker.check()?;
            // Uses copy_file_range on Linux/Android. Unlike fs::copy it does
            // not set permissions, which shared storage can refuse.
            let copied = io::copy(&mut Read::take(&mut input, COPY_CHUNK), &mut output)?;
            if copied == 0 {
                break;
            }
            tracker.advance(copied);
        }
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
        )
        .into());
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
pub(crate) mod tests {
    use super::*;

    #[test]
    fn lists_folders_first_ignoring_case() {
        let dir = std::env::temp_dir().join(format!("filecore-test-{}", std::process::id()));
        fs::create_dir_all(dir.join("zeta")).unwrap();
        fs::write(dir.join("b.txt"), "12").unwrap();
        fs::write(dir.join("A.txt"), "1").unwrap();

        let list = list_dir(dir.to_string_lossy().into_owned(), false).unwrap();
        let names: Vec<_> = list.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, ["zeta", "A.txt", "b.txt"]);
        assert_eq!(list[2].size_bytes, 2);
        fs::remove_dir_all(dir).unwrap();
    }

    struct FirstItems(Arc<Mutex<Vec<Vec<FileEntry>>>>);

    impl ListListener for FirstItems {
        fn on_first(&self, entries: Vec<FileEntry>) {
            self.0.lock().unwrap().push(entries);
        }
    }

    #[test]
    fn chunked_list_reports_an_exact_prefix_then_everything() {
        let t = Temp::new();
        t.dir("d/sub10");
        t.dir("d/sub2");
        for i in 0..30 {
            let kind = if i % 2 == 0 { "txt" } else { "jpg" };
            t.file(&format!("d/File{i}.{kind}"), &"x".repeat(i));
        }
        t.file("d/.hidden", "");
        let paths = |list: &[FileEntry]| list.iter().map(|e| e.path.clone()).collect::<Vec<_>>();
        for key in [SortKey::Name, SortKey::Type, SortKey::Date, SortKey::Size] {
            for ascending in [true, false] {
                let sort = SortOrder { key, ascending, folders_first: true };
                let seen = Arc::new(Mutex::new(Vec::new()));
                let listener = Box::new(FirstItems(seen.clone()));
                let all = list_dir_chunked(t.path("d"), sort, false, 5, listener).unwrap();
                let plain = list_dir_sorted(t.path("d"), sort, false).unwrap();
                assert_eq!(paths(&all), paths(&plain));
                assert_eq!(all.len(), 32);
                let seen = seen.lock().unwrap();
                if matches!(key, SortKey::Name | SortKey::Type) {
                    assert_eq!(seen.len(), 1);
                    assert_eq!(paths(&seen[0]), paths(&plain[..5]));
                } else {
                    assert!(seen.is_empty());
                }
            }
        }
        // A folder that fits in one chunk reports nothing early.
        let seen = Arc::new(Mutex::new(Vec::new()));
        let listener = Box::new(FirstItems(seen.clone()));
        list_dir_chunked(t.path("d"), DEFAULT_SORT, false, 32, listener).unwrap();
        assert!(seen.lock().unwrap().is_empty());
    }

    #[test]
    fn missing_folder_is_not_found() {
        let result = list_dir("/no/such/folder/here".into(), false);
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
                &mut Tracker::silent(),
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

    fn order(key: SortKey, ascending: bool, folders_first: bool) -> SortOrder {
        SortOrder {
            key,
            ascending,
            folders_first,
        }
    }

    fn listed(t: &Temp, sort: SortOrder) -> Vec<String> {
        list_dir_sorted(t.path(""), sort, true)
            .unwrap()
            .into_iter()
            .map(|e| e.name)
            .collect()
    }

    fn search(t: &Temp, query: &str, limit: u32) -> SearchResult {
        search_items(
            t.path(""),
            query.into(),
            limit,
            DEFAULT_SORT,
            true,
            SearchToken::new(),
        )
        .unwrap()
    }

    #[test]
    fn sorts_names_naturally_and_by_other_keys() {
        let t = Temp::new();
        t.file("file10.a", "1");
        t.file("File2.b", "333");
        t.dir("zdir");
        assert_eq!(listed(&t, DEFAULT_SORT), ["zdir", "File2.b", "file10.a"]);
        assert_eq!(
            listed(&t, order(SortKey::Name, false, true)),
            ["zdir", "file10.a", "File2.b"]
        );
        assert_eq!(
            listed(&t, order(SortKey::Size, false, false)),
            ["File2.b", "file10.a", "zdir"]
        );
        assert_eq!(
            listed(&t, order(SortKey::Type, true, false)),
            ["zdir", "file10.a", "File2.b"]
        );
        assert_eq!(natural_cmp("a007", "a7"), Order::Equal);
        assert_eq!(natural_cmp("a9b", "a10"), Order::Less);
    }

    #[test]
    fn search_finds_nested_items_ignoring_case() {
        let t = Temp::new();
        t.file("a/b/c/Report.TXT", "1");
        t.dir("a/reports");
        t.file("a/other", "1");
        let result = search(&t, "rEpOrT", 500);
        let names: Vec<_> = result.entries.iter().map(|e| e.name.as_str()).collect();
        assert_eq!(names, ["reports", "Report.TXT"]);
        assert!(!result.truncated);
        assert!(search(&t, "", 500).entries.is_empty());
    }

    #[test]
    fn search_skips_the_trash() {
        let t = Temp::new();
        t.file(".FilesTrash/1/data/secret", "1");
        t.file("keep/secret", "1");
        assert_eq!(search(&t, "secret", 500).entries.len(), 1);
    }

    #[test]
    fn search_respects_limit_and_cancel() {
        let t = Temp::new();
        for i in 0..20 {
            t.file(&format!("d{}/match{i}", i % 4), "1");
        }
        let result = search(&t, "match", 5);
        assert_eq!(result.entries.len(), 5);
        assert!(result.truncated);
        assert!(!search(&t, "match", 20).truncated);

        let token = SearchToken::new();
        token.cancel();
        let result = search_items(t.path(""), "match".into(), 50, DEFAULT_SORT, true, token).unwrap();
        assert!(result.entries.is_empty());
    }

    #[cfg(unix)]
    #[test]
    fn search_skips_unreadable_folders_and_link_loops() {
        use std::os::unix::fs::PermissionsExt;
        let t = Temp::new();
        t.file("locked/x-hit", "1");
        t.file("open/x-hit", "1");
        std::os::unix::fs::symlink(t.path(""), t.path("open/loop")).unwrap();
        fs::set_permissions(t.path("locked"), fs::Permissions::from_mode(0o000)).unwrap();
        // Root can read everything, so only the other folder is certain.
        let hits = search(&t, "x-hit", 500).entries;
        fs::set_permissions(t.path("locked"), fs::Permissions::from_mode(0o755)).unwrap();
        assert!(hits.iter().any(|e| e.path.ends_with("open/x-hit")));
        assert!(hits.len() <= 2);
    }

    fn names_of(entries: &[FileEntry]) -> Vec<&str> {
        entries.iter().map(|e| e.name.as_str()).collect()
    }

    #[test]
    fn hidden_items_are_listed_only_on_request_and_trash_never() {
        let t = Temp::new();
        t.file(".secret", "1");
        t.file("plain", "1");
        t.dir(".config");
        t.dir(".FilesTrash");
        let shown = list_dir(t.path(""), false).unwrap();
        assert_eq!(names_of(&shown), ["plain"]);
        let all = list_dir(t.path(""), true).unwrap();
        assert_eq!(names_of(&all), [".config", ".secret", "plain"]);
    }

    #[test]
    fn search_filters_hidden_items_and_folders() {
        let t = Temp::new();
        t.file(".hit", "1");
        t.file(".dir/hit-inside", "1");
        t.file("a/hit", "1");
        t.file(".FilesTrash/1/data/hit", "1");
        let run = |root: String, show_hidden| {
            search_items(
                root,
                "hit".into(),
                500,
                DEFAULT_SORT,
                show_hidden,
                SearchToken::new(),
            )
            .unwrap()
            .entries
        };
        assert_eq!(names_of(&run(t.path(""), false)), ["hit"]);
        assert_eq!(
            names_of(&run(t.path(""), true)),
            [".hit", "hit", "hit-inside"]
        );
        // Searching from inside a hidden folder finds what is in it.
        assert_eq!(names_of(&run(t.path(".dir"), false)), ["hit-inside"]);
    }

    #[test]
    fn folder_info_totals_everything_but_the_trash() {
        let t = Temp::new();
        t.file("d/a", "12");
        t.file("d/sub/deeper/b", "345");
        t.file("d/.hidden", "6");
        t.file("d/.FilesTrash/1/data/old", "789");
        t.dir("d/empty");
        let info = folder_info(t.path("d"), SearchToken::new()).unwrap();
        assert_eq!((info.size_bytes, info.files, info.folders), (6, 3, 3));
        assert!(!info.incomplete);
    }

    #[test]
    fn folder_info_handles_missing_and_cancel() {
        let t = Temp::new();
        assert!(matches!(
            folder_info(t.path("missing"), SearchToken::new()),
            Err(FileError::NotFound)
        ));
        t.file("a", "1");
        let token = SearchToken::new();
        token.cancel();
        assert_eq!(folder_info(t.path(""), token).unwrap().files, 0);
    }

    #[cfg(unix)]
    #[test]
    fn folder_info_does_not_follow_links() {
        let t = Temp::new();
        t.file("real/big", "123456");
        t.dir("d");
        std::os::unix::fs::symlink(t.path("real"), t.path("d/link")).unwrap();
        let info = folder_info(t.path("d"), SearchToken::new()).unwrap();
        assert_eq!((info.files, info.folders), (1, 0));
    }

    /// Cancels once more than `.1` bytes are done while on the file `.0`.
    pub(crate) struct CancelAt(pub &'static str, pub u64, pub Arc<CancelToken>);

    impl ProgressListener for CancelAt {
        fn on_progress(&self, progress: Progress) {
            if progress.current == self.0 && progress.done_bytes > self.1 {
                self.2.cancel();
            }
        }
    }

    #[test]
    fn cancelled_copy_keeps_finished_items_and_no_partial_file() {
        for is_move in [false, true] {
            let t = Temp::new();
            let sources = vec![t.file("a", "1"), t.file("d/big", "22"), t.file("c", "3")];
            let folder = t.path("d");
            let out = t.dir("out");
            let token = CancelToken::new();
            let listener = CancelAt("big", 1, token.clone());
            let mut tracker = Tracker::unthrottled(&listener, &token);
            tracker.total = 4;
            // A move across storages copies; renaming is switched off here.
            let dest = fs::canonicalize(&out).unwrap();
            transfer(Path::new(&sources[0]), &dest, ConflictPolicy::Fail, is_move, false, &mut tracker)
                .unwrap();
            assert!(matches!(
                transfer(Path::new(&folder), &dest, ConflictPolicy::Fail, is_move, false, &mut tracker),
                Err(FileError::Cancelled)
            ));
            assert_eq!(t.names("out"), ["a"]);
            assert_eq!(t.read("d/big"), "22");
        }
    }

    #[test]
    fn cancelled_batch_stops_and_keeps_the_overwritten_item() {
        let t = Temp::new();
        let sources = vec![t.file("a", "1"), t.file("big", "new"), t.file("c", "3")];
        t.file("out/big", "old");
        let token = CancelToken::new();
        let listener = CancelAt("big", 1, token.clone());
        let mut tracker = Tracker::unthrottled(&listener, &token);
        let out = t.path("out");
        let report = transfer_all(
            &sources,
            Path::new(&out),
            ConflictPolicy::Overwrite,
            false,
            &mut tracker,
        )
        .unwrap();
        assert!(report.cancelled && report.failures.is_empty());
        assert_eq!(t.names("out"), ["a", "big"]);
        assert_eq!(t.read("out/big"), "old");
    }

    #[test]
    fn only_trash_older_than_the_cutoff_is_deleted() {
        const DAY: i64 = 24 * 60 * 60;
        let t = Temp::new();
        let now = 100 * DAY;
        assert_eq!(expiry_cutoff(now, 7), 93 * DAY);
        // Deletion dates are written directly: just too old, exactly on the
        // limit, recent, and unreadable.
        for (slot, info) in [
            ("old", (93 * DAY - 1).to_string()),
            ("limit", (93 * DAY).to_string()),
            ("new", now.to_string()),
            ("odd", "unknown".to_string()),
        ] {
            t.file(&format!("trash/{slot}/data/f"), "x");
            t.file(&format!("trash/{slot}/info"), &format!("{info}\n/somewhere/f"));
        }
        let trash = t.path("trash");
        let report = delete_older_than(Path::new(&trash), expiry_cutoff(now, 7)).unwrap();
        assert!(report.failures.is_empty());
        assert_eq!(report.changed.len(), 1);
        assert_eq!(t.names("trash"), ["limit", "new", "odd"]);
    }

    fn batches(t: &Temp, limit: u32, cancel_at_first: bool) -> (Vec<Vec<FileEntry>>, bool) {
        let token = SearchToken::new();
        let mut batches = Vec::new();
        let truncated = run_search(t.path(""), "match", limit, true, &token, &mut |batch| {
            batches.push(batch);
            if cancel_at_first {
                token.cancel();
            }
        })
        .unwrap();
        (batches, truncated)
    }

    #[test]
    fn search_streams_every_match_once_in_small_batches() {
        let t = Temp::new();
        for n in 0..120 {
            t.file(&format!("d{}/match{n}", n % 7), "x");
        }
        t.file(".FilesTrash/1/data/match-trashed", "x");
        let (found, truncated) = batches(&t, 500, false);
        assert!(!truncated);
        assert!(found.iter().all(|b| !b.is_empty() && b.len() <= BATCH_SIZE));
        let mut names: Vec<_> = found.iter().flatten().map(|e| e.name.clone()).collect();
        names.sort();
        names.dedup();
        assert_eq!(names.len(), 120);
        assert_eq!(found.iter().map(Vec::len).sum::<usize>(), 120);

        let (found, truncated) = batches(&t, 60, false);
        assert!(truncated);
        assert_eq!(found.iter().map(Vec::len).sum::<usize>(), 60);
    }

    #[test]
    fn cancelled_search_hands_over_nothing_more() {
        let t = Temp::new();
        for n in 0..120 {
            t.file(&format!("match{n}"), "x");
        }
        let (found, _) = batches(&t, 500, true);
        assert_eq!(found.len(), 1);
    }

    #[test]
    fn parallel_search_and_sizes_are_complete_and_repeatable() {
        let t = Temp::new();
        // Equal names in many folders, so only the path can order them.
        for a in 0..6 {
            for b in 0..6 {
                t.file(&format!("{a}/{b}/match"), "12");
                t.file(&format!("{a}/{b}/other"), "3");
            }
        }
        t.file("0/.FilesTrash/1/data/match", "trashed");
        let first = search(&t, "match", 500);
        let paths = |r: &SearchResult| r.entries.iter().map(|e| e.path.clone()).collect::<Vec<_>>();
        let mut unique = paths(&first);
        unique.dedup();
        assert_eq!(unique.len(), 36);
        assert!(!first.truncated);
        for _ in 0..20 {
            assert_eq!(paths(&search(&t, "match", 500)), paths(&first));
        }
        let info = folder_info(t.path(""), SearchToken::new()).unwrap();
        assert_eq!((info.files, info.folders, info.size_bytes), (72, 42, 108));
        assert_eq!(content_size(Path::new(&t.path("")), true), 108);
        assert_eq!(tree_size(Path::new(&t.path(""))), 115);
    }
}
