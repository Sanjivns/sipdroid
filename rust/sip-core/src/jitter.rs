//! Bounded, sequence-ordered jitter buffer for 20 ms PCM frames.
//!
//! Playout is pull-driven by the AudioTrack thread. Missing packets produce
//! silence (never a stall), the target depth adapts between 40 ms and 160 ms,
//! and the queue itself is capped so a burst cannot grow memory without bound.

use std::collections::VecDeque;

use crate::codec::FRAME_SAMPLES;

pub const MIN_TARGET_PACKETS: usize = 2; // 40 ms
pub const DEFAULT_TARGET_PACKETS: usize = 3; // 60 ms
pub const MAX_TARGET_PACKETS: usize = 10; // 200 ms
pub const MAX_QUEUE_PACKETS: usize = 12; // 240 ms hard cap

const MAX_START_PULLS: u32 = 8;
const DEEP_PULLS_TO_SHRINK: u32 = 50;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum JitterStatus {
    Played,
    Buffering,
    Missing,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct JitterFrame {
    pub samples: [i16; FRAME_SAMPLES],
    pub status: JitterStatus,
}

impl JitterFrame {
    fn silent(status: JitterStatus) -> Self {
        Self {
            samples: [0; FRAME_SAMPLES],
            status,
        }
    }
}

#[derive(Debug, Clone)]
pub struct JitterBuffer {
    queue: VecDeque<(u16, [i16; FRAME_SAMPLES])>,
    next_sequence: Option<u16>,
    last_frame: [i16; FRAME_SAMPLES],
    consecutive_missing: u32,
    consecutive_late: u32,
    started: bool,
    start_pulls: u32,
    deep_pulls: u32,
    target: usize,
    late: u64,
    duplicates: u64,
    missing: u64,
    dropped: u64,
}

impl Default for JitterBuffer {
    fn default() -> Self {
        Self::new()
    }
}

impl JitterBuffer {
    pub fn new() -> Self {
        Self {
            queue: VecDeque::with_capacity(MAX_QUEUE_PACKETS),
            next_sequence: None,
            last_frame: [0; FRAME_SAMPLES],
            consecutive_missing: 0,
            consecutive_late: 0,
            started: false,
            start_pulls: 0,
            deep_pulls: 0,
            target: DEFAULT_TARGET_PACKETS,
            late: 0,
            duplicates: 0,
            missing: 0,
            dropped: 0,
        }
    }

    pub fn push(&mut self, sequence: u16, samples: [i16; FRAME_SAMPLES]) {
        let Some(mut expected) = self.next_sequence else {
            self.next_sequence = Some(sequence);
            self.queue.push_back((sequence, samples));
            self.maybe_start();
            return;
        };

        let mut distance = sequence.wrapping_sub(expected) as i16;
        if distance < 0 {
            self.late += 1;
            self.consecutive_late += 1;
            if self.consecutive_late >= 5 {
                self.resync_to(sequence, samples);
            }
            return;
        }
        if distance > 50 {
            self.resync_to(sequence, samples);
            return;
        }
        self.consecutive_late = 0;
        if self.queue.iter().any(|(queued, _)| *queued == sequence) {
            self.duplicates += 1;
            return;
        }
        if self.queue.len() >= MAX_QUEUE_PACKETS {
            // A long burst: drop the oldest queued audio so newer frames keep flowing.
            self.queue.pop_front();
            self.dropped += 1;
            if let Some((front_seq, _)) = self.queue.front() {
                expected = *front_seq;
                self.next_sequence = Some(expected);
                distance = sequence.wrapping_sub(expected) as i16;
            }
        }

        let position = self
            .queue
            .iter()
            .position(|(queued, _)| (queued.wrapping_sub(expected) as i16) > distance)
            .unwrap_or(self.queue.len());
        self.queue.insert(position, (sequence, samples));
        self.maybe_start();
    }

    pub fn pull(&mut self) -> JitterFrame {
        let Some(expected) = self.next_sequence else {
            return JitterFrame::silent(JitterStatus::Buffering);
        };

        if !self.started {
            if self.queue.is_empty() {
                return JitterFrame::silent(JitterStatus::Buffering);
            }
            self.start_pulls += 1;
            if self.queue.len() < self.target && self.start_pulls < MAX_START_PULLS {
                return JitterFrame::silent(JitterStatus::Buffering);
            }
            self.started = true;
        }

        if self
            .queue
            .front()
            .map(|(sequence, _)| *sequence == expected)
            .unwrap_or(false)
        {
            let (_, samples) = self.queue.pop_front().expect("front exists");
            self.last_frame = samples;
            self.consecutive_missing = 0;
            self.next_sequence = Some(expected.wrapping_add(1));
            self.track_depth();
            return JitterFrame {
                samples,
                status: JitterStatus::Played,
            };
        }

        // A gap. Fade short packet loss smoothly; reset cleanly on long DTX gaps.
        self.missing += 1;
        self.consecutive_missing += 1;
        self.target = (self.target + 1).min(MAX_TARGET_PACKETS);
        if self.consecutive_missing <= 3 {
            self.next_sequence = Some(expected.wrapping_add(1));
            for sample in &mut self.last_frame {
                *sample = ((i32::from(*sample) * 3) / 4) as i16;
            }
            JitterFrame {
                samples: self.last_frame,
                status: JitterStatus::Missing,
            }
        } else {
            self.last_frame = [0; FRAME_SAMPLES];
            if self.queue.is_empty() && self.consecutive_missing >= 5 {
                self.next_sequence = None;
                self.started = false;
                self.start_pulls = 0;
            } else {
                self.next_sequence = Some(expected.wrapping_add(1));
            }
            JitterFrame::silent(JitterStatus::Missing)
        }
    }

    fn resync_to(&mut self, sequence: u16, samples: [i16; FRAME_SAMPLES]) {
        self.queue.clear();
        self.next_sequence = Some(sequence);
        self.started = false;
        self.start_pulls = 0;
        self.consecutive_late = 0;
        self.consecutive_missing = 0;
        self.queue.push_back((sequence, samples));
        self.maybe_start();
    }

    pub fn reset(&mut self) {
        *self = Self::new();
    }

    fn maybe_start(&mut self) {
        if !self.started && self.queue.len() >= self.target {
            self.started = true;
        }
    }

    fn track_depth(&mut self) {
        if self.queue.len() > self.target + 2 {
            self.deep_pulls += 1;
            if self.deep_pulls >= DEEP_PULLS_TO_SHRINK {
                self.target = self.target.saturating_sub(1).max(MIN_TARGET_PACKETS);
                self.deep_pulls = 0;
            }
        } else {
            self.deep_pulls = 0;
        }
    }

    pub fn target_packets(&self) -> usize {
        self.target
    }

    pub fn queued_packets(&self) -> usize {
        self.queue.len()
    }

    pub fn is_playing(&self) -> bool {
        self.started
    }

    pub fn late_count(&self) -> u64 {
        self.late
    }

    pub fn duplicate_count(&self) -> u64 {
        self.duplicates
    }

    pub fn missing_count(&self) -> u64 {
        self.missing
    }

    pub fn dropped_count(&self) -> u64 {
        self.dropped
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(value: i16) -> [i16; FRAME_SAMPLES] {
        [value; FRAME_SAMPLES]
    }

    #[test]
    fn reorders_out_of_order_packets_and_starts_at_target() {
        let mut jitter = JitterBuffer::new();
        jitter.push(100, frame(100));
        assert!(!jitter.is_playing());
        jitter.push(102, frame(102));
        jitter.push(101, frame(101));
        assert!(jitter.is_playing());
        assert_eq!(jitter.pull().samples[0], 100);
        assert_eq!(jitter.pull().samples[0], 101);
        assert_eq!(jitter.pull().samples[0], 102);
        assert_eq!(jitter.pull().status, JitterStatus::Missing);
    }

    #[test]
    fn drops_late_and_duplicate_packets() {
        let mut jitter = JitterBuffer::new();
        for sequence in 1..=3 {
            jitter.push(sequence, frame(sequence as i16));
        }
        assert_eq!(jitter.pull().samples[0], 1);
        jitter.push(1, frame(99));
        assert_eq!(jitter.late_count(), 1);
        jitter.push(2, frame(2));
        assert_eq!(jitter.duplicate_count(), 1);
        assert_eq!(jitter.pull().samples[0], 2);
    }

    #[test]
    fn emits_silence_and_grows_target_on_gap() {
        let mut jitter = JitterBuffer::new();
        jitter.push(1, frame(1));
        jitter.push(3, frame(3));
        jitter.push(4, frame(4));
        assert_eq!(jitter.pull().samples[0], 1);
        let missing = jitter.pull();
        assert_eq!(missing.status, JitterStatus::Missing);
        assert!(missing.samples.iter().all(|sample| *sample == 0));
        assert_eq!(jitter.target_packets(), 4);
        assert_eq!(jitter.missing_count(), 1);
        assert_eq!(jitter.pull().samples[0], 3);
    }

    #[test]
    fn starts_after_max_wait_with_a_partial_prebuffer() {
        let mut jitter = JitterBuffer::new();
        jitter.push(65535, frame(1));
        for _ in 0..(MAX_START_PULLS - 1) {
            assert_eq!(jitter.pull().status, JitterStatus::Buffering);
        }
        let started = jitter.pull();
        assert_eq!(started.status, JitterStatus::Played);
        assert_eq!(started.samples[0], 1);
    }

    #[test]
    fn handles_sequence_wrap() {
        let mut jitter = JitterBuffer::new();
        jitter.push(65535, frame(1));
        jitter.push(0, frame(2));
        jitter.push(1, frame(3));
        assert_eq!(jitter.pull().samples[0], 1);
        assert_eq!(jitter.pull().samples[0], 2);
        assert_eq!(jitter.pull().samples[0], 3);
    }

    #[test]
    fn queue_is_bounded() {
        let mut jitter = JitterBuffer::new();
        for sequence in 0..(MAX_QUEUE_PACKETS as u16 + 5) {
            jitter.push(sequence, frame(sequence as i16));
        }
        assert!(jitter.queued_packets() <= MAX_QUEUE_PACKETS);
        assert_eq!(jitter.dropped_count(), 5);
    }
    #[test]
    fn reset_clears_state() {
        let mut jitter = JitterBuffer::new();
        jitter.push(1, frame(1));
        jitter.reset();
        assert!(!jitter.is_playing());
        assert_eq!(jitter.queued_packets(), 0);
        assert_eq!(jitter.pull().status, JitterStatus::Buffering);
    }

    #[test]
    fn conceals_short_packet_loss_and_fades_to_silence() {
        let mut jitter = JitterBuffer::new();
        jitter.push(1, frame(1000));
        jitter.push(2, frame(1000));
        jitter.push(3, frame(1000));
        assert_eq!(jitter.pull().samples[0], 1000);
        assert_eq!(jitter.pull().samples[0], 1000);
        assert_eq!(jitter.pull().samples[0], 1000);
        assert_eq!(jitter.pull().samples[0], 750);
        assert_eq!(jitter.pull().samples[0], 562);
        assert_eq!(jitter.pull().samples[0], 421);
        assert_eq!(jitter.pull().samples[0], 0);
    }

    #[test]
    fn resyncs_after_sequence_jump() {
        let mut jitter = JitterBuffer::new();
        jitter.push(10, frame(10));
        jitter.push(11, frame(11));
        jitter.push(12, frame(12));
        assert_eq!(jitter.pull().samples[0], 10);
        jitter.push(500, frame(500));
        jitter.push(501, frame(501));
        jitter.push(502, frame(502));
        assert_eq!(jitter.pull().samples[0], 500);
    }
}
