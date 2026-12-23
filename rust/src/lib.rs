use std::{fs, io, path::Path, time::UNIX_EPOCH};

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
    #[error("Folder not found")]
    NotFound,
    #[error("Permission denied")]
    PermissionDenied,
    #[error("Cannot read folder: {0}")]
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
}
