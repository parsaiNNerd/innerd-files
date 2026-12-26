//! PDF engine on Pdfium: open, page sizes, tiles, text, search and outline.
//! Pdfium is not thread safe, so every call into it holds `LOCK`.
//! Positions are fractions (0..1) of the shown page, from its top left corner.

use std::{
    collections::{HashSet, VecDeque},
    ffi::c_void,
    ptr,
    sync::{Arc, Mutex, MutexGuard, OnceLock},
};

use pdfium_render::prelude::*;

use crate::{
    pdf_text::{self, Char},
    CancelToken,
};

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum PdfError {
    #[error("This PDF needs a password")]
    PasswordRequired,
    #[error("Wrong password")]
    WrongPassword,
    #[error("Cannot open this PDF. The file is damaged or not a PDF.")]
    Corrupt,
    #[error("File not found or cannot be read")]
    Unreadable,
    #[error("The PDF engine could not be loaded")]
    Engine,
    #[error("This page cannot be shown")]
    Page,
}

#[derive(uniffi::Record)]
pub struct PdfSize {
    pub width: f32,
    pub height: f32,
}

#[derive(Debug, Clone, PartialEq, uniffi::Record)]
pub struct PdfBox {
    pub left: f32,
    pub top: f32,
    pub right: f32,
    pub bottom: f32,
}

#[derive(uniffi::Record)]
pub struct PdfMatch {
    pub boxes: Vec<PdfBox>,
}

#[derive(uniffi::Record)]
pub struct PdfSelection {
    pub text: String,
    pub boxes: Vec<PdfBox>,
}

#[derive(uniffi::Record)]
pub struct PdfOutlineItem {
    pub title: String,
    /// -1 if the entry does not point to a page.
    pub page: i32,
    pub depth: i32,
}

#[uniffi::export(callback_interface)]
pub trait PdfSearchListener: Send + Sync {
    /// Called for every page, also without matches.
    fn on_page(&self, page: i32, matches: Vec<PdfMatch>);
}

static LOCK: Mutex<()> = Mutex::new(());

fn lock<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|e| e.into_inner())
}

fn library() -> Result<&'static Pdfium, PdfError> {
    static LIBRARY: OnceLock<Option<Pdfium>> = OnceLock::new();
    LIBRARY
        .get_or_init(|| {
            Pdfium::bind_to_library("libpdfium.so")
                .ok()
                .map(Pdfium::new)
        })
        .as_ref()
        .ok_or(PdfError::Engine)
}

/// Pdfium's `FPDF_GetLastError` codes: 2 is a file error, 4 a password error.
fn open_error(code: u64, had_password: bool) -> PdfError {
    match code {
        2 => PdfError::Unreadable,
        4 if had_password => PdfError::WrongPassword,
        4 => PdfError::PasswordRequired,
        _ => PdfError::Corrupt,
    }
}

/// Parsed pages kept open, so tiles of a heavy page are not parsed again.
const OPEN_PAGES: usize = 3;
/// Pages whose text is kept for selection.
const TEXT_PAGES: usize = 6;

#[derive(Default)]
struct Cache {
    pages: VecDeque<(i32, FPDF_PAGE)>,
    texts: VecDeque<(i32, Arc<Vec<Char>>)>,
}

#[derive(uniffi::Object)]
pub struct PdfDocument {
    handle: FPDF_DOCUMENT,
    count: i32,
    cache: Mutex<Cache>,
}

// SAFETY: the raw handles are only used while `LOCK` is held.
unsafe impl Send for PdfDocument {}
unsafe impl Sync for PdfDocument {}

