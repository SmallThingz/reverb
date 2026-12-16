//! Exact-preimage selection for cleanup and verified staging. A cursor has no
//! write access to the live journal. The host publishes only a successful plan.
use super::*;
const ID: i32 = 0;
const PUBLISHED: i32 = 1;
const FIRST: i32 = 2;
const REMOVE: i32 = 3;
const JOB: i32 = 4;
const RECOVER: i32 = 5;
const RETIRE: i32 = 6;
const COPY_TOKEN: i32 = 7;

struct Query {
    op: i32,
    cursor: Object,
    key: Object,
    storage: i32,
    bytes: i64,
    hash: Object,
    file: Object,
    provider: Object,
}

enum Row {
    Keep,
    Skip,
    Found { legacy: bool, name: Object },
}

impl Reader {
    unsafe fn ok(&self) -> Option<()> {
        (((**self.env).exception_check)(self.env) == 0).then_some(())
    }

    unsafe fn same(&self, a: Object, b: Object) -> Option<bool> {
        if a.is_null() || b.is_null() {
            return Some(false);
        }
        utf16(self.env, a, |first| utf16(self.env, b, |last| first == last))?
    }

    unsafe fn update(&self, method: Object, cursor: Object, item: Object) -> Option<()> {
        ((**self.env).call_void_a)(self.env, self.owner, method, [obj(cursor), obj(item)].as_ptr());
        self.ok()
    }

    unsafe fn decide(&self, q: &Query, text: &[u16]) -> Option<Row> {
        use Row::*;
        let retain = |yes| if yes { Keep } else { Skip };
        if matches!(q.op, ID | PUBLISHED) {
            let hint = self.output(text, SUPPRESSION).unwrap_or(null_mut());
            self.ok()?;
            let selected = self.same(hint, q.key)?;
            if q.op == ID || !selected {
                return Some(retain(q.op != ID || selected));
            }
        }
        let o = self.decode(text, !matches!(q.op, PUBLISHED | FIRST));
        self.ok()?;
        let Some(o) = o else {
            // A malformed v4 with this recoverable job cannot silently lose its receipt.
            if q.op == JOB {
                let hint = self.output(text, JOB_HINT).unwrap_or(null_mut());
                self.ok()?;
                if self.same(hint, q.key)? {
                    return None;
                }
            }
            return match q.op {
                PUBLISHED => None,
                FIRST | RECOVER => Some(Skip),
                _ => Some(Keep),
            };
        };
        let digest = || Some(q.storage == o.storage && q.bytes == o.bytes && self.same(o.hash, q.hash)?);
        if q.op == JOB {
            return if !self.same(o.job, q.key)? {
                Some(Keep)
            } else {
                digest()?.then_some(Skip)
            };
        }
        if q.op == PUBLISHED {
            return (o.file.is_null() && o.provider.is_null() && digest()?).then_some(Skip);
        }
        let removing = matches!(q.op, REMOVE | RETIRE);
        if q.storage != o.storage || !self.same(o.id, q.key)? {
            return Some(retain(removing));
        }
        if q.op == RETIRE {
            if !o.job.is_null() {
                return Some(Keep);
            }
            let listed = self
                .check(
                    c"listed",
                    c"(Lapp/smallthingz/reverb/StorageReceipts$Selection;Ljava/lang/String;)Z",
                    &[obj(q.cursor), obj(self.raw)],
                )
                .is_some();
            self.ok()?;
            if listed {
                return Some(Skip);
            }
        }
        if !digest()? {
            return Some(retain(removing));
        }
        let exact = match_proof(
            self.env, self.owner, q.storage, 1, 0, o.file, o.provider, q.file, q.provider,
        ) == EXACT;
        self.ok()?;
        if q.op != RECOVER {
            return Some(retain(removing != exact));
        }

        // Legacy migration requires a current MediaStore revision, matching
        // payload, and the exact bytes of a supported historical writer.
        if !exact {
            if q.storage != 3
                || o.provider.is_null()
                || q.provider.is_null()
                || !utf16(self.env, o.provider, |a| {
                    utf16(self.env, q.provider, |b| crate::provider_identity::compare(3, a, b))
                })??
            {
                return Some(Skip);
            }
            let record = self.construct(&o, true)?;
            let canonical = self
                .check(
                    c"canonicalLegacyStagingMarker",
                    c"(Ljava/lang/String;Lapp/smallthingz/reverb/VerifiedExportStagingRecord;Ljava/lang/String;)Z",
                    &[obj(self.raw), obj(record), obj(q.provider)],
                )
                .is_some();
            self.ok()?;
            if !canonical {
                return Some(Skip);
            }
        }
        // A durable job always owns its own rename and publication transaction.
        o.job.is_null().then_some(Found {
            legacy: !exact,
            name: o.name,
        })
    }

