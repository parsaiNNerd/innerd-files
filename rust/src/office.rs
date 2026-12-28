//! View-only rendering of Word, PowerPoint, Excel and RTF files into small HTML
//! pages that Android's own WebView shows. Everything from the file is escaped,
//! and the pages hold no scripts.

use std::{
    collections::HashMap,
    fs::{self, File},
    io::{BufReader, Read, Seek},
    path::Path,
};

use quick_xml::{events::Event, Reader};
use zip::ZipArchive;

mod rtf;

const MAX_XML: u64 = 48 * 1024 * 1024;
const MAX_IMAGE: u64 = 20 * 1024 * 1024;
const MAX_IMAGES_TOTAL: u64 = 80 * 1024 * 1024;
const MAX_HTML: usize = 6 * 1024 * 1024;
const MAX_ROWS: usize = 3000;
const MAX_COLS: usize = 100;
const MAX_CELLS: usize = 60_000;
const MAX_DEPTH: usize = 120;

#[derive(Debug, Clone, Copy, PartialEq, Eq, uniffi::Enum)]
pub enum OfficeKind {
    Document,
    Slides,
    Sheets,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct OfficePage {
    /// File name inside the output folder.
    pub file: String,
    /// Sheet name; empty for documents and slide decks.
    pub title: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct OfficeDoc {
    pub kind: OfficeKind,
    pub pages: Vec<OfficePage>,
    /// Slide titles in order (empty string for an untitled slide).
    pub slide_titles: Vec<String>,
    /// Only the first part of a very large file is shown.
    pub truncated: bool,
}

#[derive(Debug, thiserror::Error, uniffi::Error)]
#[uniffi(flat_error)]
pub enum OfficeError {
    #[error("The file is password protected")]
    PasswordProtected,
    #[error("Old Office format")]
    OldFormat,
    #[error("The file is damaged")]
    Damaged,
    #[error("Not a supported document")]
    Unsupported,
    #[error("The file is too large")]
    TooLarge,
    #[error("Cannot read the file: {0}")]
    Io(String),
}

type Result<T> = std::result::Result<T, OfficeError>;

fn io_error(e: std::io::Error) -> OfficeError {
    OfficeError::Io(e.to_string())
}

/// Reads `path` and writes its pages and pictures into `out_dir`.
#[uniffi::export]
pub fn open_office(path: String, out_dir: String) -> Result<OfficeDoc> {
    let out = Path::new(&out_dir);
    fs::create_dir_all(out).map_err(io_error)?;
    let mut file = File::open(&path).map_err(io_error)?;
    let mut head = Vec::new();
    (&mut file).take(8).read_to_end(&mut head).map_err(io_error)?;
    if head.starts_with(&[0xD0, 0xCF, 0x11, 0xE0]) {
        return Err(ole_error(Path::new(&path)));
    }
    if head.starts_with(b"{\\rtf") {
        return rtf::render(Path::new(&path), out);
    }
    if !head.starts_with(b"PK") {
        return Err(OfficeError::Damaged);
    }
    file.rewind().map_err(io_error)?;
    let zip = ZipArchive::new(BufReader::new(file)).map_err(|_| OfficeError::Damaged)?;
    let mut package = Package { zip, out, images: HashMap::new(), image_bytes: 0 };
    if package.has("word/document.xml") {
        docx(&mut package)
    } else if package.has("xl/workbook.xml") {
        xlsx(&mut package)
    } else if package.has("ppt/presentation.xml") {
        pptx(&mut package)
    } else {
        Err(OfficeError::Unsupported)
    }
}

/// Old .doc/.xls/.ppt and encrypted new files share one container format.
fn ole_error(path: &Path) -> OfficeError {
    let mut bytes = Vec::new();
    let read = File::open(path).and_then(|f| f.take(32 * 1024 * 1024).read_to_end(&mut bytes));
    if let Err(e) = read {
        return io_error(e);
    }
    let marker: Vec<u8> = "EncryptedPackage".bytes().flat_map(|b| [b, 0]).collect();
    if bytes.windows(marker.len()).any(|w| w == marker.as_slice()) {
        OfficeError::PasswordProtected
    } else {
        OfficeError::OldFormat
    }
}

// ---------- package and XML ----------

struct Package<'a> {
    zip: ZipArchive<BufReader<File>>,
    out: &'a Path,
    images: HashMap<String, Option<String>>,
    image_bytes: u64,
}

impl Package<'_> {
    fn has(&mut self, name: &str) -> bool {
        self.zip.index_for_name(name).is_some()
    }

    fn bytes(&mut self, name: &str, limit: u64) -> Result<Vec<u8>> {
        let entry = self.zip.by_name(name).map_err(|e| match e {
            zip::result::ZipError::UnsupportedArchive(m) if m.contains("assword") => {
                OfficeError::PasswordProtected
            }
            _ => OfficeError::Damaged,
        })?;
        if entry.size() > limit {
            return Err(OfficeError::TooLarge);
        }
        let mut data = Vec::new();
        entry.take(limit + 1).read_to_end(&mut data).map_err(|_| OfficeError::Damaged)?;
        if data.len() as u64 > limit {
            return Err(OfficeError::TooLarge);
        }
        Ok(data)
    }

