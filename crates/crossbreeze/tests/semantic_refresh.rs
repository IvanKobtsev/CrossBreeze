use crossbreeze::{
    transport::{read_message, write_message},
    workspace::uri,
};
use serde_json::{Value, json};
use std::{
    io::BufReader,
    process::{Child, ChildStdin, Command, Stdio},
    sync::mpsc,
    time::{Duration, Instant},
};

/// A bounded stdio client that retains server requests received while awaiting responses.
struct Client {
    child: Child,
    input: ChildStdin,
    messages: mpsc::Receiver<Value>,
    requests: Vec<Value>,
    sequence: u64,
}

impl Client {
    fn new(params: Value) -> Self {
        let mut child = Command::new(env!("CARGO_BIN_EXE_crossbreeze"))
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::inherit())
            .spawn()
            .unwrap();
        let input = child.stdin.take().unwrap();
        let mut output = BufReader::new(child.stdout.take().unwrap());
        let (sender, messages) = mpsc::channel();
        std::thread::spawn(move || {
            while let Ok(Some(body)) = read_message(&mut output) {
                if sender.send(serde_json::from_slice(&body).unwrap()).is_err() {
                    break;
                }
            }
        });
        let mut client = Self {
            child,
            input,
            messages,
            requests: Vec::new(),
            sequence: 0,
        };
        client.request("initialize", params);
        client.notify("initialized", json!({}));
        client
    }

    fn send(&mut self, message: Value) {
        write_message(&mut self.input, &serde_json::to_vec(&message).unwrap()).unwrap();
    }

    fn notify(&mut self, method: &str, params: Value) {
        self.send(json!({"jsonrpc":"2.0","method":method,"params":params}));
    }

    fn request(&mut self, method: &str, params: Value) -> Value {
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            self.sequence += 1;
            let id = self.sequence;
            self.send(json!({"jsonrpc":"2.0","id":id,"method":method,"params":params}));
            loop {
                let message = self
                    .messages
                    .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                    .expect("Timed out waiting for server response");
                if message["id"] == id {
                    // A filesystem notification may invalidate an in-flight snapshot.
                    if message["error"]["code"] == -32801 {
                        break;
                    }
                    assert!(message.get("error").is_none(), "{message}");
                    return message["result"].clone();
                }
                if message.get("method").is_some() && message.get("id").is_some() {
                    self.requests.push(message);
                }
            }
        }
    }

    fn server_request(&mut self, method: &str) -> Value {
        let deadline = Instant::now() + Duration::from_secs(20);
        loop {
            if let Some(index) = self
                .requests
                .iter()
                .position(|request| request["method"] == method)
            {
                return self.requests.remove(index);
            }
            let message = self
                .messages
                .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                .expect("Timed out waiting for server request");
            if message.get("method").is_some() && message.get("id").is_some() {
                self.requests.push(message);
            }
        }
    }

    fn refresh(&mut self) -> Value {
        let request = self.server_request("workspace/semanticTokens/refresh");
        assert!(request["id"].is_string());
        assert!(request.get("params").is_none());
        self.send(json!({"jsonrpc":"2.0","id":request["id"],"result":null}));
        request
    }

    fn open(&mut self, uri: &str, language: &str, text: &str) {
        self.notify(
            "textDocument/didOpen",
            json!({"textDocument":{"uri":uri,"languageId":language,"version":1,"text":text}}),
        );
    }

    fn change(&mut self, uri: &str, version: u64, text: &str) {
        self.notify(
            "textDocument/didChange",
            json!({"textDocument":{"uri":uri,"version":version},"contentChanges":[{"text":text}]}),
        );
    }
}

