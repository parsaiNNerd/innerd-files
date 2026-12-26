//! Search, selection and outline logic. No Pdfium here, so it is tested on a PC.

use std::collections::HashSet;

use crate::pdf::PdfBox;

pub(crate) struct Char {
    pub value: char,
    /// None for characters that are not drawn, such as added line breaks.
    pub area: Option<PdfBox>,
}

/// Converts common Arabic/Persian Presentation Forms-A/B glyphs back to
/// canonical logical Unicode characters so copied text and outline titles
/// render and paste cleanly.
fn normalize_presentation_form(c: char) -> char {
    match c {
        // Hamza / Alef
        '\u{FE80}' => '\u{0621}',
        '\u{FE81}' | '\u{FE82}' => '\u{0622}',
        '\u{FE83}' | '\u{FE84}' => '\u{0623}',
        '\u{FE85}' | '\u{FE86}' => '\u{0624}',
        '\u{FE87}' | '\u{FE88}' => '\u{0625}',
        '\u{FE89}'..='\u{FE8C}' => '\u{0626}',
        '\u{FE8D}' | '\u{FE8E}' => '\u{0627}',
        // Beh, Teh Marbuta, Teh, Theh
        '\u{FE8F}'..='\u{FE92}' => '\u{0628}',
        '\u{FE93}' | '\u{FE94}' => '\u{0629}',
        '\u{FE95}'..='\u{FE98}' => '\u{062A}',
        '\u{FE99}'..='\u{FE9C}' => '\u{062B}',
        // Jeem, Hah, Khah
        '\u{FE9D}'..='\u{FEA0}' => '\u{062C}',
        '\u{FEA1}'..='\u{FEA4}' => '\u{062D}',
        '\u{FEA5}'..='\u{FEA8}' => '\u{062E}',
        // Dal, Thal, Reh, Zain
        '\u{FEA9}' | '\u{FEAA}' => '\u{062F}',
        '\u{FEAB}' | '\u{FEAC}' => '\u{0630}',
        '\u{FEAD}' | '\u{FEAE}' => '\u{0631}',
        '\u{FEAF}' | '\u{FEB0}' => '\u{0632}',
        // Seen, Sheen, Sad, Dad
        '\u{FEB1}'..='\u{FEB4}' => '\u{0633}',
        '\u{FEB5}'..='\u{FEB8}' => '\u{0634}',
        '\u{FEB9}'..='\u{FEBC}' => '\u{0635}',
        '\u{FEBD}'..='\u{FEC0}' => '\u{0636}',
        // Tah, Zah, Ain, Ghain
        '\u{FEC1}'..='\u{FEC4}' => '\u{0637}',
        '\u{FEC5}'..='\u{FEC8}' => '\u{0638}',
        '\u{FEC9}'..='\u{FECC}' => '\u{0639}',
        '\u{FECD}'..='\u{FED0}' => '\u{063A}',
        // Feh, Qaf, Kaf, Lam, Meem, Noon, Heh, Waw, Alef Maksura, Yeh
        '\u{FED1}'..='\u{FED4}' => '\u{0641}',
        '\u{FED5}'..='\u{FED8}' => '\u{0642}',
        '\u{FED9}'..='\u{FEDC}' => '\u{06A9}',
        '\u{FEDD}'..='\u{FEE0}' => '\u{0644}',
        '\u{FEE1}'..='\u{FEE4}' => '\u{0645}',
        '\u{FEE5}'..='\u{FEE8}' => '\u{0646}',
        '\u{FEE9}'..='\u{FEEC}' => '\u{0647}',
        '\u{FEED}' | '\u{FEEE}' => '\u{0648}',
        '\u{FEEF}' | '\u{FEF0}' | '\u{FEF1}'..='\u{FEF4}' => '\u{06CC}',
        // Persian-specific presentation forms (Peh, Cheh, Jeh, Keheh, Gaf, Farsi Yeh)
        '\u{FB56}'..='\u{FB59}' => '\u{067E}',
        '\u{FB7A}'..='\u{FB7D}' => '\u{0686}',
        '\u{FB8A}' | '\u{FB8B}' => '\u{0698}',
        '\u{FB8E}'..='\u{FB91}' => '\u{06A9}',
        '\u{FB92}'..='\u{FB95}' => '\u{06AF}',
        '\u{FBFC}'..='\u{FBFF}' => '\u{06CC}',
        _ => c,
    }
}