    fn xml(&mut self, name: &str) -> Result<Node> {
        let data = self.bytes(name, MAX_XML)?;
        let mut root = Node::default();
        stream(&data, &[], &mut |n| {
            root.children.push(n);
            true
        })?;
        Ok(root)
    }

    /// Relationship id -> (type, full path inside the package).
    fn rels(&mut self, part: &str) -> Result<HashMap<String, (String, String)>> {
        let (dir, file) = part.rsplit_once('/').unwrap_or(("", part));
        let name = format!("{dir}/_rels/{file}.rels");
        let mut map = HashMap::new();
        if !self.has(&name) {
            return Ok(map);
        }
        for r in self.xml(&name)?.all("Relationship") {
            if r.attr("TargetMode") == Some("External") {
                continue;
            }
            let (Some(id), Some(target)) = (r.attr("Id"), r.attr("Target")) else { continue };
            let kind = r.attr("Type").unwrap_or("").rsplit('/').next().unwrap_or("");
            map.insert(id.to_string(), (kind.to_string(), resolve(dir, target)));
        }
        Ok(map)
    }

    /// Copies a picture out once and returns its `<img>` tag.
    fn image(&mut self, name: &str) -> String {
        if !self.images.contains_key(name) {
            let ext = name.rsplit('.').next().unwrap_or("").to_ascii_lowercase();
            let mut saved = None;
            if matches!(ext.as_str(), "png" | "jpg" | "jpeg" | "gif" | "bmp" | "webp") {
                let left = MAX_IMAGES_TOTAL.saturating_sub(self.image_bytes);
                if let Ok(data) = self.bytes(name, MAX_IMAGE.min(left)) {
                    let file = format!("img{}.{ext}", self.images.len());
                    if fs::write(self.out.join(&file), &data).is_ok() {
                        self.image_bytes += data.len() as u64;
                        saved = Some(file);
                    }
                }
            }
            self.images.insert(name.to_string(), saved);
        }
        match &self.images[name] {
            Some(file) => format!("<img src=\"{file}\" alt=\"\">"),
            None => "<span class=\"noimg\"></span>".to_string(),
        }
    }
}

fn resolve(dir: &str, target: &str) -> String {
    if let Some(absolute) = target.strip_prefix('/') {
        return absolute.to_string();
    }
    let mut parts: Vec<&str> = dir.split('/').filter(|p| !p.is_empty()).collect();
    for piece in target.split('/') {
        match piece {
            "." | "" => {}
            ".." => {
                parts.pop();
            }
            p => parts.push(p),
        }
    }
    parts.join("/")
}

/// A tiny XML tree. Element names are kept without their namespace prefix.
#[derive(Default)]
struct Node {
    name: String,
    attrs: Vec<(String, String)>,
    children: Vec<Node>,
    text: String,
}

impl Node {
    fn attr(&self, name: &str) -> Option<&str> {
        self.attrs
            .iter()
            .find(|(k, _)| k == name)
            .or_else(|| self.attrs.iter().find(|(k, _)| local(k) == name))
            .map(|(_, v)| v.as_str())
    }

    /// The relationship reference (`r:id`, `r:embed`), never a plain `id`.
    fn rel(&self, name: &str) -> Option<&str> {
        self.attrs
            .iter()
            .find(|(k, _)| k.contains(':') && local(k) == name)
            .map(|(_, v)| v.as_str())
    }

    fn child(&self, name: &str) -> Option<&Node> {
        self.children.iter().find(|c| c.name == name)
    }

    fn path(&self, names: &[&str]) -> Option<&Node> {
        names.iter().try_fold(self, |n, name| n.child(name))
    }

    fn val(&self, name: &str) -> Option<&str> {
        self.child(name)?.attr("val")
    }

    /// An on/off property such as `<w:b/>` or `<w:b w:val="0"/>`.
    fn on(&self, name: &str) -> Option<bool> {
        let c = self.child(name)?;
        Some(!matches!(c.attr("val"), Some("0" | "false" | "none" | "off")))
    }

    fn all<'a>(&'a self, name: &str) -> Vec<&'a Node> {
        let mut found = Vec::new();
        let mut todo: Vec<&Node> = self.children.iter().rev().collect();
        while let Some(n) = todo.pop() {
            if n.name == name {
                found.push(n);
            }
            todo.extend(n.children.iter().rev());
        }
        found
    }

    fn find(&self, name: &str) -> Option<&Node> {
        self.all(name).into_iter().next()
    }

    /// All `<t>` text below, without phonetic guides.
    fn plain(&self) -> String {
        let mut s = String::new();
        fn walk(n: &Node, s: &mut String) {
            if n.name == "t" {
                s.push_str(&n.text);
            } else if n.name != "rPh" {
                n.children.iter().for_each(|c| walk(c, s));
            }
        }
        walk(self, &mut s);
        s
    }
}

fn local(name: &str) -> &str {
    name.rsplit(':').next().unwrap_or(name)
}

