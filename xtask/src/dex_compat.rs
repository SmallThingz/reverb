//! Data-only readers for the released saved-state wire classes. All behavior is
//! emitted here; there is no Compose/Kotlin runtime or compatibility JNI library.

use crate::dex::{
    ClassSpec, CodeSpec, FieldRef, FieldSpec, Indices, MethodRef, MethodSpec, NestedSpec,
    Reference::{Field, Method, String as Literal, Type},
    BRIDGE, CONSTRUCTOR, ENUM, FINAL, PRIVATE, PUBLIC, STATIC, SYNTHETIC,
};
use crate::{fail, Result};

const OBJECT: &str = "Ljava/lang/Object;";
const ENUM_BASE: &str = "Ljava/lang/Enum;";
const SERVICE: &str = "Lapp/smallthingz/reverb/ReverbService;";
const SLOT: &str = "Lapp/smallthingz/reverb/ReverbService$BufferSlot;";
const SLOTS: &str = "[Lapp/smallthingz/reverb/ReverbService$BufferSlot;";
const PARCEL: &str = "Landroid/os/Parcel;";
const PARCELABLE: &str = "Landroid/os/Parcelable;";
const CREATOR: &str = "Landroid/os/Parcelable$Creator;";
const LOADER_CREATOR: &str = "Landroid/os/Parcelable$ClassLoaderCreator;";
const STATE: &str = "Landroidx/compose/runtime/ParcelableSnapshotMutableState;";
const STATE_ARRAY: &str = "[Landroidx/compose/runtime/ParcelableSnapshotMutableState;";
const STATE_CREATOR: &str = "Landroidx/compose/runtime/ParcelableSnapshotMutableState$LegacyCreator;";
const INT: &str = "Landroidx/compose/runtime/ParcelableSnapshotMutableIntState;";
const INT_ARRAY: &str = "[Landroidx/compose/runtime/ParcelableSnapshotMutableIntState;";
const INT_CREATOR: &str = "Landroidx/compose/runtime/ParcelableSnapshotMutableIntState$LegacyCreator;";

pub(crate) const NESTED: &[NestedSpec] = &[
    NestedSpec { inner: STATE_CREATOR, outer: STATE, name: "LegacyCreator", flags: PUBLIC | STATIC | FINAL },
    NestedSpec { inner: INT_CREATOR, outer: INT, name: "LegacyCreator", flags: PUBLIC | STATIC | FINAL },
    NestedSpec { inner: SLOT, outer: SERVICE, name: "BufferSlot", flags: PUBLIC | STATIC | FINAL | ENUM },
];

const fn method(owner: &'static str, name: &'static str, signature: &'static str) -> MethodRef {
    MethodRef { owner, name, signature }
}
const fn field(owner: &'static str, name: &'static str, ty: &'static str) -> FieldRef {
    FieldRef { owner, name, ty }
}
const fn member(field: FieldRef, flags: u32) -> FieldSpec {
    FieldSpec { name: field.name, ty: field.ty, flags }
}
const fn define(name: &'static str, signature: &'static str, flags: u32, code: Option<CodeSpec>) -> MethodSpec {
    MethodSpec { name, signature, flags, code }
}

macro_rules! body {
    ($registers:literal, $ins:literal, $outs:literal, [$($reference:expr),* $(,)?], |$ids:ident, $out:ident| $code:block) => {
        Some(CodeSpec {
            registers: $registers, ins: $ins, outs: $outs,
            refs: &[$($reference),*], emit: |$ids, $out| $code,
        })
    };
}

// The generated helpers only use low registers, and no wide arguments.
fn invoke(ids: &Indices<'_>, out: &mut Vec<u16>, op: u16, method: MethodRef, regs: &[u16]) -> Result<()> {
    if regs.len() > 4 || regs.iter().any(|&r| r > 15) {
        return Err(fail("legacy DEX invoke exceeds its 35c register encoding"));
    }
    let args = regs.iter().enumerate().fold(0, |word, (i, r)| word | (*r << (4 * i)));
    out.extend([op | ((regs.len() as u16) << 12), ids.method(method)?, args]);
    Ok(())
}
const VIRTUAL: u16 = 0x6e;
const DIRECT: u16 = 0x70;
const CALL_STATIC: u16 = 0x71;
const RETURN_VOID: u16 = 0x000e;
const RETURN_V0: u16 = 0x000f;
const RETURN_OBJECT_V0: u16 = 0x0011;