impl PdfDocument {
    /// The caller holds `LOCK`.
    fn page(&self, index: i32) -> Result<FPDF_PAGE, PdfError> {
        if index < 0 || index >= self.count {
            return Err(PdfError::Page);
        }
        let library = library()?;
        let api = library.bindings();
        let mut cache = lock(&self.cache);
        if let Some(at) = cache.pages.iter().position(|p| p.0 == index) {
            if let Some(entry) = cache.pages.remove(at) {
                cache.pages.push_back(entry);
                return Ok(entry.1);
            }
        }
        let page = unsafe { api.FPDF_LoadPage(self.handle, index as _) };
        if page.is_null() {
            return Err(PdfError::Page);
        }
        cache.pages.push_back((index, page));
        while cache.pages.len() > OPEN_PAGES {
            if let Some((_, old)) = cache.pages.pop_front() {
                unsafe { api.FPDF_ClosePage(old) };
            }
        }
        Ok(page)
    }

    /// The characters of a page with their boxes. The caller holds `LOCK`.
    fn chars(&self, index: i32) -> Result<Arc<Vec<Char>>, PdfError> {
        if let Some(found) = lock(&self.cache).texts.iter().find(|t| t.0 == index) {
            return Ok(found.1.clone());
        }
        let page = self.page(index)?;
        let library = library()?;
        let api = library.bindings();
        let mut chars = Vec::new();
        let text = unsafe { api.FPDFText_LoadPage(page) };
        if !text.is_null() {
            // A large square "screen", so that integer positions stay exact.
            const SIDE: i32 = 100_000;
            let count = unsafe { api.FPDFText_CountChars(text) };
            for i in 0..count.max(0) {
                let value = unsafe { api.FPDFText_GetUnicode(text, i as _) } as u32;
                let (mut l, mut r, mut b, mut t) = (0.0f64, 0.0f64, 0.0f64, 0.0f64);
                let found = unsafe {
                    api.FPDFText_GetCharBox(text, i as _, &mut l, &mut r, &mut b, &mut t)
                };
                let mut area = None;
                if found != 0 && r > l && t > b {
                    let device = |x: f64, y: f64| {
                        let (mut dx, mut dy) = (0, 0);
                        unsafe {
                            api.FPDF_PageToDevice(
                                page, 0, 0, SIDE, SIDE, 0, x, y, &mut dx, &mut dy,
                            )
                        };
                        (dx as f32 / SIDE as f32, dy as f32 / SIDE as f32)
                    };
                    let (a, c) = (device(l, t), device(r, b));
                    area = Some(PdfBox {
                        left: a.0.min(c.0),
                        top: a.1.min(c.1),
                        right: a.0.max(c.0),
                        bottom: a.1.max(c.1),
                    });
                }
                chars.push(Char {
                    value: char::from_u32(value).unwrap_or('\u{fffd}'),
                    area,
                });
            }
            unsafe { api.FPDFText_ClosePage(text) };
        }
        let chars = Arc::new(chars);
        let mut cache = lock(&self.cache);
        cache.texts.push_back((index, chars.clone()));
        while cache.texts.len() > TEXT_PAGES {
            cache.texts.pop_front();
        }
        Ok(chars)
    }

    /// The caller holds `LOCK`.
    fn title(&self, mark: FPDF_BOOKMARK) -> String {
        let Ok(library) = library() else {
            return String::new();
        };
        let api = library.bindings();
        let size = unsafe { api.FPDFBookmark_GetTitle(mark, ptr::null_mut(), 0) } as usize;
        let mut bytes = vec![0u8; size.min(4096)];
        if !bytes.is_empty() {
            unsafe {
                api.FPDFBookmark_GetTitle(
                    mark,
                    bytes.as_mut_ptr() as *mut c_void,
                    bytes.len() as _,
                )
            };
        }
        pdf_text::utf16le(&bytes)
    }