/// Hands each outermost element named in `wanted` (or each top element when
/// `wanted` is empty) to `take`, which returns false to stop. Only one such
/// element is in memory at a time.
fn stream(data: &[u8], wanted: &[&str], take: &mut dyn FnMut(Node) -> bool) -> Result<()> {
    let mut reader = Reader::from_reader(data);
    let mut buffer = Vec::new();
    let mut stack: Vec<Node> = Vec::new();
    let mut open = 0usize;
    loop {
        let event = reader.read_event_into(&mut buffer).map_err(|_| OfficeError::Damaged)?;
        match event {
            Event::Start(ref e) | Event::Empty(ref e) => {
                let empty = matches!(event, Event::Empty(_));
                if !empty {
                    open += 1;
                }
                let name = local(&String::from_utf8_lossy(e.name().as_ref())).to_string();
                if !stack.is_empty() || wanted.is_empty() || wanted.contains(&name.as_str()) {
                    if stack.len() > MAX_DEPTH {
                        return Err(OfficeError::Damaged);
                    }
                    let mut attrs = Vec::new();
                    for a in e.attributes().flatten() {
                        let key = String::from_utf8_lossy(a.key.as_ref()).into_owned();
                        let value = a.unescape_value().map_err(|_| OfficeError::Damaged)?;
                        attrs.push((key, value.into_owned()));
                    }
                    let node = Node { name, attrs, ..Node::default() };
                    if !empty {
                        stack.push(node);
                    } else if let Some(parent) = stack.last_mut() {
                        parent.children.push(node);
                    } else if !take(node) {
                        return Ok(());
                    }
                }
            }
            Event::End(_) => {
                open = open.checked_sub(1).ok_or(OfficeError::Damaged)?;
                if let Some(node) = stack.pop() {
                    if let Some(parent) = stack.last_mut() {
                        parent.children.push(node);
                    } else if !take(node) {
                        return Ok(());
                    }
                }
            }
            Event::Text(t) => {
                if let Some(node) = stack.last_mut() {
                    node.text.push_str(&t.unescape().map_err(|_| OfficeError::Damaged)?);
                }
            }
            Event::CData(t) => {
                if let Some(node) = stack.last_mut() {
                    node.text.push_str(&String::from_utf8_lossy(&t));
                }
            }
            Event::Eof => {
                // A file cut off in the middle leaves elements open.
                return if open == 0 { Ok(()) } else { Err(OfficeError::Damaged) };
            }
            _ => {}
        }
        buffer.clear();
    }
}

// ---------- HTML ----------

fn escape(text: &str) -> String {
    let mut out = String::with_capacity(text.len());
    for c in text.chars() {
        match c {
            '&' => out.push_str("&amp;"),
            '<' => out.push_str("&lt;"),
            '>' => out.push_str("&gt;"),
            '"' => out.push_str("&quot;"),
            c => out.push(c),
        }
    }
    out
}

fn styled(text: String, bold: bool, italic: bool, underline: bool, strike: bool) -> String {
    let mut s = text;
    for (on, tag) in [(strike, "s"), (underline, "u"), (italic, "i"), (bold, "b")] {
        if on && !s.is_empty() {
            s = format!("<{tag}>{s}</{tag}>");
        }
    }
    s
}

fn write_page(out: &Path, index: usize, body: &str, rtl: bool) -> Result<String> {
    let name = format!("p{index}.html");
    let root = if rtl { " dir=\"rtl\"" } else { "" };
    let html = format!(
        "<!DOCTYPE html><html{root}><head><meta charset=\"utf-8\">\
         <meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; \
         img-src https://office.invalid; style-src https://office.invalid\">\
         <meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\
         <link rel=\"stylesheet\" href=\"style.css\"></head><body>{body}</body></html>"
    );
    fs::write(out.join(&name), html).map_err(io_error)?;
    Ok(name)
}

fn single(out: &Path, kind: OfficeKind, body: &str, titles: Vec<String>, truncated: bool) -> Result<OfficeDoc> {
    let file = write_page(out, 0, body, false)?;
    Ok(OfficeDoc {
        kind,
        pages: vec![OfficePage { file, title: String::new() }],
        slide_titles: titles,
        truncated,
    })
}

// ---------- Word ----------

#[derive(Default, Clone, Copy)]
struct Style {
    heading: u8,
    bold: Option<bool>,
    italic: Option<bool>,
    rtl: Option<bool>,
    list: bool,
}