fn op21c(out: &mut Vec<u16>, op: u16, a: u16, index: u16) {
    out.extend([op | (a << 8), index]);
}
fn op22c(out: &mut Vec<u16>, op: u16, a: u16, b: u16, index: u16) {
    out.extend([op | (a << 8) | (b << 12), index]);
}
fn small_int(out: &mut Vec<u16>, register: u16, value: u16) {
    out.push(0x12 | (register << 8) | (value << 12)); // const/4, literals here are 0..=2
}
fn literal(ids: &Indices<'_>, out: &mut Vec<u16>, reg: u16, text: &str) -> Result<()> {
    let index = ids.string(text)?;
    out.extend([0x1b | (reg << 8), index as u16, (index >> 16) as u16]); // const-string/jumbo
    Ok(())
}
fn patch_branch(out: &mut [u16], at: usize, target: usize) -> Result<()> {
    out[at + 1] = i16::try_from(target as isize - at as isize)
        .map_err(|_| fail("legacy DEX branch exceeds its 16-bit displacement"))? as u16;
    Ok(())
}

const OBJECT_INIT: MethodRef = method(OBJECT, "<init>", "()V");
const GET_CLASS: MethodRef = method(OBJECT, "getClass", "()Ljava/lang/Class;");
const GET_LOADER: MethodRef = method("Ljava/lang/Class;", "getClassLoader", "()Ljava/lang/ClassLoader;");
const INTEGER_TEXT: MethodRef = method("Ljava/lang/Integer;", "toString", "(I)Ljava/lang/String;");
const CONCAT: MethodRef = method("Ljava/lang/String;", "concat", "(Ljava/lang/String;)Ljava/lang/String;");
const ILLEGAL_STATE: &str = "Ljava/lang/IllegalStateException;";
const ILLEGAL_STATE_INIT: MethodRef = method(ILLEGAL_STATE, "<init>", "(Ljava/lang/String;)V");
const POLICY_PREFIX: &str = "Unsupported MutableState policy ";
const POLICY_SUFFIX: &str = " was restored";

const READ_INT: MethodRef = method(PARCEL, "readInt", "()I");
const WRITE_INT: MethodRef = method(PARCEL, "writeInt", "(I)V");
const READ_VALUE: MethodRef = method(PARCEL, "readValue", "(Ljava/lang/ClassLoader;)Ljava/lang/Object;");
const WRITE_VALUE: MethodRef = method(PARCEL, "writeValue", "(Ljava/lang/Object;)V");

const STATE_INIT: MethodRef = method(STATE, "<init>", "(Ljava/lang/Object;I)V");
const STATE_CREATOR_INIT: MethodRef = method(STATE_CREATOR, "<init>", "()V");
const STATE_CREATOR_FIELD: FieldRef = field(STATE, "CREATOR", LOADER_CREATOR);
const STATE_VALUE: FieldRef = field(STATE, "savedValue", OBJECT);
const STATE_POLICY: FieldRef = field(STATE, "savedPolicy", "I");
const STATE_CREATE: MethodRef = method(STATE_CREATOR, "createFromParcel",
    "(Landroid/os/Parcel;)Landroidx/compose/runtime/ParcelableSnapshotMutableState;");
const STATE_CREATE_LOADER: MethodRef = method(STATE_CREATOR, "createFromParcel",
    "(Landroid/os/Parcel;Ljava/lang/ClassLoader;)Landroidx/compose/runtime/ParcelableSnapshotMutableState;");
const STATE_NEW_ARRAY: MethodRef = method(STATE_CREATOR, "newArray",
    "(I)[Landroidx/compose/runtime/ParcelableSnapshotMutableState;");

