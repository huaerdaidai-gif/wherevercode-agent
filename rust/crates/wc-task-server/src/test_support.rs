//! Shared fixtures for the inline unit tests.

use crate::{StartTask, TaskService};

pub(crate) fn svc() -> TaskService {
    let mut s = TaskService::new();
    s.register_agent("dev1").unwrap();
    s.register_agent("rev1").unwrap();
    s.register_agent("pack1").unwrap();
    s.register_agent("dev2").unwrap();
    s
}

pub(crate) fn start(s: &mut TaskService, goal: &str, now: u64) -> String {
    s.start_task(StartTask::new("dev1", goal, "proj1").unwrap(), now)
        .unwrap()
}
