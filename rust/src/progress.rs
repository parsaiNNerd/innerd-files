//! Progress reports and cancelling for long operations.

use std::{
    path::Path,
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc,
    },
    time::{Duration, Instant},
};

use crate::FileError;

/// At most four reports a second.
const REPORT_EVERY: Duration = Duration::from_millis(250);

#[derive(uniffi::Record)]
pub struct Progress {
    /// Name of the file being worked on.
    pub current: String,
    pub done_bytes: u64,
    /// Zero if there is nothing to copy.
    pub total_bytes: u64,
}

#[uniffi::export(callback_interface)]
pub trait ProgressListener: Send + Sync {
    fn on_progress(&self, progress: Progress);
}

#[derive(uniffi::Object, Default)]
pub struct CancelToken(AtomicBool);

#[uniffi::export]
impl CancelToken {
    #[uniffi::constructor]
    pub fn new() -> Arc<Self> {
        Arc::default()
    }

    pub fn cancel(&self) {
        self.0.store(true, Ordering::Relaxed);
    }

    pub fn is_cancelled(&self) -> bool {
        self.0.load(Ordering::Relaxed)
    }
}

pub(crate) struct Tracker<'a> {
    listener: Option<&'a dyn ProgressListener>,
    token: Option<&'a CancelToken>,
    every: Duration,
    last: Option<Instant>,
    current: String,
    done: u64,
    pub total: u64,
}

impl<'a> Tracker<'a> {
    pub fn new(listener: &'a dyn ProgressListener, token: &'a CancelToken) -> Self {
        Tracker {
            listener: Some(listener),
            token: Some(token),
            every: REPORT_EVERY,
            ..Self::silent()
        }
    }

    /// For work that nobody watches and nobody can stop.
    pub fn silent() -> Self {
        Tracker {
            listener: None,
            token: None,
            every: Duration::ZERO,
            last: None,
            current: String::new(),
            done: 0,
            total: 0,
        }
    }

    /// Reports every step, so tests can cancel at an exact point.
    #[cfg(test)]
    pub fn unthrottled(listener: &'a dyn ProgressListener, token: &'a CancelToken) -> Self {
        Tracker {
            every: Duration::ZERO,
            ..Self::new(listener, token)
        }
    }

    /// Fails with `Cancelled` once the user has asked to stop.
    pub fn check(&self) -> Result<(), FileError> {
        match self.token {
            Some(token) if token.0.load(Ordering::Relaxed) => Err(FileError::Cancelled),
            _ => Ok(()),
        }
    }

    /// Names the file that the following bytes belong to.
    pub fn file(&mut self, path: &Path) {
        self.current = path
            .file_name()
            .map_or_else(String::new, |n| n.to_string_lossy().into_owned());
        self.report();
    }

    pub fn advance(&mut self, bytes: u64) {
        self.done += bytes;
        self.report();
    }

    fn report(&mut self) {
        let Some(listener) = self.listener else { return };
        if self.last.is_some_and(|last| last.elapsed() < self.every) {
            return;
        }
        self.last = Some(Instant::now());
        listener.on_progress(Progress {
            current: self.current.clone(),
            done_bytes: self.done.min(self.total),
            total_bytes: self.total,
        });
    }
}