const INT_INIT: MethodRef = method(INT, "<init>", "(I)V");
const INT_CREATOR_INIT: MethodRef = method(INT_CREATOR, "<init>", "()V");
const INT_CREATOR_FIELD: FieldRef = field(INT, "CREATOR", CREATOR);
const INT_VALUE: FieldRef = field(INT, "savedValue", "I");
const INT_CREATE: MethodRef = method(INT_CREATOR, "createFromParcel",
    "(Landroid/os/Parcel;)Landroidx/compose/runtime/ParcelableSnapshotMutableIntState;");
const INT_NEW_ARRAY: MethodRef = method(INT_CREATOR, "newArray",
    "(I)[Landroidx/compose/runtime/ParcelableSnapshotMutableIntState;");

const NO_CONTENTS: MethodSpec = define("describeContents", "()I", PUBLIC,
    body!(1, 1, 0, [], |_ids, out| {
        small_int(out, 0, 0);
        out.push(RETURN_V0);
        Ok(())
    }));
const CREATOR_INIT: MethodSpec = define("<init>", "()V", PUBLIC | CONSTRUCTOR,
    body!(1, 1, 1, [Method(OBJECT_INIT)], |ids, out| {
        invoke(ids, out, DIRECT, OBJECT_INIT, &[0])?;
        out.push(RETURN_VOID);
        Ok(())
    }));

macro_rules! install_creator {
    ($creator:ident, $init:ident, $field:ident) => {
        define("<clinit>", "()V", STATIC | CONSTRUCTOR,
            body!(1, 0, 1, [Type($creator), Method($init), Field($field)], |ids, out| {
                op21c(out, 0x22, 0, ids.ty($creator)?); // new-instance
                invoke(ids, out, DIRECT, $init, &[0])?;
                op21c(out, 0x69, 0, ids.field($field)?); // sput-object
                out.push(RETURN_VOID);
                Ok(())
            }))
    };
}
macro_rules! bridge_method {
    ($method:ident, $erased:literal, $words:literal, [$($reg:literal),+]) => {
        define($method.name, $erased, PUBLIC | BRIDGE | SYNTHETIC,
            body!($words, $words, $words, [Method($method)], |ids, out| {
                invoke(ids, out, VIRTUAL, $method, &[$($reg),+])?;
                out.extend([0x000c, RETURN_OBJECT_V0]); // move-result-object v0
                Ok(())
            }))
    };
}
macro_rules! array_method {
    ($method:ident, $array:ident) => {
        define($method.name, $method.signature, PUBLIC,
            body!(2, 2, 0, [Type($array)], |ids, out| {
                op22c(out, 0x23, 0, 1, ids.ty($array)?); // new-array v0, v1 (size)
                out.push(RETURN_OBJECT_V0);
                Ok(())
            }))
    };
}