fn word_styles(package: &mut Package) -> Result<HashMap<String, Style>> {
    let mut map = HashMap::new();
    if !package.has("word/styles.xml") {
        return Ok(map);
    }
    let root = package.xml("word/styles.xml")?;
    let list = root.all("style");
    let by_id: HashMap<&str, &Node> =
        list.iter().filter_map(|s| Some((s.attr("styleId")?, *s))).collect();
    for (id, node) in &by_id {
        let mut style = Style::default();
        let mut current = Some(*node);
        // Follows basedOn a few levels; the limit also ends cycles.
        for _ in 0..8 {
            let Some(n) = current else { break };
            if style.heading == 0 {
                let name = n.val("name").unwrap_or("").to_ascii_lowercase();
                style.heading = if name == "title" {
                    1
                } else if let Some(level) = name.strip_prefix("heading ") {
                    level.parse::<u8>().map_or(0, |l| l.clamp(1, 6))
                } else {
                    0
                };
            }
            if let Some(r) = n.child("rPr") {
                style.bold = style.bold.or(r.on("b"));
                style.italic = style.italic.or(r.on("i"));
            }
            if let Some(p) = n.child("pPr") {
                style.rtl = style.rtl.or(p.on("bidi"));
                style.list |= p.child("numPr").is_some();
            }
            current = n.val("basedOn").and_then(|b| by_id.get(b).copied());
        }
        map.insert(id.to_string(), style);
    }
    Ok(map)
}

struct Word<'a, 'b> {
    package: &'a mut Package<'b>,
    styles: HashMap<String, Style>,
    rels: HashMap<String, (String, String)>,
}

impl Word<'_, '_> {
    fn block(&mut self, node: &Node, out: &mut String) {
        match node.name.as_str() {
            "p" => self.paragraph(node, out),
            "tbl" => self.table(node, out),
            "Fallback" | "del" => {}
            _ => node.children.iter().for_each(|c| self.block(c, out)),
        }
    }

    fn paragraph(&mut self, p: &Node, out: &mut String) {
        let props = p.child("pPr");
        let style = props
            .and_then(|x| x.val("pStyle"))
            .and_then(|id| self.styles.get(id).copied())
            .unwrap_or_default();
        let rtl = props.and_then(|x| x.on("bidi")).or(style.rtl).unwrap_or(false);
        let mut heading = style.heading;
        if let Some(level) = props.and_then(|x| x.val("outlineLvl")).and_then(|v| v.parse::<u8>().ok()) {
            if level < 6 {
                heading = level + 1;
            }
        }
        let mut css = String::new();
        match props.and_then(|x| x.val("jc")) {
            Some("center") => css.push_str("text-align:center;"),
            Some("both" | "distribute") => css.push_str("text-align:justify;"),
            Some("right" | "end") => css.push_str("text-align:end;"),
            Some("left" | "start") => css.push_str("text-align:start;"),
            _ => {}
        }
        let list = props.and_then(|x| x.child("numPr"));
        let is_list = list.is_some() || (style.list && heading == 0);
        if is_list {
            let level: u32 = list.and_then(|n| n.val("ilvl")).and_then(|v| v.parse().ok()).unwrap_or(0).min(8);
            css.push_str(&format!("margin-inline-start:{}em;", level + 1));
        }
        let mut inner = String::new();
        p.children.iter().for_each(|c| self.inline(c, style, &mut inner));
        let tag = if heading > 0 { format!("h{heading}") } else { "p".to_string() };
        let class = if is_list { " class=\"li\"" } else { "" };
        let dir = if rtl { "rtl" } else { "auto" };
        out.push_str(&format!("<{tag}{class} dir=\"{dir}\" style=\"{css}\">{inner}</{tag}>"));
    }

    fn inline(&mut self, node: &Node, style: Style, out: &mut String) {
        match node.name.as_str() {
            "r" => {
                let props = node.child("rPr");
                let flag = |name: &str| props.and_then(|r| r.on(name));
                let mut text = String::new();
                for c in &node.children {
                    match c.name.as_str() {
                        "t" => text.push_str(&escape(&c.text)),
                        "tab" => text.push('\t'),
                        "br" | "cr" => text.push_str("<br>"),
                        "noBreakHyphen" => text.push('-'),
                        "rPr" | "delText" | "instrText" => {}
                        _ => self.inline(c, style, &mut text),
                    }
                }
                out.push_str(&styled(
                    text,
                    flag("b").or(style.bold).unwrap_or(false),
                    flag("i").or(style.italic).unwrap_or(false),
                    flag("u").unwrap_or(false),
                    flag("strike").unwrap_or(false),
                ));
            }
            "blip" | "imagedata" => {
                let id = node.rel("embed").or_else(|| node.rel("id"));
                if let Some((_, target)) = id.and_then(|i| self.rels.get(i)) {
                    let target = target.clone();
                    out.push_str(&self.package.image(&target));
                }
            }
            // Text boxes hold whole paragraphs.
            "txbxContent" => node.children.iter().for_each(|c| self.block(c, out)),
            "pPr" | "rPr" | "del" | "moveFrom" | "Fallback" => {}
            _ => node.children.iter().for_each(|c| self.inline(c, style, out)),
        }
    }

