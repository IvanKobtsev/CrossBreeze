//! Host-owned presentation of XCSS's structured hover data.
use serde_json::{Value, json};
use std::path::PathBuf;
use xcss_language_service::{Hover, HoverSymbolKind, HoverType};

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum HoverFormat {
    Markdown,
    PlainText,
}

impl HoverFormat {
    pub fn from_capabilities(capabilities: &Value) -> Self {
        // LSP content formats are ordered by the client's preference.
        capabilities["textDocument"]["hover"]["contentFormat"]
            .as_array()
            .and_then(|formats| {
                formats.iter().find_map(|format| match format.as_str() {
                    Some("markdown") => Some(Self::Markdown),
                    Some("plaintext") => Some(Self::PlainText),
                    _ => None,
                })
            })
            .unwrap_or(Self::PlainText)
    }
}

fn value_type(value: &HoverType) -> String {
    match value {
        HoverType::Unknown => "unknown".into(),
        HoverType::Named(name) => name.clone(),
        HoverType::Union(members) => members
            .iter()
            .map(value_type)
            .collect::<Vec<_>>()
            .join(" | "),
    }
}

fn declaration(hover: &Hover) -> String {
    let mut text = match hover.kind {
        HoverSymbolKind::Injection => format!("@injection {}", hover.name),
        HoverSymbolKind::Function => format!("@function {}", hover.name),
        HoverSymbolKind::Util => format!("@util {}", hover.name),
        _ => hover.name.clone(),
    };
    if let Some(signature) = &hover.signature {
        text.push('(');
        text.push_str(
            &signature
                .parameters
                .iter()
                .map(|parameter| {
                    let mut text =
                        format!("{}: {}", parameter.name, value_type(&parameter.value_type));
                    if let Some(default) = &parameter.default_value {
                        text.push_str(" = ");
                        text.push_str(default);
                    }
                    text
                })
                .collect::<Vec<_>>()
                .join(", "),
        );
        text.push(')');
        if hover.kind == HoverSymbolKind::Function {
            text.push_str(": ");
            text.push_str(&value_type(&hover.value_type));
        }
        if signature.accepts_content {
            text.push_str(" { @content }");
        }
    } else if matches!(
        hover.kind,
        HoverSymbolKind::Variable | HoverSymbolKind::Parameter | HoverSymbolKind::Constant
    ) {
        text.push_str(": ");
        text.push_str(&value_type(&hover.value_type));
    }
    if let Some(initializer) = &hover.constant_value {
        text.push_str(" = ");
        text.push_str(initializer);
    }
    text
}

fn code(text: &str) -> String {
    // A longer fence keeps arbitrary initializer source literal, including HTML,
    // Markdown, and lines containing their own closing fences.
    let longest = text.split(|ch| ch != '`').map(str::len).max().unwrap_or(0);
    let fence = "`".repeat(3.max(longest + 1));
    format!("{fence}XCSS\n{text}\n{fence}")
}

pub fn render(hover: &Hover, format: HoverFormat, workspace_roots: &[PathBuf]) -> Value {
    let markdown = format == HoverFormat::Markdown;
    let declaration = declaration(hover);
    let mut text = if markdown {
        code(&declaration)
    } else {
        declaration
    };
    if let Some(variable) = &hover.variable {
        if let Some(initial) = &variable.initial_value {
            if markdown {
                text.push_str(&format!("\n\n**Initial value**\n\n{}", code(initial)));
            } else {
                text.push_str(&format!("\n\nInitial value:\n{initial}"));
            }
        }
        if markdown {
            text.push_str(&format!("\n\n**Inherits:** {}", variable.inherits));
        } else {
            text.push_str(&format!("\n\nInherits: {}", variable.inherits));
        }
    }
    let source = source_path(&hover.declaration.file.0, workspace_roots);
    if markdown {
        // A native documentation icon resolves to the same Icon instance as the
        // file tree. An HTML paragraph keeps path punctuation literal and uses
        // the popup's normal text font, rather than code-block styling.
        let escaped = source
            .replace('&', "&amp;")
            .replace('<', "&lt;")
            .replace('>', "&gt;")
            .replace('"', "&quot;");
        text.push_str(&format!(
            "\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;{escaped}</p>"
        ));
    } else {
        text.push_str(&format!("\n\n{source}"));
    }
    json!({"kind":if markdown {"markdown"} else {"plaintext"},"value":text})
}

