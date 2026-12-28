//! A small RTF reader: text, headings, bold/italic/underline, tables, pictures,
//! direction, and the Latin and Arabic/Persian code pages.

use std::{collections::HashMap, fs, path::Path};

use super::{escape, io_error, single, styled, OfficeDoc, OfficeError, OfficeKind, Result, MAX_HTML, MAX_XML};

const CP1256: &str = "€پ‚ƒ„…†‡ˆ‰ٹ‹Œچژڈگ‘’“”•–—ک™ڑ›œ\u{200c}\u{200d}ں\u{a0}،¢£¤¥¦§¨©ھ«¬\u{ad}®¯°±²³´µ¶·¸¹؛»¼½¾؟ہءآأؤإئابةتثجحخدذرزسشصض×طظعغـفقكàلâمنهوçèéêëىيîïًٌٍَôُِ÷ّùْûü\u{200e}\u{200f}ے";
const CP1252: &str = "€\u{81}‚ƒ„…†‡ˆ‰Š‹Œ\u{8d}Ž\u{8f}\u{90}‘’“”•–—˜™š›œ\u{9d}žŸ";

fn decode(byte: u8, page: u32) -> char {
    if byte < 0x80 {
        return byte as char;
    }
    let index = usize::from(byte - 0x80);
    let table = if page == 1256 { CP1256 } else { CP1252 };
    table.chars().nth(index).unwrap_or(byte as char)
}

#[derive(Clone, Default)]
struct State {
    bold: bool,
    italic: bool,
    underline: bool,
    skip: bool,
    fonts: bool,
    picture: bool,
    unicode_skip: u32,
    page: u32,
}

#[derive(Default)]
struct Out {
    body: String,
    paragraph: String,
    run: String,
    run_style: (bool, bool, bool),
    row: Vec<String>,
    cell: String,
    in_table: bool,
    table_open: bool,
    rtl: bool,
    align: &'static str,
    heading: u8,
}

impl Out {
    fn flush_run(&mut self) {
        let (b, i, u) = self.run_style;
        let text = std::mem::take(&mut self.run);
        self.paragraph.push_str(&styled(text, b, i, u, false));
    }

    fn text(&mut self, text: &str, state: &State) {
        let style = (state.bold, state.italic, state.underline);
        if style != self.run_style {
            self.flush_run();
            self.run_style = style;
        }
        self.run.push_str(text);
    }

    fn block(&mut self) -> String {
        self.flush_run();
        let inner = std::mem::take(&mut self.paragraph);
        let tag = if self.heading > 0 { format!("h{}", self.heading) } else { "p".to_string() };
        let dir = if self.rtl { "rtl" } else { "auto" };
        let align = self.align;
        format!("<{tag} dir=\"{dir}\" style=\"{align}\">{inner}</{tag}>")
    }

    fn end_table(&mut self) {
        if self.table_open {
            self.body.push_str("</table></div>");
            self.table_open = false;
        }
    }

    fn paragraph_end(&mut self) {
        let block = self.block();
        if self.in_table {
            self.cell.push_str(&block);
        } else {
            self.end_table();
            self.body.push_str(&block);
        }
    }

    fn cell_end(&mut self) {
        let block = self.block();
        self.cell.push_str(&block);
        self.row.push(std::mem::take(&mut self.cell));
    }

    fn row_end(&mut self) {
        if !self.table_open {
            self.body.push_str("<div class=\"scroll\"><table>");
            self.table_open = true;
        }
        self.body.push_str("<tr>");
        for cell in self.row.drain(..) {
            self.body.push_str("<td>");
            self.body.push_str(&cell);
            self.body.push_str("</td>");
        }
        self.body.push_str("</tr>");
    }
}

