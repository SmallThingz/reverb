//! Bound save manifest publication and preservation; caller owns journal serialization.
use super::*;
use super::super::filesystem::{close_file, finish};

impl SaveCoordinator {
    pub(super) fn archive(&self, dir: &Dir, record: &Manifest) -> io::Result<()> {
        let source_stamp = dir.probe("manifest")?.ok_or_else(|| changed("interrupted save receipt disappeared"))?;
        let bytes = read_regular(dir, "manifest", MAX_STATE)?.ok_or_else(|| changed("interrupted save receipt disappeared"))?;
        let evidence = decode_manifest(&bytes, &record.id)?;
        if evidence.stage != SaveStage::Writing || evidence.output != record.output ||
            dir.probe("manifest")? != Some(source_stamp) || dir.probe("manifest.new")?.is_some() {
            return Err(changed("interrupted write receipt changed"));
        }
        let preserved = self.no_backup.sub("durable-save-preserved", true)?;
        let name = format!("{}-{}.manifest", record.id, hex(&digest(&bytes)));
        let (mut file, created) = match preserved.reserve_file(&name) {
            Ok(file) => (file, true),
            Err(e) if e.kind() == io::ErrorKind::AlreadyExists => (preserved.open_file(&name, libc::O_RDWR)?, false),
            Err(e) => return Err(e),
        };
        let result = (|| {
            let before = preserved.bound(&name, &file)?;
            if created {
                if before.len != 0 { return Err(changed("new save archive is not empty")); }
                file.write_all(&bytes)?;
            } else if read_regular(&preserved, &name, MAX_STATE)?.as_deref() != Some(bytes.as_slice()) {
                return Err(changed("existing save archive does not match its receipt"));
            }
            // A retry may see bytes from a failed payload barrier. Reestablish
            // that barrier, not just the archive directory's membership.
            file.sync_all()?;
            let written = preserved.bound(&name, &file)?;
            if !written.same_object(before) || written.len != bytes.len() as u64 ||
                read_regular(&preserved, &name, MAX_STATE)?.as_deref() != Some(bytes.as_slice()) ||
                preserved.bound(&name, &file)? != written {
                return Err(changed("save archive changed during preservation"));
            }
            Ok(written)
        })();
        let written = finish(result, close_file(file))?;
        if preserved.probe(&name)? != Some(written) { return Err(changed("save archive changed after close")); }
        preserved.sync()?;
        if preserved.probe(&name)? != Some(written) || dir.probe("manifest")? != Some(source_stamp) ||
            dir.probe("manifest.new")?.is_some() {
            return Err(changed("save archive or source changed across durability barrier"));
        }
        Ok(())
    }
    pub(super) fn read(&self, dir: &Dir, id: &str) -> io::Result<Manifest> {
        if let Some(stamp) = dir.probe("manifest.new")? {
            let data = read_regular(dir, "manifest.new", MAX_STATE)?.ok_or_else(|| changed("prepared save manifest disappeared"))?;
            if dir.probe("manifest.new")? != Some(stamp) { return Err(changed("prepared save manifest changed during read")); }
            let previous_stamp = dir.probe("manifest")?;
            let previous = read_regular(dir, "manifest", MAX_STATE)?;
            if let Some(bytes) = &previous { decode_manifest(bytes, id)?; }
            if previous.is_some() != previous_stamp.is_some() || dir.probe("manifest")? != previous_stamp {
                return Err(changed("previous save manifest changed during recovery"));
            }
            let valid = decode_manifest(&data, id).is_ok();
            if !valid && previous.is_none() { return Err(invalid("only save manifest candidate is corrupt")); }
            let file = dir.open_file("manifest.new", libc::O_RDWR)?;
            let result = (|| {
                if dir.bound("manifest.new", &file)? != stamp { return Err(changed("prepared save descriptor changed")); }
                file.sync_all()?;
                if dir.bound("manifest.new", &file)? != stamp ||
                    read_regular(dir, "manifest.new", MAX_STATE)?.as_deref() != Some(data.as_slice()) ||
                    dir.bound("manifest.new", &file)? != stamp {
                    return Err(changed("prepared save manifest changed"));
                }
                Ok(())
            })();
            // Close exactly once before granting the prepared bytes publication
            // authority. No early return above can hide a terminal close error.
            finish(result, close_file(file))?;
            if dir.probe("manifest.new")? != Some(stamp) || dir.probe("manifest")? != previous_stamp {
                return Err(changed("save recovery authority changed after close"));
            }
            if valid {
                dir.move_to("manifest.new", dir, "manifest", true)?;
                let published = dir.probe("manifest")?.ok_or_else(|| changed("recovered save manifest disappeared"))?;
                if !published.same_object(stamp) || published.len != stamp.len || dir.probe("manifest.new")?.is_some() ||
                    read_regular(dir, "manifest", MAX_STATE)?.as_deref() != Some(data.as_slice()) ||
                    dir.probe("manifest")? != Some(published) {
                    return Err(changed("recovered manifest changed after rename"));
                }
                dir.sync()?;
                if dir.probe("manifest")? != Some(published) || dir.probe("manifest.new")?.is_some() {
                    return Err(changed("recovered manifest changed across durability barrier"));
                }
            } else {
                let preserved = self.no_backup.sub("durable-save-preserved", true)?;
                let name = format!("{id}-{}.manifest", uuid()?);
                if dir.probe("manifest.new")? != Some(stamp) || dir.probe("manifest")? != previous_stamp {
                    return Err(changed("save evidence changed before preservation"));
                }
                match dir.move_to("manifest.new", &preserved, &name, false) {
                    Err(e) if unsupported_move(&e) && preserved.probe(&name)?.is_none() => {
                        if dir.probe("manifest.new")? != Some(stamp) || dir.probe("manifest")? != previous_stamp {
                            return Err(changed("save evidence changed before preservation fallback"));
                        }
                        dir.move_to("manifest.new", &preserved, &name, true)?;
                    }
                    other => other?,
                }
                let archived = preserved.probe(&name)?.ok_or_else(|| changed("preserved save evidence disappeared"))?;
                if !archived.same_object(stamp) || archived.len != stamp.len || dir.probe("manifest.new")?.is_some() ||
                    read_regular(&preserved, &name, MAX_STATE)?.as_deref() != Some(data.as_slice()) ||
                    preserved.probe(&name)? != Some(archived) {
                    return Err(changed("prepared save evidence changed"));
                }
                // Attempt both barriers, retaining the first failure as primary.
                finish(preserved.sync(), dir.sync())?;
                if preserved.probe(&name)? != Some(archived) || dir.probe("manifest")? != previous_stamp ||
                    dir.probe("manifest.new")?.is_some() {
                    return Err(changed("save evidence changed across preservation barriers"));
                }
            }
        }
        dir.sync()?;
        let stamp = dir.probe("manifest")?.ok_or_else(|| changed("save manifest is missing"))?;
        let bytes = read_regular(dir, "manifest", MAX_STATE)?.ok_or_else(|| changed("save manifest is missing"))?;
        let record = decode_manifest(&bytes, id)?;
        if dir.probe("manifest")? != Some(stamp) || dir.probe("manifest.new")?.is_some() {
            return Err(changed("save manifest changed before recovery handoff"));
        }
        Ok(record)
    }
    pub(super) fn write(&self, dir: &Dir, record: &Manifest) -> io::Result<()> {
        let data = encode_manifest(record)?;
        let previous = dir.probe("manifest")?;
        let mut file = dir.reserve_file("manifest.new")?;
        let result = (|| {
            let created = dir.bound("manifest.new", &file)?;
            if created.len != 0 { return Err(changed("new save manifest is not empty")); }
            file.write_all(&data)?;
            file.sync_all()?;
            let written = dir.bound("manifest.new", &file)?;
            if !written.same_object(created) || written.len != data.len() as u64 ||
                read_regular(dir, "manifest.new", MAX_STATE)?.as_deref() != Some(data.as_slice()) ||
                dir.bound("manifest.new", &file)? != written {
                return Err(changed("save journal bytes changed during write"));
            }
            Ok(written)
        })();
        let stamp = finish(result, close_file(file))?;
        if dir.probe("manifest.new")? != Some(stamp) || dir.probe("manifest")? != previous {
            return Err(changed("save journal authority changed before publication"));
        }
        dir.move_to("manifest.new", dir, "manifest", true)?;
        let published = dir.probe("manifest")?.ok_or_else(|| changed("published save manifest disappeared"))?;
        if !published.same_object(stamp) || published.len != stamp.len || dir.probe("manifest.new")?.is_some() ||
            read_regular(dir, "manifest", MAX_STATE)?.as_deref() != Some(data.as_slice()) ||
            dir.probe("manifest")? != Some(published) {
            return Err(changed("saved manifest changed after replacement"));
        }
        dir.sync()?;
        if dir.probe("manifest")? != Some(published) || dir.probe("manifest.new")?.is_some() {
            return Err(changed("saved manifest changed across publication barrier"));
        }
        Ok(())
    }
}
