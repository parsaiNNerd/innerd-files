//! Search, selection and outline logic. No Pdfium here, so it is tested on a PC.

use std::collections::HashSet;

use crate::pdf::PdfBox;

pub(crate) struct Char {
    pub value: char,
    /// None for characters that are not drawn, such as added line breaks.
    pub area: Option<PdfBox>,
}

/// Lower case with every run of white space as one space, each output
/// character paired with the index it came from.
fn fold(chars: impl Iterator<Item = char>) -> Vec<(char, usize)> {
    let mut out: Vec<(char, usize)> = Vec::new();
    for (i, c) in chars.enumerate() {
        if c == '\u{ad}' || c == '\0' {
            continue;
        }
        if c.is_whitespace() {
            if out.last().is_some_and(|l| l.0 != ' ') {
                out.push((' ', i));
            }
        } else {
            out.extend(c.to_lowercase().map(|l| (l, i)));
        }
    }
    out
}

/// First and last character index of every match, without overlaps.
pub(crate) fn find(chars: &[Char], query: &str) -> Vec<(usize, usize)> {
    let text = fold(chars.iter().map(|c| c.value));
    let wanted: Vec<char> = fold(query.trim().chars()).into_iter().map(|c| c.0).collect();
    let mut found = Vec::new();
    if wanted.is_empty() {
        return found;
    }
    let mut at = 0;
    while at + wanted.len() <= text.len() {
        if wanted.iter().enumerate().all(|(k, c)| text[at + k].0 == *c) {
            found.push((text[at].1, text[at + wanted.len() - 1].1));
            at += wanted.len();
        } else {
            at += 1;
        }
    }
    found
}

/// One box for each line that the characters cover.
pub(crate) fn line_boxes(chars: &[Char]) -> Vec<PdfBox> {
    let mut boxes: Vec<PdfBox> = Vec::new();
    for area in chars.iter().filter_map(|c| c.area.as_ref()) {
        if let Some(last) = boxes.last_mut() {
            let middle = (area.top + area.bottom) / 2.0;
            let height = last.bottom - last.top;
            if middle > last.top && middle < last.bottom && area.left - last.right < height * 2.0 {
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
    let part = |i: usize| chars[i].value.is_alphanumeric() || chars[i].value == '_';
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

pub(crate) fn text(chars: &[Char]) -> String {
    chars
        .iter()
        .map(|c| c.value)
        .filter(|c| !matches!(c, '\r' | '\0'))
        .collect()
}

pub(crate) fn utf16le(bytes: &[u8]) -> String {
    let units: Vec<u16> = bytes
        .chunks_exact(2)
        .map(|p| u16::from_le_bytes([p[0], p[1]]))
        .take_while(|u| *u != 0)
        .collect();
    String::from_utf16_lossy(&units)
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

    /// Characters 0.01 wide; a new line starts after '\n'.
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
    fn a_match_over_two_lines_has_two_boxes() {
        assert_eq!(line_boxes(&page("ab\ncd")).len(), 2);
        assert_eq!(line_boxes(&page("abcd")).len(), 1);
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