pub(super) fn render(path: &Path, out_dir: &Path) -> Result<OfficeDoc> {
    if fs::metadata(path).map_err(io_error)?.len() > MAX_XML {
        return Err(OfficeError::TooLarge);
    }
    let data = fs::read(path).map_err(io_error)?;
    let mut out = Out::default();
    let mut state = State { unicode_skip: 1, page: 1252, ..State::default() };
    let mut stack: Vec<State> = Vec::new();
    let mut charsets: HashMap<i32, u32> = HashMap::new();
    let mut font = 0;
    let mut default_page = 1252;
    // Fallback characters still to drop after \u.
    let mut drop = 0u32;
    let mut high: Option<u16> = None;
    let mut hex = Vec::new();
    let mut extension = "";
    let mut images = 0;
    let mut truncated = false;
    // True right after \*, which marks a group that may be ignored.
    let mut ignorable = false;
    let mut at = 0;
    let mut closed = false;
    while at < data.len() {
        if out.body.len() > MAX_HTML {
            truncated = true;
            break;
        }
        let byte = data[at];
        at += 1;
        let mut literal: Option<char> = None;
        match byte {
            b'{' => {
                if stack.len() > 200 {
                    return Err(OfficeError::Damaged);
                }
                stack.push(state.clone());
                drop = 0;
            }
            b'}' => {
                let was_picture = state.picture;
                state = stack.pop().ok_or(OfficeError::Damaged)?;
                drop = 0;
                if was_picture && !state.picture {
                    if !extension.is_empty() && hex.len() > 1 {
                        let bytes: Vec<u8> = hex.chunks_exact(2).map(|p: &[u8]| p[0] << 4 | p[1]).collect();
                        let name = format!("img{images}.{extension}");
                        fs::write(out_dir.join(&name), bytes).map_err(io_error)?;
                        images += 1;
                        out.flush_run();
                        out.paragraph.push_str(&format!("<img src=\"{name}\" alt=\"\">"));
                    } else {
                        out.flush_run();
                        out.paragraph.push_str("<span class=\"noimg\"></span>");
                    }
                    hex.clear();
                    extension = "";
                }
                if stack.is_empty() {
                    closed = true;
                    break;
                }
            }
            b'\r' | b'\n' => {}
            b'\\' => {
                let Some(&next) = data.get(at) else { break };
                if !next.is_ascii_alphabetic() {
                    at += 1;
                    match next {
                        b'\'' => {
                            let pair = data.get(at..at + 2).ok_or(OfficeError::Damaged)?;
                            let value = std::str::from_utf8(pair)
                                .ok()
                                .and_then(|s| u8::from_str_radix(s, 16).ok())
                                .ok_or(OfficeError::Damaged)?;
                            at += 2;
                            literal = Some(decode(value, state.page));
                        }
                        b'\\' | b'{' | b'}' => literal = Some(next as char),
                        b'~' => literal = Some('\u{a0}'),
                        b'_' => literal = Some('-'),
                        b'*' => ignorable = true,
                        b'\r' | b'\n' => out.paragraph_end(),
                        _ => {}
                    }
                } else {
                    let start = at;
                    while data.get(at).is_some_and(u8::is_ascii_alphabetic) {
                        at += 1;
                    }
                    let word = std::str::from_utf8(&data[start..at]).unwrap_or("");
                    let number_start = at;
                    if data.get(at) == Some(&b'-') {
                        at += 1;
                    }
                    while data.get(at).is_some_and(u8::is_ascii_digit) {
                        at += 1;
                    }
                    let number: Option<i32> = std::str::from_utf8(&data[number_start..at]).ok().and_then(|s| s.parse().ok());
                    if data.get(at) == Some(&b' ') {
                        at += 1;
                    }
                    let on = number != Some(0);
                    if ignorable {
                        ignorable = false;
                        if word != "shppict" {
                            state.skip = true;
                        }
                    }
                    match word {
                        "bin" => at = at.saturating_add(number.unwrap_or(0).max(0) as usize),
                        "fonttbl" => {
                            state.fonts = true;
                            state.skip = true;
                        }
                        "f" => {
                            font = number.unwrap_or(0);
                            if !state.fonts {
                                state.page = charsets.get(&font).copied().unwrap_or(default_page);
                            }
                        }
                        "fcharset" => {
                            let page = if matches!(number, Some(178..=180)) { 1256 } else { 1252 };
                            charsets.insert(font, page);
                        }
                        "ansicpg" => {
                            default_page = number.unwrap_or(1252).max(0) as u32;
                            state.page = default_page;
                        }
                        "colortbl" | "stylesheet" | "info" | "header" | "headerl" | "headerr" | "headerf"
                        | "footer" | "footerl" | "footerr" | "footerf" | "nonshppict" | "object"
                        | "fldinst" | "listtable" => state.skip = true,
                        "pict" => state.picture = true,
                        "pngblip" => extension = "png",
                        "jpegblip" => extension = "jpg",
                        "uc" => state.unicode_skip = number.unwrap_or(1).clamp(0, 16) as u32,
                        "u" => {
                            if !state.skip {
                                let unit = number.unwrap_or(0) as u16;
                                if (0xD800..0xDC00).contains(&unit) {
                                    high = Some(unit);
                                } else {
                                    let units: Vec<u16> = high.take().into_iter().chain([unit]).collect();
                                    let text: String = char::decode_utf16(units).map(|c| c.unwrap_or('\u{fffd}')).collect();
                                    out.text(&escape(&text), &state);
                                }
                                drop = state.unicode_skip;
                            }
                        }
                        _ if state.skip || state.picture => {}
                        "b" => state.bold = on,
                        "i" => state.italic = on,
                        "ul" => state.underline = on,
                        "ulnone" => state.underline = false,
                        "plain" => {
                            state.bold = false;
                            state.italic = false;
                            state.underline = false;
                        }
                        "par" | "sect" | "page" => out.paragraph_end(),
                        "line" => out.text("<br>", &state),
                        "tab" => out.text("\t", &state),
                        "bullet" => out.text("•", &state),
                        "emdash" => out.text("—", &state),
                        "endash" => out.text("–", &state),
                        "lquote" => out.text("‘", &state),
                        "rquote" => out.text("’", &state),
                        "ldblquote" => out.text("“", &state),
                        "rdblquote" => out.text("”", &state),
                        "zwnj" => out.text("\u{200c}", &state),
                        "pard" => {
                            out.in_table = false;
                            out.rtl = false;
                            out.align = "";
                            out.heading = 0;
                        }
                        "rtlpar" => out.rtl = true,
                        "ltrpar" => out.rtl = false,
                        "qc" => out.align = "text-align:center",
                        "qj" => out.align = "text-align:justify",
                        "qr" => out.align = "text-align:right",
                        "ql" => out.align = "text-align:left",
                        "outlinelevel" => out.heading = number.map_or(0, |n| if (0..6).contains(&n) { n as u8 + 1 } else { 0 }),
                        "intbl" => out.in_table = true,
                        "cell" => out.cell_end(),
                        "row" => out.row_end(),
                        _ => {}
                    }
                }
            }
            _ => literal = Some(decode(byte, state.page)),
        }
        if let Some(c) = literal {
            if state.picture && !state.skip {
                if let Some(digit) = c.to_digit(16) {
                    hex.push(digit as u8);
                }
            } else if drop > 0 {
                drop -= 1;
            } else if !state.skip {
                out.text(&escape(c.encode_utf8(&mut [0; 4])), &state);
            }
        }
    }
    if !closed && !truncated {
        return Err(OfficeError::Damaged);
    }
    if !out.run.is_empty() || !out.paragraph.is_empty() {
        out.paragraph_end();
    }
    out.end_table();
    single(out_dir, OfficeKind::Document, &out.body, Vec::new(), truncated)
}