/// True for Arabic/Persian script characters (including presentation forms).
fn is_rtl_char(c: char) -> bool {
    matches!(
        c,
        '\u{0600}'..='\u{06FF}'
            | '\u{0750}'..='\u{077F}'
            | '\u{08A0}'..='\u{08FF}'
            | '\u{FB50}'..='\u{FDFF}'
            | '\u{FE70}'..='\u{FEFF}'
    )
}

/// Normalizes a character for case- and script-variant-insensitive search
/// (Persian/Arabic `ی`/`ي`/`ى` -> `ی`, `ک`/`ك` -> `ک`).
fn normalize_search_char(c: char) -> char {
    match normalize_presentation_form(c) {
        '\u{064A}' | '\u{0649}' | '\u{0626}' => '\u{06CC}', // ي / ى / ئ -> ی
        '\u{0643}' => '\u{06A9}', // ك -> ک
        '\u{0629}' => '\u{0647}', // ة -> ه
        '\u{0622}' | '\u{0623}' | '\u{0625}' => '\u{0627}', // آ / أ / إ -> ا
        other => other,
    }
}

fn is_ignored_in_search(c: char) -> bool {
    matches!(
        c,
        '\u{00AD}' // soft hyphen
            | '\0'
            | '\u{0640}' // Arabic tatweel (kashida)
            | '\u{064B}'..='\u{065F}' // Arabic diacritics / tashkeel
            | '\u{0670}' // superscript alef
            | '\u{200E}' | '\u{200F}' // LRM / RLM
            | '\u{202A}'..='\u{202E}' // bidi embedding/override
            | '\u{2066}'..='\u{2069}' // bidi isolate
    )
}

/// Lower case with Persian/Arabic normalization and every run of white space
/// (including ZWNJ) as one space, each output character paired with the index
/// it came from.
fn fold(chars: impl Iterator<Item = char>) -> Vec<(char, usize)> {
    let mut out: Vec<(char, usize)> = Vec::new();
    for (i, c) in chars.enumerate() {
        if is_ignored_in_search(c) {
            continue;
        }
        if c.is_whitespace() || c == '\u{200C}' {
            if out.last().is_some_and(|l| l.0 != ' ') {
                out.push((' ', i));
            }
        } else {
            let norm = normalize_search_char(c);
            out.extend(norm.to_lowercase().map(|l| (l, i)));
        }
    }
    out
}

fn find_pattern(text: &[(char, usize)], wanted: &[char], out: &mut Vec<(usize, usize)>) {
    if wanted.is_empty() {
        return;
    }
    let mut at = 0;
    while at + wanted.len() <= text.len() {
        if wanted.iter().enumerate().all(|(k, c)| text[at + k].0 == *c) {
            out.push((text[at].1, text[at + wanted.len() - 1].1));
            at += wanted.len();
        } else {
            at += 1;
        }
    }
}