    fn table(&mut self, table: &Node, out: &mut String) {
        let rtl = table.child("tblPr").and_then(|p| p.on("bidiVisual")).unwrap_or(false);
        out.push_str(if rtl { "<div class=\"scroll\"><table dir=\"rtl\">" } else { "<div class=\"scroll\"><table>" });
        for row in table.children.iter().filter(|c| c.name == "tr") {
            out.push_str("<tr>");
            for cell in row.children.iter().filter(|c| c.name == "tc") {
                let span: u32 = cell
                    .child("tcPr")
                    .and_then(|p| p.val("gridSpan"))
                    .and_then(|v| v.parse().ok())
                    .unwrap_or(1)
                    .clamp(1, 64);
                out.push_str(&format!("<td colspan=\"{span}\">"));
                cell.children.iter().for_each(|c| self.block(c, out));
                out.push_str("</td>");
            }
            out.push_str("</tr>");
        }
        out.push_str("</table></div>");
    }
}

fn docx(package: &mut Package) -> Result<OfficeDoc> {
    let styles = word_styles(package)?;
    let rels = package.rels("word/document.xml")?;
    let data = package.bytes("word/document.xml", MAX_XML)?;
    let out = package.out;
    let mut word = Word { package, styles, rels };
    let mut body = String::new();
    let mut truncated = false;
    stream(&data, &["p", "tbl"], &mut |node| {
        word.block(&node, &mut body);
        truncated = body.len() > MAX_HTML;
        !truncated
    })?;
    single(out, OfficeKind::Document, &body, Vec::new(), truncated)
}

// ---------- PowerPoint ----------

fn slide_text(body: &Node, out: &mut String) {
    for p in body.children.iter().filter(|c| c.name == "p") {
        let props = p.child("pPr");
        let rtl = props.and_then(|x| x.attr("rtl")) == Some("1");
        let level: u32 = props.and_then(|x| x.attr("lvl")).and_then(|v| v.parse().ok()).unwrap_or(0).min(8);
        let mut inner = String::new();
        for c in &p.children {
            match c.name.as_str() {
                "r" | "fld" => {
                    let r = c.child("rPr");
                    let is = |n: &str| r.and_then(|r| r.attr(n)) == Some("1");
                    let text = c.child("t").map_or_else(String::new, |t| escape(&t.text));
                    inner.push_str(&styled(text, is("b"), is("i"), false, false));
                }
                "br" => inner.push_str("<br>"),
                _ => {}
            }
        }
        if !inner.is_empty() {
            let dir = if rtl { "rtl" } else { "auto" };
            out.push_str(&format!("<p dir=\"{dir}\" style=\"margin-inline-start:{level}em\">{inner}</p>"));
        }
    }
}

fn shapes(
    package: &mut Package,
    rels: &HashMap<String, (String, String)>,
    node: &Node,
    title: &mut String,
    out: &mut String,
) {
    match node.name.as_str() {
        "sp" => {
            let Some(body) = node.child("txBody") else { return };
            let kind = node.path(&["nvSpPr", "nvPr", "ph"]).and_then(|p| p.attr("type"));
            if matches!(kind, Some("title" | "ctrTitle")) {
                let text = body.plain();
                out.push_str(&format!("<h2 dir=\"auto\">{}</h2>", escape(&text)));
                *title = text;
            } else if !matches!(kind, Some("sldNum" | "dt" | "ftr")) {
                slide_text(body, out);
            }
        }
        "blip" => {
            if let Some((_, target)) = node.rel("embed").and_then(|i| rels.get(i)) {
                out.push_str(&package.image(target));
            }
        }
        "tbl" => {
            let rtl = node.child("tblPr").and_then(|p| p.attr("rtl")) == Some("1");
            out.push_str(if rtl { "<div class=\"scroll\"><table dir=\"rtl\">" } else { "<div class=\"scroll\"><table>" });
            for row in node.children.iter().filter(|c| c.name == "tr") {
                out.push_str("<tr>");
                for cell in row.children.iter().filter(|c| c.name == "tc") {
                    if cell.attr("hMerge") == Some("1") || cell.attr("vMerge") == Some("1") {
                        continue;
                    }
                    let number = |n: &str| cell.attr(n).and_then(|v| v.parse::<u32>().ok()).unwrap_or(1).clamp(1, 64);
                    out.push_str(&format!("<td colspan=\"{}\" rowspan=\"{}\">", number("gridSpan"), number("rowSpan")));
                    if let Some(body) = cell.child("txBody") {
                        slide_text(body, out);
                    }
                    out.push_str("</td>");
                }
                out.push_str("</tr>");
            }
            out.push_str("</table></div>");
        }
        "Fallback" => {}
        _ => node.children.iter().for_each(|c| shapes(package, rels, c, title, out)),
    }
}

