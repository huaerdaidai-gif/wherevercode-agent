//! member unit tests (split from the former single tests.rs).

use super::super::*;
use super::mention;

#[test]
fn member_join_leave_and_mention_validation_happy_path() {
    let mut members = MemberSet::new(vec!["muse".to_owned(), "muse2".to_owned()]).unwrap();
    members.join("muse3").unwrap();
    assert!(members.contains("muse3"));
    assert_eq!(members.len(), 3);
    members.validate_mention(&mention()).unwrap();
    members.leave("muse3").unwrap();
    assert!(!members.contains("muse3"));
    // Rejoining after leaving is a fresh join, not an error.
    members.join("muse3").unwrap();
    members.validate_mention(&mention()).unwrap();
}

#[test]
fn member_duplicate_join_and_roster_rejected() {
    assert_eq!(
        MemberSet::new(vec!["muse2".to_owned(), "muse2".to_owned()]).unwrap_err(),
        SignalError::DuplicateMember("muse2".to_owned())
    );
    let mut members = MemberSet::new(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        members.join("muse2"),
        Err(SignalError::AlreadyMember("muse2".to_owned()))
    );
    assert_eq!(members.len(), 1);
}

#[test]
fn member_leave_absent_and_invalid_seat_rejected() {
    let mut members = MemberSet::new(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        members.leave("muse3"),
        Err(SignalError::NotMember("muse3".to_owned()))
    );
    assert_eq!(members.join(""), Err(SignalError::EmptyId("seat_id")));
    assert_eq!(
        members.join("muse 3"),
        Err(SignalError::IdInvalidChars("seat_id"))
    );
    assert_eq!(
        MemberSet::new(vec!["".to_owned()]).unwrap_err(),
        SignalError::EmptyId("seat_id")
    );
    assert_eq!(members.len(), 1);
}

#[test]
fn mention_target_who_left_or_never_joined_rejected() {
    // muse3 was a member when the mention was composed, then left.
    let mut members = MemberSet::new(vec![
        "muse".to_owned(),
        "muse2".to_owned(),
        "muse3".to_owned(),
    ])
    .unwrap();
    members.leave("muse3").unwrap();
    assert_eq!(
        members.validate_mention(&mention()),
        Err(SignalError::TargetNotMember("muse3".to_owned()))
    );
    // A target that never joined fails the same way.
    let partial = MemberSet::new(vec!["muse2".to_owned()]).unwrap();
    assert_eq!(
        partial.validate_mention(&mention()),
        Err(SignalError::TargetNotMember("muse3".to_owned()))
    );
}

#[test]
fn mention_into_empty_member_set_rejected() {
    let empty = MemberSet::new(vec![]).unwrap();
    assert!(empty.is_empty());
    assert_eq!(
        empty.validate_mention(&mention()),
        Err(SignalError::TargetNotMember("muse2".to_owned()))
    );
    let mut empty = empty;
    assert_eq!(
        empty.leave("muse2"),
        Err(SignalError::NotMember("muse2".to_owned()))
    );
}