/// First and last character index of every match, without duplicates or overlaps.
/// For Persian/Arabic queries, matches both logical order and reversed
/// (visual-order) text stored by some PDF generators.
pub(crate) fn find(chars: &[Char], query: &str) -> Vec<(usize, usize)> {
    let text = fold(chars.iter().map(|c| c.value));
    let wanted: Vec<char> = fold(query.trim().chars()).into_iter().map(|c| c.0).collect();
    let mut raw = Vec::new();
    if wanted.is_empty() {
        return raw;
    }
    // Try logical order first; only fall back to reversed (visual-order) RTL
    // when zero logical matches are found on this page.
    find_pattern(&text, &wanted, &mut raw);
    if raw.is_empty() && wanted.iter().any(|c| is_rtl_char(*c)) {
        let reversed: Vec<char> = wanted.iter().rev().copied().collect();
        if reversed != wanted {
            find_pattern(&text, &reversed, &mut raw);
        }
    }
    raw.sort_unstable();
    raw.dedup();
    // Remove overlapping ranges so highlights and counts never double-count.
    let mut found: Vec<(usize, usize)> = Vec::with_capacity(raw.len());
    for (start, end) in raw {
        if let Some(last) = found.last() {
            if start <= last.1 {
                continue;
            }
        }
        found.push((start, end));
    }
    found
}

/// One box for each line that the characters cover. Works for both LTR and RTL lines.
pub(crate) fn line_boxes(chars: &[Char]) -> Vec<PdfBox> {
    let mut boxes: Vec<PdfBox> = Vec::new();
    for area in chars.iter().filter_map(|c| c.area.as_ref()) {
        if let Some(last) = boxes.last_mut() {
            let middle = (area.top + area.bottom) / 2.0;
            let height = last.bottom - last.top;
            let gap = (area.left - last.right).max(last.left - area.right);
            if middle > last.top && middle < last.bottom && gap < height * 2.0 {
                last.left = last.left.min(area.left);
                last.right = last.right.max(area.right);
                last.top = last.top.min(area.top);
                last.bottom = last.bottom.max(area.bottom);
                continue;
            }
        }
        boxes.push(area.clone());
    }
    boxes
}

/// The character under the point, or one very close to it.
pub(crate) fn nearest(chars: &[Char], x: f32, y: f32) -> Option<usize> {
    chars
        .iter()
        .enumerate()
        .filter_map(|(i, c)| {
            let a = c.area.as_ref()?;
            let dx = (a.left - x).max(x - a.right).max(0.0);
            let dy = (a.top - y).max(y - a.bottom).max(0.0);
            Some((i, dx * dx + dy * dy))
        })
        .min_by(|a, b| a.1.total_cmp(&b.1))
        .filter(|found| found.1 < 0.03 * 0.03)
        .map(|found| found.0)
}

pub(crate) fn word(chars: &[Char], index: usize) -> (usize, usize) {
    let part = |i: usize| {
        let c = chars[i].value;
        c.is_alphanumeric() || c == '_' || c == '\u{200C}'
    };
    if !part(index) {
        return (index, index);
    }
    let (mut a, mut b) = (index, index);
    while a > 0 && part(a - 1) {
        a -= 1;
    }
    while b + 1 < chars.len() && part(b + 1) {
        b += 1;
    }
    (a, b)
}

/// True if a line slice containing RTL characters is stored left-to-right
/// visually (i.e. reversed relative to logical Persian/Arabic reading order).
fn is_visually_reversed_rtl(line: &[&Char]) -> bool {
    let rtl_areas: Vec<&PdfBox> = line
        .iter()
        .filter(|c| is_rtl_char(normalize_presentation_form(c.value)))
        .filter_map(|c| c.area.as_ref())
        .collect();
    if rtl_areas.len() < 2 {
        return false;
    }
    let mut ltr_steps = 0usize;
    let mut rtl_steps = 0usize;
    for pair in rtl_areas.windows(2) {
        let dx = pair[1].left - pair[0].left;
        if dx > 0.001 {
            ltr_steps += 1;
        } else if dx < -0.001 {
            rtl_steps += 1;
        }
    }
    ltr_steps > rtl_steps
}

