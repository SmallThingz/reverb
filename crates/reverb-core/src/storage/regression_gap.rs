//! Capture-gap coverage through normal store entrypoints, without production hooks.
//! Baseline mapping: PersistentAudioChunkStoreDurabilityTest's
//! captureGapSeals_coalesceFullIndexWritesOnPayloadSyncCadence,
//! restartBeforeGapIndexPublication_recoversSealedSpansAndContinuesIds, and
//! failedIndexPublicationKeepsPreviousSlotAndRetryCreatesFreshStaging.
//! Reopen and a deliberate .new obstacle are not a power-loss simulation.
use super::{chunks::read_header, wire::{crc, le32, le64}, BufferKind,
    PersistentAudioChunkStore, RangeLease, RetentionLimit, RetentionMode,
    CHUNK_HEADER_BYTES, CHUNK_PAYLOAD_BYTES, LOOPING_DIRECTORY, ONE_SHOT_DIRECTORY};
use super::regression_support::{TestRoot, mono_i16, pcm};
use crate::audio::PcmFormat;
use std::{fs::{self, File}, io::{self, Read}, path::{Path, PathBuf}};

const KINDS: [BufferKind; 2] = [BufferKind::OneShot, BufferKind::Looping];

fn each_kind(label: &str, mut case: impl FnMut(&Path, BufferKind) -> io::Result<()>) -> io::Result<()> {
    for kind in KINDS {
        let root = TestRoot::new(label)?;
        case(root.path(), kind)?;
    }
    Ok(())
}

fn configured(parent: &Path, kind: BufferKind, format: PcmFormat) -> io::Result<PersistentAudioChunkStore> {
    let mut store = PersistentAudioChunkStore::open(parent, kind)?;
    store.configure(RetentionLimit { mode: RetentionMode::Size, value: CHUNK_PAYLOAD_BYTES }, format, true)?;
    Ok(store)
}

fn store_root(parent: &Path, kind: BufferKind) -> PathBuf {
    parent.join(match kind { BufferKind::OneShot => ONE_SHOT_DIRECTORY, BufferKind::Looping => LOOPING_DIRECTORY })
}

#[derive(Debug, Eq, PartialEq)]
struct IndexImage([Option<Vec<u8>>; 2]);
impl IndexImage {
    fn read(root: &Path) -> io::Result<Self> {
        let mut slots = [None, None];
        for (i, name) in ["index.a", "index.b"].into_iter().enumerate() {
            slots[i] = match fs::read(root.join(name)) {
                Ok(bytes) => {
                    assert!(bytes.len() >= 28);
                    assert_eq!(le32(&bytes, 0), 0x52564958);
                    assert_eq!(le32(&bytes, 4), 2);
                    assert_eq!(bytes.len(), 28 + 48 * le32(&bytes, 20) as usize);
                    assert_eq!(le32(&bytes, bytes.len() - 4), crc(&bytes[..bytes.len() - 4]));
                    Some(bytes)
                }
                Err(error) if error.kind() == io::ErrorKind::NotFound => None,
                Err(error) => return Err(error),
            };
        }
        Ok(Self(slots))
    }

    fn newest(&self) -> &[u8] {
        self.0.iter().flatten().max_by_key(|bytes| le64(bytes, 8))
            .expect("opening a store publishes its recovery index").as_slice()
    }

    fn generation(&self) -> u64 { le64(self.newest(), 8) }

    fn rows(&self) -> Vec<(u32, u32)> {
        let bytes = self.newest();
        bytes[24..bytes.len() - 4].chunks_exact(48).map(|row| (le32(row, 0), le32(row, 4))).collect()
    }
}

fn whole_range(store: &PersistentAudioChunkStore) -> io::Result<RangeLease> {
    Ok(store.acquire_range(0., f64::MAX)?.expect("appended PCM has a readable range"))
}

fn assert_segment(lease: &RangeLease, index: usize, payload: &[u8]) -> io::Result<()> {
    let segment = &lease.segments()[index];
    assert_eq!(segment.frame_count as usize * segment.format().frame_bytes(), payload.len());
    let mut read = vec![0; payload.len()];
    lease.read(index, 0, &mut read)?;
    assert_eq!(read.as_slice(), payload);
    Ok(())
}

fn assert_final_chunk(root: &Path, id: u32, payload: &[u8]) -> io::Result<()> {
    let mut file = File::open(root.join("chunks").join(id.to_string()))?;
    let header = read_header(&file)?.expect("durable RVCH has a valid mutable slot");
    assert!(header.finalized);
    assert_eq!(header.id, id);
    assert_eq!(header.bytes, payload.len() as u64);
    assert_eq!(header.checksum, crc(payload));
    let mut bytes = Vec::new();
    file.read_to_end(&mut bytes)?;
    assert_eq!(bytes.len(), CHUNK_HEADER_BYTES as usize + payload.len());
    assert_eq!(&bytes[CHUNK_HEADER_BYTES as usize..], payload);
    Ok(())
}

