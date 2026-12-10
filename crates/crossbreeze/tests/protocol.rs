use crossbreeze::transport::{read_message, write_message};
use serde_json::{Value, json};
use std::{
    io::BufReader,
    process::{Command, Stdio},
};

/// A real stdio client that ignores asynchronous diagnostic notifications.
struct HoverClient {
    child: std::process::Child,
    input: std::process::ChildStdin,
    output: BufReader<std::process::ChildStdout>,
    next_id: u64,
}

impl HoverClient {
    fn new(params: Value) -> Self {
        let mut child = Command::new(env!("CARGO_BIN_EXE_crossbreeze"))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()
            .unwrap();
        let input = child.stdin.take().unwrap();
        let output = BufReader::new(child.stdout.take().unwrap());
        let mut client = Self {
            child,
            input,
            output,
            next_id: 0,
        };
        assert_eq!(
            client.request("initialize", params)["capabilities"]["hoverProvider"],
            true
        );
        client
    }

    fn send(&mut self, message: Value) {
        write_message(&mut self.input, &serde_json::to_vec(&message).unwrap()).unwrap();
    }

    fn notify(&mut self, method: &str, params: Value) {
        self.send(json!({"jsonrpc":"2.0","method":method,"params":params}));
    }

    fn request(&mut self, method: &str, params: Value) -> Value {
        self.next_id += 1;
        let id = self.next_id;
        self.send(json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}));
        loop {
            let message: Value =
                serde_json::from_slice(&read_message(&mut self.output).unwrap().unwrap()).unwrap();
            if message["id"] == id {
                assert!(message.get("error").is_none(), "{message}");
                return message["result"].clone();
            }
        }
    }

    fn open(&mut self, uri: &str, text: &str) {
        self.notify(
            "textDocument/didOpen",
            json!({"textDocument":{"uri":uri,"languageId":"xcss","version":1,"text":text}}),
        );
    }

    fn hover(&mut self, uri: &str, text: &str, needle: &str) -> Value {
        let offset = text.rfind(needle).unwrap();
        let position = xcss_source::SourceFile::new(xcss_source::FileId(uri.into()), 1, text)
            .byte_to_utf16(offset)
            .unwrap();
        self.request("textDocument/hover", json!({"textDocument":{"uri":uri},"position":{"line":position.line,"character":position.character}}))
    }
}

