//! Lock-free single-producer/single-consumer ring of PCM16 samples.
//!
//! The JNI AudioRecord thread is the producer for TX and the AudioTrack thread
//! is the consumer for RX. Network tasks use the opposite ends. Positions are
//! monotonic and the sample slots are atomics, so this stays safe without
//! `unsafe` code and without a mutex anywhere near the audio callback.

use std::sync::atomic::{AtomicI32, AtomicUsize, Ordering};

pub struct PcmRing {
    slots: Box<[AtomicI32]>,
    mask: usize,
    head: AtomicUsize,
    tail: AtomicUsize,
}

impl PcmRing {
    pub fn new(capacity: usize) -> Self {
        let capacity = capacity.max(2).next_power_of_two();
        let slots = (0..capacity)
            .map(|_| AtomicI32::new(0))
            .collect::<Vec<_>>()
            .into_boxed_slice();
        Self {
            slots,
            mask: capacity - 1,
            head: AtomicUsize::new(0),
            tail: AtomicUsize::new(0),
        }
    }

    pub fn capacity(&self) -> usize {
        self.mask + 1
    }

    pub fn len(&self) -> usize {
        let head = self.head.load(Ordering::Acquire);
        let tail = self.tail.load(Ordering::Acquire);
        head.wrapping_sub(tail).min(self.capacity())
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Writes as many samples as fit. Returns the number accepted.
    pub fn write(&self, samples: &[i16]) -> usize {
        let head = self.head.load(Ordering::Relaxed);
        let tail = self.tail.load(Ordering::Acquire);
        let used = head.wrapping_sub(tail).min(self.capacity());
        let writable = self.capacity() - used;
        let count = samples.len().min(writable);
        for (offset, sample) in samples.iter().take(count).enumerate() {
            self.slots[(head + offset) & self.mask].store(i32::from(*sample), Ordering::Relaxed);
        }
        self.head.store(head.wrapping_add(count), Ordering::Release);
        count
    }

    /// Reads as many samples as are available. Returns the number produced.
    pub fn read(&self, out: &mut [i16]) -> usize {
        let tail = self.tail.load(Ordering::Relaxed);
        let head = self.head.load(Ordering::Acquire);
        let available = head.wrapping_sub(tail).min(self.capacity());
        let count = out.len().min(available);
        for (offset, sample) in out.iter_mut().take(count).enumerate() {
            let raw = self.slots[(tail + offset) & self.mask].load(Ordering::Relaxed);
            *sample = raw as i16;
        }
        self.tail.store(tail.wrapping_add(count), Ordering::Release);
        count
    }

    /// Drops all buffered samples. Only call when both threads are quiesced.
    pub fn clear(&mut self) {
        self.head.store(0, Ordering::Relaxed);
        self.tail.store(0, Ordering::Relaxed);
    }

    /// Drops buffered samples without requiring mutable access. Safe to call
    /// between call phases; a concurrently writing producer keeps its current
    /// position.
    pub fn discard(&self) {
        let head = self.head.load(Ordering::Acquire);
        self.tail.store(head, Ordering::Release);
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Arc;
    use std::thread;

    #[test]
    fn rounds_capacity_and_wraps_around() {
        let ring = PcmRing::new(5);
        assert_eq!(ring.capacity(), 8);
        let mut out = [0i16; 8];
        assert_eq!(ring.write(&[1, 2, 3, 4, 5, 6, 7, 8]), 8);
        assert_eq!(ring.write(&[9]), 0);
        assert_eq!(ring.read(&mut out), 8);
        assert_eq!(out, [1, 2, 3, 4, 5, 6, 7, 8]);
        assert!(ring.is_empty());

        assert_eq!(ring.write(&[10, 11, 12]), 3);
        let mut small = [0i16; 2];
        assert_eq!(ring.read(&mut small), 2);
        assert_eq!(small, [10, 11]);
        assert_eq!(ring.write(&[13, 14]), 2);
        let mut rest = [0i16; 4];
        assert_eq!(ring.read(&mut rest), 3);
        assert_eq!(&rest[..3], &[12, 13, 14]);
    }

    #[test]
    fn preserves_samples_across_threads() {
        const TOTAL: usize = 200_000;
        let ring = Arc::new(PcmRing::new(64));
        let producer_ring = Arc::clone(&ring);
        let producer = thread::spawn(move || {
            let mut next = 0usize;
            while next < TOTAL {
                let chunk = [next as i16, (next + 1) as i16];
                let len = (TOTAL - next).min(2);
                let written = producer_ring.write(&chunk[..len]);
                if written > 0 {
                    next += written;
                } else {
                    thread::yield_now();
                }
            }
        });

        let mut received = 0usize;
        let mut buffer = [0i16; 3];
        while received < TOTAL {
            let count = ring.read(&mut buffer);
            for sample in &buffer[..count] {
                if received >= TOTAL {
                    break;
                }
                assert_eq!(*sample, received as i16);
                received += 1;
            }
            if count == 0 {
                thread::yield_now();
            }
        }
        producer.join().unwrap();
        assert_eq!(received, TOTAL);
    }
}
