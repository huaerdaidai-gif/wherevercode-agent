use std::collections::HashSet;

use crate::error::SignalError;
use crate::id::validate_id;
use crate::mention::MentionSignal;

/// The current member seats of one channel. Pure state, no IO;
/// persistence/transport belong to the caller.
///
/// Joining twice, leaving while absent, and mentioning a seat that
/// has left (or never joined) are distinct, specifically-typed
/// failures so a stale member view fails closed instead of waking
/// a seat that is no longer in the channel.
#[derive(Debug, Default)]
pub struct MemberSet {
    members: HashSet<String>,
}

impl MemberSet {
    /// Build from an initial roster. An empty roster is valid (a
    /// channel everyone left); duplicate or invalid seats are not.
    pub fn new(members: Vec<String>) -> Result<Self, SignalError> {
        let mut set = Self::default();
        for seat in members {
            validate_id("seat_id", &seat)?;
            if !set.members.insert(seat.clone()) {
                return Err(SignalError::DuplicateMember(seat));
            }
        }
        Ok(set)
    }

    pub fn join(&mut self, seat_id: &str) -> Result<(), SignalError> {
        validate_id("seat_id", seat_id)?;
        if !self.members.insert(seat_id.to_owned()) {
            return Err(SignalError::AlreadyMember(seat_id.to_owned()));
        }
        Ok(())
    }

    pub fn leave(&mut self, seat_id: &str) -> Result<(), SignalError> {
        validate_id("seat_id", seat_id)?;
        if !self.members.remove(seat_id) {
            return Err(SignalError::NotMember(seat_id.to_owned()));
        }
        Ok(())
    }

    pub fn contains(&self, seat_id: &str) -> bool {
        self.members.contains(seat_id)
    }

    pub fn len(&self) -> usize {
        self.members.len()
    }

    pub fn is_empty(&self) -> bool {
        self.members.is_empty()
    }

    /// Every target of `mention` must currently be a member. With
    /// an empty member set every mention fails this check.
    pub fn validate_mention(&self, mention: &MentionSignal) -> Result<(), SignalError> {
        for target in mention.targets() {
            if !self.members.contains(target) {
                return Err(SignalError::TargetNotMember(target.clone()));
            }
        }
        Ok(())
    }
}
