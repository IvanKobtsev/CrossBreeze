//! Click navigation: a usage opens its declarations; a declaration opens its usages.
use std::{collections::BTreeSet, sync::Arc};
use xcss_language_service::{EditorLocation, HoverSymbolKind, Range, ServiceSnapshot};
use xcss_source::{FileId, Position, SourceFile, TextRange};
use xcss_syntax::{
    Node, NodeKind, ParseResult,
    ast::{Value, ValueKind, decode_identifier},
};

#[derive(Debug, PartialEq)]
pub enum Navigation {
    Declarations(Vec<EditorLocation>),
    /// Usages of the declaration under the caret. `variable` holds a module CSS
    /// variable's name so hosts can add TypeScript `cssVars` usages.
    Usages {
        locations: Vec<EditorLocation>,
        variable: Option<(String, EditorLocation)>,
    },
}

fn contains(range: &Range, position: Position) -> bool {
    (range.start.line, range.start.character) <= (position.line, position.character)
        && (position.line, position.character) <= (range.end.line, range.end.character)
}

/// Resolve XCSS click navigation. `sources` lists every XCSS module of the
/// snapshot; it is used for project-wide `:root` variables of `*.global.xcss`
/// files, which the engine does not track as symbols.
pub fn navigate(
    snapshot: &ServiceSnapshot,
    file: &FileId,
    position: Position,
    sources: &[(FileId, String)],
) -> Navigation {
    let definitions = snapshot.definition(file, position);
    if definitions.is_empty() {
        return global_variable(snapshot, file, position, sources)
            .unwrap_or(Navigation::Declarations(vec![]));
    }
    let at_declaration = definitions
        .iter()
        .any(|d| d.file == *file && contains(&d.range, position));
    let hover = snapshot.hover(file, position);
    // Classes and variants keep their declaration-to-declaration navigation.
    let class = hover
        .as_ref()
        .is_some_and(|h| h.kind == HoverSymbolKind::Class)
        || !snapshot.symbols_at(file, position).is_empty();
    if !at_declaration || class {
        return Navigation::Declarations(definitions);
    }
    let mut locations = snapshot.references(file, position, false);
    locations.retain(|l| !definitions.contains(l));
    let variable = hover
        .filter(|h| h.kind == HoverSymbolKind::Variable)
        .and_then(|h| {
            let declaration = definitions
                .iter()
                .find(|d| d.file == *file && contains(&d.range, position))?;
            Some((h.name, declaration.clone()))
        });
    Navigation::Usages {
        locations,
        variable,
    }
}

/// The `cssVars` key the engine exports for a CSS variable name.
pub fn export_key(name: &str) -> String {
    let mut parts = name
        .trim_start_matches("--")
        .split('-')
        .filter(|p| !p.is_empty());
    let mut key = parts.next().unwrap_or_default().to_owned();
    for part in parts {
        let mut chars = part.chars();
        key.extend(chars.next().into_iter().flat_map(char::to_uppercase));
        key.push_str(chars.as_str());
    }
    key
}

struct Occurrence {
    name: String,
    range: TextRange,
    declaration: bool,
    root: bool,
}

fn uses(value: &Value, out: &mut Vec<(String, TextRange)>) {
    match &value.kind {
        ValueKind::Annotation { value: inner, .. } => uses(inner, out),
        ValueKind::CustomProperty(name) => out.push((name.clone(), value.range)),
        ValueKind::Function { arguments, .. }
        | ValueKind::Call { arguments, .. }
        | ValueKind::Group(arguments)
        | ValueKind::Sequence(arguments) => {
            for argument in arguments {
                uses(argument, out);
            }
        }
        _ => {}
    }
}

/// Custom property declarations and value uses, mirroring the engine's rules
/// for project-wide `:root` variables.
fn occurrences(parse: &ParseResult, node: &Node, root: bool, out: &mut Vec<Occurrence>) {
    if matches!(node.kind, NodeKind::Raw | NodeKind::Error) {
        return;
    }
    let root = match node.kind {
        NodeKind::Rule => xcss_syntax::targets_root(parse, node),
        NodeKind::AtRule => {
            root && [
                "@media",
                "@supports",
                "@container",
                "@layer",
                "@starting-style",
            ]
            .iter()
            .any(|name| parse.slice(node.header).trim_start().starts_with(name))
        }
        _ => root,
    };
    if let Some(declaration) = parse.declaration(node) {
        let name = decode_identifier(declaration.property);
        if name.starts_with("--") {
            out.push(Occurrence {
                name,
                range: declaration.property_range,
                declaration: true,
                root,
            });
        }
    }
    let mut found = vec![];
    for value in parse.values(node) {
        uses(&value, &mut found);
    }
    out.extend(found.into_iter().map(|(name, range)| Occurrence {
        name,
        range,
        declaration: false,
        root: false,
    }));
    for child in &node.children {
        occurrences(parse, child, root, out);
    }
}

fn global_variable(
    snapshot: &ServiceSnapshot,
    file: &FileId,
    position: Position,
    sources: &[(FileId, String)],
) -> Option<Navigation> {
    let parsed: Vec<_> = sources
        .iter()
        .map(|(id, text)| {
            let source = Arc::new(SourceFile::new(id.clone(), 1, text.clone()));
            let parse = xcss_syntax::parse(source.clone());
            let mut found = vec![];
            occurrences(&parse, &parse.tree, false, &mut found);
            (id, source, found)
        })
        .collect();
    let (_, source, found) = parsed.iter().find(|(id, ..)| *id == file)?;
    let offset = source.utf16_to_byte(position)?;
    let current = found
        .iter()
        .filter(|o| o.range.start <= offset && offset <= o.range.end)
        .min_by_key(|o| o.range.end - o.range.start)?;
    let location = |id: &FileId, source: &SourceFile, range: TextRange| {
        Some(EditorLocation {
            file: id.clone(),
            range: Range {
                start: source.byte_to_utf16(range.start)?,
                end: source.byte_to_utf16(range.end)?,
            },
        })
    };
    let declarations: Vec<_> = parsed
        .iter()
        .filter(|(id, ..)| id.is_global())
        .flat_map(|(id, source, found)| {
            found
                .iter()
                .filter(|o| o.declaration && o.root && o.name == current.name)
                .filter_map(|o| location(id, source, o.range))
        })
        .collect();
    if declarations.is_empty() {
        return None;
    }
    if !(current.declaration && file.is_global()) {
        return Some(Navigation::Declarations(declarations));
    }
    // Modules that declare the name themselves shadow the global variable.
    let mut seen = BTreeSet::new();
    let locations = parsed
        .iter()
        .flat_map(|(id, source, found)| {
            found
                .iter()
                .filter(|o| !o.declaration && o.name == current.name)
                .filter_map(|o| location(id, source, o.range))
        })
        .filter(|l| snapshot.definition(&l.file, l.range.start).is_empty())
        .filter(|l| seen.insert((l.file.clone(), l.range.start.line, l.range.start.character)))
        .collect();
    Some(Navigation::Usages {
        locations,
        variable: None,
    })
}