const STATE_METHODS: &[MethodSpec] = &[
    define("<init>", STATE_INIT.signature, PUBLIC | CONSTRUCTOR,
        body!(5, 3, 2, [
            Method(OBJECT_INIT), Field(STATE_VALUE), Field(STATE_POLICY),
            Method(INTEGER_TEXT), Method(CONCAT), Type(ILLEGAL_STATE), Method(ILLEGAL_STATE_INIT),
            Literal(POLICY_PREFIX), Literal(POLICY_SUFFIX),
        ], |ids, out| {
            // v2=this, v3=value, v4=policy; v0/v1 are locals.
            invoke(ids, out, DIRECT, OBJECT_INIT, &[2])?;
            let low = out.len();
            out.extend([0x043a, 0]); // if-ltz v4
            small_int(out, 0, 2);
            let high = out.len();
            out.extend([0x0436, 0]); // if-gt v4, v0
            op22c(out, 0x5b, 3, 2, ids.field(STATE_VALUE)?); // iput-object
            op22c(out, 0x59, 4, 2, ids.field(STATE_POLICY)?); // iput
            out.push(RETURN_VOID);
            let invalid = out.len();
            patch_branch(out, low, invalid)?;
            patch_branch(out, high, invalid)?;
            invoke(ids, out, CALL_STATIC, INTEGER_TEXT, &[4])?;
            out.push(0x000c);
            literal(ids, out, 1, POLICY_PREFIX)?;
            invoke(ids, out, VIRTUAL, CONCAT, &[1, 0])?;
            out.push(0x000c);
            literal(ids, out, 1, POLICY_SUFFIX)?;
            invoke(ids, out, VIRTUAL, CONCAT, &[0, 1])?;
            out.push(0x000c);
            op21c(out, 0x22, 1, ids.ty(ILLEGAL_STATE)?);
            invoke(ids, out, DIRECT, ILLEGAL_STATE_INIT, &[1, 0])?;
            out.push(0x0127); // throw v1
            Ok(())
        })),
    install_creator!(STATE_CREATOR, STATE_CREATOR_INIT, STATE_CREATOR_FIELD),
    define("getSavedValue", "()Ljava/lang/Object;", PUBLIC,
        body!(1, 1, 0, [Field(STATE_VALUE)], |ids, out| {
            op22c(out, 0x54, 0, 0, ids.field(STATE_VALUE)?); // iget-object
            out.push(RETURN_OBJECT_V0);
            Ok(())
        })),
    NO_CONTENTS,
    define("writeToParcel", "(Landroid/os/Parcel;I)V", PUBLIC,
        body!(4, 3, 2, [Field(STATE_VALUE), Field(STATE_POLICY), Method(WRITE_VALUE), Method(WRITE_INT)], |ids, out| {
            // v1=this, v2=parcel, v3=flags (not consumed by Parcel.writeValue).
            op22c(out, 0x54, 0, 1, ids.field(STATE_VALUE)?);
            invoke(ids, out, VIRTUAL, WRITE_VALUE, &[2, 0])?;
            op22c(out, 0x52, 0, 1, ids.field(STATE_POLICY)?); // iget
            invoke(ids, out, VIRTUAL, WRITE_INT, &[2, 0])?;
            out.push(RETURN_VOID);
            Ok(())
        })),
];

const STATE_CREATOR_METHODS: &[MethodSpec] = &[
    CREATOR_INIT,
    define(STATE_CREATE_LOADER.name, STATE_CREATE_LOADER.signature, PUBLIC,
        body!(6, 3, 3, [Method(GET_CLASS), Method(GET_LOADER), Method(READ_VALUE),
            Method(READ_INT), Type(STATE), Method(STATE_INIT)], |ids, out| {
            // v3=this, v4=parcel, v5=provided (or defining) loader.
            let nonnull = out.len();
            out.extend([0x0539, 0]); // if-nez v5
            invoke(ids, out, VIRTUAL, GET_CLASS, &[3])?;
            out.push(0x050c);
            invoke(ids, out, VIRTUAL, GET_LOADER, &[5])?;
            out.push(0x050c);
            let read = out.len();
            patch_branch(out, nonnull, read)?;
            invoke(ids, out, VIRTUAL, READ_VALUE, &[4, 5])?;
            out.push(0x010c); // move-result-object v1: savedValue
            invoke(ids, out, VIRTUAL, READ_INT, &[4])?;
            out.push(0x020a); // move-result v2: savedPolicy
            op21c(out, 0x22, 0, ids.ty(STATE)?);
            invoke(ids, out, DIRECT, STATE_INIT, &[0, 1, 2])?;
            out.push(RETURN_OBJECT_V0);
            Ok(())
        })),
    define(STATE_CREATE.name, STATE_CREATE.signature, PUBLIC,
        body!(3, 2, 3, [Method(STATE_CREATE_LOADER)], |ids, out| {
            small_int(out, 0, 0); // null ClassLoader; the two-argument overload resolves fallback
            invoke(ids, out, VIRTUAL, STATE_CREATE_LOADER, &[1, 2, 0])?;
            out.extend([0x000c, RETURN_OBJECT_V0]);
            Ok(())
        })),
    array_method!(STATE_NEW_ARRAY, STATE_ARRAY),
    bridge_method!(STATE_CREATE, "(Landroid/os/Parcel;)Ljava/lang/Object;", 2, [0, 1]),
    bridge_method!(STATE_CREATE_LOADER, "(Landroid/os/Parcel;Ljava/lang/ClassLoader;)Ljava/lang/Object;", 3, [0, 1, 2]),
    bridge_method!(STATE_NEW_ARRAY, "(I)[Ljava/lang/Object;", 2, [0, 1]),
];