impl Drop for HoverClient {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

#[test]
fn class_creation_tracks_background_edits_and_releases_saved_overlays() {
    use std::fs;
    let root = std::env::temp_dir().join(format!("crossbreeze-background-{}", std::process::id()));
    fs::create_dir_all(&root).unwrap();
    fs::write(root.join("tsconfig.json"), r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler"},"files":["app.ts"]}"#).unwrap();
    let text = "import s from './theme.xcss'; s.missing;";
    fs::write(root.join("app.ts"), text).unwrap();
    fs::write(root.join("theme.xcss"), ".existing {}").unwrap();
    let uri = crossbreeze::workspace::uri(&root.join("app.ts"));
    let css_uri = crossbreeze::workspace::uri(&root.join("theme.xcss"));
    let mut client = HoverClient::new(
        json!({"capabilities":{},"workspaceFolders":[{"uri":crossbreeze::workspace::uri(&root),"name":"test"}]}),
    );
    client.open(&uri, text);
    let params = json!({"textDocument":{"uri":uri},"position":{"line":0,"character":text.find("missing").unwrap()+3}});
    assert_eq!(
        client.request("crossbreeze/createClassCandidate", params.clone())["name"],
        "missing"
    );
    let mut typed = params.clone();
    typed["sourceText"] = json!(text.replace("missing", "newMissing"));
    assert_eq!(
        client.request("crossbreeze/createClassCandidate", typed)["name"],
        "newMissing"
    );
    // The speculative source must not replace the ordinary document overlay.
    assert_eq!(
        client.request("crossbreeze/createClassCandidate", params.clone())["name"],
        "missing"
    );
    client.notify(
        "crossbreeze/backgroundDocument",
        json!({"uri":css_uri,"text":".existing {}\n.missing {}"}),
    );
    assert!(
        client
            .request("crossbreeze/createClassCandidate", params.clone())
            .is_null()
    );
    client.notify(
        "crossbreeze/backgroundDocument",
        json!({"uri":css_uri,"text":".existing {}"}),
    );
    assert_eq!(
        client.request("crossbreeze/createClassCandidate", params.clone())["name"],
        "missing"
    );
    fs::write(root.join("theme.xcss"), ".existing {}\n.missing {}\n").unwrap();
    client.notify(
        "crossbreeze/backgroundDocument",
        json!({"uri":css_uri,"text":null}),
    );
    assert!(
        client
            .request("crossbreeze/createClassCandidate", params)
            .is_null()
    );
    drop(client);
    fs::remove_dir_all(root).unwrap();
}

#[test]
fn diagnostics_publish_warnings_alongside_errors_and_clear_them_after_edits() {
    // Engine warnings remain enabled even when optional CSS validation is disabled.
    let mut client = HoverClient::new(json!({"capabilities":{},"workspaceFolders":[],
        "initializationOptions":{"checkCssProperties":false,"checkCssValues":false}}));
    let uri = "untitled:warnings.xcss";
    client.open(uri, "/* 😀 */ @msesdia screen;\n.empty {}\nbogus;");
    let receive = |client: &mut HoverClient, version| -> Value {
        loop {
            let message: Value =
                serde_json::from_slice(&read_message(&mut client.output).unwrap().unwrap())
                    .unwrap();
            if message["method"] == "textDocument/publishDiagnostics"
                && message["params"]["uri"] == uri
                && message["params"]["version"] == version
            {
                return message["params"]["diagnostics"].clone();
            }
        }
    };
    let published = receive(&mut client, 1);
    let diagnostics = published.as_array().unwrap();
    let unknown = diagnostics.iter().find(|d| d["code"] == "XC-505").unwrap();
    assert_eq!(unknown["severity"], 2);
    assert_eq!(unknown["source"], "XCSS");
    assert!(diagnostics.iter().all(|d| d.get("tags").is_none()));
    assert_eq!(unknown["message"], "XC-505 Unknown at-rule '@msesdia'.");
    assert_eq!(
        unknown["range"],
        json!({"start":{"line":0,"character":9},"end":{"line":0,"character":17}})
    );
    assert!(
        diagnostics
            .iter()
            .any(|d| d["code"] == "XC-503" && d["severity"] == 2)
    );
    assert!(
        diagnostics
            .iter()
            .any(|d| d["code"] == "XC-105" && d["severity"] == 1)
    );

    for (version, text) in [
        (
            2,
            "// @xcss-ignore xc-505\n@msesdia screen;\n// @xcss-ignore xc-503\n.empty {}",
        ),
        (3, "@media screen { .a { color: red; } }"),
    ] {
        client.notify(
            "textDocument/didChange",
            json!({"textDocument":{"uri":uri,"version":version},"contentChanges":[{"text":text}]}),
        );
        assert_eq!(receive(&mut client, version), json!([]));
    }
}

#[test]
fn unused_declarations_are_tagged_and_clear_after_use_or_suppression() {
    let mut client = HoverClient::new(json!({"capabilities":{},"workspaceFolders":[],
        "initializationOptions":{"checkCssProperties":false,"checkCssValues":false}}));
    let uri = "untitled:unused.xcss";
    let source = "/* 😀 */ @vars { --unused = 1px; }\n$unused = 2px;\n@function size($param: length): length => 3px;";
    client.open(uri, source);
    let receive = |client: &mut HoverClient, version| -> Value {
        loop {
            let message: Value =
                serde_json::from_slice(&read_message(&mut client.output).unwrap().unwrap())
                    .unwrap();
            if message["method"] == "textDocument/publishDiagnostics"
                && message["params"]["uri"] == uri
                && message["params"]["version"] == version
            {
                return message["params"]["diagnostics"].clone();
            }
        }
    };
    let published = receive(&mut client, 1);
    let diagnostics = published.as_array().unwrap();
    assert_eq!(diagnostics.len(), 3, "{published}");
    for (code, name, message, line, start, end) in [
        (
            "XC-511",
            "--unused",
            "Variable '--unused' is unused in this module.",
            0,
            17,
            25,
        ),
        (
            "XC-512",
            "$unused",
            "Constant '$unused' is unused in this module.",
            1,
            0,
            7,
        ),
        (
            "XC-513",
            "$param",
            "Parameter '$param' is unused in this callable.",
            2,
            15,
            21,
        ),
    ] {
        let diagnostic = diagnostics.iter().find(|d| d["code"] == code).unwrap();
        assert_eq!(diagnostic["tags"], json!([1]));
        assert_eq!(diagnostic["severity"], 2);
        assert_eq!(diagnostic["source"], "XCSS");
        assert_eq!(diagnostic["message"], format!("{code} {message}"));
        assert_eq!(
            diagnostic["range"],
            json!({
                "start":{"line":line,"character":start},
                "end":{"line":line,"character":end}
            }),
            "{name}"
        );
    }

    for (version, text) in [
        (
            2,
            "// @xcss-ignore XC-511\n@vars { --unused = 1px; }\n// @xcss-ignore XC-512\n$unused = 2px;\n// @xcss-ignore XC-513\n@function size($param: length): length => 3px;",
        ),
        (3, source),
        (
            4,
            "@vars { --unused = 1px; }\n$unused = 2px;\n@function size($param: length): length => $param;\n.a { width: --unused; height: $unused; }",
        ),
    ] {
        client.notify(
            "textDocument/didChange",
            json!({"textDocument":{"uri":uri,"version":version},"contentChanges":[{"text":text}]}),
        );
        let updated = receive(&mut client, version);
        if version == 3 {
            assert_eq!(updated, published);
        } else {
            assert_eq!(updated, json!([]));
        }
    }
}

#[test]
fn completion_returns_complete_lists_with_function_kinds_and_name_edits() {
    let uri = "untitled:completion.xcss";
    let text = "@function size(): length => 1px; .a { width: @:si; }";
    let mut client = HoverClient::new(json!({"capabilities":{},"workspaceFolders":[]}));
    client.open(uri, text);
    let offset = text.rfind("si;").unwrap() + 2;
    let result = client.request(
        "textDocument/completion",
        json!({"textDocument":{"uri":uri},"position":{"line":0,"character":offset}}),
    );
    assert_eq!(result["isIncomplete"], false);
    let item = result["items"]
        .as_array()
        .unwrap()
        .iter()
        .find(|item| item["label"] == "size")
        .unwrap();
    assert_eq!(item["kind"], 3);
    assert_eq!(item["textEdit"]["newText"], "size");
    assert_eq!(
        item["textEdit"]["range"],
        json!({"start":{"line":0,"character":offset-2},"end":{"line":0,"character":offset}})
    );
}

#[test]
fn completion_includes_unfiltered_statement_callables_and_value_functions() {
    let definitions = "@util equalGridColumns() { display: grid; } @injection paint() { color: red; } @function size(): length => 1px;";
    let mut client = HoverClient::new(json!({"capabilities":{},"workspaceFolders":[]}));
    for (suffix, expected) in [
        (".a { @:Grid", vec!["equalGridColumns", "paint"]),
        (".a { @:", vec!["equalGridColumns", "paint"]),
        (".a { width: @:Other", vec!["size"]),
    ] {
        let text = format!("{definitions} {suffix}");
        let uri = format!("untitled:completion-{}.xcss", text.len());
        client.open(&uri, &text);
        let result = client.request(
            "textDocument/completion",
            json!({"textDocument":{"uri":uri},"position":{"line":0,"character":text.len()}}),
        );
        assert_eq!(result["isIncomplete"], false);
        let items = result["items"].as_array().unwrap();
        assert_eq!(items.len(), expected.len(), "{result}");
        for name in expected {
            let item = items.iter().find(|item| item["label"] == name).unwrap();
            assert_eq!(item["kind"], 3);
            assert_eq!(item["textEdit"]["newText"], name);
        }
    }
}

#[test]
fn variable_and_lexical_completion_preserves_kinds_edits_and_scope() {
    let mut client = HoverClient::new(json!({"capabilities":{},"workspaceFolders":[]}));
    let definitions = "$base = 1px; @vars { --gap = 2px; } .a { --a\\+b: red; } ";
    for (index, (context, label, kind, original, replacement)) in [
        (
            ".b { width: --zz|suffix; }",
            "--gap",
            6,
            "--zzsuffix",
            "--gap",
        ),
        (".b { width: var(|, red); }", "--gap", 6, "", "--gap"),
        (
            ".b { /* 😀 */ color: var(ab|suffix, red); }",
            "--a+b",
            6,
            "absuffix",
            "--a\\2b b",
        ),
        (
            ".b { width: $zz|suffix; }",
            "$base",
            21,
            "$zzsuffix",
            "$base",
        ),
        (
            "@util paint($amount: length) { width: $zz|; }",
            "$amount",
            6,
            "$zz",
            "$amount",
        ),
        (
            "@function size($amount: length = $zz|): length => $amount;",
            "$base",
            21,
            "$zz",
            "$base",
        ),
    ]
    .into_iter()
    .enumerate()
    {
        let marked = format!("{definitions}{context}");
        let cursor = marked.find('|').unwrap();
        let text = marked.replacen('|', "", 1);
        let uri = format!("untitled:references-{index}.xcss");
        client.open(&uri, &text);
        let source =
            xcss_source::SourceFile::new(xcss_source::FileId(uri.clone()), 1, text.clone());
        let position = source.byte_to_utf16(cursor).unwrap();
        let result = client.request("textDocument/completion", json!({"textDocument":{"uri":uri},"position":{"line":position.line,"character":position.character}}));
        assert_eq!(result["isIncomplete"], false);
        let items = result["items"].as_array().unwrap();
        let item = items
            .iter()
            .find(|item| item["label"] == label)
            .unwrap_or_else(|| panic!("{context}: {result}"));
        assert_eq!(item["kind"], kind);
        assert_eq!(item["textEdit"]["newText"], replacement);
        let edit_position = |key: &str| xcss_source::Position {
            line: item["textEdit"]["range"][key]["line"].as_u64().unwrap() as usize,
            character: item["textEdit"]["range"][key]["character"]
                .as_u64()
                .unwrap() as usize,
        };
        let start = source.utf16_to_byte(edit_position("start")).unwrap();
        let end = source.utf16_to_byte(edit_position("end")).unwrap();
        assert_eq!(&text[start..end], original);
        assert_eq!(
            format!("{}{}{}", &text[..start], replacement, &text[end..]),
            if original.is_empty() {
                marked.replacen('|', replacement, 1)
            } else {
                text.replacen(original, replacement, 1)
            }
        );
        assert!(!items.iter().any(|item| item["label"] == "$zz"));
    }
}

#[test]
fn reference_completion_excludes_non_values_and_follows_unsaved_changes() {
    let mut client = HoverClient::new(json!({"capabilities":{},"workspaceFolders":[]}));
    let uri = "untitled:reference-context.xcss";
    for (index, context) in [
        "$| = 2px;",
        ".a { --|: red; }",
        ".--| {}",
        "/* $| */",
        ".a { content: '--|'; }",
        ".a { color: url(--|); }",
        "@raw { color: $|; }",
        "@util paint($|: length) {}",
        ".a { color: var(--gap, |); }",
        ".a { color: $|; } $later = red;",
        "@util paint($arg: length) {} .a { width: $|; }",
    ]
    .into_iter()
    .enumerate()
    {
        let marked = format!("@vars {{ --gap = 1px; }} {context}");
        let cursor = marked.find('|').unwrap();
        let text = marked.replacen('|', "", 1);
        if index == 0 {
            client.open(uri, &text);
        } else {
            client.notify("textDocument/didChange", json!({"textDocument":{"uri":uri,"version":index+1},"contentChanges":[{"text":text}]}));
        }
        let result = client.request(
            "textDocument/completion",
            json!({"textDocument":{"uri":uri},"position":{"line":0,"character":cursor}}),
        );
        assert_eq!(result["items"], json!([]), "{context}: {result}");
    }
    for (version, name) in [(20, "$before"), (21, "$after")] {
        let text = format!("{name} = 1px; .a {{ width: $ }}");
        client.notify(
            "textDocument/didChange",
            json!({"textDocument":{"uri":uri,"version":version},"contentChanges":[{"text":text}]}),
        );
        let result = client.request("textDocument/completion", json!({"textDocument":{"uri":uri},"position":{"line":0,"character":text.rfind('$').unwrap()+1}}));
        assert_eq!(result["items"].as_array().unwrap().len(), 1);
        assert_eq!(result["items"][0]["label"], name);
    }
}

#[test]
fn tsx_xvars_completion_returns_export_keys_for_resolved_imports() {
    let root =
        std::env::temp_dir().join(format!("crossbreeze-tsx-completion-{}", std::process::id()));
    std::fs::create_dir_all(&root).unwrap();
    std::fs::write(root.join("tsconfig.json"), r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"files":["app.tsx"]}"#).unwrap();
    std::fs::write(root.join("app.tsx"), "").unwrap();
    std::fs::write(
        root.join("theme.xcss"),
        "@vars { --gap = 1px; --grid-columns = 2; --equal-grid-columns = 3; }",
    )
    .unwrap();
    let uri = url::Url::from_file_path(root.join("app.tsx"))
        .unwrap()
        .to_string();
    let root_uri = url::Url::from_directory_path(&root).unwrap().to_string();
    let mut client = HoverClient::new(
        json!({"capabilities":{},"workspaceFolders":[{"uri":root_uri,"name":"test"}]}),
    );
    for (index, (import, context, original, expected)) in [
        (
            "styles",
            "const view = <div xVars={{ |: '2px' }} />;",
            "",
            true,
        ),
        (
            "styles",
            "/* 😀 */ const view = <div xVars={{ eg|c: '2px' }} />;",
            "egc",
            true,
        ),
        (
            "theme",
            "const view = <div xVars={{ zz|suffix: '2px' }} />;",
            "zzsuffix",
            true,
        ),
        (
            "styles",
            "function view() { return <Custom xVars={{ |: '2px' }} />; }",
            "",
            false,
        ),
        (
            "styles",
            "const ordinary = {}; const view = <div xVars={{ gap: ordinary.| }} />;",
            "",
            false,
        ),
    ]
    .into_iter()
    .enumerate()
    {
        let marked = format!("import {import} from './theme.xcss';\n{context}");
        let cursor = marked.find('|').unwrap();
        let text = marked.replacen('|', "", 1);
        if index == 0 {
            client.notify("textDocument/didOpen", json!({"textDocument":{"uri":uri,"languageId":"typescriptreact","version":1,"text":text}}));
        } else {
            client.notify("textDocument/didChange", json!({"textDocument":{"uri":uri,"version":index+1},"contentChanges":[{"text":text}]}));
        }
        let source =
            xcss_source::SourceFile::new(xcss_source::FileId(uri.clone()), 1, text.clone());
        let position = source.byte_to_utf16(cursor).unwrap();
        let result = client.request("textDocument/completion", json!({"textDocument":{"uri":uri},"position":{"line":position.line,"character":position.character}}));
        assert_eq!(result["isIncomplete"], false);
        let items = result["items"].as_array().unwrap();
        if !expected {
            assert!(items.is_empty(), "{context}: {result}");
            continue;
        }
        let names: Vec<_> = items
            .iter()
            .map(|item| item["label"].as_str().unwrap())
            .collect();
        assert_eq!(names, ["equalGridColumns", "gap", "gridColumns"]);
        let item = &items[0];
        assert_eq!(item["kind"], 6);
        assert_eq!(item["textEdit"]["newText"], "equalGridColumns");
        let edit_position = |key: &str| xcss_source::Position {
            line: item["textEdit"]["range"][key]["line"].as_u64().unwrap() as usize,
            character: item["textEdit"]["range"][key]["character"]
                .as_u64()
                .unwrap() as usize,
        };
        let start = source.utf16_to_byte(edit_position("start")).unwrap();
        let end = source.utf16_to_byte(edit_position("end")).unwrap();
        assert_eq!(&text[start..end], original);
        assert_eq!(
            format!("{}equalGridColumns{}", &text[..start], &text[end..]),
            if original.is_empty() {
                marked.replacen('|', "equalGridColumns", 1)
            } else {
                text.replacen(original, "equalGridColumns", 1)
            }
        );
    }
    drop(client);
    std::fs::remove_file(root.join("theme.xcss")).unwrap();
    std::fs::remove_file(root.join("app.tsx")).unwrap();
    std::fs::remove_file(root.join("tsconfig.json")).unwrap();
    std::fs::remove_dir(root).unwrap();
}

#[test]
fn hover_negotiates_markup_preserves_utf16_ranges_and_follows_unsaved_edits() {
    for (capabilities, kind) in [
        (
            json!({"textDocument":{"hover":{"contentFormat":["markdown","plaintext"]}}}),
            "markdown",
        ),
        (
            json!({"textDocument":{"hover":{"contentFormat":["plaintext","markdown"]}}}),
            "plaintext",
        ),
        (json!({}), "plaintext"),
    ] {
        let mut client = HoverClient::new(json!({"capabilities":capabilities}));
        let uri = "untitled:hover.xcss";
        let text = "/* 😀 */ @vars { --tone: color = red; } .a { color: --tone; }";
        client.open(uri, text);
        let hover = client.hover(uri, text, "--tone");
        assert_eq!(hover["contents"]["kind"], kind);
        let rendered = hover["contents"]["value"].as_str().unwrap();
        assert!(rendered.contains("--tone: color"), "{rendered}");
        assert!(rendered.contains("red"), "{rendered}");
        assert!(rendered.starts_with(if kind == "markdown" {
            "```XCSS"
        } else {
            "--tone: color"
        }));
        assert!(rendered.ends_with(if kind == "markdown" {
            "<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;untitled:hover.xcss</p>"
        } else {
            "untitled:hover.xcss"
        }));
        let start = text[..text.rfind("--tone").unwrap()].encode_utf16().count();
        assert_eq!(
            hover["range"],
            json!({"start":{"line":0,"character":start},"end":{"line":0,"character":start+6}})
        );

        let changed = text.replace("red", "blue");
        client.notify(
            "textDocument/didChange",
            json!({"textDocument":{"uri":uri,"version":2},"contentChanges":[{"text":changed}]}),
        );
        let hover = client.hover(uri, &changed, "--tone");
        assert!(
            hover["contents"]["value"]
                .as_str()
                .unwrap()
                .contains("blue")
        );
        assert!(client.hover(uri, &changed, "color:").is_null());
    }
}

#[test]
fn hover_resolves_imported_signatures_at_the_qualified_occurrence() {
    let root = std::env::temp_dir().join(format!("crossbreeze-hover-{}", std::process::id()));
    std::fs::create_dir_all(&root).unwrap();
    let styles = root.join("styles");
    std::fs::create_dir_all(&styles).unwrap();
    let recipes = styles.join("recipes.xcss");
    let main = root.join("main.xcss");
    std::fs::write(
        &recipes,
        "@injection paint($tone: color = red) { color: $tone; @content; }",
    )
    .unwrap();
    let text = "@import theme from \"./styles/recipes.xcss\";\n.a { @:theme.paint(blue) {} }";
    std::fs::write(&main, text).unwrap();
    let uri = crossbreeze::workspace::uri(&main);
    let mut client = HoverClient::new(
        json!({"capabilities":{"textDocument":{"hover":{"contentFormat":["markdown"]}}},"workspaceFolders":[{"uri":crossbreeze::workspace::uri(&root),"name":"hover"}]}),
    );
    client.open(&uri, text);
    let namespace = client.hover(&uri, text, "theme.paint");
    assert_eq!(
        namespace["contents"]["value"],
        "```XCSS\ntheme\n```\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;main.xcss</p>"
    );
    let hover = client.hover(&uri, text, "paint");
    assert_eq!(
        hover["contents"]["value"],
        "```XCSS\n@injection paint($tone: color = red) { @content }\n```\n\n---\n\n<p><icon src=\"dev.crossbreeze.jetbrains.XcssIcons.File\"/> &nbsp;styles/recipes.xcss</p>"
    );
    assert_eq!(
        hover["range"],
        json!({"start":{"line":1,"character":7},"end":{"line":1,"character":18}})
    );
    drop(client);
    std::fs::remove_file(main).unwrap();
    std::fs::remove_file(recipes).unwrap();
    std::fs::remove_dir(styles).unwrap();
    std::fs::remove_dir(root).unwrap();
}

#[test]
fn formatting_configuration_rejects_cancelled_and_stale_requests() {
    let mut child = Command::new(env!("CARGO_BIN_EXE_crossbreeze"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .spawn()
        .unwrap();
    let mut input = child.stdin.take().unwrap();
    let mut output = BufReader::new(child.stdout.take().unwrap());
    let send = |input: &mut std::process::ChildStdin, value: Value| {
        write_message(input, &serde_json::to_vec(&value).unwrap()).unwrap()
    };
    let receive = |output: &mut BufReader<std::process::ChildStdout>| -> Value {
        serde_json::from_slice(&read_message(output).unwrap().unwrap()).unwrap()
    };
    send(
        &mut input,
        json!({"jsonrpc":"2.0","id":1,"method":"initialize","params":{"capabilities":{"workspace":{"configuration":true}}}}),
    );
    assert_eq!(receive(&mut output)["id"], 1);
    send(
        &mut input,
        json!({"jsonrpc":"2.0","method":"textDocument/didOpen","params":{"textDocument":{"uri":"untitled:format.xcss","languageId":"xcss","version":1,"text":".a{color:red}"}}}),
    );
    assert_eq!(
        receive(&mut output)["method"],
        "textDocument/publishDiagnostics"
    );
    for (id, code) in [(2, -32800), (3, -32801)] {
        send(
            &mut input,
            json!({"jsonrpc":"2.0","id":id,"method":"textDocument/formatting","params":{"textDocument":{"uri":"untitled:format.xcss"},"options":{"tabSize":2,"insertSpaces":true}}}),
        );
        let config = receive(&mut output);
        assert_eq!(config["method"], "workspace/configuration");
        if id == 2 {
            send(
                &mut input,
                json!({"jsonrpc":"2.0","method":"$/cancelRequest","params":{"id":id}}),
            );
        } else {
            send(
                &mut input,
                json!({"jsonrpc":"2.0","method":"textDocument/didChange","params":{"textDocument":{"uri":"untitled:format.xcss","version":2},"contentChanges":[{"text":".b{color:blue}"}]}}),
            );
        }
        send(
            &mut input,
            json!({"jsonrpc":"2.0","id":config["id"],"result":[{"tabWidth":4,"useTabs":true,"printWidth":90,"endOfLine":"crlf"}]}),
        );
        loop {
            let response = receive(&mut output);
            if response["id"] == id {
                assert_eq!(response["error"]["code"], code, "{response}");
                break;
            }
        }
    }
    send(
        &mut input,
        json!({"jsonrpc":"2.0","id":4,"method":"shutdown"}),
    );
    assert_eq!(receive(&mut output)["id"], 4);
    send(&mut input, json!({"jsonrpc":"2.0","method":"exit"}));
    drop(input);
    assert!(child.wait().unwrap().success());
}

#[test]
fn stdio_initialize_and_shutdown() {
    let mut child = Command::new(env!("CARGO_BIN_EXE_crossbreeze"))
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .spawn()
        .unwrap();
    let mut input = child.stdin.take().unwrap();
    let mut output = BufReader::new(child.stdout.take().unwrap());
    for (id, method, params) in [
        (1, "initialize", json!({"capabilities":{}})),
        (2, "shutdown", Value::Null),
    ] {
        write_message(
            &mut input,
            &serde_json::to_vec(&json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}))
                .unwrap(),
        )
        .unwrap();
        let response: Value =
            serde_json::from_slice(&read_message(&mut output).unwrap().unwrap()).unwrap();
        assert_eq!(response["id"], id);
        assert!(response.get("error").is_none(), "{response}");
        if id == 1 {
            assert_eq!(
                response["result"]["capabilities"]["positionEncoding"],
                "utf-16"
            );
        }
    }
    write_message(&mut input, br#"{"jsonrpc":"2.0","method":"exit"}"#).unwrap();
    drop(input);
    assert!(child.wait().unwrap().success());
}

#[test]
fn click_navigation_opens_usages_from_declarations_and_declarations_from_usages() {
    let root = std::env::temp_dir().join(format!("crossbreeze-navigation-{}", std::process::id()));
    let _ = std::fs::remove_dir_all(&root);
    std::fs::create_dir_all(&root).unwrap();
    let root = std::fs::canonicalize(&root).unwrap();
    let files = [
        (
            "tsconfig.json",
            r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"files":["app.tsx"]}"#,
        ),
        (
            "theme.global.xcss",
            ":root { --brand: red; }\n.dark { --brand: blue; }",
        ),
        (
            "lib.xcss",
            "@util grid() { display: grid; }\n@injection paint() { color: red; }\n@function size(): length => 1px;\n$base = 2px;\n@vars { --gap = 1px; }\n.lib { width: $base; padding: --gap; }",
        ),
        (
            "app.xcss",
            "@import lib from './lib';\n.a { @:lib.grid; @:lib.paint; width: @:lib.size(); color: --brand; margin: var(--brand); }\n.b { width: 1px; }",
        ),
        ("shadow.xcss", ".s { --brand: green; color: --brand; }"),
        (
            "app.tsx",
            "import styles from './lib.xcss';\nconst view = <div xVars={{ gap: '2px' }} />;",
        ),
    ];
    for (name, text) in files {
        std::fs::write(root.join(name), text).unwrap();
    }
    let uri = |name: &str| {
        url::Url::from_file_path(root.join(name))
            .unwrap()
            .to_string()
    };
    let root_uri = url::Url::from_directory_path(&root).unwrap().to_string();
    let mut client = HoverClient::new(
        json!({"capabilities":{},"workspaceFolders":[{"uri":root_uri,"name":"test"}]}),
    );
    for (name, text) in files.iter().filter(|(n, _)| n.ends_with(".xcss")) {
        client.open(&uri(name), text);
    }
    let text = |name: &str| files.iter().find(|(n, _)| *n == name).unwrap().1;
    let at = |name: &str, needle: &str, skip: usize| {
        let text = text(name);
        let offset = text.find(needle).unwrap_or_else(|| panic!("{needle}")) + skip;
        let p = xcss_source::SourceFile::new(xcss_source::FileId(name.into()), 1, text)
            .byte_to_utf16(offset)
            .unwrap();
        (name.to_owned(), p.line, p.character)
    };
    let mut navigate = |name: &str, needle: &str, skip: usize| {
        let (_, line, character) = at(name, needle, skip);
        let result = client.request(
            "crossbreeze/navigation",
            json!({"textDocument":{"uri":uri(name)},"position":{"line":line,"character":character}}),
        );
        let mut locations: Vec<_> = result["locations"]
            .as_array()
            .unwrap()
            .iter()
            .map(|l| {
                let path = url::Url::parse(l["uri"].as_str().unwrap())
                    .unwrap()
                    .to_file_path()
                    .unwrap();
                (
                    path.file_name().unwrap().to_string_lossy().into_owned(),
                    l["range"]["start"]["line"].as_u64().unwrap() as usize,
                    l["range"]["start"]["character"].as_u64().unwrap() as usize,
                )
            })
            .collect();
        locations.sort();
        (result["kind"].as_str().unwrap().to_owned(), locations)
    };
    let usages = |list: Vec<(String, usize, usize)>| ("usages".to_owned(), list);
    let declarations = |list: Vec<(String, usize, usize)>| ("declarations".to_owned(), list);

    // Utils, injections, and functions.
    for (declaration, usage) in [
        ("grid", "lib.grid"),
        ("paint", "lib.paint"),
        ("size", "lib.size"),
    ] {
        let target = at("lib.xcss", declaration, 0);
        let reference = at("app.xcss", usage, 0);
        assert_eq!(
            navigate("lib.xcss", declaration, 1),
            usages(vec![reference]),
            "{declaration}"
        );
        assert_eq!(
            navigate("app.xcss", usage, 5),
            declarations(vec![target]),
            "{usage}"
        );
    }
    // XCSS constants.
    assert_eq!(
        navigate("lib.xcss", "$base =", 2),
        usages(vec![at("lib.xcss", "$base;", 0)])
    );
    assert_eq!(
        navigate("lib.xcss", "$base;", 2),
        declarations(vec![at("lib.xcss", "$base =", 0)])
    );
    // @vars variables include TypeScript cssVars usages.
    let (_, line, character) = at("app.tsx", "gap:", 0);
    let ts_usage = navigate("lib.xcss", "--gap =", 3).1;
    assert_eq!(ts_usage.len(), 2, "{ts_usage:?}");
    assert!(
        ts_usage.contains(&at("lib.xcss", "--gap;", 0)),
        "{ts_usage:?}"
    );
    assert!(
        ts_usage
            .iter()
            .any(|(f, l, c)| f == "app.tsx" && *l == line && *c >= character),
        "{ts_usage:?}"
    );
    assert_eq!(
        navigate("lib.xcss", "--gap;", 3),
        declarations(vec![at("lib.xcss", "--gap =", 0)])
    );
    // Global :root variables; locally declared names shadow them.
    let global = at("theme.global.xcss", "--brand", 0);
    assert_eq!(
        navigate("theme.global.xcss", "--brand", 3),
        usages(vec![
            at("app.xcss", "--brand;", 0),
            at("app.xcss", "--brand)", 0)
        ])
    );
    assert_eq!(
        navigate("app.xcss", "--brand;", 3),
        declarations(vec![global.clone()])
    );
    assert_eq!(
        navigate("app.xcss", "--brand)", 3),
        declarations(vec![global])
    );
    assert_eq!(
        navigate("shadow.xcss", "--brand;", 3),
        declarations(vec![at("shadow.xcss", "--brand:", 0)])
    );
    // Classes keep their declaration navigation.
    assert_eq!(navigate("app.xcss", ".b", 1).0, "declarations");
    let _ = std::fs::remove_dir_all(&root);
}