fn source_path(file: &str, workspace_roots: &[PathBuf]) -> String {
    let source = match crate::workspace::path(file) {
        Some(path) => {
            let root = workspace_roots
                .iter()
                .map(|root| crate::workspace::canonical(root))
                .filter(|root| path.starts_with(root))
                .max_by_key(|root| root.components().count());
            let display = root
                .as_ref()
                .and_then(|root| path.strip_prefix(root).ok())
                .unwrap_or(&path)
                .to_string_lossy()
                .replace('\\', "/");
            // Windows canonicalization adds a verbatim prefix. Keep ordinary
            // drive and UNC paths in the UI instead of displaying //?/.
            if let Some(unc) = display.strip_prefix("//?/UNC/") {
                format!("//{unc}")
            } else {
                display.strip_prefix("//?/").unwrap_or(&display).to_owned()
            }
        }
        // Keep non-filesystem URIs (for example unsaved documents) intact.
        None => file.to_owned(),
    };
    source.replace(['\r', '\n'], " ")
}

#[cfg(test)]
mod tests {
    use super::*;
    use xcss_language_service::{
        EditorLocation, HoverParameter, HoverSignature, HoverVariable, Range,
    };
    use xcss_source::{FileId, Position};

    fn hover(kind: HoverSymbolKind, name: &str) -> Hover {
        let range = Range {
            start: Position {
                line: 0,
                character: 0,
            },
            end: Position {
                line: 0,
                character: name.len(),
            },
        };
        Hover {
            range: range.clone(),
            kind,
            name: name.into(),
            declaration: EditorLocation {
                file: FileId("hover.xcss".into()),
                range,
            },
            value_type: HoverType::Unknown,
            signature: None,
            variable: None,
            constant_value: None,
        }
    }

    #[test]
    fn symbol_kinds_and_unknown_types() {
        for (kind, name, expected) in [
            (HoverSymbolKind::Namespace, "theme", "theme"),
            (HoverSymbolKind::Keyframe, "fade", "fade"),
            (HoverSymbolKind::Class, "button", "button"),
            (HoverSymbolKind::Variable, "--tone", "--tone: unknown"),
            (HoverSymbolKind::Parameter, "$size", "$size: unknown"),
            (HoverSymbolKind::Constant, "$gap", "$gap: unknown"),
        ] {
            assert_eq!(
                render(&hover(kind, name), HoverFormat::PlainText, &[])["value"],
                format!("{expected}\n\nhover.xcss")
            );
        }
    }

    #[test]
    fn callable_signatures_preserve_parameter_order_defaults_and_unions() {
        let mut hover = hover(HoverSymbolKind::Function, "size");
        hover.value_type = HoverType::Named("length".into());
        hover.signature = Some(HoverSignature {
            accepts_content: false,
            parameters: vec![
                HoverParameter {
                    name: "$first".into(),
                    value_type: HoverType::Unknown,
                    default_value: None,
                },
                HoverParameter {
                    name: "$second".into(),
                    value_type: HoverType::Union(vec![
                        HoverType::Named("color".into()),
                        HoverType::Union(vec![
                            HoverType::Named("length".into()),
                            HoverType::Unknown,
                        ]),
                    ]),
                    default_value: Some("2px + 3px".into()),
                },
            ],
        });
        assert_eq!(
            declaration(&hover),
            "@function size($first: unknown, $second: color | length | unknown = 2px + 3px): length"
        );
        for (kind, expected) in [
            (HoverSymbolKind::Function, "@function size(): length"),
            (HoverSymbolKind::Injection, "@injection size() { @content }"),
            (HoverSymbolKind::Util, "@util size() { @content }"),
        ] {
            hover.kind = kind;
            hover.signature = Some(HoverSignature {
                parameters: vec![],
                accepts_content: kind != HoverSymbolKind::Function,
            });
            assert_eq!(declaration(&hover), expected);
        }
    }

    #[test]
    fn variable_metadata_and_absent_values() {
        let mut hover = hover(HoverSymbolKind::Variable, "--tone");
        hover.value_type = HoverType::Named("color".into());
        hover.variable = Some(HoverVariable {
            inherits: false,
            initial_value: Some("red".into()),
        });
        assert_eq!(
            render(&hover, HoverFormat::Markdown, &[])["value"],
            "```XCSS\n--tone: color\n```\n\n**Initial value**\n\n```XCSS\nred\n```\n\n**Inherits:** false\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;hover.xcss</p>"
        );
        assert_eq!(
            render(&hover, HoverFormat::PlainText, &[])["value"],
            "--tone: color\n\nInitial value:\nred\n\nInherits: false\n\nhover.xcss"
        );
        hover.variable = Some(HoverVariable {
            inherits: true,
            initial_value: None,
        });
        assert_eq!(
            render(&hover, HoverFormat::Markdown, &[])["value"],
            "```XCSS\n--tone: color\n```\n\n**Inherits:** true\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;hover.xcss</p>"
        );
    }