#[test]
fn gap_final_payload_precedes_index_and_survives_reopen() -> io::Result<()> {
    each_kind("gap-final", |parent, kind| {
        let payload = pcm(80);
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        let before = IndexImage::read(&root)?;
        assert!(before.rows().is_empty());
        assert_eq!(store.append(&payload, 1_000)?, payload.len());
        store.seal_capture_gap()?;

        let lease = whole_range(&store)?;
        assert_eq!(lease.segments().len(), 1);
        let id = lease.segments()[0].chunk_id();
        assert_final_chunk(&root, id, &payload)?;
        assert_segment(&lease, 0, &payload)?;
        assert_eq!(IndexImage::read(&root)?, before);

        // Do not call close/seal/checkpoint: they would flush the deferred index.
        // Reopen checks recovery from FINAL, not a simulated power-loss barrier.
        drop(lease);
        drop(store);
        assert_eq!(IndexImage::read(&root)?, before);
        let recovered = PersistentAudioChunkStore::open(parent, kind)?;
        assert_eq!(recovered.snapshot().filled_bytes, payload.len() as u64);
        let lease = whole_range(&recovered)?;
        assert_eq!(lease.segments().len(), 1);
        assert_eq!(lease.segments()[0].chunk_id(), id);
        assert_segment(&lease, 0, &payload)
    })
}

#[test]
fn gap_breaks_next_append_and_sync_keeps_unchanged_active_index() -> io::Result<()> {
    each_kind("gap-continuity", |parent, kind| {
        let payload = pcm(80); // Five milliseconds: the next timestamp is contiguous.
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        let before = IndexImage::read(&root)?;
        assert_eq!(store.append(&payload, 1_000)?, payload.len());
        store.seal_capture_gap()?;
        assert_eq!(store.append(&payload, 1_005)?, payload.len());
        assert_eq!(IndexImage::read(&root)?, before);
        let lease = whole_range(&store)?;
        assert_eq!(lease.segments().len(), 2);
        let first = &lease.segments()[0];
        let next = &lease.segments()[1];
        assert_ne!(first.chunk_id(), next.chunk_id());
        assert_eq!(next.started_at_ms(), 1_005);
        assert!(!next.continues_previous);
        assert_segment(&lease, 0, &payload)?;
        assert_segment(&lease, 1, &payload)?;

        assert_eq!(store.sync_active_payload()?, payload.len() as u64);
        let synced = IndexImage::read(&root)?;
        assert_eq!(synced.generation(), before.generation() + 1);
        assert_eq!(synced.rows(), vec![(first.chunk_id(), 2), (next.chunk_id(), 1)]);
        assert_eq!(store.sync_active_payload()?, 0);
        assert_eq!(IndexImage::read(&root)?, synced);
        Ok(())
    })
}

#[test]
fn no_active_gap_clears_rollover_continuation_without_index_write() -> io::Result<()> {
    each_kind("gap-rollover", |parent, kind| {
        let payload = pcm(80);
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        // A full normal chunk seeds continuation, leaving no active descriptor.
        store.configure(RetentionLimit { mode: RetentionMode::Size, value: 16 * payload.len() as u64 }, mono_i16(), true)?;
        assert_eq!(store.append(&payload, 1_000)?, payload.len());
        let rolled = IndexImage::read(&root)?;
        assert_eq!(rolled.rows().len(), 1);
        assert_eq!(rolled.rows()[0].1, 2);
        store.seal_capture_gap()?;
        assert_eq!(IndexImage::read(&root)?, rolled);
        assert_eq!(store.append(&payload, 1_005)?, payload.len());
        let lease = whole_range(&store)?;
        assert_eq!(lease.segments().len(), 2);
        assert!(!lease.segments()[1].continues_previous);
        assert_segment(&lease, 1, &payload)
    })
}

#[test]
fn repeated_gaps_coalesce_until_no_active_sync() -> io::Result<()> {
    each_kind("gap-cadence", |parent, kind| {
        let payload = pcm(80);
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        let before = IndexImage::read(&root)?;
        let mut ids = Vec::new();
        for span in 0..3 {
            assert_eq!(store.append(&payload, 1_000 + span * 5)?, payload.len());
            store.seal_capture_gap()?;
            let lease = whole_range(&store)?;
            let id = lease.segments().last().unwrap().chunk_id();
            ids.push((id, 2));
            assert_final_chunk(&root, id, &payload)?;
            assert_eq!(IndexImage::read(&root)?, before);
            store.seal_capture_gap()?;
            assert_eq!(IndexImage::read(&root)?, before);
        }
        assert_eq!(store.sync_active_payload()?, 0);
        let synced = IndexImage::read(&root)?;
        assert_eq!(synced.generation(), before.generation() + 1);
        assert_eq!(synced.rows(), ids);
        store.seal_capture_gap()?;
        assert_eq!(store.sync_active_payload()?, 0);
        assert_eq!(IndexImage::read(&root)?, synced);
        Ok(())
    })
}

