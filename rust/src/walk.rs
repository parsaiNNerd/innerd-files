//! Reading a folder tree with several threads. Waiting for storage dominates,
//! so a few threads help even on few cores.

use std::{
    fs,
    path::{Path, PathBuf},
    sync::{
        atomic::{AtomicU64, Ordering},
        Condvar, Mutex,
    },
};

/// Enough for a phone; more threads only queue up on the storage.
pub(crate) fn threads() -> usize {
    std::thread::available_parallelism().map_or(4, |n| n.get().clamp(2, 8))
}

struct State {
    /// Folders still to read.
    queue: Vec<PathBuf>,
    /// Threads reading a folder now; they may add more.
    busy: usize,
}

/// The work shared by the threads. Each folder is handed out exactly once.
pub(crate) struct Walk {
    state: Mutex<State>,
    wake: Condvar,
}

/// Gives a folder's subfolders back, also if reading it panicked, so that the
/// other threads never wait for ever.
struct Busy<'a> {
    walk: &'a Walk,
    found: Vec<PathBuf>,
}

impl Drop for Busy<'_> {
    fn drop(&mut self) {
        let mut state = self.walk.state.lock().unwrap_or_else(|e| e.into_inner());
        state.queue.append(&mut self.found);
        state.busy -= 1;
        self.walk.wake.notify_all();
    }
}

impl Walk {
    pub fn new(folders: Vec<PathBuf>) -> Self {
        Walk {
            state: Mutex::new(State {
                queue: folders,
                busy: 0,
            }),
            wake: Condvar::new(),
        }
    }

    /// Run by every thread. `visit` reads one folder and pushes its
    /// subfolders. Returns when nothing is left or `stopped` says so.
    pub fn work(
        &self,
        stopped: &(dyn Fn() -> bool + Sync),
        visit: &(dyn Fn(&Path, &mut Vec<PathBuf>) + Sync),
    ) {
        loop {
            let folder = {
                let mut state = self.state.lock().unwrap_or_else(|e| e.into_inner());
                loop {
                    if stopped() || (state.queue.is_empty() && state.busy == 0) {
                        self.wake.notify_all();
                        return;
                    }
                    if let Some(folder) = state.queue.pop() {
                        state.busy += 1;
                        break folder;
                    }
                    state = self.wake.wait(state).unwrap_or_else(|e| e.into_inner());
                }
            };
            let mut busy = Busy {
                walk: self,
                found: Vec::new(),
            };
            visit(&folder, &mut busy.found);
        }
    }
}

/// Visits `root` and every folder `visit` reports, then returns. A folder
/// without subfolders is read on the calling thread alone.
pub(crate) fn walk(
    root: &Path,
    stopped: &(dyn Fn() -> bool + Sync),
    visit: &(dyn Fn(&Path, &mut Vec<PathBuf>) + Sync),
) {
    if stopped() {
        return;
    }
    let mut first = Vec::new();
    visit(root, &mut first);
    if first.is_empty() {
        return;
    }
    let walk = Walk::new(first);
    std::thread::scope(|scope| {
        for _ in 1..threads() {
            scope.spawn(|| walk.work(stopped, visit));
        }
        walk.work(stopped, visit);
    });
}

/// Total length of the items at or below `path` that `counts` accepts. Links
/// are not followed; unreadable parts count as empty.
pub(crate) fn size_below(path: &Path, skip: Option<&str>, counts: fn(&fs::Metadata) -> bool) -> u64 {
    let Ok(meta) = fs::symlink_metadata(path) else {
        return 0;
    };
    if !meta.is_dir() {
        return if counts(&meta) { meta.len() } else { 0 };
    }
    let total = AtomicU64::new(0);
    walk(path, &|| false, &|folder, folders| {
        let mut sum = 0;
        for item in fs::read_dir(folder).into_iter().flatten().flatten() {
            if skip.is_some_and(|name| item.file_name() == name) {
                continue;
            }
            // Does not follow links.
            let Ok(meta) = item.metadata() else { continue };
            if meta.is_dir() {
                folders.push(item.path());
            } else if counts(&meta) {
                sum += meta.len();
            }
        }
        total.fetch_add(sum, Ordering::Relaxed);
    });
    total.into_inner()
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, AtomicUsize};

    use super::*;

    /// A tree that is only names: every folder up to `depth` has `width` more.
    fn fake(depth: usize, width: usize) -> impl Fn(&Path, &mut Vec<PathBuf>) + Sync {
        move |folder, folders| {
            if folder.components().count() <= depth {
                folders.extend((0..width).map(|n| folder.join(n.to_string())));
            }
        }
    }

    #[test]
    fn every_folder_is_visited_exactly_once() {
        let seen = Mutex::new(Vec::new());
        let tree = fake(5, 4);
        walk(Path::new("r"), &|| false, &|folder, folders| {
            seen.lock().unwrap().push(folder.to_path_buf());
            tree(folder, folders);
        });
        let mut seen = seen.into_inner().unwrap();
        let count = seen.len();
        seen.sort();
        seen.dedup();
        assert_eq!(count, 1 + 4 + 16 + 64 + 256 + 1024);
        assert_eq!(seen.len(), count);
    }

    #[test]
    fn stopping_ends_every_thread_soon() {
        let stop = AtomicBool::new(false);
        let visits = AtomicUsize::new(0);
        let tree = fake(30, 3);
        walk(
            Path::new("r"),
            &|| stop.load(Ordering::SeqCst),
            &|folder, folders| {
                if visits.fetch_add(1, Ordering::SeqCst) == 10 {
                    stop.store(true, Ordering::SeqCst);
                }
                tree(folder, folders);
            },
        );
        // At most the folder each thread already held.
        assert!(visits.load(Ordering::SeqCst) <= 11 + threads());
    }
}