    #[test]
    fn source_is_not_evaluated_or_interpreted_as_markdown() {
        let mut hover = hover(HoverSymbolKind::Constant, "$value");
        hover.constant_value = Some("2px + 3px\n```\n<img src=x> *hello* `value`".into());
        let value = render(&hover, HoverFormat::Markdown, &[]);
        assert_eq!(
            value["value"],
            "````XCSS\n$value: unknown = 2px + 3px\n```\n<img src=x> *hello* `value`\n````\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;hover.xcss</p>"
        );
    }

    #[test]
    fn source_footer_uses_the_declaration_and_keeps_filenames_literal() {
        let mut hover = hover(HoverSymbolKind::Class, "button");
        for (file, name) in [
            ("src/tokens.xcss", "src/tokens.xcss"),
            ("src/literal%20name.xcss", "src/literal%20name.xcss"),
            ("untitled:unsaved.xcss", "untitled:unsaved.xcss"),
        ] {
            hover.declaration.file = FileId(file.into());
            assert_eq!(
                render(&hover, HoverFormat::PlainText, &[])["value"],
                format!("button\n\n{name}")
            );
        }
        let root = std::env::temp_dir().join("crossbreeze-hover-paths");
        hover.declaration.file = FileId(crate::workspace::uri(&root.join("src/a`[1]&<dark>.xcss")));
        assert_eq!(
            render(&hover, HoverFormat::Markdown, &[root])["value"],
            "```XCSS\nbutton\n```\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;src/a`[1]&amp;&lt;dark&gt;.xcss</p>"
        );
    }

    #[test]
    fn source_paths_are_relative_only_inside_a_workspace_root() {
        // TEMP may use an 8.3 alias on Windows; compare with the resolved path.
        let temp = std::fs::canonicalize(std::env::temp_dir()).unwrap();
        let parent = url::Url::from_file_path(temp)
            .unwrap()
            .to_file_path()
            .unwrap()
            .join("crossbreeze-hover-paths");
        let root = parent.join("app");
        let nested = root.join("packages/ui");
        let source = nested.join("src/theme tokens.xcss");
        let uri = crate::workspace::uri(&source);
        assert_eq!(
            source_path(&uri, std::slice::from_ref(&root)),
            "packages/ui/src/theme tokens.xcss"
        );
        assert_eq!(
            source_path(&uri, &[root.clone(), nested]),
            "src/theme tokens.xcss"
        );
        assert_eq!(
            source_path(&uri, &[]),
            source.to_string_lossy().replace('\\', "/")
        );
        for source in [
            parent.join("shared/theme.xcss"),
            parent.join("app-other/theme.xcss"),
        ] {
            let uri = crate::workspace::uri(&source);
            assert_eq!(
                source_path(&uri, std::slice::from_ref(&root)),
                source.to_string_lossy().replace('\\', "/")
            );
        }
        let existing = std::env::temp_dir().join(format!(
            "crossbreeze-hover-absolute-{}.xcss",
            std::process::id()
        ));
        std::fs::write(&existing, "").unwrap();
        let displayed = source_path(&crate::workspace::uri(&existing), &[]);
        assert!(std::path::Path::new(&displayed).is_absolute());
        assert!(!displayed.starts_with("//?/"));
        assert_eq!(
            std::fs::canonicalize(&displayed).unwrap(),
            std::fs::canonicalize(&existing).unwrap()
        );
        std::fs::remove_file(existing).unwrap();
    }

    #[test]
    fn content_format_follows_client_preference_and_defaults_to_plain_text() {
        for (formats, expected) in [
            (json!(["markdown", "plaintext"]), HoverFormat::Markdown),
            (json!(["plaintext", "markdown"]), HoverFormat::PlainText),
            (json!(["unsupported", "markdown"]), HoverFormat::Markdown),
            (json!([]), HoverFormat::PlainText),
        ] {
            assert_eq!(
                HoverFormat::from_capabilities(
                    &json!({"textDocument":{"hover":{"contentFormat":formats}}})
                ),
                expected
            );
        }
        assert_eq!(
            HoverFormat::from_capabilities(&json!({})),
            HoverFormat::PlainText
        );
    }
}