/// Returns selected text in logical Unicode order, normalizing any shaped
/// Arabic/Persian presentation-form glyphs and reversing lines that are
/// demonstrably stored in visual (left-to-right) order.
pub(crate) fn text(chars: &[Char]) -> String {
    let mut out_lines: Vec<String> = Vec::new();
    let mut current: Vec<&Char> = Vec::new();
    for c in chars {
        if c.value == '\r' || c.value == '\0' {
            continue;
        }
        if c.value == '\n' {
            let mut s: Vec<char> = current
                .iter()
                .map(|ch| normalize_presentation_form(ch.value))
                .collect();
            if is_visually_reversed_rtl(&current) {
                s.reverse();
            }
            out_lines.push(s.into_iter().collect());
            current.clear();
        } else {
            current.push(c);
        }
    }
    if !current.is_empty() {
        let mut s: Vec<char> = current
            .iter()
            .map(|ch| normalize_presentation_form(ch.value))
            .collect();
        if is_visually_reversed_rtl(&current) {
            s.reverse();
        }
        out_lines.push(s.into_iter().collect());
    }
    out_lines.join("\n")
}

pub(crate) fn utf16le(bytes: &[u8]) -> String {
    let units: Vec<u16> = bytes
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]))
        .take_while(|u| *u != 0)
        .collect();
    String::from_utf16_lossy(&units)
        .chars()
        .map(normalize_presentation_form)
        .collect()
}

/// Entries to keep at most; damaged files can have endless outlines.
const MAX_ENTRIES: usize = 5000;

