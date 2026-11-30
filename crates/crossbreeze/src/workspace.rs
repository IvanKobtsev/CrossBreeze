//! Filesystem-backed analysis with open-document overlays.
use crate::{LanguageService, ServiceSnapshot};
use std::{
    collections::{BTreeMap, BTreeSet},
    fs,
    path::{Path, PathBuf},
};
use url::Url;
use xcss_language_service::EditorLocation;
use xcss_source::{FileId, Position};

#[derive(Default)]
pub struct Workspace {
    pub roots: Vec<PathBuf>,
    pub excluded: Vec<PathBuf>,
    pub aliases: BTreeMap<String, Vec<String>>,
    pub overlays: BTreeMap<PathBuf, String>,
    files: BTreeMap<PathBuf, String>,
    revision: u64,
    cached_xcss: Option<(BTreeMap<PathBuf, String>, ServiceSnapshot)>,
    xcss_service: LanguageService,
    ts_projects: BTreeMap<PathBuf, ProjectCache>,
    inventory: Option<BTreeMap<PathBuf, String>>,
    pub project_configs: BTreeMap<PathBuf, PathBuf>,
}
#[derive(Default)]
struct ProjectCache {
    service: LanguageService,
    inputs: BTreeMap<PathBuf, String>,
    anchor: PathBuf,
}

pub fn path(uri: &str) -> Option<PathBuf> {
    Url::parse(uri)
        .ok()?
        .to_file_path()
        .ok()
        .map(|p| canonical(&p))
}
pub fn uri(path: &Path) -> String {
    Url::from_file_path(path)
        .expect("absolute file path")
        .to_string()
}
pub(crate) fn canonical(path: &Path) -> PathBuf {
    // Deleted/renamed paths must keep the same keys as when they existed.
    // On Windows canonicalize adds a verbatim prefix; a raw fallback would
    // leave the old file and its open-document overlay in the workspace.
    for ancestor in path.ancestors() {
        if let Ok(base) = fs::canonicalize(ancestor) {
            return if ancestor == path {
                base
            } else {
                base.join(path.strip_prefix(ancestor).unwrap())
            };
        }
    }
    path.to_path_buf()
}