    /// The caller holds `LOCK`.
    fn target(&self, mark: FPDF_BOOKMARK) -> i32 {
        let Ok(library) = library() else {
            return -1;
        };
        let api = library.bindings();
        unsafe {
            let mut dest = api.FPDFBookmark_GetDest(self.handle, mark);
            if dest.is_null() {
                let action = api.FPDFBookmark_GetAction(mark);
                if !action.is_null() {
                    dest = api.FPDFAction_GetDest(self.handle, action);
                }
            }
            if dest.is_null() {
                -1
            } else {
                api.FPDFDest_GetDestPageIndex(self.handle, dest) as i32
            }
        }
    }
}

#[uniffi::export]
impl PdfDocument {
    #[uniffi::constructor]
    pub fn open(path: String, password: Option<String>) -> Result<Arc<Self>, PdfError> {
        if !std::path::Path::new(&path).is_file() {
            return Err(PdfError::Unreadable);
        }
        let library = library()?;
        let api = library.bindings();
        let _guard = lock(&LOCK);
        let handle = unsafe { api.FPDF_LoadDocument(&path, password.as_deref()) };
        if handle.is_null() {
            let code = unsafe { api.FPDF_GetLastError() } as u64;
            return Err(open_error(code, password.is_some()));
        }
        let count = unsafe { api.FPDF_GetPageCount(handle) } as i32;
        if count <= 0 {
            unsafe { api.FPDF_CloseDocument(handle) };
            return Err(PdfError::Corrupt);
        }
        Ok(Arc::new(PdfDocument {
            handle,
            count,
            cache: Mutex::default(),
        }))
    }

    pub fn page_count(&self) -> i32 {
        self.count
    }

    /// Sizes in points, read without parsing the pages.
    pub fn page_sizes(&self) -> Result<Vec<PdfSize>, PdfError> {
        let library = library()?;
        let api = library.bindings();
        let _guard = lock(&LOCK);
        Ok((0..self.count)
            .map(|i| {
                let mut size = FS_SIZEF {
                    width: 0.0,
                    height: 0.0,
                };
                let ok = unsafe { api.FPDF_GetPageSizeByIndexF(self.handle, i as _, &mut size) };
                if ok != 0 && size.width > 0.0 && size.height > 0.0 {
                    PdfSize {
                        width: size.width,
                        height: size.height,
                    }
                } else {
                    PdfSize {
                        width: 595.0,
                        height: 842.0,
                    }
                }
            })
            .collect())
    }

    /// RGBA pixels of the part (x, y, width, height) of the page scaled to
    /// `full_width` by `full_height` pixels.
    pub fn render(
        &self,
        page: i32,
        full_width: i32,
        full_height: i32,
        x: i32,
        y: i32,
        width: i32,
        height: i32,
    ) -> Result<Vec<u8>, PdfError> {
        const MAX_PIXELS: i64 = 8_000_000;
        if width <= 0 || height <= 0 || width as i64 * height as i64 > MAX_PIXELS {
            return Err(PdfError::Page);
        }
        let library = library()?;
        let api = library.bindings();
        let _guard = lock(&LOCK);
        let loaded = self.page(page)?;
        let mut pixels = vec![0u8; width as usize * height as usize * 4];
        unsafe {
            // 4 is BGRA.
            let bitmap = api.FPDFBitmap_CreateEx(
                width,
                height,
                4,
                pixels.as_mut_ptr() as *mut c_void,
                width * 4,
            );
            if bitmap.is_null() {
                return Err(PdfError::Page);
            }
            let _ = api.FPDFBitmap_FillRect(bitmap, 0, 0, width, height, 0xFFFF_FFFFu32 as _);
            // 0x01: annotations. 0x10: RGBA byte order, as Android wants it.
            api.FPDF_RenderPageBitmap(
                bitmap,
                loaded,
                -x,
                -y,
                full_width,
                full_height,
                0,
                0x11,
            );
            api.FPDFBitmap_Destroy(bitmap);
        }
        Ok(pixels)
    }

