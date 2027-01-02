//! Double-buffered typed event channels with independent reader
//! cursors — the ECS event bus pattern.
//!
//! Writers send during a frame; readers each keep a cursor and see
//! every event exactly once. [`EventChannel::update`] (called once
//! per frame) swaps buffers: events live for two frames, so a reader
//! that runs every frame never misses one, and a reader that skips
//! frames gets a detectable gap ([`EventReader::missed`]) instead of
//! silently losing events. Sequence numbers are monotonic per
//! channel, which makes replay/rollback auditing trivial.

/// One event with its channel sequence number.
#[derive(Debug, Clone, PartialEq)]
pub struct SequencedEvent<T> {
    pub sequence: u64,
    pub event: T,
}

/// Double-buffered channel for events of type `T`.
#[derive(Debug, Clone)]
pub struct EventChannel<T> {
    /// Events sent in the previous frame (still readable).
    previous: Vec<SequencedEvent<T>>,
    /// Events sent in the current frame.
    current: Vec<SequencedEvent<T>>,
    next_sequence: u64,
    frame: u64,
}

impl<T> Default for EventChannel<T> {
    fn default() -> Self {
        Self::new()
    }
}

impl<T> EventChannel<T> {
    #[must_use]
    pub fn new() -> Self {
        Self {
            previous: Vec::new(),
            current: Vec::new(),
            next_sequence: 0,
            frame: 0,
        }
    }

    /// Queues an event; returns its sequence number.
    pub fn send(&mut self, event: T) -> u64 {
        let sequence = self.next_sequence;
        self.next_sequence += 1;
        self.current.push(SequencedEvent { sequence, event });
        sequence
    }

    pub fn send_batch(&mut self, events: impl IntoIterator<Item = T>) {
        for event in events {
            self.send(event);
        }
    }

    /// Advances one frame: current becomes previous, the old
    /// previous buffer is dropped (its capacity is reused).
    pub fn update(&mut self) {
        std::mem::swap(&mut self.previous, &mut self.current);
        self.current.clear();
        self.frame += 1;
    }

    #[must_use]
    pub fn frame(&self) -> u64 {
        self.frame
    }

    /// Events currently retained (previous + current frame).
    #[must_use]
    pub fn len(&self) -> usize {
        self.previous.len() + self.current.len()
    }

    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    /// Sequence number the next sent event will get; also the total
    /// number of events ever sent.
    #[must_use]
    pub fn next_sequence(&self) -> u64 {
        self.next_sequence
    }

    /// Oldest retained sequence, if any event is retained.
    #[must_use]
    pub fn oldest_sequence(&self) -> Option<u64> {
        self.previous
            .first()
            .or_else(|| self.current.first())
            .map(|entry| entry.sequence)
    }

    /// Creates a reader positioned at the newest event (it will only
    /// see events sent after this call).
    #[must_use]
    pub fn reader(&self) -> EventReader {
        EventReader {
            next_sequence: self.next_sequence,
            missed: 0,
        }
    }

    /// Creates a reader positioned at the oldest retained event (it
    /// replays everything still in the buffers).
    #[must_use]
    pub fn reader_from_oldest(&self) -> EventReader {
        EventReader {
            next_sequence: self.oldest_sequence().unwrap_or(self.next_sequence),
            missed: 0,
        }
    }
}

/// Independent cursor into an [`EventChannel`]. Cheap to clone for
/// per-system readers.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EventReader {
    next_sequence: u64,
    missed: u64,
}

impl<T: Clone> EventChannel<T> {
    /// Reads every event `reader` has not seen yet, oldest first,
    /// advancing the cursor. Events that expired before the reader
    /// got to them are counted in [`EventReader::missed`].
    pub fn read(&self, reader: &mut EventReader) -> Vec<T> {
        self.read_sequenced(reader)
            .into_iter()
            .map(|entry| entry.event)
            .collect()
    }

    pub fn read_sequenced(&self, reader: &mut EventReader) -> Vec<SequencedEvent<T>> {
        if let Some(oldest) = self.oldest_sequence() {
            if reader.next_sequence < oldest {
                reader.missed += oldest - reader.next_sequence;
                reader.next_sequence = oldest;
            }
        }
        let mut out = Vec::new();
        for entry in self.previous.iter().chain(self.current.iter()) {
            if entry.sequence >= reader.next_sequence {
                out.push(entry.clone());
            }
        }
        reader.next_sequence = self.next_sequence;
        out
    }
}

impl EventReader {
    /// Events this reader lost because they expired unread.
    #[must_use]
    pub fn missed(&self) -> u64 {
        self.missed
    }