    unsafe fn copy_token_row(&self, key: &[u16; 36]) -> Option<Row> {
        const PREFIX: usize = 40; // "v1|" + canonical UUID + "|"
        let j = &**self.env;
        if (j.get_string_length)(self.env, self.raw) < PREFIX as i32 {
            return Some(Row::Skip);
        }
        let mut prefix = [0u16; PREFIX];
        (j.get_string_region)(self.env, self.raw, 0, PREFIX as i32, prefix.as_mut_ptr());
        self.ok()?;
        if prefix[..3] != [118, 49, 124] || prefix[3..39] != key[..] || prefix[39] != 124 {
            return Some(Row::Skip);
        }
        // The prefix is a reject filter, never a receipt. Even the first exact
        // prefix must pass the original full grammar, scope and phase proof.
        let valid = utf16(self.env, self.raw, |raw| self.copy(raw).is_some())?;
        self.ok()?;
        Some(if valid { Row::Keep } else { Row::Skip })
    }

    unsafe fn scan(&mut self, q: &Query) -> Option<()> {
        let key: Option<[u16; 36]> = if q.op == COPY_TOKEN {
            let raw = utf16(self.env, q.key, |s| if uuid(s) { s.try_into().ok() } else { None })?;
            if raw.is_none() {
                return Some(()); // No valid FILE receipt can have a noncanonical token.
            }
            raw
        } else {
            None
        };
        if q.op == JOB
            && (q.bytes <= 0 || !utf16(self.env, q.key, uuid)? || !utf16(self.env, q.hash, |s| s.len() == 64)?)
        {
            return None;
        }
        let next = self.method(
            c"next",
            c"(Lapp/smallthingz/reverb/StorageReceipts$Selection;)Ljava/lang/String;",
        )?;
        let retain = self.method(
            c"retain",
            c"(Lapp/smallthingz/reverb/StorageReceipts$Selection;Ljava/lang/String;)V",
        )?;
        let j = &**self.env;
        let mut found = false;
        let mut upgraded = false;
        let mut conflict = false;
        let mut first: Object = null_mut();
        loop {
            // Only one row's temporary strings are live; the first unambiguous
            // basename may escape to the invocation's outer local frame.
            if (j.push_local_frame)(self.env, 20) != 0 {
                return None;
            }
            let mut keep_name = null_mut();
            let result = (|| {
                self.raw = self.call(next, &[obj(q.cursor)])?;
                if self.raw.is_null() {
                    return Some(false);
                }
                let decision = if let Some(key) = &key {
                    self.copy_token_row(key)?
                } else {
                    utf16(self.env, self.raw, |s| self.decide(q, s))??
                };
                match decision {
                    Row::Keep => {
                        self.update(retain, q.cursor, self.raw)?;
                        if matches!(q.op, FIRST | COPY_TOKEN) {
                            return Some(false);
                        }
                    }
                    Row::Skip => {}
                    Row::Found { legacy, name } => {
                        found = true;
                        if legacy {
                            upgraded = true;
                            self.update(retain, q.cursor, self.raw)?;
                        }
                        if !name.is_null() {
                            if first.is_null() {
                                keep_name = name;
                            } else if !self.same(first, name)? {
                                conflict = true;
                            }
                        }
                    }
                }
                Some(true)
            })();
            let promoted = (j.pop_local_frame)(self.env, keep_name);
            if !keep_name.is_null() {
                if promoted.is_null() {
                    return None;
                }
                first = promoted;
            }
            if !result? {
                break;
            }
        }
        if q.op == RECOVER {
            if !found || (upgraded && conflict) {
                return None;
            }
            if !conflict && !first.is_null() {
                self.update(
                    self.method(
                        c"resolve",
                        c"(Lapp/smallthingz/reverb/StorageReceipts$Selection;Ljava/lang/String;)V",
                    )?,
                    q.cursor,
                    first,
                )?;
            }
        }
        Some(())
    }
}

#[export_name = "Java_app_smallthingz_reverb_StorageReceipts_scan"]
unsafe extern "system" fn scan(
    env: Env,
    owner: Object,
    op: i32,
    cursor: Object,
    key: Object,
    storage: i32,
    bytes: i64,
    hash: Object,
    file: Object,
    provider: Object,
) -> u8 {
    if !(ID..=COPY_TOKEN).contains(&op) || owner.is_null() || cursor.is_null() || key.is_null() {
        return 0;
    }
    if !matches!(op, ID | COPY_TOKEN) && (hash.is_null() || !(1..=3).contains(&storage)) {
        return 0;
    }
    let Some(mut reader) = Reader::new(env, owner, null_mut()) else {
        return 0;
    };
    u8::from(
        reader
            .scan(&Query {
                op,
                cursor,
                key,
                storage,
                bytes,
                hash,
                file,
                provider,
            })
            .is_some(),
    )
}
