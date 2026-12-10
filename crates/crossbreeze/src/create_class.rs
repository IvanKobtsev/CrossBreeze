//! Read-only class creation discovery. Only the IDE edits documents.
use crate::{
    ServiceSnapshot,
    documents::byte_offset,
    typescript::class_creation_site,
    workspace::{self, Workspace},
};
use serde_json::{Value, json};
use std::path::Path;
use xcss_source::{FileId, NamingConvention, Position, SourceFile};

pub fn candidate(
    workspace: &Workspace,
    snapshot: &ServiceSnapshot,
    file: &FileId,
    anchor: &Path,
    text: &str,
    position: Position,
) -> Option<Value> {
    let offset = byte_offset(text, position)?;
    let (start, end, receiver) = class_creation_site(text, offset)?;
    let source = SourceFile::new(file.clone(), 0, text);
    let start_position = source.byte_to_utf16(start)?;
    // XC-001 proves this is an unknown styles-map member, including lexical
    // shadowing and TypeScript module resolution. Never infer scope from spelling.
    if !snapshot
        .plain_diagnostics(file)
        .iter()
        .any(|d| d.diagnostic.code == "XC-001" && d.location.range.start == start_position)
    {
        return None;
    }
    let targets = snapshot.definition(file, source.byte_to_utf16(receiver)?);
    let [target] = targets.as_slice() else {
        return None;
    };
    let module = anchor.join(&target.file.0);
    if module.extension()? != "xcss" || !module.is_file() {
        return None;
    }
    let name = &text[start..end];
    let mut convention = NamingConvention::default();
    let root = workspace
        .roots
        .iter()
        .filter(|r| module.starts_with(r))
        .max_by_key(|r| r.components().count())?;
    let mut config_guard = Vec::new();
    for directory in module
        .parent()?
        .ancestors()
        .take_while(|d| d.starts_with(root))
    {
        let path = directory.join("xcss.config.json");
        let contents = workspace
            .overlays
            .get(&path)
            .cloned()
            .or_else(|| std::fs::read_to_string(&path).ok());
        config_guard.push(json!({"uri":workspace::uri(&path),"text":contents}));
        if let Some(contents) = contents {
            let config: Value = serde_json::from_str(&contents).ok()?;
            config.as_object()?;
            if let Some(names) = config.get("namingConventions") {
                for (key, value) in names.as_object()? {
                    if !["classes", "constants", "states", "variantGroups"].contains(&key.as_str())
                    {
                        return None;
                    }
                    let parsed = NamingConvention::parse(value.as_str()?).ok()?;
                    if key == "classes" {
                        convention = parsed;
                    }
                }
            }
            break;
        }
    }
    if !convention.accepts(name) {
        return None;
    }
    let target_text = workspace
        .overlays
        .get(&module)
        .cloned()
        .or_else(|| std::fs::read_to_string(&module).ok())?;
    let parsed = xcss_syntax::parse(std::sync::Arc::new(SourceFile::new(
        FileId(target.file.0.clone()),
        0,
        target_text.clone(),
    )));
    if !parsed.diagnostics.is_empty() {
        return None;
    }
    let end_position = source.byte_to_utf16(end)?;
    Some(
        json!({"name":name,"sourceText":text,"targetUri":workspace::uri(&module),"targetText":target_text,
        "configs":config_guard,"range":{"start":{"line":start_position.line,"character":start_position.character},"end":{"line":end_position.line,"character":end_position.character}}}),
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::{
        fs,
        sync::atomic::{AtomicUsize, Ordering},
    };
    static NEXT: AtomicUsize = AtomicUsize::new(0);

    fn discover(
        expression: &str,
        stylesheet: &str,
        config: Option<&str>,
        overlay: Option<&str>,
    ) -> Option<Value> {
        let directory = std::env::temp_dir().join(format!(
            "crossbreeze-create-{}-{}",
            std::process::id(),
            NEXT.fetch_add(1, Ordering::Relaxed)
        ));
        fs::create_dir_all(&directory).unwrap();
        fs::write(directory.join("tsconfig.json"), r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler"},"files":["app.ts"]}"#).unwrap();
        fs::write(directory.join("theme.xcss"), stylesheet).unwrap();
        if let Some(config) = config {
            fs::write(directory.join("xcss.config.json"), config).unwrap();
        }
        let text = format!("import s from './theme.xcss'; /* 😀 */ {expression}");
        fs::write(directory.join("app.ts"), &text).unwrap();
        let root = workspace::canonical(&directory);
        let path = root.join("app.ts");
        let mut workspace = Workspace::default();
        workspace.roots = vec![root.clone()];
        workspace.refresh();
        if let Some(config) = overlay {
            workspace
                .overlays
                .insert(root.join("xcss.config.json"), config.into());
        }
        let (snapshot, anchor) = workspace.typescript_snapshot(&path).unwrap();
        let file = FileId(
            path.strip_prefix(&anchor)
                .unwrap()
                .to_string_lossy()
                .replace('\\', "/"),
        );
        let source = SourceFile::new(file.clone(), 0, text.clone());
        let position = source
            .byte_to_utf16(text.rfind("missing").unwrap() + 3)
            .unwrap();
        let result = candidate(&workspace, &snapshot, &file, &anchor, &text, position);
        fs::remove_dir_all(&directory).unwrap();
        result
    }

    #[test]
    fn resolves_alias_and_preserves_full_member_and_target() {
        let result = discover("s.missingClass;", ".existing {}\n", None, None).unwrap();
        assert_eq!(result["name"], "missingClass");
        assert_eq!(result["targetText"], ".existing {}\n");
        assert!(
            result["targetUri"]
                .as_str()
                .unwrap()
                .ends_with("/theme.xcss")
        );
    }

    #[test]
    fn excludes_existing_shadowed_bracket_and_non_code_sites() {
        assert!(discover("s.missing;", ".missing {}", None, None).is_none());
        for expression in [
            "function f(s: any) { s.missing; }",
            "const other: any = {}; other.missing;",
            "import absent from './absent.xcss'; absent.missing;",
            "s['missing'];",
            "// s.missing",
            "const text = 's.missing';",
        ] {
            assert!(
                discover(expression, "", None, None).is_none(),
                "{expression}"
            );
        }
        assert!(discover("s.missing;", ".broken {", None, None).is_none());
    }

    #[test]
    fn uses_validated_convention_and_unsaved_configuration() {
        let kebab = r#"{"namingConventions":{"classes":"kebab-case"}}"#;
        assert!(discover("s.missingClass;", "", Some(kebab), None).is_none());
        assert!(discover("s.missing;", "", Some(kebab), None).is_some());
        assert!(discover("s.missingClass;", "", None, Some(kebab)).is_none());
        assert!(discover("s.missing;", "", Some("{"), None).is_none());
        assert!(
            discover(
                "s.missing;",
                "",
                Some(r#"{"namingConventions":{"classes":"invalid"}}"#),
                None
            )
            .is_none()
        );
    }
}
