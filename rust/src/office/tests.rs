use std::{fs, io::Write, path::PathBuf};

use zip::{write::SimpleFileOptions, ZipWriter};

use super::*;

struct Folder(PathBuf);

impl Folder {
    fn new(name: &str) -> Self {
        let path = std::env::temp_dir().join(format!("office-{name}-{}", std::process::id()));
        let _ = fs::remove_dir_all(&path);
        fs::create_dir_all(&path).unwrap();
        Self(path)
    }

    fn open(&self, data: &[u8]) -> Result<OfficeDoc> {
        let file = self.0.join("in");
        fs::write(&file, data).unwrap();
        open_office(file.to_string_lossy().into(), self.0.join("out").to_string_lossy().into())
    }

    fn page(&self, index: usize) -> String {
        fs::read_to_string(self.0.join(format!("out/p{index}.html"))).unwrap()
    }
}

impl Drop for Folder {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.0);
    }
}

fn package(parts: &[(&str, &str)]) -> Vec<u8> {
    let mut zip = ZipWriter::new(std::io::Cursor::new(Vec::new()));
    for (name, text) in parts {
        zip.start_file(*name, SimpleFileOptions::default()).unwrap();
        zip.write_all(text.as_bytes()).unwrap();
    }
    zip.finish().unwrap().into_inner()
}