    /// Searches the whole document. The lock is taken per page, so pages can
    /// still be drawn while this runs.
    pub fn search(
        &self,
        query: String,
        listener: Box<dyn PdfSearchListener>,
        token: Arc<CancelToken>,
    ) {
        for page in 0..self.count {
            if token.is_cancelled() {
                return;
            }
            let chars = {
                let _guard = lock(&LOCK);
                self.chars(page)
            };
            let matches = chars.map_or_else(
                |_| Vec::new(),
                |chars| {
                    pdf_text::find(&chars, &query)
                        .into_iter()
                        .map(|(start, end)| PdfMatch {
                            boxes: pdf_text::line_boxes(&chars[start..=end]),
                        })
                        .collect()
                },
            );
            listener.on_page(page, matches);
        }
    }

    /// Index of the character at a point of the page, or -1.
    pub fn char_at(&self, page: i32, x: f32, y: f32) -> i32 {
        let _guard = lock(&LOCK);
        self.chars(page)
            .ok()
            .and_then(|chars| pdf_text::nearest(&chars, x, y))
            .map_or(-1, |i| i as i32)
    }

    /// The word around a character: the first and last index.
    pub fn word_at(&self, page: i32, index: i32) -> Vec<i32> {
        let _guard = lock(&LOCK);
        match self.chars(page) {
            Ok(chars) if index >= 0 && (index as usize) < chars.len() => {
                let (a, b) = pdf_text::word(&chars, index as usize);
                vec![a as i32, b as i32]
            }
            _ => Vec::new(),
        }
    }

    /// Text and boxes from one character to another, in either order.
    pub fn selection(&self, page: i32, from: i32, to: i32) -> PdfSelection {
        let _guard = lock(&LOCK);
        let empty = PdfSelection {
            text: String::new(),
            boxes: Vec::new(),
        };
        let Ok(chars) = self.chars(page) else {
            return empty;
        };
        let (a, b) = (from.min(to).max(0) as usize, from.max(to).max(0) as usize);
        if a >= chars.len() {
            return empty;
        }
        let part = &chars[a..=b.min(chars.len() - 1)];
        PdfSelection {
            text: pdf_text::text(part),
            boxes: pdf_text::line_boxes(part),
        }
    }

    pub fn outline(&self) -> Vec<PdfOutlineItem> {
        let Ok(library) = library() else {
            return Vec::new();
        };
        let api = library.bindings();
        let _guard = lock(&LOCK);
        let found = pdf_text::walk_outline(
            unsafe { api.FPDFBookmark_GetFirstChild(self.handle, ptr::null_mut()) },
            |mark| mark.is_null(),
            |mark| mark as usize,
            |mark| unsafe { api.FPDFBookmark_GetFirstChild(self.handle, mark) },
            |mark| unsafe { api.FPDFBookmark_GetNextSibling(self.handle, mark) },
            &mut HashSet::new(),
        );
        found
            .into_iter()
            .map(|(mark, depth)| PdfOutlineItem {
                title: self.title(mark),
                page: self.target(mark),
                depth,
            })
            .collect()
    }
}

impl Drop for PdfDocument {
    fn drop(&mut self) {
        let Ok(library) = library() else { return };
        let api = library.bindings();
        let _guard = lock(&LOCK);
        for (_, page) in lock(&self.cache).pages.drain(..) {
            unsafe { api.FPDF_ClosePage(page) };
        }
        unsafe { api.FPDF_CloseDocument(self.handle) };
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn password_errors_are_told_apart() {
        assert!(matches!(open_error(4, false), PdfError::PasswordRequired));
        assert!(matches!(open_error(4, true), PdfError::WrongPassword));
        assert!(matches!(open_error(3, false), PdfError::Corrupt));
        assert!(matches!(open_error(2, false), PdfError::Unreadable));
    }

    #[test]
    fn missing_file_is_unreadable() {
        assert!(matches!(
            PdfDocument::open("/no/such/file.pdf".into(), None),
            Err(PdfError::Unreadable)
        ));
    }
}