const INT_METHODS: &[MethodSpec] = &[
    define("<init>", INT_INIT.signature, PUBLIC | CONSTRUCTOR,
        body!(2, 2, 1, [Method(OBJECT_INIT), Field(INT_VALUE)], |ids, out| {
            invoke(ids, out, DIRECT, OBJECT_INIT, &[0])?;
            op22c(out, 0x59, 1, 0, ids.field(INT_VALUE)?);
            out.push(RETURN_VOID);
            Ok(())
        })),
    install_creator!(INT_CREATOR, INT_CREATOR_INIT, INT_CREATOR_FIELD),
    define("getSavedValue", "()I", PUBLIC,
        body!(1, 1, 0, [Field(INT_VALUE)], |ids, out| {
            op22c(out, 0x52, 0, 0, ids.field(INT_VALUE)?);
            out.push(RETURN_V0);
            Ok(())
        })),
    NO_CONTENTS,
    define("writeToParcel", "(Landroid/os/Parcel;I)V", PUBLIC,
        body!(4, 3, 2, [Field(INT_VALUE), Method(WRITE_INT)], |ids, out| {
            op22c(out, 0x52, 0, 1, ids.field(INT_VALUE)?);
            invoke(ids, out, VIRTUAL, WRITE_INT, &[2, 0])?;
            out.push(RETURN_VOID);
            Ok(())
        })),
];

const INT_CREATOR_METHODS: &[MethodSpec] = &[
    CREATOR_INIT,
    define(INT_CREATE.name, INT_CREATE.signature, PUBLIC,
        body!(4, 2, 2, [Method(READ_INT), Type(INT), Method(INT_INIT)], |ids, out| {
            invoke(ids, out, VIRTUAL, READ_INT, &[3])?; // v2=this, v3=parcel
            out.push(0x010a);
            op21c(out, 0x22, 0, ids.ty(INT)?);
            invoke(ids, out, DIRECT, INT_INIT, &[0, 1])?;
            out.push(RETURN_OBJECT_V0);
            Ok(())
        })),
    array_method!(INT_NEW_ARRAY, INT_ARRAY),
    bridge_method!(INT_CREATE, "(Landroid/os/Parcel;)Ljava/lang/Object;", 2, [0, 1]),
    bridge_method!(INT_NEW_ARRAY, "(I)[Ljava/lang/Object;", 2, [0, 1]),
];

const ONE: FieldRef = field(SLOT, "ONE_SHOT", SLOT);
const LOOPING: FieldRef = field(SLOT, "LOOPING", SLOT);
const VALUES: FieldRef = field(SLOT, "$VALUES", SLOTS);
const STORAGE: FieldRef = field(SLOT, "storageCode", "B");
const ENUM_INIT: MethodRef = method(ENUM_BASE, "<init>", "(Ljava/lang/String;I)V");
const SLOT_INIT: MethodRef = method(SLOT, "<init>", "(Ljava/lang/String;IB)V");
const CLONE: MethodRef = method(SLOTS, "clone", "()Ljava/lang/Object;");
const VALUE_OF: MethodRef = method(ENUM_BASE, "valueOf", "(Ljava/lang/Class;Ljava/lang/String;)Ljava/lang/Enum;");