#[test]
fn ordinary_seal_flushes_pending_with_no_active_writer() -> io::Result<()> {
    each_kind("gap-seal", |parent, kind| {
        let payload = pcm(80);
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        let before = IndexImage::read(&root)?;
        assert_eq!(store.append(&payload, 1_000)?, payload.len());
        store.seal_capture_gap()?;
        assert_eq!(IndexImage::read(&root)?, before);
        store.seal()?;
        let sealed = IndexImage::read(&root)?;
        assert_eq!(sealed.generation(), before.generation() + 1);
        assert_eq!(sealed.rows().len(), 1);
        assert_eq!(sealed.rows()[0].1, 2);
        store.seal()?;
        assert_eq!(IndexImage::read(&root)?, sealed);

        assert_eq!(store.append(&payload, 1_005)?, payload.len());
        store.seal()?;
        let eager = IndexImage::read(&root)?;
        assert_eq!(eager.generation(), sealed.generation() + 1);
        assert_eq!(eager.rows().len(), 2);
        assert!(eager.rows().iter().all(|(_, state)| *state == 2));
        Ok(())
    })
}

#[test]
fn checkpoint_publishes_pending_gap_exactly_once_with_or_without_active() -> io::Result<()> {
    each_kind("gap-checkpoint", |parent, kind| {
        let payload = pcm(80);
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        let before = IndexImage::read(&root)?;
        assert_eq!(store.append(&payload, 1_000)?, payload.len());
        store.seal_capture_gap()?;
        store.checkpoint()?;
        let first = IndexImage::read(&root)?;
        assert_eq!(first.generation(), before.generation() + 1);

        assert_eq!(store.append(&payload, 1_005)?, payload.len());
        store.seal_capture_gap()?;
        assert_eq!(store.append(&payload, 1_010)?, payload.len());
        assert_eq!(IndexImage::read(&root)?, first);
        store.checkpoint()?;
        let second = IndexImage::read(&root)?;
        assert_eq!(second.generation(), first.generation() + 1);
        let lease = whole_range(&store)?;
        assert_eq!(lease.segments().len(), 3);
        let ids: Vec<_> = lease.segments().iter().map(|s| s.chunk_id()).collect();
        assert_eq!(second.rows(), vec![(ids[0], 2), (ids[1], 2), (ids[2], 1)]);
        assert_eq!(store.sync_active_payload()?, 0);
        assert_eq!(IndexImage::read(&root)?, second);
        Ok(())
    })
}

#[test]
fn failed_gap_index_publication_retains_retry_authority() -> io::Result<()> {
    each_kind("gap-index-retry", |parent, kind| {
        let payload = pcm(80);
        let root = store_root(parent, kind);
        let mut store = configured(parent, kind, mono_i16())?;
        let before = IndexImage::read(&root)?;
        assert_eq!(store.append(&payload, 1_000)?, payload.len());
        store.seal_capture_gap()?;
        let id = whole_range(&store)?.segments()[0].chunk_id();
        let pending = root.join(if (before.generation() + 1) & 1 == 0 { "index.a.new" } else { "index.b.new" });
        // The real publisher rejects a directory at .new before touching its
        // recovery names. This owned obstacle works even for a privileged test user.
        fs::create_dir(&pending)?;
        for _ in 0..2 {
            assert!(store.sync_active_payload().is_err());
            assert!(fs::symlink_metadata(&pending)?.is_dir());
            assert_eq!(IndexImage::read(&root)?, before);
        }
        assert_final_chunk(&root, id, &payload)?;
        assert_segment(&whole_range(&store)?, 0, &payload)?;
        store.seal_capture_gap()?; // No active writer must not forget the failed flush.
        fs::remove_dir(&pending)?; // Only this test's create-new, empty directory.
        assert_eq!(store.sync_active_payload()?, 0);
        let retried = IndexImage::read(&root)?;
        assert_eq!(retried.generation(), before.generation() + 1);
        assert_eq!(retried.rows(), vec![(id, 2)]);
        assert_eq!(store.sync_active_payload()?, 0);
        assert_eq!(IndexImage::read(&root)?, retried);
        Ok(())
    })
}