    #[must_use]
    pub fn next_sequence(&self) -> u64 {
        self.next_sequence
    }

    /// How many retained events this reader has not read yet.
    #[must_use]
    pub fn unread<T>(&self, channel: &EventChannel<T>) -> usize {
        channel
            .previous
            .iter()
            .chain(channel.current.iter())
            .filter(|entry| entry.sequence >= self.next_sequence)
            .count()
    }
}

/// A set of named channels is overkill; games typically hold one
/// channel per event type in a struct. This registry covers the
/// dynamic case (scripting/Rotlang-defined events keyed by id),
/// storing byte payloads like ECS components.
#[derive(Debug, Default, Clone)]
pub struct ByteEventBus {
    channels: std::collections::BTreeMap<u32, EventChannel<Vec<u8>>>,
}

impl ByteEventBus {
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    pub fn send(&mut self, channel: u32, payload: Vec<u8>) -> u64 {
        self.channels.entry(channel).or_default().send(payload)
    }

    /// Advances every channel one frame.
    pub fn update(&mut self) {
        for channel in self.channels.values_mut() {
            channel.update();
        }
    }

    #[must_use]
    pub fn channel(&self, id: u32) -> Option<&EventChannel<Vec<u8>>> {
        self.channels.get(&id)
    }

    pub fn reader(&mut self, id: u32) -> EventReader {
        self.channels.entry(id).or_default().reader()
    }

    #[must_use]
    pub fn channel_count(&self) -> usize {
        self.channels.len()
    }

    /// Drops channels with no retained events (housekeeping for
    /// long sessions with many transient event types).
    pub fn prune_empty(&mut self) -> usize {
        let before = self.channels.len();
        self.channels.retain(|_, channel| !channel.is_empty());
        before - self.channels.len()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn readers_see_each_event_once_across_frames() {
        let mut channel: EventChannel<i32> = EventChannel::new();
        let mut reader = channel.reader();
        channel.send(1);
        channel.send(2);
        assert_eq!(channel.read(&mut reader), vec![1, 2]);
        assert!(channel.read(&mut reader).is_empty(), "expected empty");
        channel.update();
        channel.send(3);
        assert_eq!(channel.read(&mut reader), vec![3]);
        channel.update();
        // Event 3 still retained in previous buffer, already read.
        assert!(channel.read(&mut reader).is_empty(), "expected empty");
        assert_eq!(reader.missed(), 0);
        assert_eq!(channel.frame(), 2);
        assert_eq!(channel.next_sequence(), 3);
    }

    #[test]
    fn late_reader_replays_retained_and_counts_missed() {
        let mut channel: EventChannel<i32> = EventChannel::new();
        channel.send(10);
        channel.update();
        channel.send(20);
        // Reader from oldest replays both retained events.
        let mut replay = channel.reader_from_oldest();
        assert_eq!(channel.read(&mut replay), vec![10, 20]);
        // A reader created at sequence 0 that sleeps three frames
        // misses everything and is told so.
        let mut sleepy = EventReader {
            next_sequence: 0,
            missed: 0,
        };
        channel.update();
        channel.update();
        channel.send(30);
        assert_eq!(channel.read(&mut sleepy), vec![30]);
        assert_eq!(sleepy.missed(), 2);
    }

    #[test]
    fn independent_readers_and_unread_counts() {
        let mut channel: EventChannel<&str> = EventChannel::new();
        let mut a = channel.reader();
        channel.send_batch(["x", "y", "z"]);
        let mut b = channel.reader_from_oldest();
        assert_eq!(a.unread(&channel), 3);
        assert_eq!(channel.read(&mut a), vec!["x", "y", "z"]);
        assert_eq!(a.unread(&channel), 0);
        assert_eq!(b.unread(&channel), 3);
        let sequenced = channel.read_sequenced(&mut b);
        assert_eq!(sequenced[0].sequence, 0);
        assert_eq!(sequenced[2].event, "z");
    }

    #[test]
    fn byte_event_bus_channels() {
        let mut bus = ByteEventBus::new();
        let mut reader = bus.reader(7);
        bus.send(7, vec![1, 2, 3]);
        bus.send(9, vec![4]);
        assert_eq!(bus.channel_count(), 2);
        let channel = bus.channel(7).unwrap();
        assert_eq!(channel.read(&mut reader), vec![vec![1, 2, 3]]);
        bus.update();
        bus.update();
        bus.update();
        assert_eq!(bus.prune_empty(), 2);
        assert_eq!(bus.channel_count(), 0);
    }
}