impl Drop for Client {
    fn drop(&mut self) {
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

struct Project(std::path::PathBuf);
impl Project {
    fn new(name: &str) -> Self {
        let root =
            std::env::temp_dir().join(format!("crossbreeze-refresh-{name}-{}", std::process::id()));
        std::fs::create_dir_all(&root).unwrap();
        std::fs::write(root.join("tsconfig.json"), r#"{"compilerOptions":{"module":"esnext","moduleResolution":"bundler","jsx":"preserve"},"files":["app.tsx"]}"#).unwrap();
        std::fs::write(root.join("app.tsx"), TSX).unwrap();
        std::fs::write(root.join("theme.xcss"), ".other { color: red; }").unwrap();
        Self(root)
    }

    fn client(&self, configuration: bool) -> Client {
        Client::new(
            json!({"capabilities":{"workspace":{"configuration":configuration,"semanticTokens":{"refreshSupport":true}}},"workspaceFolders":[{"uri":uri(&self.0),"name":"refresh"}]}),
        )
    }
}
impl Drop for Project {
    fn drop(&mut self) {
        for name in ["app.tsx", "theme.xcss", "tsconfig.json"] {
            let _ = std::fs::remove_file(self.0.join(name));
        }
        let _ = std::fs::remove_dir(&self.0);
    }
}

const TSX: &str = "import styles from './theme.xcss';\nconst view = <div xClass={styles.hello} />;";

#[test]
fn semantic_source_snapshots_do_not_replace_document_overlays() {
    let project = Project::new("source-snapshots");
    let mut client = project.client(false);
    for (name, language, original, supplied) in [
        (
            "theme.xcss",
            "xcss",
            ".before { color: red; }".to_owned(),
            ".longerName { color: blue; }".to_owned(),
        ),
        (
            "app.tsx",
            "typescriptreact",
            TSX.to_owned(),
            format!("// 😀 new line\n{TSX}"),
        ),
    ] {
        let source = uri(&project.0.join(name));
        client.open(&source, language, &original);
        let original_tokens = client.request(
            "textDocument/semanticTokens/full",
            json!({"textDocument":{"uri":source}}),
        );
        let supplied_tokens = client.request(
            "textDocument/semanticTokens/full",
            json!({"textDocument":{"uri":source},"sourceText":supplied}),
        );
        assert_ne!(
            original_tokens, supplied_tokens,
            "sourceText must affect {language} tokens"
        );
        assert_eq!(
            original_tokens,
            client.request(
                "textDocument/semanticTokens/full",
                json!({"textDocument":{"uri":source}})
            ),
            "temporary snapshot must not replace the open overlay"
        );
        client.change(&source, 2, &supplied);
        assert_eq!(
            supplied_tokens,
            client.request(
                "textDocument/semanticTokens/full",
                json!({"textDocument":{"uri":source}})
            ),
            "snapshot and subsequent didChange must produce identical tokens"
        );
        assert_eq!(
            client.request(
                "textDocument/semanticTokens/full",
                json!({"textDocument":{"uri":source},"sourceText":""})
            )["data"],
            json!([])
        );
        assert_eq!(
            supplied_tokens,
            client.request(
                "textDocument/semanticTokens/full",
                json!({"textDocument":{"uri":source}})
            )
        );
    }
}

#[test]
fn semantic_source_snapshot_does_not_leave_an_overlay_for_a_closed_file() {
    let project = Project::new("closed-source-snapshot");
    let mut client = project.client(false);
    let source = uri(&project.0.join("theme.xcss"));
    let disk = client.request(
        "textDocument/semanticTokens/full",
        json!({"textDocument":{"uri":source}}),
    );
    let supplied = client.request(
        "textDocument/semanticTokens/full",
        json!({"textDocument":{"uri":source},"sourceText":".aMuchLongerClass { color: red; }"}),
    );
    assert_ne!(disk, supplied);
    assert_eq!(
        disk,
        client.request(
            "textDocument/semanticTokens/full",
            json!({"textDocument":{"uri":source}})
        )
    );
}

fn hello_highlighted(client: &mut Client, source: &str) -> bool {
    let tokens = client.request(
        "textDocument/semanticTokens/full",
        json!({"textDocument":{"uri":source}}),
    );
    let class_type = xcss_language_service::TOKEN_TYPES
        .iter()
        .position(|kind| *kind == "xcssClassMember")
        .unwrap();
    let offset = TSX.rfind("hello").unwrap();
    let position = xcss_source::SourceFile::new(xcss_source::FileId(source.into()), 1, TSX)
        .byte_to_utf16(offset)
        .unwrap();
    let (mut line, mut character) = (0, 0);
    tokens["data"]
        .as_array()
        .unwrap()
        .as_chunks::<5>()
        .0
        .iter()
        .any(|token| {
            let delta = token[0].as_u64().unwrap() as usize;
            line += delta;
            character =
                if delta == 0 { character } else { 0 } + token[1].as_u64().unwrap() as usize;
            line == position.line
                && character == position.character
                && token[2] == 5
                && token[3] == class_type
        })
}

#[test]
fn unsaved_xcss_edits_refresh_unchanged_tsx_and_close_restores_disk() {
    let project = Project::new("overlays");
    let mut client = project.client(false);
    let tsx = uri(&project.0.join("app.tsx"));
    let xcss = uri(&project.0.join("theme.xcss"));
    client.open(&tsx, "typescriptreact", TSX);
    client.open(&xcss, "xcss", ".other { color: red; }");
    client.refresh();
    assert!(!hello_highlighted(&mut client, &tsx));
    for (version, text, expected) in [
        (2, ".hello { color: red; }", true),
        (3, ".renamed { color: red; }", false),
        (4, ".hello { color: blue; }", true),
    ] {
        client.change(&xcss, version, text);
        client.refresh();
        assert_eq!(hello_highlighted(&mut client, &tsx), expected);
    }
    client.notify(
        "textDocument/didClose",
        json!({"textDocument":{"uri":xcss}}),
    );
    client.refresh();
    assert!(!hello_highlighted(&mut client, &tsx));
    // The TSX document has never changed or been saved.
}

#[test]
fn native_watcher_refreshes_tsx_after_xcss_changes_and_deletion() {
    let project = Project::new("watcher");
    let mut client = project.client(false);
    let tsx = uri(&project.0.join("app.tsx"));
    client.open(&tsx, "typescriptreact", TSX);
    assert!(!hello_highlighted(&mut client, &tsx));
    std::fs::write(project.0.join("theme.xcss"), ".hello { color: red; }").unwrap();
    client.refresh();
    assert!(hello_highlighted(&mut client, &tsx));
    std::fs::remove_file(project.0.join("theme.xcss")).unwrap();
    client.refresh();
    assert!(!hello_highlighted(&mut client, &tsx));
}

#[test]
fn configuration_responses_and_refresh_errors_do_not_block_later_refreshes() {
    let project = Project::new("configuration");
    let mut client = project.client(true);
    let tsx = uri(&project.0.join("app.tsx"));
    client.open(&tsx, "typescriptreact", TSX);
    let configuration = client.server_request("workspace/configuration");
    assert_eq!(
        configuration["params"]["items"][0]["section"],
        "crossbreeze.typescriptProject"
    );
    client.send(json!({"jsonrpc":"2.0","id":configuration["id"],"result":[uri(&project.0.join("tsconfig.json"))]}));
    let refresh = client.server_request("workspace/semanticTokens/refresh");
    // Queue another change before acknowledging the first refresh with an error.
    client.notify(
        "workspace/didChangeConfiguration",
        json!({"settings":{"crossbreeze":{}}}),
    );
    client.send(json!({"jsonrpc":"2.0","id":refresh["id"],"error":{"code":-32603,"message":"test refresh failure"}}));
    let next = client.refresh();
    assert_ne!(refresh["id"], next["id"]);
    assert!(!hello_highlighted(&mut client, &tsx));
}

#[test]
fn clients_without_refresh_support_receive_no_refresh_requests() {
    let project = Project::new("unsupported");
    for capabilities in [
        json!({}),
        json!({"workspace":{"semanticTokens":{"refreshSupport":false}}}),
    ] {
        let mut client = Client::new(
            json!({"capabilities":capabilities,"workspaceFolders":[{"uri":uri(&project.0),"name":"refresh"}]}),
        );
        let xcss = uri(&project.0.join("theme.xcss"));
        client.open(&xcss, "xcss", ".other { color: red; }");
        client.change(&xcss, 2, ".hello { color: red; }");
        client.notify(
            "workspace/didChangeConfiguration",
            json!({"settings":{"crossbreeze":{}}}),
        );
        let deadline = Instant::now() + Duration::from_millis(400);
        loop {
            match client
                .messages
                .recv_timeout(deadline.saturating_duration_since(Instant::now()))
            {
                Ok(message) => assert_ne!(message["method"], "workspace/semanticTokens/refresh"),
                Err(mpsc::RecvTimeoutError::Timeout) => break,
                Err(error) => panic!("Server exited: {error}"),
            }
        }
        assert!(client.requests.is_empty());
        client.request("crossbreeze/status", json!({}));
    }
}
