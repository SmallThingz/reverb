use super::{changed, invalid};
use super::filesystem::{digest, hex, Dir, read_state};
use super::wire::{crc, le32, le64, put32, put64, MAX_SIGNED};
use std::{io, path::Path, sync::Mutex};

pub const LOOPING_DIRECTORY: &str = "reverb";
pub const ONE_SHOT_DIRECTORY: &str = "reverb-one-shot";
const RECOVERY: &str = "retention-config.v1";
const MAGIC: u32 = 0x5254524e;
static TRANSACTION: Mutex<()> = Mutex::new(());

#[derive(Clone, Copy, Debug, Eq, PartialEq)]
#[repr(u8)]
pub enum RetentionMode { Size = 0, Time = 1 }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct RetentionLimit { pub mode: RetentionMode, pub value: u64 }
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub struct RetentionConfiguration {
    pub mode: RetentionMode,
    pub one_shot_seconds: u64,
    pub one_shot_bytes: u64,
    pub looping_seconds: u64,
    pub looping_bytes: u64,
}
impl Default for RetentionConfiguration {
    fn default() -> Self {
        Self { mode: RetentionMode::Size, one_shot_seconds: 86_400, one_shot_bytes: 512 << 20,
            looping_seconds: 86_400, looping_bytes: 512 << 20 }
    }
}
impl RetentionConfiguration {
    pub fn limit(self, looping: bool) -> RetentionLimit {
        let value = match (self.mode, looping) {
            (RetentionMode::Size, false) => self.one_shot_bytes,
            (RetentionMode::Size, true) => self.looping_bytes,
            (RetentionMode::Time, false) => self.one_shot_seconds,
            (RetentionMode::Time, true) => self.looping_seconds,
        };
        RetentionLimit { mode: self.mode, value }
    }
    pub fn encode(self) -> io::Result<[u8; 48]> {
        let mut data = [0; 48];
        put32(&mut data, 0, MAGIC); put32(&mut data, 4, 1); put32(&mut data, 8, self.mode as u32);
        for (i, value) in [self.one_shot_seconds, self.one_shot_bytes, self.looping_seconds, self.looping_bytes].into_iter().enumerate() {
            if value > MAX_SIGNED { return Err(invalid("retention exceeds signed wire range")); }
            put64(&mut data, 12 + i * 8, value);
        }
        let checksum = crc(&data[..44]);
        put32(&mut data, 44, checksum);
        Ok(data)
    }
    pub fn decode(data: &[u8]) -> io::Result<Self> {
        if data.len() != 48 || le32(data, 0) != MAGIC || le32(data, 4) != 1 || le32(data, 44) != crc(&data[..44]) {
            return Err(invalid("invalid retention recovery snapshot"));
        }
        let mode = match le32(data, 8) {
            0 => RetentionMode::Size, 1 => RetentionMode::Time, _ => return Err(invalid("retention mode")),
        };
        let result = Self { mode, one_shot_seconds: le64(data, 12), one_shot_bytes: le64(data, 20),
            looping_seconds: le64(data, 28), looping_bytes: le64(data, 36) };
        result.encode()?;
        Ok(result)
    }
    pub fn digest(self) -> io::Result<String> { Ok(hex(&digest(&self.encode()?[..44]))) }
}
#[derive(Clone, Debug)]
pub struct RetentionPreferenceSnapshot<Raw> {
    /// Exact submitted keys including malformed types/missing values, for rollback.
    pub raw: Raw,
    pub configuration: Option<RetentionConfiguration>,
    pub digest: Option<String>,
}
pub trait RetentionPreferences {
    type Raw;
    fn snapshot(&self) -> io::Result<RetentionPreferenceSnapshot<Self::Raw>>;
    /// Atomically commit the retention keys, digest, and any caller-owned accompanying settings.
    fn commit(&self, value: RetentionConfiguration, digest: &str) -> io::Result<()>;
    fn restore(&self, previous: Self::Raw) -> io::Result<()>;
}
#[derive(Clone, Copy, Debug, Eq, PartialEq)]
pub enum RetentionSource { Preferences, Recovery, Defaults }

pub struct RetentionStore { dir: Dir }
impl RetentionStore {
    pub fn open(no_backup: &Path) -> io::Result<Self> { Ok(Self { dir: Dir::open(no_backup)? }) }
    fn history_exists(&self) -> bool {
        if self.dir.current().is_err() { return true; }
        let possible = [LOOPING_DIRECTORY, ONE_SHOT_DIRECTORY].iter().any(|name| {
            let root = match self.dir.sub(name, false) {
                Ok(root) => root,
                Err(e) => return e.kind() != io::ErrorKind::NotFound || self.dir.current().is_err(),
            };
            match root.sub("chunks", false) {
                Ok(dir) => dir.entries().map_or(true, |mut entries| entries.next().is_some()) || dir.current().is_err(),
                Err(e) => e.kind() != io::ErrorKind::NotFound || root.current().is_err(),
            }
        });
        possible || self.dir.current().is_err()
    }
    pub fn resolve<P: RetentionPreferences>(&self, preferences: &P)
        -> io::Result<Option<(RetentionConfiguration, RetentionSource)>>
    {
        let _guard = TRANSACTION.lock().map_err(|_| changed("retention transaction poisoned"))?;
        let primary = preferences.snapshot()?;
        let raw = read_state(&self.dir, RECOVERY, 48);
        let genuinely_missing = matches!(&raw, Ok(None));
        let recovery = raw.ok().flatten().and_then(|bytes| RetentionConfiguration::decode(&bytes).ok());
        let preference = primary.configuration.filter(|value| match &primary.digest {
            Some(digest) => value.digest().is_ok_and(|expected| expected.eq_ignore_ascii_case(digest)),
            None => genuinely_missing,
        });
        Ok(match (preference, recovery) {
            (Some(a), Some(b)) if a != b && self.history_exists() => None,
            (Some(a), _) => Some((a, RetentionSource::Preferences)),
            (_, Some(b)) => Some((b, RetentionSource::Recovery)),
            _ if !self.history_exists() && genuinely_missing && primary.digest.is_none() =>
                Some((RetentionConfiguration::default(), RetentionSource::Defaults)),
            _ => None,
        })
    }
    pub fn commit<P: RetentionPreferences>(&self, preferences: &P, value: RetentionConfiguration) -> io::Result<()> {
        let _guard = TRANSACTION.lock().map_err(|_| changed("retention transaction poisoned"))?;
        let state = self.dir.state()?;
        let previous = state.read(RECOVERY, 48)?;
        let raw = preferences.snapshot()?;
        let data = value.encode()?;
        let digest = value.digest()?;
        let restore_disk = || match &previous {
            Some(bytes) => state.publish(RECOVERY, bytes).map(|_| ()).map_err(io::Error::other),
            None => state.remove(RECOVERY).map(|_| ()),
        };
        if let Err(error) = state.publish(RECOVERY, &data) {
            if error.publication_started {
                return match restore_disk() {
                    Ok(()) => Err(io::Error::other(error)),
                    Err(rollback) => Err(io::Error::other(format!("{error}; snapshot rollback: {rollback}"))),
                };
            }
            return Err(io::Error::other(error));
        }
        if let Err(primary) = preferences.commit(value, &digest) {
            let pref_error = preferences.restore(raw.raw).err();
            let disk_error = restore_disk().err();
            if pref_error.is_some() || disk_error.is_some() {
                return Err(io::Error::other(format!("{primary}; preference rollback: {pref_error:?}; snapshot rollback: {disk_error:?}")));
            }
            return Err(primary);
        }
        self.dir.current()
    }
}