impl Workspace {
    pub fn asset_watch_roots(&mut self) -> BTreeSet<PathBuf> {
        let snapshot = self.snapshot();
        let mut roots = BTreeSet::new();
        for source in self.files.keys() {
            for asset in crate::assets::urls(&snapshot.css_values(&FileId(uri(source)))) {
                if let Some(target) = self.resolve_asset(source, &asset.value)
                    && !self.roots.iter().any(|root| target.starts_with(root))
                {
                    let mut parent = target.parent();
                    while let Some(path) = parent {
                        if path.is_dir() {
                            roots.insert(path.to_path_buf());
                            break;
                        }
                        parent = path.parent();
                    }
                }
            }
        }
        roots
    }
    pub fn resolve_asset(&self, importer: &Path, value: &str) -> Option<PathBuf> {
        let value = crate::assets::local_path(value)?;
        if value.starts_with('/') {
            return self
                .public_directory(importer)
                .map(|directory| canonical(&directory.join(value.trim_start_matches('/'))));
        }
        let parent = importer.parent()?;
        if value.starts_with('.') || Path::new(&value).is_absolute() {
            return Some(canonical(&parent.join(value)));
        }
        let (base, aliases) = self.nearest_paths(importer);
        let root = self
            .roots
            .iter()
            .find(|r| importer.starts_with(r))
            .map_or(parent, |r| r.as_path());
        for (rules, base) in [(&self.aliases, root), (&aliases, base.as_path())] {
            let mut matched: Vec<_> = rules
                .iter()
                .filter_map(|(key, values)| {
                    if let Some((prefix, suffix)) = key.split_once('*') {
                        value
                            .strip_prefix(prefix)?
                            .strip_suffix(suffix)
                            .map(|capture| (false, prefix.len(), capture, values))
                    } else {
                        (key == &value).then_some((true, key.len(), "", values))
                    }
                })
                .collect();
            matched.sort_by_key(|r| std::cmp::Reverse((r.0, r.1)));
            if let Some((_, _, capture, values)) = matched.first() {
                let paths: Vec<_> = values
                    .iter()
                    .map(|v| canonical(&base.join(v.replace('*', capture))))
                    .collect();
                return paths
                    .iter()
                    .find(|p| p.is_file())
                    .cloned()
                    .or_else(|| paths.first().cloned());
            }
        }
        Some(canonical(&parent.join(value)))
    }
    fn public_directory(&self, importer: &Path) -> Option<PathBuf> {
        let boundary = self
            .roots
            .iter()
            .filter(|root| importer.starts_with(root))
            .max_by_key(|root| root.components().count())?;
        let read = |path: &Path| {
            self.overlays
                .get(&canonical(path))
                .cloned()
                .or_else(|| fs::read_to_string(path).ok())
        };
        let mut package = None;
        for directory in importer
            .parent()?
            .ancestors()
            .take_while(|dir| dir.starts_with(boundary))
        {
            if package.is_none() && read(&directory.join("package.json")).is_some() {
                package = Some(directory.to_path_buf());
            }
            let configs: Vec<_> = ["ts", "js", "mts", "mjs", "cts", "cjs"]
                .iter()
                .filter_map(|ext| read(&directory.join(format!("vite.config.{ext}"))))
                .collect();
            if configs.len() > 1 {
                return None;
            }
            if let Some(source) = configs.first() {
                let (root, public) = crate::vite::public_paths(source)?;
                return Some(directory.join(root).join(public));
            }
        }
        Some(package.unwrap_or_else(|| boundary.clone()).join("public"))
    }
    fn config_paths(
        &self,
        path: &Path,
        seen: &mut BTreeSet<PathBuf>,
    ) -> Option<(PathBuf, BTreeMap<String, Vec<String>>)> {
        let path = canonical(path);
        if !seen.insert(path.clone()) {
            return None;
        }
        let text = self
            .overlays
            .get(&path)
            .cloned()
            .or_else(|| fs::read_to_string(&path).ok())?;
        let data: serde_json::Value =
            jsonc_parser::parse_to_serde_value(&text, &Default::default())
                .ok()
                .flatten()?;
        let directory = path.parent()?;
        let mut inherited = (directory.to_path_buf(), BTreeMap::new());
        let parents: Vec<_> = data["extends"]
            .as_array()
            .map(|a| a.iter().filter_map(serde_json::Value::as_str).collect())
            .unwrap_or_else(|| data["extends"].as_str().into_iter().collect());
        for parent in parents {
            let candidates: Vec<_> = if parent.starts_with('.') || Path::new(parent).is_absolute() {
                vec![directory.join(parent)]
            } else {
                directory
                    .ancestors()
                    .map(|dir| dir.join("node_modules").join(parent))
                    .collect()
            };
            for candidate in candidates {
                let paths = [
                    candidate.clone(),
                    candidate.with_extension("json"),
                    candidate.join("tsconfig.json"),
                ];
                if let Some(found) = paths
                    .iter()
                    .find_map(|p| self.config_paths(p, &mut seen.clone()))
                {
                    inherited = found;
                    break;
                }
            }
        }
        let options = &data["compilerOptions"];
        let base = options["baseUrl"]
            .as_str()
            .map(|base| canonical(&directory.join(base)))
            .unwrap_or_else(|| {
                if options.get("paths").is_some() {
                    directory.into()
                } else {
                    inherited.0
                }
            });
        let aliases = options
            .get("paths")
            .and_then(|paths| serde_json::from_value(paths.clone()).ok())
            .unwrap_or(inherited.1);
        Some((base, aliases))
    }