fn pptx(package: &mut Package) -> Result<OfficeDoc> {
    let presentation = package.xml("ppt/presentation.xml")?;
    let rels = package.rels("ppt/presentation.xml")?;
    let mut body = String::new();
    let mut titles = Vec::new();
    let mut truncated = false;
    for entry in presentation.all("sldId") {
        let Some((_, part)) = entry.rel("id").and_then(|i| rels.get(i)) else { continue };
        if body.len() > MAX_HTML {
            truncated = true;
            break;
        }
        let slide = package.xml(part)?;
        let slide_rels = package.rels(part)?;
        let number = titles.len() + 1;
        let mut title = String::new();
        body.push_str(&format!("<section class=\"slide\" id=\"s{number}\"><div class=\"num\">{number}</div>"));
        if let Some(tree) = slide.find("spTree") {
            shapes(package, &slide_rels, tree, &mut title, &mut body);
        }
        if let Some((_, notes_part)) = slide_rels.values().find(|(kind, _)| kind == "notesSlide") {
            let notes = package.xml(notes_part)?;
            let mut text = String::new();
            for shape in notes.all("sp") {
                let kind = shape.path(&["nvSpPr", "nvPr", "ph"]).and_then(|p| p.attr("type"));
                if let (Some("body"), Some(t)) = (kind, shape.child("txBody")) {
                    slide_text(t, &mut text);
                }
            }
            if !text.is_empty() {
                body.push_str(&format!("<div class=\"notes\"><div class=\"label\"></div>{text}</div>"));
            }
        }
        body.push_str("</section>");
        titles.push(title);
    }
    single(package.out, OfficeKind::Slides, &body, titles, truncated)
}

// ---------- Excel ----------

#[derive(Default, Clone)]
struct CellStyle {
    format: u32,
    code: String,
    bold: bool,
    italic: bool,
    align: String,
}

fn cell_styles(package: &mut Package) -> Result<Vec<CellStyle>> {
    if !package.has("xl/styles.xml") {
        return Ok(Vec::new());
    }
    let root = package.xml("xl/styles.xml")?;
    let Some(sheet) = root.child("styleSheet") else { return Ok(Vec::new()) };
    let codes: HashMap<u32, &str> = sheet
        .all("numFmt")
        .iter()
        .filter_map(|n| Some((n.attr("numFmtId")?.parse().ok()?, n.attr("formatCode")?)))
        .collect();
    let fonts: Vec<&Node> = sheet.child("fonts").map_or_else(Vec::new, |f| f.children.iter().collect());
    let Some(formats) = sheet.child("cellXfs") else { return Ok(Vec::new()) };
    Ok(formats
        .children
        .iter()
        .map(|xf| {
            let number = |n: &str| xf.attr(n).and_then(|v| v.parse::<u32>().ok()).unwrap_or(0);
            let font = fonts.get(number("fontId") as usize);
            let format = number("numFmtId");
            CellStyle {
                format,
                code: codes.get(&format).map_or_else(String::new, |c| c.to_string()),
                bold: font.and_then(|f| f.on("b")).unwrap_or(false),
                italic: font.and_then(|f| f.on("i")).unwrap_or(false),
                align: xf.child("alignment").and_then(|a| a.attr("horizontal")).unwrap_or("").to_string(),
            }
        })
        .collect())
}

/// Days since 1970-01-01 to (year, month, day).
fn civil(days: i64) -> (i64, i64, i64) {
    let z = days + 719_468;
    let era = z.div_euclid(146_097);
    let doe = z.rem_euclid(146_097);
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    (yoe + era * 400 + i64::from(month <= 2), month, day)
}

/// The number format with quoted text, colors and escapes removed.
fn bare_code(code: &str) -> String {
    let mut out = String::new();
    let mut chars = code.split(';').next().unwrap_or("").chars();
    while let Some(c) = chars.next() {
        match c {
            '"' => {
                chars.by_ref().find(|&c| c == '"');
            }
            '[' => {
                chars.by_ref().find(|&c| c == ']');
            }
            '\\' | '_' | '*' => {
                chars.next();
            }
            c => out.push(c.to_ascii_lowercase()),
        }
    }
    out
}

fn format_number(raw: &str, style: &CellStyle, date1904: bool) -> String {
    let Ok(value) = raw.parse::<f64>() else { return raw.to_string() };
    if !value.is_finite() {
        return raw.to_string();
    }
    let code = bare_code(&style.code);
    let id = style.format;
    let custom_date = !code.is_empty()
        && code != "general"
        && code.chars().any(|c| "ymdhs".contains(c))
        && !code.contains(['0', '#']);
    if (matches!(id, 14..=22 | 45..=47) || custom_date) && (0.0..2_958_466.0).contains(&value) {
        let seconds = (value * 86_400.0).round() as i64;
        let (days, rest) = (seconds / 86_400, seconds % 86_400);
        let time = format!("{:02}:{:02}", rest / 3600, rest / 60 % 60);
        let time_only = matches!(id, 18..=21 | 45..=47) || (custom_date && !code.contains(['y', 'd']));
        if time_only {
            return time;
        }
        // 25569 is 1970-01-01 in Excel's 1900 calendar.
        let base = if date1904 { 24_107 } else { 25_569 };
        let (y, m, d) = civil(days - base);
        let date = format!("{y:04}-{m:02}-{d:02}");
        return if rest == 0 { date } else { format!("{date} {time}") };
    }
    let decimals = code.split_once('.').map_or(0, |(_, after)| after.chars().take_while(|&c| c == '0' || c == '#').count()).min(10);
    let percent = matches!(id, 9 | 10) || code.contains('%');
    if percent {
        let places = if id == 10 { 2 } else { decimals };
        return format!("{:.places$}%", value * 100.0);
    }
    let grouped = matches!(id, 3 | 4) || code.contains("#,#");
    let fixed = matches!(id, 2 | 4) || code.contains('0');
    let places = if matches!(id, 2 | 4) { 2 } else { decimals };
    if grouped || (fixed && code != "general") || matches!(id, 1 | 2) {
        let text = format!("{:.places$}", value.abs());
        let (whole, fraction) = text.split_once('.').map_or((text.as_str(), None), |(w, f)| (w, Some(f)));
        let mut result = String::new();
        if value < 0.0 && text.chars().any(|c| matches!(c, '1'..='9')) {
            result.push('-');
        }
        for (i, c) in whole.chars().enumerate() {
            if grouped && i > 0 && (whole.len() - i) % 3 == 0 {
                result.push(',');
            }
            result.push(c);
        }
        if let Some(f) = fraction {
            result.push('.');
            result.push_str(f);
        }
        return result;
    }
    // General: at most ten decimals, without trailing zeros.
    if value.abs() >= 1e15 || (value != 0.0 && value.abs() < 1e-9) {
        return format!("{value:e}");
    }
    let text = format!("{value:.10}");
    text.trim_end_matches('0').trim_end_matches('.').to_string()
}

