//! Debounced, capability-gated server-to-client semantic token refreshes.
use serde_json::{Value, json};
use std::time::{Duration, Instant};

const QUIET_PERIOD: Duration = Duration::from_millis(150);

#[derive(Default)]
pub struct SemanticRefresh {
    supported: bool,
    initialized: bool,
    deadline: Option<Instant>,
    pending: Option<String>,
    sequence: u64,
}

impl SemanticRefresh {
    pub fn configure(&mut self, capabilities: &Value) {
        self.supported = capabilities["workspace"]["semanticTokens"]["refreshSupport"] == true;
    }

    pub fn initialized(&mut self) {
        self.initialized = true;
    }

    pub fn stop(&mut self) {
        self.supported = false;
        self.deadline = None;
        self.pending = None;
    }

    pub fn changed(&mut self, now: Instant) {
        if self.supported {
            self.deadline = Some(now + QUIET_PERIOD);
        }
    }

    pub fn timeout(&self, now: Instant) -> Option<Duration> {
        if !self.supported || !self.initialized || self.pending.is_some() {
            return None;
        }
        self.deadline
            .map(|deadline| deadline.saturating_duration_since(now))
    }

    pub fn request(&mut self, now: Instant) -> Option<Value> {
        if self.timeout(now)? != Duration::ZERO {
            return None;
        }
        self.deadline = None;
        self.sequence += 1;
        let id = format!("crossbreeze.semanticRefresh.{}", self.sequence);
        self.pending = Some(id.clone());
        Some(json!({"jsonrpc":"2.0","id":id,"method":"workspace/semanticTokens/refresh"}))
    }

    /// Both success and error responses complete the request. Later changes can retry.
    pub fn acknowledge(&mut self, id: &Value) -> bool {
        if self
            .pending
            .as_deref()
            .is_some_and(|pending| id.as_str() == Some(pending))
        {
            self.pending = None;
            true
        } else {
            false
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn supported() -> SemanticRefresh {
        let mut refresh = SemanticRefresh::default();
        refresh.configure(&json!({"workspace":{"semanticTokens":{"refreshSupport":true}}}));
        refresh
    }

    #[test]
    fn waits_for_initialization_and_a_quiet_period() {
        let mut refresh = supported();
        let now = Instant::now();
        refresh.changed(now);
        assert!(refresh.request(now + QUIET_PERIOD).is_none());
        refresh.initialized();
        refresh.changed(now + QUIET_PERIOD);
        assert!(refresh.request(now + QUIET_PERIOD).is_none());
        let request = refresh.request(now + 2 * QUIET_PERIOD).unwrap();
        assert_eq!(request["method"], "workspace/semanticTokens/refresh");
        assert!(request.get("params").is_none());
    }

    #[test]
    fn coalesces_changes_during_an_outstanding_request() {
        let mut refresh = supported();
        refresh.initialized();
        let now = Instant::now();
        refresh.changed(now);
        let first = refresh.request(now + QUIET_PERIOD).unwrap();
        refresh.changed(now + QUIET_PERIOD);
        refresh.changed(now + 2 * QUIET_PERIOD);
        assert!(refresh.request(now + 3 * QUIET_PERIOD).is_none());
        assert!(!refresh.acknowledge(&json!("crossbreeze.project.1")));
        assert!(refresh.acknowledge(&first["id"]));
        let second = refresh.request(now + 3 * QUIET_PERIOD).unwrap();
        assert_ne!(first["id"], second["id"]);
        assert!(refresh.acknowledge(&second["id"]));
        assert!(refresh.timeout(now + 4 * QUIET_PERIOD).is_none());
    }

    #[test]
    fn unsupported_and_stopped_clients_never_receive_requests() {
        for capability in [
            json!({}),
            json!({"workspace":{"semanticTokens":{"refreshSupport":false}}}),
        ] {
            let mut refresh = SemanticRefresh::default();
            refresh.configure(&capability);
            refresh.initialized();
            let now = Instant::now();
            refresh.changed(now);
            assert!(refresh.request(now + QUIET_PERIOD).is_none());
        }
        let mut refresh = supported();
        refresh.initialized();
        let now = Instant::now();
        refresh.changed(now);
        refresh.stop();
        assert!(refresh.request(now + QUIET_PERIOD).is_none());
    }
}