const SLOT_METHODS: &[MethodSpec] = &[
    define("<init>", SLOT_INIT.signature, PRIVATE | CONSTRUCTOR,
        body!(4, 4, 3, [Method(ENUM_INIT), Field(STORAGE)], |ids, out| {
            invoke(ids, out, DIRECT, ENUM_INIT, &[0, 1, 2])?;
            op22c(out, 0x5d, 3, 0, ids.field(STORAGE)?); // iput-byte
            out.push(RETURN_VOID);
            Ok(())
        })),
    define("<clinit>", "()V", STATIC | CONSTRUCTOR,
        body!(4, 0, 4, [
            Type(SLOT), Type(SLOTS), Method(SLOT_INIT), Field(ONE), Field(LOOPING), Field(VALUES),
            Literal(ONE.name), Literal(LOOPING.name),
        ], |ids, out| {
            for (ordinal, slot) in [(0, ONE), (1, LOOPING)] {
                op21c(out, 0x22, ordinal, ids.ty(SLOT)?);
                literal(ids, out, 2, slot.name)?;
                small_int(out, 3, ordinal); // ordinal and released storage code coincide
                invoke(ids, out, DIRECT, SLOT_INIT, &[ordinal, 2, 3, 3])?;
                op21c(out, 0x69, ordinal, ids.field(slot)?);
            }
            small_int(out, 2, 2);
            op22c(out, 0x23, 2, 2, ids.ty(SLOTS)?);
            small_int(out, 3, 0);
            out.extend([0x004d, 0x0302]); // aput-object v0, v2, v3
            small_int(out, 3, 1);
            out.extend([0x014d, 0x0302]); // aput-object v1, v2, v3
            op21c(out, 0x69, 2, ids.field(VALUES)?);
            out.push(RETURN_VOID);
            Ok(())
        })),
    define("values", "()[Lapp/smallthingz/reverb/ReverbService$BufferSlot;", PUBLIC | STATIC,
        body!(1, 0, 1, [Field(VALUES), Method(CLONE), Type(SLOTS)], |ids, out| {
            op21c(out, 0x62, 0, ids.field(VALUES)?); // sget-object
            invoke(ids, out, VIRTUAL, CLONE, &[0])?;
            out.push(0x000c);
            op21c(out, 0x1f, 0, ids.ty(SLOTS)?); // check-cast
            out.push(RETURN_OBJECT_V0);
            Ok(())
        })),
    define("valueOf", "(Ljava/lang/String;)Lapp/smallthingz/reverb/ReverbService$BufferSlot;", PUBLIC | STATIC,
        body!(2, 1, 2, [Type(SLOT), Method(VALUE_OF)], |ids, out| {
            op21c(out, 0x1c, 0, ids.ty(SLOT)?); // const-class
            invoke(ids, out, CALL_STATIC, VALUE_OF, &[0, 1])?;
            out.push(0x000c);
            op21c(out, 0x1f, 0, ids.ty(SLOT)?);
            out.push(RETURN_OBJECT_V0);
            Ok(())
        })),
    define("getStorageCode", "()B", PUBLIC | FINAL,
        body!(1, 1, 0, [Field(STORAGE)], |ids, out| {
            op22c(out, 0x56, 0, 0, ids.field(STORAGE)?); // iget-byte
            out.push(RETURN_V0);
            Ok(())
        })),
];

pub(crate) const CLASSES: &[ClassSpec] = &[
    ClassSpec {
        descriptor: STATE, parent: OBJECT, interfaces: &[PARCELABLE], flags: PUBLIC | FINAL,
        fields: &[
            member(STATE_CREATOR_FIELD, PUBLIC | STATIC | FINAL),
            member(STATE_VALUE, PRIVATE | FINAL), member(STATE_POLICY, PRIVATE | FINAL),
        ],
        methods: STATE_METHODS,
    },
    ClassSpec {
        descriptor: STATE_CREATOR, parent: OBJECT, interfaces: &[LOADER_CREATOR], flags: PUBLIC | FINAL,
        fields: &[], methods: STATE_CREATOR_METHODS,
    },
    ClassSpec {
        descriptor: INT, parent: OBJECT, interfaces: &[PARCELABLE], flags: PUBLIC | FINAL,
        fields: &[member(INT_CREATOR_FIELD, PUBLIC | STATIC | FINAL), member(INT_VALUE, PRIVATE | FINAL)],
        methods: INT_METHODS,
    },
    ClassSpec {
        descriptor: INT_CREATOR, parent: OBJECT, interfaces: &[CREATOR], flags: PUBLIC | FINAL,
        fields: &[], methods: INT_CREATOR_METHODS,
    },
    ClassSpec {
        descriptor: SLOT, parent: ENUM_BASE, interfaces: &[], flags: PUBLIC | FINAL | ENUM,
        fields: &[
            member(ONE, PUBLIC | STATIC | FINAL | ENUM), member(LOOPING, PUBLIC | STATIC | FINAL | ENUM),
            member(VALUES, PRIVATE | STATIC | FINAL | SYNTHETIC), member(STORAGE, PRIVATE | FINAL),
        ],
        methods: SLOT_METHODS,
    },
];