/// Shared or inline text with its bold and italic runs.
fn rich(node: &Node) -> String {
    let mut out = String::new();
    for c in &node.children {
        match c.name.as_str() {
            "t" => out.push_str(&escape(&c.text)),
            "r" => {
                let p = c.child("rPr");
                let is = |n: &str| p.and_then(|p| p.on(n)).unwrap_or(false);
                out.push_str(&styled(escape(&c.plain()), is("b"), is("i"), false, false));
            }
            _ => {}
        }
    }
    out
}

/// "B12" -> zero-based (column, row).
fn cell_ref(text: &str) -> Option<(usize, usize)> {
    let split = text.find(|c: char| c.is_ascii_digit())?;
    let (letters, digits) = text.split_at(split);
    if letters.is_empty() || letters.len() > 3 {
        return None;
    }
    let column = letters.bytes().try_fold(0usize, |n, b| {
        b.is_ascii_uppercase().then(|| n * 26 + usize::from(b - b'A') + 1)
    })?;
    let row: usize = digits.parse().ok()?;
    Some((column - 1, row.checked_sub(1)?))
}

fn column_name(mut index: usize) -> String {
    let mut name = Vec::new();
    loop {
        name.push(b'A' + (index % 26) as u8);
        if index < 26 {
            break;
        }
        index = index / 26 - 1;
    }
    name.iter().rev().map(|&b| b as char).collect()
}

struct Sheet {
    cells: HashMap<(usize, usize), String>,
    rows: usize,
    columns: usize,
    merges: Vec<(usize, usize, usize, usize)>,
    rtl: bool,
    truncated: bool,
}

fn read_sheet(data: &[u8], shared: &[String], styles: &[CellStyle], date1904: bool) -> Result<Sheet> {
    let mut sheet = Sheet { cells: HashMap::new(), rows: 0, columns: 0, merges: Vec::new(), rtl: false, truncated: false };
    let mut next_row = 0usize;
    let mut bytes = 0usize;
    stream(data, &["sheetView", "row", "mergeCell"], &mut |node| {
        match node.name.as_str() {
            "sheetView" => sheet.rtl = matches!(node.attr("rightToLeft"), Some("1" | "true")),
            "mergeCell" => {
                let range = node.attr("ref").and_then(|r| r.split_once(':'));
                if let Some((a, b)) = range.and_then(|(a, b)| Some((cell_ref(a)?, cell_ref(b)?))) {
                    if sheet.merges.len() < 2000 {
                        sheet.merges.push((a.0, a.1, b.0, b.1));
                    }
                }
            }
            _ => {
                let row = node.attr("r").and_then(|v| v.parse::<usize>().ok()).and_then(|v| v.checked_sub(1)).unwrap_or(next_row);
                next_row = row.saturating_add(1);
                let mut next_column = 0usize;
                for c in node.children.iter().filter(|c| c.name == "c") {
                    let column = c.attr("r").and_then(cell_ref).map_or(next_column, |p| p.0);
                    next_column = column + 1;
                    let style = c.attr("s").and_then(|s| s.parse::<usize>().ok()).and_then(|s| styles.get(s)).cloned().unwrap_or_default();
                    let value = c.child("v").map_or("", |v| v.text.as_str());
                    let text = match c.attr("t") {
                        Some("s") => value.parse::<usize>().ok().and_then(|i| shared.get(i)).cloned().unwrap_or_default(),
                        Some("inlineStr") => c.child("is").map_or_else(String::new, rich),
                        Some("b") => if value == "1" { "TRUE" } else { "FALSE" }.to_string(),
                        Some("str" | "e" | "d") => escape(value),
                        _ if value.is_empty() => String::new(),
                        _ => escape(&format_number(value, &style, date1904)),
                    };
                    if text.is_empty() {
                        continue;
                    }
                    if row >= MAX_ROWS || column >= MAX_COLS || sheet.cells.len() >= MAX_CELLS || bytes > MAX_HTML {
                        sheet.truncated = true;
                        continue;
                    }
                    let mut html = styled(text, style.bold, style.italic, false, false);
                    let align = match style.align.as_str() {
                        "center" | "centerContinuous" => Some("center"),
                        "right" => Some("right"),
                        "left" => Some("left"),
                        _ => None,
                    };
                    if let Some(a) = align {
                        html = format!("<div style=\"text-align:{a}\">{html}</div>");
                    }
                    bytes += html.len();
                    sheet.rows = sheet.rows.max(row + 1);
                    sheet.columns = sheet.columns.max(column + 1);
                    sheet.cells.insert((column, row), html);
                }
                // Nothing after this row can be shown; merged ranges are skipped too.
                if row >= MAX_ROWS {
                    sheet.truncated = true;
                }
            }
        }
        true
    })?;
    Ok(sheet)
}