    fn nearest_paths(&self, importer: &Path) -> (PathBuf, BTreeMap<String, Vec<String>>) {
        for directory in importer.parent().into_iter().flat_map(Path::ancestors) {
            for name in ["tsconfig.json", "jsconfig.json"] {
                if let Some(paths) = self.config_paths(&directory.join(name), &mut BTreeSet::new())
                {
                    return paths;
                }
            }
        }
        (importer.parent().unwrap().into(), BTreeMap::new())
    }
    /// Build a project-relative TypeScript view; the engine supplies its own libs.
    pub fn typescript_snapshot(&mut self, source: &Path) -> Option<(ServiceSnapshot, PathBuf)> {
        let config = self.project_configs.get(source).cloned().or_else(|| {
            source.parent()?.ancestors().find_map(|dir| {
                let path = dir.join("tsconfig.json");
                (path.is_file() || self.overlays.contains_key(&path)).then_some(path)
            })
        })?;
        fn owning_config(
            config: PathBuf,
            source: &Path,
            seen: &mut BTreeSet<PathBuf>,
        ) -> Option<PathBuf> {
            if !seen.insert(canonical(&config)) {
                return None;
            }
            let text = fs::read_to_string(&config).ok()?;
            let data: serde_json::Value =
                jsonc_parser::parse_to_serde_value(&text, &Default::default())
                    .ok()
                    .flatten()?;
            if let Some(references) = data["references"].as_array() {
                for reference in references {
                    let mut target = config.parent()?.join(reference["path"].as_str()?);
                    if target.is_dir() {
                        target = target.join("tsconfig.json");
                    }
                    if let Some(found) = owning_config(target, source, seen) {
                        return Some(found);
                    }
                }
            }
            if data["files"]
                .as_array()
                .is_some_and(|files| files.is_empty())
            {
                return None;
            }
            let directory = config.parent()?;
            let relative = source
                .strip_prefix(directory)
                .ok()?
                .to_string_lossy()
                .replace('\\', "/");
            let includes = data["include"].as_array();
            if includes.is_some_and(|items| {
                !items.iter().filter_map(|v| v.as_str()).any(|pattern| {
                    relative.starts_with(
                        pattern
                            .split('*')
                            .next()
                            .unwrap_or("")
                            .trim_end_matches('/'),
                    )
                })
            }) {
                return None;
            }
            Some(config)
        }
        let config = self
            .project_configs
            .get(source)
            .cloned()
            .or_else(|| owning_config(config.clone(), source, &mut BTreeSet::new()))
            .unwrap_or(config);
        let mut inputs = self.inventory.clone().unwrap_or_default();
        let mut visited = BTreeSet::new();
        fn inventory(
            dir: &Path,
            inputs: &mut BTreeMap<PathBuf, String>,
            visited: &mut BTreeSet<PathBuf>,
        ) {
            if !visited.insert(canonical(dir)) {
                return;
            }
            let Ok(entries) = fs::read_dir(dir) else {
                return;
            };
            for entry in entries.flatten() {
                let path = entry.path();
                if [".git", ".pnpm", "target", "coverage", ".idea"]
                    .contains(&entry.file_name().to_string_lossy().as_ref())
                {
                    continue;
                }
                if path.is_dir() {
                    inventory(&path, inputs, visited);
                } else if path.extension().is_some_and(|ext| {
                    [
                        "ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs", "json", "xcss",
                    ]
                    .iter()
                    .any(|e| ext == *e)
                }) && let Ok(text) = fs::read_to_string(&path)
                {
                    inputs.insert(path, text);
                }
            }
        }
        if self.inventory.is_none() {
            for root in &self.roots {
                inventory(root, &mut inputs, &mut visited);
            }
            for dir in config.parent()?.ancestors() {
                inventory(&dir.join("node_modules"), &mut inputs, &mut visited);
            }
            self.inventory = Some(inputs.clone());
        }
        inputs.extend(self.files.clone());
        inputs.extend(self.overlays.clone());
        inputs.insert(
            config.clone(),
            self.overlays
                .get(&config)
                .cloned()
                .or_else(|| fs::read_to_string(&config).ok())?,
        );
        let mut anchor = config.parent()?.to_path_buf();
        for path in inputs.keys() {
            while !path.starts_with(&anchor) {
                anchor = anchor.parent()?.to_path_buf();
            }
        }
        let id = |p: &Path| {
            p.strip_prefix(&anchor)
                .ok()
                .map(|p| FileId(p.to_string_lossy().replace('\\', "/")))
        };
        let config_id = id(&config)?.0;
        if std::env::var_os("CROSSBREEZE_TRACE").is_some() {
            eprintln!(
                "project={} files={} anchor={}",
                config_id,
                inputs.len(),
                anchor.display()
            );
        }
        let mut cache = self.ts_projects.remove(&config).unwrap_or_default();
        if cache.anchor != anchor {
            cache = ProjectCache::default();
        }
        if cache.inputs == inputs && cache.anchor == anchor {
            let snapshot = cache.service.snapshot();
            self.ts_projects.insert(config, cache);
            return Some((snapshot, anchor));
        }
        let service = &mut cache.service;
        if cache.anchor != anchor {
            service.set_typescript_project(Some(config_id));
        }
        self.revision += 1;
        self.revision += 1;
        for path in cache.inputs.keys().filter(|p| !inputs.contains_key(*p)) {
            let file = id(path)?;
            if path.extension().is_some_and(|e| e == "xcss") {
                service.remove_file(&file, self.revision).ok()?;
            } else {
                service.remove_typescript_file(&file, self.revision).ok()?;
            }
        }
        for (path, text) in &inputs {
            if cache.inputs.get(path) == Some(text) {
                continue;
            }
            let Some(file) = id(path) else {
                continue;
            };
            if path.extension().is_some_and(|ext| ext == "xcss") {
                let parsed = xcss_syntax::parse(std::sync::Arc::new(xcss_source::SourceFile::new(
                    file.clone(),
                    self.revision,
                    text.clone(),
                )));
                for import in parsed
                    .tree
                    .descendants()
                    .filter_map(|n| parsed.injection_import(n))
                {
                    service.set_resolution(
                        file.clone(),
                        import.specifier.into(),
                        self.resolve(path, import.specifier).as_deref().and_then(id),
                    );
                }
                service.set_file(file, self.revision, text.clone()).ok()?;
            } else {
                service
                    .set_typescript_file(file, self.revision, text.clone())
                    .ok()?;
            }
        }
        let snapshot = service.snapshot();
        cache.inputs = inputs;
        cache.anchor = anchor.clone();
        self.ts_projects.insert(config, cache);
        Some((snapshot, anchor))
    }
    pub fn changed(&mut self, path: &Path) {
        let path = canonical(path);
        if path.extension().is_some_and(|e| e == "xcss") {
            match fs::read_to_string(&path) {
                Ok(text) => {
                    self.files.insert(path.clone(), text);
                }
                Err(_) => {
                    self.files.remove(&path);
                }
            }
        }
        if let Some(inventory) = self.inventory.as_mut() {
            match fs::read_to_string(&path) {
                Ok(text) => {
                    inventory.insert(path, text);
                }
                Err(_) => {
                    inventory.remove(&path);
                }
            }
        }
        // Resolutions may change after a target is created/deleted or aliases change.
        self.xcss_service = LanguageService::new();
        self.cached_xcss = None;
    }
    pub fn refresh(&mut self) {
        self.inventory = None;
        self.xcss_service = LanguageService::new();
        self.cached_xcss = None;
        let mut files = BTreeMap::new();
        for root in &self.roots {
            self.scan(root, &mut files);
        }
        files.extend(
            self.overlays
                .iter()
                .filter(|(p, _)| p.extension().is_some_and(|e| e == "xcss"))
                .map(|(p, text)| (p.clone(), text.clone())),
        );
        self.files = files;
    }
    fn scan(&self, directory: &Path, files: &mut BTreeMap<PathBuf, String>) {
        if self.excluded.iter().any(|p| directory.starts_with(p)) {
            return;
        }
        let Ok(entries) = fs::read_dir(directory) else {
            return;
        };
        for entry in entries.flatten() {
            let Ok(kind) = entry.file_type() else {
                continue;
            };
            if kind.is_symlink() {
                continue;
            }
            let path = entry.path();
            if kind.is_dir() {
                if ![
                    ".git",
                    ".idea",
                    "node_modules",
                    "dist",
                    "target",
                    "build",
                    "coverage",
                ]
                .contains(&entry.file_name().to_string_lossy().as_ref())
                {
                    self.scan(&path, files);
                }
            } else if path.extension().is_some_and(|e| e == "xcss")
                && let Ok(text) = fs::read_to_string(&path)
            {
                files.insert(canonical(&path), text);
            }
        }
    }
    fn resolve(&self, importer: &Path, specifier: &str) -> Option<PathBuf> {
        let parent = importer.parent()?;
        let root = self
            .roots
            .iter()
            .find(|r| importer.starts_with(r))
            .map_or(parent, |r| r.as_path());
        let target = |candidate: PathBuf| {
            [
                candidate.clone(),
                PathBuf::from(format!("{}.xcss", candidate.display())),
                candidate.join("index.xcss"),
            ]
            .into_iter()
            .map(|p| canonical(&p))
            .find(|p| {
                p.extension().is_some_and(|e| e == "xcss")
                    && (self.overlays.contains_key(p) || p.is_file())
            })
        };
        if specifier.starts_with('.') || Path::new(specifier).is_absolute() {
            return target(parent.join(specifier));
        }
        let mut rules: Vec<_> = self
            .aliases
            .iter()
            .filter_map(|(key, values)| {
                if let Some((prefix, suffix)) = key.split_once('*') {
                    specifier
                        .strip_prefix(prefix)?
                        .strip_suffix(suffix)
                        .map(|capture| (false, prefix.len(), capture, values))
                } else {
                    (key == specifier).then_some((true, key.len(), "", values))
                }
            })
            .collect();
        rules.sort_by_key(|r| std::cmp::Reverse((r.0, r.1)));
        if let Some((_, _, capture, values)) = rules.first() {
            return values
                .iter()
                .find_map(|v| target(root.join(v.replace('*', capture))));
        }
        let (base, aliases) = self.nearest_paths(importer);
        let mut rules: Vec<_> = aliases
            .iter()
            .filter_map(|(key, values)| {
                if let Some((prefix, suffix)) = key.split_once('*') {
                    specifier
                        .strip_prefix(prefix)?
                        .strip_suffix(suffix)
                        .map(|capture| (false, prefix.len(), capture, values))
                } else {
                    (key == specifier).then_some((true, key.len(), "", values))
                }
            })
            .collect();
        rules.sort_by_key(|r| std::cmp::Reverse((r.0, r.1)));
        if let Some((_, _, capture, values)) = rules.first() {
            return values
                .iter()
                .find_map(|value| target(base.join(value.replace('*', capture))));
        }
        target(base.join(specifier))
    }
    /// XCSS modules of the workspace snapshot, keyed by their engine file ids.
    pub fn xcss_sources(&self) -> Vec<(FileId, String)> {
        let mut current = self.files.clone();
        current.extend(
            self.overlays
                .iter()
                .filter(|(p, _)| p.extension().is_some_and(|e| e == "xcss"))
                .map(|(p, t)| (p.clone(), t.clone())),
        );
        current
            .into_iter()
            .map(|(path, text)| (FileId(uri(&path)), text))
            .collect()
    }
    /// TypeScript usages of a module CSS variable through its `cssVars` key,
    /// such as `cssVars.gap` or `vars["gap"]`. Locations use URI file ids.
    pub fn typescript_variable_usages(
        &mut self,
        xcss: &Path,
        declaration: Position,
        key: &str,
    ) -> Vec<EditorLocation> {
        if key.is_empty() {
            return vec![];
        }
        let Some((snapshot, anchor)) = self.typescript_snapshot(xcss) else {
            return vec![];
        };
        let relative = |p: &Path| {
            p.strip_prefix(&anchor)
                .ok()
                .map(|p| FileId(p.to_string_lossy().replace('\\', "/")))
        };
        let Some(target) = relative(xcss) else {
            return vec![];
        };
        let Some(cache) = self
            .ts_projects
            .values()
            .find(|c| c.anchor == anchor && c.inputs.contains_key(xcss))
        else {
            return vec![];
        };
        let identifier = |c: char| c.is_alphanumeric() || c == '_' || c == '$';
        let mut usages = vec![];
        for (path, text) in &cache.inputs {
            if !path
                .extension()
                .is_some_and(|e| ["ts", "tsx", "mts", "cts"].iter().any(|x| e == *x))
                || path.components().any(|c| c.as_os_str() == "node_modules")
                || !text.contains(".xcss")
            {
                continue;
            }
            let Some(id) = relative(path) else {
                continue;
            };
            let source = xcss_source::SourceFile::new(id.clone(), 1, text.as_str());
            for (offset, _) in text.match_indices(key) {
                if text[..offset].chars().next_back().is_some_and(identifier)
                    || text[offset + key.len()..]
                        .chars()
                        .next()
                        .is_some_and(identifier)
                {
                    continue;
                }
                let Some(details) = source
                    .byte_to_utf16(offset)
                    .and_then(|position| snapshot.definition_details(&id, position))
                else {
                    continue;
                };
                if details
                    .targets
                    .iter()
                    .any(|t| t.file == target && t.range.start == declaration)
                {
                    usages.push(EditorLocation {
                        file: FileId(uri(path)),
                        range: details.origin,
                    });
                }
            }
        }
        usages.dedup();
        usages
    }
    pub fn snapshot(&mut self) -> ServiceSnapshot {
        let mut current = self.files.clone();
        current.extend(
            self.overlays
                .iter()
                .filter(|(p, _)| p.extension().is_some_and(|e| e == "xcss"))
                .map(|(p, t)| (p.clone(), t.clone())),
        );
        if let Some((previous, snapshot)) = &self.cached_xcss
            && previous == &current
        {
            return snapshot.clone();
        }
        self.revision += 1;
        let mut service = std::mem::take(&mut self.xcss_service);
        if let Some((previous, _)) = &self.cached_xcss {
            for old in previous.keys().filter(|p| !current.contains_key(*p)) {
                let _ = service.remove_file(&FileId(uri(old)), self.revision);
            }
        }
        let mut pending: Vec<_> = current.keys().cloned().collect();
        let mut visited = BTreeSet::new();
        while let Some(path) = pending.pop() {
            if !visited.insert(path.clone()) {
                continue;
            }
            let text = self
                .overlays
                .get(&path)
                .or_else(|| self.files.get(&path))
                .cloned()
                .or_else(|| fs::read_to_string(&path).ok());
            let Some(text) = text else {
                continue;
            };
            let id = FileId(uri(&path));
            if self
                .cached_xcss
                .as_ref()
                .is_some_and(|(old, _)| old.get(&path) == Some(&text))
            {
                continue;
            }
            let parsed = xcss_syntax::parse(std::sync::Arc::new(xcss_source::SourceFile::new(
                id.clone(),
                self.revision,
                text.clone(),
            )));
            for specifier in parsed.tree.descendants().filter_map(|node| {
                parsed
                    .injection_import(node)
                    .map(|import| import.specifier.to_owned())
            }) {
                let resolved = self.resolve(&path, &specifier);
                service.set_resolution(
                    id.clone(),
                    specifier,
                    resolved.as_ref().map(|p| FileId(uri(p))),
                );
                if let Some(target) = resolved {
                    pending.push(target);
                }
            }
            let _ = service.set_file(id, self.revision, text);
        }
        let snapshot = service.snapshot();
        self.xcss_service = service;
        self.cached_xcss = Some((current, snapshot.clone()));
        snapshot
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn renaming_global_files_removes_old_paths_and_refreshes_warnings() {
        let root =
            std::env::temp_dir().join(format!("crossbreeze-global-rename-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        let text = ":root { --theme: red; }";
        let local = root.join("theme.xcss");
        let global = root.join("theme.global.xcss");
        fs::write(&local, text).unwrap();
        let mut workspace = Workspace {
            roots: vec![canonical(&root)],
            ..Default::default()
        };
        workspace.refresh();
        for (old, new, is_global) in [(&local, &global, true), (&global, &local, false)] {
            let old_uri = uri(&canonical(old));
            let old_path = path(&old_uri).unwrap();
            workspace.overlays.insert(old_path.clone(), text.into());
            assert_eq!(
                workspace
                    .snapshot()
                    .plain_diagnostics(&FileId(old_uri.clone()))
                    .iter()
                    .any(|w| w.diagnostic.code == "XC-507"),
                is_global
            );
            fs::rename(old, new).unwrap();
            // A watcher deletion and didClose arrive after the old path stops existing.
            let deleted = path(&old_uri).unwrap();
            assert_eq!(deleted, old_path);
            workspace.changed(&deleted);
            workspace.overlays.remove(&deleted);
            let new_path = path(&uri(new)).unwrap();
            workspace.changed(&new_path);
            workspace.overlays.insert(new_path.clone(), text.into());
            let snapshot = workspace.snapshot();
            assert!(!workspace.files.contains_key(&old_path));
            assert!(!workspace.overlays.contains_key(&old_path));
            assert_eq!(workspace.files.len(), 1);
            assert_eq!(
                snapshot
                    .plain_diagnostics(&FileId(uri(&new_path)))
                    .iter()
                    .any(|w| w.diagnostic.code == "XC-507"),
                !is_global
            );
        }
        fs::remove_file(local).unwrap();
        fs::remove_dir(root).unwrap();
    }

    #[test]
    fn referenced_project_loads_dist_declarations_and_tracks_overlays() {
        let root = std::env::temp_dir().join(format!("crossbreeze-dist-{}", std::process::id()));
        fs::create_dir_all(root.join("src")).unwrap();
        fs::create_dir_all(root.join("node_modules/units/dist")).unwrap();
        fs::write(
            root.join("tsconfig.json"),
            r#"{"files":[],"references":[{"path":"./tsconfig.app.json"}]}"#,
        )
        .unwrap();
        fs::write(root.join("tsconfig.app.json"), r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"include":["src"]}"#).unwrap();
        fs::write(
            root.join("node_modules/units/package.json"),
            r#"{"name":"units","types":"dist/index.d.ts"}"#,
        )
        .unwrap();
        fs::write(root.join("node_modules/units/dist/index.d.ts"), "export declare function deg(n:number): '23deg'; export declare function px(n:number): '23px';").unwrap();
        fs::write(
            root.join("src/theme.xcss"),
            "@vars { --width = 12px; } .button {}",
        )
        .unwrap();
        let source = "import {cssVars,styles} from './theme.xcss'; import {deg,px} from 'units'; const el = <div xClass={styles.button} xVars={{[cssVars.width]:deg(23)}}/>;";
        fs::write(root.join("src/app.tsx"), source).unwrap();
        let root = canonical(&root);
        let file = root.join("src/app.tsx");
        let mut workspace = Workspace {
            roots: vec![root.clone()],
            ..Default::default()
        };
        workspace.refresh();
        let (snapshot, anchor) = workspace.typescript_snapshot(&file).unwrap();
        let id = FileId(
            file.strip_prefix(&anchor)
                .unwrap()
                .to_string_lossy()
                .replace('\\', "/"),
        );
        assert!(snapshot.typescript_project_warning().is_none());
        assert!(snapshot.diagnostics(&id).iter().any(|d| d.code == "XC-008"));
        let revision = snapshot.revision();
        assert_eq!(
            workspace.typescript_snapshot(&file).unwrap().0.revision(),
            revision
        );
        workspace
            .overlays
            .insert(file.clone(), source.replace("deg(23)", "px(23)"));
        assert!(
            !workspace
                .typescript_snapshot(&file)
                .unwrap()
                .0
                .diagnostics(&id)
                .iter()
                .any(|d| d.code == "XC-008")
        );
        workspace.overlays.remove(&file);
        assert!(
            workspace
                .typescript_snapshot(&file)
                .unwrap()
                .0
                .diagnostics(&id)
                .iter()
                .any(|d| d.code == "XC-008")
        );
        // Deleted sources must be removed from the persistent project.
        fs::remove_file(&file).unwrap();
        workspace.changed(&file);
        assert!(
            !workspace
                .typescript_snapshot(&root.join("src/other.tsx"))
                .unwrap()
                .0
                .diagnostics(&id)
                .iter()
                .any(|d| d.code == "XC-008")
        );
        fs::remove_dir_all(root).unwrap();
    }
    #[test]
    fn public_assets_follow_configuration_overlays_creation_and_deletion() {
        let root = std::env::temp_dir().join(format!("crossbreeze-public-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        fs::write(root.join("package.json"), "{}").unwrap();
        let root = canonical(&root);
        let importer = root.join("app.xcss");
        let config = root.join("vite.config.ts");
        let mut workspace = Workspace {
            roots: vec![root.clone()],
            ..Default::default()
        };
        let default = workspace.resolve_asset(&importer, "/logo.png").unwrap();
        assert!(default.ends_with("public/logo.png"));
        workspace.overlays.insert(
            config.clone(),
            "export default defineConfig({root:'web', publicDir:'static'});".into(),
        );
        let target = workspace
            .resolve_asset(&importer, "/logo.png?raw#icon")
            .unwrap();
        assert!(target.ends_with("web/static/logo.png"));
        assert!(!target.is_file());
        fs::create_dir_all(root.join("web/static")).unwrap();
        fs::write(&target, []).unwrap();
        assert!(
            workspace
                .resolve_asset(&importer, "/logo.png")
                .unwrap()
                .is_file()
        );
        fs::remove_file(&target).unwrap();
        assert!(
            !workspace
                .resolve_asset(&importer, "/logo.png")
                .unwrap()
                .is_file()
        );
        workspace
            .overlays
            .insert(config, "export default { publicDir: false };".into());
        assert!(workspace.resolve_asset(&importer, "/logo.png").is_none());
        fs::remove_dir(root.join("web/static")).unwrap();
        fs::remove_dir(root.join("web")).unwrap();
        fs::remove_file(root.join("package.json")).unwrap();
        fs::remove_dir(root).unwrap();
    }
    #[test]
    fn inherited_jsonc_aliases_follow_overlays_and_authoritative_overrides() {
        let root = std::env::temp_dir().join(format!("crossbreeze-aliases-{}", std::process::id()));
        fs::create_dir_all(root.join("config")).unwrap();
        fs::create_dir_all(root.join("styles")).unwrap();
        fs::write(
            root.join("config/base.json"),
            r#"{"compilerOptions":{"baseUrl":"..","paths":{"@theme/*":["styles/*"]}}}"#,
        )
        .unwrap();
        fs::write(
            root.join("tsconfig.json"),
            "{ /* JSONC */ \"extends\": \"./config/base.json\", }",
        )
        .unwrap();
        fs::write(root.join("styles/lib.xcss"), "@injection paint {}").unwrap();
        let root = canonical(&root);
        let importer = root.join("app #é.xcss");
        let mut workspace = Workspace {
            roots: vec![root.clone()],
            ..Default::default()
        };
        assert_eq!(
            workspace.resolve(&importer, "@theme/lib"),
            Some(root.join("styles/lib.xcss"))
        );
        workspace.overlays.insert(
            root.join("config/base.json"),
            r#"{"compilerOptions":{"baseUrl":"..","paths":{"@theme/*":["missing/*"]}}}"#.into(),
        );
        assert!(workspace.resolve(&importer, "@theme/lib").is_none());
        workspace
            .aliases
            .insert("@theme/*".into(), vec!["styles/*".into()]);
        assert_eq!(
            workspace.resolve(&importer, "@theme/lib"),
            Some(root.join("styles/lib.xcss"))
        );
        workspace
            .aliases
            .insert("@theme/*".into(), vec!["absent/*".into()]);
        assert!(workspace.resolve(&importer, "@theme/lib").is_none());
        fs::remove_file(root.join("config/base.json")).unwrap();
        fs::remove_file(root.join("tsconfig.json")).unwrap();
        fs::remove_file(root.join("styles/lib.xcss")).unwrap();
        fs::remove_dir(root.join("styles")).unwrap();
        fs::remove_dir(root.join("config")).unwrap();
        fs::remove_dir(root).unwrap();
    }
    #[test]
    fn typescript_navigation_uses_project_relative_engine_inputs() {
        let root = std::env::temp_dir().join(format!("crossbreeze-ts-{}", std::process::id()));
        fs::create_dir_all(&root).unwrap();
        fs::write(root.join("tsconfig.json"), r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler"},"files":["app.ts"]}"#).unwrap();
        fs::write(root.join("a.xcss"), ".button {}").unwrap();
        let root = canonical(&root);
        let source = root.join("app.ts");
        let text = "import { styles } from './a.xcss'; const button = styles.button;";
        let mut workspace = Workspace {
            roots: vec![root.clone()],
            ..Default::default()
        };
        workspace.overlays.insert(source.clone(), text.into());
        workspace.refresh();
        let (snapshot, anchor) = workspace.typescript_snapshot(&source).unwrap();
        let file = FileId(
            source
                .strip_prefix(&anchor)
                .unwrap()
                .to_string_lossy()
                .replace('\\', "/"),
        );
        let definitions = snapshot.definition(
            &file,
            xcss_source::Position {
                line: 0,
                character: text.rfind("button").unwrap(),
            },
        );
        assert_eq!(definitions.len(), 1);
        assert_eq!(definitions[0].file.0, "a.xcss");
        fs::remove_file(root.join("a.xcss")).unwrap();
        fs::remove_file(root.join("tsconfig.json")).unwrap();
        fs::remove_dir(root).unwrap();
    }
    #[test]
    fn overlays_resolve_imports_and_excluded_directories_are_not_scanned() {
        let root =
            std::env::temp_dir().join(format!("crossbreeze-workspace-{}", std::process::id()));
        fs::create_dir_all(root.join("node_modules")).unwrap();
        fs::write(root.join("node_modules/ignored.xcss"), "broken").unwrap();
        fs::write(
            root.join("lib.xcss"),
            "@injection paint($p: color = red) { color: $p; }",
        )
        .unwrap();
        let root = canonical(&root);
        let app = root.join("app.xcss");
        let text = "@import lib from \"./lib\"; .button { @:lib.paint; }";
        let mut workspace = Workspace {
            roots: vec![root.clone()],
            ..Default::default()
        };
        workspace.overlays.insert(app.clone(), text.into());
        workspace.refresh();
        assert_eq!(workspace.files.len(), 2);
        let snapshot = workspace.snapshot();
        let definitions = snapshot.definition(
            &FileId(uri(&app)),
            xcss_source::Position {
                line: 0,
                character: text.find("paint").unwrap(),
            },
        );
        assert_eq!(definitions.len(), 1);
        assert_eq!(definitions[0].file.0, uri(&root.join("lib.xcss")));
        workspace.overlays.remove(&app);
        workspace.refresh();
        assert_eq!(workspace.files.len(), 1);
        fs::remove_file(root.join("node_modules/ignored.xcss")).unwrap();
        fs::remove_dir(root.join("node_modules")).unwrap();
        fs::remove_file(root.join("lib.xcss")).unwrap();
        fs::remove_dir(root).unwrap();
    }
}
