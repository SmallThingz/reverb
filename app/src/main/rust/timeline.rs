//! Reconcile a validated RVIX projection with opened RVCHs. No descriptor,
//! JNI pin, or native allocation survives a callback. Only partition() may
//! consume the private scan; publish() runs once after all preservation.
use super::{reverb_writer_order, u32le, Env, Object, Value, HEADER, MAX_INDEX_BYTES, ROW};
use core::ptr;

const TILE: usize = 128;
const FACT: usize = ROW + 1; // missing, explained, or present + projected geometry

#[derive(Default)]
struct Plan {
    indexed: bool,
    generation: i64,
    next: u32,
    gaps: i32,
}

unsafe fn validate(env: Env, owner: Object, evidence: Object, index: Object, scratch: Object) -> Option<Plan> {
    if index.is_null() {
        return Some(Plan::default());
    }
    let j = &**env;
    let bytes = (j.get_array_length)(env, index);
    if bytes < HEADER as i32 || bytes > MAX_INDEX_BYTES || (bytes as usize - HEADER) % ROW != 0 {
        return None;
    }
    let count = (bytes as usize - HEADER) / ROW;
    let mut rows = [0u8; ROW * TILE];
    let mut facts = [0u8; FACT * TILE];
    (j.get_byte_region)(env, index, 0, HEADER as i32, rows.as_mut_ptr().cast());
    if (j.exception_check)(env) != 0 {
        return None;
    }
    let mut plan = Plan {
        indexed: true,
        generation: i64::from_le_bytes(rows[..8].try_into().ok()?),
        next: u32le(&rows, 8),
        gaps: 0,
    };
    if count == 0 { return Some(plan); }
    let tile = (j.new_int_array)(env, TILE as i32);
    if tile.is_null() { return None; }
    let mut keys = [0i32; TILE];
    let mut seen = false;
    let mut pending = 0;
    for start in (0..count).step_by(TILE) {
        let n = TILE.min(count - start);
        (j.get_byte_region)(
            env,
            index,
            (HEADER + start * ROW) as i32,
            (n * ROW) as i32,
            rows.as_mut_ptr().cast(),
        );
        if (j.exception_check)(env) != 0 {
            return None;
        }
        for (i, expected) in rows.chunks_exact(ROW).take(n).enumerate() {
            keys[i] = u32le(expected, 0) as i32;
        }
        (j.set_int_region)(env, tile, 0, n as i32, keys.as_ptr());
        if (j.exception_check)(env) != 0 { return None; }
        let args = [Value { object: tile }, Value { object: scratch }, Value { int: n as i32 }];
        (j.call_void_a)(env, owner, evidence, args.as_ptr());
        if (j.exception_check)(env) != 0 { return None; }
        (j.get_byte_region)(env, scratch, 0, (FACT * n) as i32, facts.as_mut_ptr().cast());
        if (j.exception_check)(env) != 0 { return None; }
        for (expected, observed) in rows.chunks_exact(ROW).zip(facts.chunks_exact(FACT)).take(n) {
            match observed[0] {
                0 => pending += i32::from(seen),
                1 => {}
                2 => {
                    if expected != &observed[1..] {
                        return Some(Plan::default());
                    }
                    // Only matching indexed audio closes a gap. An orphan tail
                    // cannot turn trailing missing entries into an incident.
                    plan.gaps += pending;
                    pending = 0;
                    seen = true;
                }
                _ => return None,
            }
        }
    }
    Some(plan)
}

unsafe fn order(env: Env, ids: Object, plan: &mut Plan) -> Option<i32> {
    let j = &**env;
    let count = (j.get_array_length)(env, ids);
    if count == 0 {
        return Some(0);
    }
    let data = (j.get_int_elements)(env, ids, ptr::null_mut());
    if data.is_null() {
        return None;
    }
    // This sort can be large; never hold a critical pin. Without a usable
    // index the entire ring is live, starting just after its largest gap.
    let origin = if plan.indexed { i64::from(plan.next) } else { -1 };
    let live = reverb_writer_order(data.cast(), count, origin);
    let ok = (0..=count).contains(&live) && (plan.indexed || count == live);
    if ok && live != 0 {
        plan.next = (*data.add(live as usize - 1) as u32).wrapping_add(1);
    }
    (j.release_int_elements)(env, ids, data, 0);
    ok.then_some(live)
}

pub(super) unsafe fn reconcile(env: Env, index: Object, owner: Object) -> Option<()> {
    let j = &**env;
    if owner.is_null() { return None; }
    let class = (j.get_object_class)(env, owner);
    if class.is_null() { return None; }
    let method = |name: &core::ffi::CStr, signature: &core::ffi::CStr| {
        let m = (j.get_method_id)(env, class, name.as_ptr(), signature.as_ptr());
        (!m.is_null()).then_some(m)
    };
    let evidence = method(c"evidence", c"([I[BI)V")?;
    let partition = method(c"partition", c"(Z)[I")?;
    let preserve = method(c"preserve", c"([III)V")?;
    let retired = method(c"retired", c"([B)I")?;
    let publish = method(c"publish", c"([IJI)V")?;
    let scratch = (j.new_byte_array)(env, (FACT * TILE) as i32);
    if scratch.is_null() { return None; }
    let mut plan = validate(env, owner, evidence, index, scratch)?;
    let flag = Value {
        int: i32::from_ne_bytes([u8::from(plan.indexed), 0, 0, 0]),
    };
    let ids = (j.call_object_method_a)(env, owner, partition, &flag);
    if (j.exception_check)(env) != 0 || ids.is_null() {
        return None;
    }
    let count = order(env, ids, &mut plan)?;
    if plan.indexed {
        let args = [Value { object: ids }, Value { int: count }, Value { int: plan.gaps }];
        (j.call_void_a)(env, owner, preserve, args.as_ptr());
        if (j.exception_check)(env) != 0 {
            return None;
        }
    }

    // Deferred retirements can survive the index. Measure every distance
    // from the same origin, excluding the opposite half of the ring.
    let mut advance = 0;
    let mut tail = [0u8; TILE * FACT];
    loop {
        let n = (j.call_int_a)(env, owner, retired, &Value { object: scratch });
        if (j.exception_check)(env) != 0 || n < 0 || n as usize > tail.len() / 4 {
            return None;
        }
        if n == 0 {
            break;
        }
        (j.get_byte_region)(env, scratch, 0, n * 4, tail.as_mut_ptr().cast());
        if (j.exception_check)(env) != 0 {
            return None;
        }
        for i in 0..n as usize {
            let distance = u32le(&tail, 4 * i).wrapping_sub(plan.next);
            if distance < 0x8000_0000 {
                advance = advance.max(distance + 1);
            }
        }
    }
    let args = [
        Value { object: ids },
        Value { long: plan.generation },
        Value {
            int: plan.next.wrapping_add(advance) as i32,
        },
    ];
    (j.call_void_a)(env, owner, publish, args.as_ptr());
    ((j.exception_check)(env) == 0).then_some(())
}

#[export_name = "Java_app_smallthingz_reverb_CaptureWriter_reconcile"]
unsafe extern "system" fn restore(env: Env, _: Object, index: Object, owner: Object) -> u8 {
    u8::from(reconcile(env, index, owner).is_some())
}