fn sheet_table(sheet: &Sheet) -> String {
    if sheet.cells.is_empty() {
        return "<p class=\"empty\"></p>".to_string();
    }
    let mut spans = HashMap::new();
    let mut hidden = std::collections::HashSet::new();
    let mut covered = 0usize;
    for &(c1, r1, c2, r2) in &sheet.merges {
        if c1 >= sheet.columns || r1 >= sheet.rows || c2 < c1 || r2 < r1 {
            continue;
        }
        let (c2, r2) = (c2.min(sheet.columns - 1), r2.min(sheet.rows - 1));
        covered += (c2 - c1 + 1) * (r2 - r1 + 1);
        if covered > MAX_CELLS {
            break;
        }
        spans.insert((c1, r1), (c2 - c1 + 1, r2 - r1 + 1));
        for r in r1..=r2 {
            for c in c1..=c2 {
                if (c, r) != (c1, r1) {
                    hidden.insert((c, r));
                }
            }
        }
    }
    let dir = if sheet.rtl { "rtl" } else { "ltr" };
    let mut out = format!("<table class=\"sheet\" dir=\"{dir}\"><tr><th></th>");
    for c in 0..sheet.columns {
        out.push_str(&format!("<th>{}</th>", column_name(c)));
    }
    out.push_str("</tr>");
    for r in 0..sheet.rows {
        out.push_str(&format!("<tr><th>{}</th>", r + 1));
        for c in 0..sheet.columns {
            if hidden.contains(&(c, r)) {
                continue;
            }
            let span = spans.get(&(c, r)).map_or_else(String::new, |(w, h)| format!(" colspan=\"{w}\" rowspan=\"{h}\""));
            let text = sheet.cells.get(&(c, r)).map_or("", String::as_str);
            out.push_str(&format!("<td dir=\"auto\"{span}>{text}</td>"));
        }
        out.push_str("</tr>");
    }
    out.push_str("</table>");
    out
}

fn xlsx(package: &mut Package) -> Result<OfficeDoc> {
    let workbook = package.xml("xl/workbook.xml")?;
    let rels = package.rels("xl/workbook.xml")?;
    let styles = cell_styles(package)?;
    let date1904 = workbook.find("workbookPr").is_some_and(|p| matches!(p.attr("date1904"), Some("1" | "true")));
    let mut shared = Vec::new();
    let mut truncated = false;
    if package.has("xl/sharedStrings.xml") {
        let data = package.bytes("xl/sharedStrings.xml", MAX_XML)?;
        stream(&data, &["si"], &mut |si| {
            shared.push(rich(&si));
            shared.len() < 200_000
        })?;
    }
    let mut pages = Vec::new();
    let mut total = 0usize;
    for entry in workbook.all("sheet") {
        if matches!(entry.attr("state"), Some("hidden" | "veryHidden")) {
            continue;
        }
        let Some((kind, part)) = entry.rel("id").and_then(|i| rels.get(i)) else { continue };
        if kind != "worksheet" {
            continue;
        }
        if pages.len() >= 100 || total > 4 * MAX_HTML {
            truncated = true;
            break;
        }
        let data = package.bytes(part, MAX_XML)?;
        let sheet = read_sheet(&data, &shared, &styles, date1904)?;
        truncated |= sheet.truncated;
        let mut body = sheet_table(&sheet);
        // Pictures are listed under the table.
        for (kind, drawing) in package.rels(part)?.into_values() {
            if kind == "drawing" {
                let mut pictures: Vec<_> = package.rels(&drawing)?.into_iter().collect();
                pictures.sort();
                for (_, (kind, target)) in pictures {
                    if kind == "image" {
                        body.push_str(&package.image(&target));
                    }
                }
            }
        }
        total += body.len();
        let file = write_page(package.out, pages.len(), &body, sheet.rtl)?;
        pages.push(OfficePage { file, title: entry.attr("name").unwrap_or("").to_string() });
    }
    if pages.is_empty() {
        return Err(OfficeError::Damaged);
    }
    Ok(OfficeDoc { kind: OfficeKind::Sheets, pages, slide_titles: Vec::new(), truncated })
}

#[cfg(test)]
mod tests;