/// The outline in reading order with each entry's depth. Loops are cut.
pub(crate) fn walk_outline<T: Copy>(
    first: T,
    missing: impl Fn(T) -> bool,
    id: impl Fn(T) -> usize,
    child: impl Fn(T) -> T,
    next: impl Fn(T) -> T,
    seen: &mut HashSet<usize>,
) -> Vec<(T, i32)> {
    let mut out = Vec::new();
    // A stack, not recursion: a very deep file must not crash the app.
    let mut stack = vec![(first, 0)];
    while let Some((node, depth)) = stack.pop() {
        if missing(node) || out.len() >= MAX_ENTRIES || !seen.insert(id(node)) {
            continue;
        }
        out.push((node, depth));
        stack.push((next(node), depth));
        stack.push((child(node), depth + 1));
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    /// Characters 0.01 wide left-to-right; a new line starts after '\n'.
    fn page(text: &str) -> Vec<Char> {
        let (mut x, mut y) = (0.0, 0.0);
        text.chars()
            .map(|value| {
                if value == '\n' {
                    x = 0.0;
                    y += 0.05;
                    return Char { value, area: None };
                }
                let area = PdfBox {
                    left: x,
                    top: y,
                    right: x + 0.01,
                    bottom: y + 0.02,
                };
                x += 0.01;
                Char {
                    value,
                    area: Some(area),
                }
            })
            .collect()
    }

    #[test]
    fn search_ignores_case_and_line_breaks() {
        let chars = page("Hello\nWorld, hello world");
        assert_eq!(find(&chars, "hello world"), vec![(0, 10), (13, 23)]);
        assert!(find(&chars, "  ").is_empty());
        assert!(find(&chars, "absent").is_empty());
    }

    #[test]
    fn search_normalizes_persian_and_arabic_variants() {
        // Arabic ك and ي in PDF text should match Persian ک and ی query and vice versa.
        let chars = page("كتاب يك");
        assert_eq!(find(&chars, "کتاب"), vec![(0, 3)]);
        assert_eq!(find(&chars, "یک"), vec![(5, 6)]);

        let persian = page("می\u{200C}شود");
        assert_eq!(find(&persian, "می شود"), vec![(0, 5)]);
    }

    #[test]
    fn search_prefers_logical_and_falls_back_to_reversed_only_if_zero() {
        // Only visual (reversed) exists -> fallback matches it.
        let visual = page("دحاو");
        assert_eq!(find(&visual, "واحد"), vec![(0, 3)]);

        // Both logical and reversed exist -> ONLY logical matches are returned.
        let both = page("واحد دحاو");
        assert_eq!(find(&both, "واحد"), vec![(0, 3)]);

        // Only logical exists -> matches logical.
        let logical = page("واحد");
        assert_eq!(find(&logical, "واحد"), vec![(0, 3)]);
    }

    #[test]
    fn search_does_not_duplicate_palindrome_matches() {
        let chars = page("نان");
        assert_eq!(find(&chars, "نان"), vec![(0, 2)]);
    }

    #[test]
    fn copy_reverses_visually_ordered_rtl_line_to_logical() {
        // Stored as د ح ا و left-to-right (increasing x), should copy as واحد.
        let visual = page("دحاو");
        assert_eq!(text(&visual), "واحد");
    }

    #[test]
    fn a_match_over_two_lines_has_two_boxes() {
        assert_eq!(line_boxes(&page("ab\ncd")).len(), 2);
        assert_eq!(line_boxes(&page("abcd")).len(), 1);
    }

    #[test]
    fn rtl_characters_on_same_line_merge_into_one_box() {
        let chars = vec![
            Char {
                value: 'س',
                area: Some(PdfBox { left: 0.50, top: 0.10, right: 0.52, bottom: 0.12 }),
            },
            Char {
                value: 'ل',
                area: Some(PdfBox { left: 0.48, top: 0.10, right: 0.50, bottom: 0.12 }),
            },
            Char {
                value: 'ا',
                area: Some(PdfBox { left: 0.46, top: 0.10, right: 0.48, bottom: 0.12 }),
            },
            Char {
                value: 'م',
                area: Some(PdfBox { left: 0.44, top: 0.10, right: 0.46, bottom: 0.12 }),
            },
        ];
        let boxes = line_boxes(&chars);
        assert_eq!(boxes.len(), 1);
        assert!((boxes[0].left - 0.44).abs() < 1e-5);
        assert!((boxes[0].right - 0.52).abs() < 1e-5);
    }

    #[test]
    fn presentation_forms_normalize_for_copy_and_outline() {
        // Isolated/final/initial forms for کتاب stored right-to-left (decreasing x).
        let chars = vec![
            Char {
                value: '\u{FED9}',
                area: Some(PdfBox { left: 0.50, top: 0.10, right: 0.52, bottom: 0.12 }),
            },
            Char {
                value: '\u{FE98}',
                area: Some(PdfBox { left: 0.48, top: 0.10, right: 0.50, bottom: 0.12 }),
            },
            Char {
                value: '\u{FE8E}',
                area: Some(PdfBox { left: 0.46, top: 0.10, right: 0.48, bottom: 0.12 }),
            },
            Char {
                value: '\u{FE8F}',
                area: Some(PdfBox { left: 0.44, top: 0.10, right: 0.46, bottom: 0.12 }),
            },
        ];
        assert_eq!(text(&chars), "کتاب");
    }

    #[test]
    fn words_and_points() {
        let chars = page("one two");
        assert_eq!(word(&chars, 5), (4, 6));
        assert_eq!(nearest(&chars, 0.045, 0.01), Some(4));
        assert_eq!(nearest(&chars, 0.9, 0.9), None);
    }

    #[test]
    fn outline_order_depth_and_loops() {
        // 1 has child 2; 1's sibling is 3, whose sibling is 1 again.
        let found = walk_outline(
            1usize,
            |n| n == 0,
            |n| n,
            |n| if n == 1 { 2 } else { 0 },
            |n| match n {
                1 => 3,
                3 => 1,
                _ => 0,
            },
            &mut HashSet::new(),
        );
        assert_eq!(found, vec![(1, 0), (2, 1), (3, 0)]);
    }

    #[test]
    fn utf16_titles_stop_at_the_end() {
        assert_eq!(utf16le(&[b'h', 0, b'i', 0, 0, 0, b'x', 0]), "hi");
    }
}