#[test]
fn word_headings_runs_tables_images_and_direction() {
    let folder = Folder::new("docx");
    let data = package(&[
        ("word/document.xml", r#"<w:document xmlns:w="w" xmlns:r="r" xmlns:a="a"><w:body>
<w:p><w:pPr><w:pStyle w:val="H"/><w:bidi/></w:pPr><w:r><w:t>سلام</w:t></w:r></w:p>
<w:p><w:r><w:rPr><w:b/><w:i/></w:rPr><w:t xml:space="preserve">a &lt;script&gt; </w:t></w:r><w:r><w:drawing><a:blip r:embed="r1"/></w:drawing></w:r></w:p>
<w:tbl><w:tr><w:tc><w:tcPr><w:gridSpan w:val="2"/></w:tcPr><w:p><w:r><w:t>cell</w:t></w:r></w:p></w:tc></w:tr></w:tbl>
</w:body></w:document>"#),
        ("word/styles.xml", r#"<w:styles><w:style w:styleId="H"><w:name w:val="heading 2"/></w:style></w:styles>"#),
        ("word/_rels/document.xml.rels", r#"<Relationships><Relationship Id="r1" Type="x/image" Target="media/a.png"/></Relationships>"#),
        ("word/media/a.png", "png"),
    ]);
    assert_eq!(folder.open(&data).unwrap().kind, OfficeKind::Document);
    let html = folder.page(0);
    assert!(html.contains("<h2 dir=\"rtl\" style=\"\">سلام</h2>"));
    assert!(html.contains("<b><i>a &lt;script&gt; </i></b>"));
    assert!(!html.contains("<script"));
    assert!(html.contains("<img src=\"img0.png\""));
    assert!(html.contains("<td colspan=\"2\">"));
}

#[test]
fn slides_keep_order_titles_and_notes() {
    let folder = Folder::new("pptx");
    let slide = r#"<p:sld xmlns:p="p" xmlns:a="a"><p:cSld><p:spTree><p:sp><p:nvSpPr><p:nvPr><p:ph type="title"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>Second file, first slide</a:t></a:r></a:p></p:txBody></p:sp></p:spTree></p:cSld></p:sld>"#;
    let data = package(&[
        ("ppt/presentation.xml", r#"<p:presentation xmlns:p="p" xmlns:r="r"><p:sldIdLst><p:sldId id="256" r:id="b"/><p:sldId id="257" r:id="a"/></p:sldIdLst></p:presentation>"#),
        ("ppt/_rels/presentation.xml.rels", r#"<Relationships><Relationship Id="a" Type="x/slide" Target="slides/slide1.xml"/><Relationship Id="b" Type="x/slide" Target="slides/slide2.xml"/></Relationships>"#),
        ("ppt/slides/slide1.xml", "<p:sld/>"),
        ("ppt/slides/slide2.xml", slide),
        ("ppt/slides/_rels/slide2.xml.rels", r#"<Relationships><Relationship Id="n" Type="x/notesSlide" Target="../notesSlides/n.xml"/></Relationships>"#),
        ("ppt/notesSlides/n.xml", r#"<p:notes><p:sp><p:nvSpPr><p:nvPr><p:ph type="body"/></p:nvPr></p:nvSpPr><p:txBody><a:p><a:r><a:t>remember</a:t></a:r></a:p></p:txBody></p:sp></p:notes>"#),
    ]);
    let doc = folder.open(&data).unwrap();
    assert_eq!(doc.slide_titles, vec!["Second file, first slide".to_string(), String::new()]);
    assert!(folder.page(0).contains("remember"));
}

#[test]
fn sheets_have_tabs_formats_merges_and_direction() {
    let folder = Folder::new("xlsx");
    let data = package(&[
        ("xl/workbook.xml", r#"<workbook xmlns:r="r"><sheets><sheet name="یک" r:id="a"/><sheet name="Two" r:id="b"/></sheets></workbook>"#),
        ("xl/_rels/workbook.xml.rels", r#"<Relationships><Relationship Id="a" Type="x/worksheet" Target="worksheets/a.xml"/><Relationship Id="b" Type="x/worksheet" Target="/xl/worksheets/b.xml"/></Relationships>"#),
        ("xl/sharedStrings.xml", "<sst><si><t>name</t></si></sst>"),
        ("xl/styles.xml", r#"<styleSheet><fonts><font/></fonts><cellXfs><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="10"/></cellXfs></styleSheet>"#),
        ("xl/worksheets/a.xml", r#"<worksheet><sheetViews><sheetView rightToLeft="1"/></sheetViews><sheetData><row r="1"><c r="A1" t="s"><v>0</v></c></row><row r="2"><c r="A2" s="1"><v>45000</v></c><c r="B2" s="2"><v>0.5</v></c></row></sheetData><mergeCells><mergeCell ref="A1:B1"/></mergeCells></worksheet>"#),
        ("xl/worksheets/b.xml", "<worksheet><sheetData/></worksheet>"),
    ]);
    let doc = folder.open(&data).unwrap();
    assert_eq!(doc.pages.len(), 2);
    let html = folder.page(0);
    assert!(html.contains("dir=\"rtl\""));
    assert!(html.contains("colspan=\"2\""));
    assert!(html.contains("2023-03-15"));
    assert!(html.contains("50.00%"));
}

#[test]
fn numbers_and_references() {
    let style = |format, code: &str| CellStyle { format, code: code.into(), ..CellStyle::default() };
    assert_eq!(format_number("1234567.5", &style(4, ""), false), "1,234,567.50");
    assert_eq!(format_number("0.1", &style(0, ""), false), "0.1");
    assert_eq!(format_number("-5", &style(164, "#,##0"), false), "-5");
    assert_eq!(cell_ref("AA10"), Some((26, 9)));
    assert_eq!(column_name(26), "AA");
}

#[test]
fn rtf_text_persian_table_and_formatting() {
    let folder = Folder::new("rtf");
    let data = br"{\rtf1\ansi\ansicpg1252{\fonttbl{\f0 Arial;}{\f1\fcharset178 Tahoma;}}{\*\generator x;}\pard\rtlpar\f1\'d3\u1604?\par\pard\f0\b bold\b0\par\intbl one\cell two\cell\row\pard end\par}";
    folder.open(data).unwrap();
    let html = folder.page(0);
    assert!(html.contains("سل"), "{html}");
    assert!(html.contains("<b>bold</b>"));
    assert!(html.contains("<td>"));
    assert!(!html.contains("Arial") && !html.contains("generator"));
}

#[test]
fn bad_files_give_clean_errors() {
    let folder = Folder::new("bad");
    let ole = [0xD0, 0xCF, 0x11, 0xE0, 0xA1, 0xB1, 0x1A, 0xE1];
    assert!(matches!(folder.open(&ole), Err(OfficeError::OldFormat)));
    let mut locked = ole.to_vec();
    locked.extend("EncryptedPackage".bytes().flat_map(|b| [b, 0]));
    assert!(matches!(folder.open(&locked), Err(OfficeError::PasswordProtected)));
    assert!(matches!(folder.open(b"PK\x03\x04broken"), Err(OfficeError::Damaged)));
    assert!(matches!(folder.open(b"hello"), Err(OfficeError::Damaged)));
    assert!(matches!(folder.open(br"{\rtf1 cut"), Err(OfficeError::Damaged)));
    assert!(matches!(folder.open(&package(&[("a.txt", "a")])), Err(OfficeError::Unsupported)));
    let cut = package(&[("word/document.xml", "<w:document><w:body><w:p>")]);
    assert!(matches!(folder.open(&cut), Err(OfficeError::Damaged)));
}
