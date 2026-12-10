//! Small, deterministic standard DEX writer for the generated JNI bridge only.
//! File format: https://source.android.com/docs/core/runtime/dex-format
//! Hosts the small JNI entrypoints and legacy process-restoration ABI.
use crate::components::{descriptor, Constructor, CLASSES, LIBRARY};
use crate::{fail, Result};
use sha1::{Digest, Sha1};
use std::collections::{BTreeMap, BTreeSet};

const HEADER: usize = 0x70;
pub(crate) const PUBLIC: u32 = 0x0001;
pub(crate) const PRIVATE: u32 = 0x0002;
pub(crate) const PROTECTED: u32 = 0x0004;
pub(crate) const STATIC: u32 = 0x0008;
pub(crate) const FINAL: u32 = 0x0010;
pub(crate) const BRIDGE: u32 = 0x0040;
pub(crate) const NATIVE: u32 = 0x0100;
pub(crate) const INTERFACE: u32 = 0x0200;
pub(crate) const ABSTRACT: u32 = 0x0400;
pub(crate) const SYNTHETIC: u32 = 0x1000;
pub(crate) const ENUM: u32 = 0x4000;
pub(crate) const CONSTRUCTOR: u32 = 0x10000;
const INIT: &str = "<init>";
const CLINIT: &str = "<clinit>";
const TOKEN: &str = "token";

pub(crate) struct ClassSpec {
    pub(crate) descriptor: &'static str,
    pub(crate) parent: &'static str,
    pub(crate) interfaces: &'static [&'static str],
    pub(crate) flags: u32,
    pub(crate) fields: &'static [FieldSpec],
    pub(crate) methods: &'static [MethodSpec],
}

pub(crate) struct NestedSpec {
    pub(crate) inner: &'static str,
    pub(crate) outer: &'static str,
    pub(crate) name: &'static str,
    pub(crate) flags: u32,
}

#[derive(Clone, Copy)]
pub(crate) struct FieldSpec {
    pub(crate) name: &'static str,
    pub(crate) ty: &'static str,
    pub(crate) flags: u32,
}

pub(crate) struct MethodSpec {
    pub(crate) name: &'static str,
    pub(crate) signature: &'static str,
    pub(crate) flags: u32,
    pub(crate) code: Option<CodeSpec>,
}

#[derive(Clone, Copy)]
pub(crate) struct CodeSpec {
    pub(crate) registers: u16,
    pub(crate) ins: u16,
    pub(crate) outs: u16,
    // All ID operands of the emitted instructions must be declared up front.
    pub(crate) refs: &'static [Reference],
    pub(crate) emit: fn(&Indices<'_>, &mut Vec<u16>) -> Result<()>,
}

pub(crate) enum Reference {
    String(&'static str),
    Type(&'static str),
    Field(FieldRef),
    Method(MethodRef),
}

#[derive(Clone, Copy)]
pub(crate) struct FieldRef {
    pub(crate) owner: &'static str,
    pub(crate) name: &'static str,
    pub(crate) ty: &'static str,
}

#[derive(Clone, Copy)]
pub(crate) struct MethodRef {
    pub(crate) owner: &'static str,
    pub(crate) name: &'static str,
    pub(crate) signature: &'static str,
}

const LOAD_LIBRARY: MethodRef = MethodRef {
    owner: "Ljava/lang/System;",
    name: "loadLibrary",
    signature: "(Ljava/lang/String;)V",
};

// JNI names emitted by this bridge are ASCII, so their UTF-8 and UTF-16 orders agree.
fn simple_name(name: &str) -> bool {
    !name.is_empty()
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'$' | b'-' | b'_'))
}

fn object_descriptor(ty: &str) -> bool {
    ty.strip_prefix('L').and_then(|s| s.strip_suffix(';'))
        .is_some_and(|path| path.split('/').all(simple_name))
}

fn take_type<'a>(input: &mut &'a str, allow_void: bool) -> Result<&'a str> {
    let bytes = input.as_bytes();
    let arrays = bytes.iter().take_while(|&&b| b == b'[').count();
    if arrays > 255 {
        return Err(fail("DEX array descriptor exceeds 255 dimensions"));
    }
    let end = match bytes.get(arrays) {
        Some(b'L') => match input[arrays..].find(';') {
            Some(last) if object_descriptor(&input[arrays..=arrays + last]) => arrays + last + 1,
            _ => return Err(fail(format!("invalid DEX object descriptor: {input}"))),
        },
        Some(b'V') if allow_void && arrays == 0 => 1,
        Some(b'Z' | b'B' | b'S' | b'C' | b'I' | b'J' | b'F' | b'D') => arrays + 1,
        _ => return Err(fail(format!("invalid DEX type descriptor: {input}"))),
    };
    let (value, rest) = (*input).split_at(end);
    *input = rest;
    Ok(value)
}

fn type_descriptor(ty: &str, allow_void: bool) -> bool {
    let mut rest = ty;
    take_type(&mut rest, allow_void).is_ok() && rest.is_empty()
}

#[derive(Clone, Debug, Eq, Ord, PartialEq, PartialOrd)]
struct Proto {
    result: String,
    args: Vec<String>,
}

impl Proto {
    fn parse(signature: &str) -> Result<Self> {
        let Some(mut rest) = signature.strip_prefix('(') else {
            return Err(fail(format!("invalid JNI signature: {signature}")));
        };
        let mut args = Vec::new();
        while !rest.starts_with(')') {
            args.push(take_type(&mut rest, false)?.to_owned());
        }
        rest = &rest[1..];
        let result = take_type(&mut rest, true)?.to_owned();
        if !rest.is_empty() {
            return Err(fail(format!("trailing bytes in JNI signature: {signature}")));
        }
        Ok(Self { result, args })
    }

    fn incoming_words(&self, is_static: bool) -> usize {
        let receiver = if is_static { 0 } else { 1 };
        receiver + self.args.iter().map(|ty| if matches!(ty.as_str(), "J" | "D") { 2 } else { 1 }).sum::<usize>()
    }

    fn shorty(&self) -> String {
        std::iter::once(&self.result)
            .chain(self.args.iter())
            .map(|s| match s.as_bytes()[0] {
                b'[' => 'L',
                primitive_or_l => char::from(primitive_or_l),
            })
            .collect()
    }
}

// Derived order is exactly method_id order (class, name, proto).
#[derive(Clone, Debug, Eq, Ord, PartialEq, PartialOrd)]
struct Method {
    class: String,
    name: &'static str,
    proto: Proto,
}

impl Method {
    fn new(class: &str, name: &'static str, signature: &str) -> Result<Self> {
        if (!object_descriptor(class) && !(class.starts_with('[') && type_descriptor(class, false)))
            || !(matches!(name, INIT | CLINIT) || simple_name(name))
        {
            return Err(fail(format!("invalid DEX method reference: {class}->{name}{signature}")));
        }
        Ok(Self { class: class.into(), name, proto: Proto::parse(signature)? })
    }
}

impl MethodRef {
    fn id(self) -> Result<Method> {
        Method::new(self.owner, self.name, self.signature)
    }
}

type FieldId = (String, &'static str, &'static str);

fn field_id(owner: &str, name: &'static str, ty: &'static str) -> Result<FieldId> {
    if !object_descriptor(owner) || !simple_name(name) || !type_descriptor(ty, false) {
        return Err(fail(format!("invalid DEX field reference: {owner}->{name}:{ty}")));
    }
    Ok((owner.into(), name, ty))
}

impl FieldRef {
    fn id(self) -> Result<FieldId> {
        field_id(self.owner, self.name, self.ty)
    }
}

pub(crate) struct Indices<'a> {
    strings: &'a BTreeMap<&'a str, u32>,
    types: &'a BTreeMap<&'a str, u16>,
    fields: &'a BTreeMap<&'a FieldId, u16>,
    methods: &'a BTreeMap<&'a Method, u16>,
}

impl Indices<'_> {
    pub(crate) fn string(&self, value: &str) -> Result<u32> {
        self.strings.get(value).copied().ok_or_else(|| fail(format!("unpooled DEX string: {value:?}")))
    }

    pub(crate) fn ty(&self, value: &str) -> Result<u16> {
        self.types.get(value).copied().ok_or_else(|| fail(format!("unpooled DEX type: {value}")))
    }

    pub(crate) fn field(&self, reference: FieldRef) -> Result<u16> {
        self.field_index(&reference.id()?)
    }

    pub(crate) fn method(&self, reference: MethodRef) -> Result<u16> {
        self.method_index(&reference.id()?)
    }

    fn field_index(&self, field: &FieldId) -> Result<u16> {
        self.fields.get(field).copied().ok_or_else(|| fail(format!("unpooled DEX field: {field:?}")))
    }

    fn method_index(&self, method: &Method) -> Result<u16> {
        self.methods.get(method).copied().ok_or_else(|| fail(format!("unpooled DEX method: {method:?}")))
    }
}

fn constructor_signature(kind: Constructor) -> &'static str {
    match kind {
        Constructor::Empty => "()V",
        Constructor::View => "(Landroid/content/Context;)V",
        Constructor::InputConnection => "(Landroid/view/View;Z)V",
        Constructor::Token => "(J)V",
        Constructor::Int => "(I)V",
        Constructor::Handler => "(Landroid/os/Handler;)V",
    }
}

fn super_constructor_signature(kind: Constructor) -> &'static str {
    match kind {
        Constructor::Token => "()V",
        other => constructor_signature(other),
    }
}

#[derive(Clone, Copy)]
enum Body {
    None,
    PlatformInit(Constructor),
    LoadLibrary,
    Custom(CodeSpec),
}

struct MethodDef {
    id: Method,
    flags: u32,
    body: Body,
}

impl MethodDef {
    fn new(owner: &str, name: &'static str, signature: &str, flags: u32, body: Body) -> Result<Self> {
        let id = Method::new(owner, name, signature)?;
        let valid_kind = match name {
            INIT => flags & (CONSTRUCTOR | STATIC | ABSTRACT | NATIVE) == CONSTRUCTOR
                && id.proto.result == "V",
            CLINIT => flags & (CONSTRUCTOR | STATIC | ABSTRACT | NATIVE) == (CONSTRUCTOR | STATIC)
                && id.proto.result == "V" && id.proto.args.is_empty(),
            _ => flags & CONSTRUCTOR == 0,
        };
        if !valid_kind || matches!(body, Body::None) != (flags & (NATIVE | ABSTRACT) != 0) {
            return Err(fail(format!("invalid generated DEX method: {owner}->{name}{signature}")));
        }
        Ok(Self { id, flags, body })
    }
}

struct ClassDef {
    owner: String,
    parent: String,
    flags: u32,
    interfaces: &'static [&'static str],
    fields: Vec<FieldSpec>,
    methods: Vec<MethodDef>,
}

fn definitions() -> Result<Vec<ClassDef>> {
    let mut defs = Vec::new();
    for class in CLASSES {
        let owner = descriptor(class.name);
        let kind = class.constructor;
        let mut methods = Vec::with_capacity(class.methods.len() + 2);
        methods.push(MethodDef::new(&owner, INIT, constructor_signature(kind), PUBLIC | CONSTRUCTOR,
            Body::PlatformInit(kind))?);
        methods.push(MethodDef::new(&owner, CLINIT, "()V", STATIC | CONSTRUCTOR, Body::LoadLibrary)?);
        for m in class.methods {
            if !simple_name(m.name) {
                return Err(fail(format!("invalid DEX native method name: {}", m.name)));
            }
            let flags = NATIVE | if m.protected { PROTECTED } else { PUBLIC };
            methods.push(MethodDef::new(&owner, m.name, m.signature, flags, Body::None)?);
        }
        let fields = match kind {
            Constructor::Empty | Constructor::Handler => Vec::new(),
            Constructor::Token => vec![FieldSpec { name: TOKEN, ty: "J", flags: PUBLIC | FINAL }],
            Constructor::View | Constructor::InputConnection | Constructor::Int =>
                vec![FieldSpec { name: TOKEN, ty: "J", flags: PUBLIC }],
        };
        defs.push(ClassDef {
            owner, parent: descriptor(class.parent),
            flags: PUBLIC | if class.abstract_class { ABSTRACT } else { FINAL },
            interfaces: class.interfaces, fields, methods,
        });
    }
    for class in crate::dex_compat::CLASSES {
        let methods = class.methods.iter().map(|m| {
            let body = m.code.map_or(Body::None, Body::Custom);
            MethodDef::new(class.descriptor, m.name, m.signature, m.flags, body)
        }).collect::<Result<Vec<_>>>()?;
        defs.push(ClassDef {
            owner: class.descriptor.into(), parent: class.parent.into(), flags: class.flags,
            interfaces: class.interfaces, fields: class.fields.to_vec(), methods,
        });
    }
    Ok(defs)
}

enum AnnotationValue {
    Type(&'static str),
    Types(Vec<&'static str>),
    String(&'static str),
    Int(u32),
}

struct Annotation {
    ty: &'static str,
    elements: Vec<(&'static str, AnnotationValue)>,
}

fn nested_annotations(class_indices: &BTreeMap<&str, usize>) -> Result<BTreeMap<usize, Vec<Annotation>>> {
    let mut annotations: BTreeMap<usize, Vec<Annotation>> = BTreeMap::new();
    let mut members: BTreeMap<usize, Vec<&'static str>> = BTreeMap::new();
    let mut seen = BTreeSet::new();
    for nested in crate::dex_compat::NESTED {
        let inner = class_indices.get(nested.inner).copied();
        let outer = class_indices.get(nested.outer).copied();
        let (Some(inner), Some(outer)) = (inner, outer) else {
            return Err(fail(format!("missing DEX nested class: {} in {}", nested.inner, nested.outer)));
        };
        if inner == outer || !simple_name(nested.name) || !seen.insert(inner) {
            return Err(fail(format!("invalid DEX nested class metadata: {}", nested.inner)));
        }
        annotations.entry(inner).or_default().extend([
            Annotation {
                ty: "Ldalvik/annotation/EnclosingClass;",
                elements: vec![("value", AnnotationValue::Type(nested.outer))],
            },
            Annotation {
                ty: "Ldalvik/annotation/InnerClass;",
                elements: vec![
                    ("accessFlags", AnnotationValue::Int(nested.flags)),
                    ("name", AnnotationValue::String(nested.name)),
                ],
            },
        ]);
        members.entry(outer).or_default().push(nested.inner);
    }
    for (outer, types) in members {
        annotations.entry(outer).or_default().push(Annotation {
            ty: "Ldalvik/annotation/MemberClasses;",
            elements: vec![("value", AnnotationValue::Types(types))],
        });
    }
    Ok(annotations)
}

fn annotation_value(dst: &mut Vec<u8>, value: &AnnotationValue, indices: &Indices<'_>) -> Result<()> {
    // Full-width encoded_value payloads preserve signed int bits and unsigned ID indices.
    let (kind, bits) = match value {
        AnnotationValue::Int(n) => (0x04, *n),
        AnnotationValue::String(s) => (0x17, indices.string(s)?),
        AnnotationValue::Type(ty) => (0x18, u32::from(indices.ty(ty)?)),
        AnnotationValue::Types(types) => {
            dst.push(0x1c); // VALUE_ARRAY; value_arg must be zero
            uleb(dst, types.len() as u32);
            for ty in types {
                annotation_value(dst, &AnnotationValue::Type(ty), indices)?;
            }
            return Ok(());
        }
    };
    dst.push(kind | (3 << 5));
    u32le(dst, bits);
    Ok(())
}

fn emit_annotations(
    dst: &mut Vec<u8>, map: &mut Vec<Section>, mut annotations: BTreeMap<usize, Vec<Annotation>>,
    classes_at: usize, indices: &Indices<'_>,
) -> Result<()> {
    let count = annotations.values().map(Vec::len).sum();
    section(map, 0x2004, count, dst.len()); // annotation_item, byte aligned
    let mut sets = Vec::with_capacity(annotations.len());
    for (class, items) in &mut annotations {
        // Annotation types and element names are ASCII: descriptor/name order is ID order.
        items.sort_unstable_by_key(|item| item.ty);
        let mut offsets = Vec::with_capacity(items.len());
        for item in items {
            offsets.push(dst.len() as u32);
            dst.push(2); // VISIBILITY_SYSTEM, used by Android's nested-class reflection
            uleb(dst, u32::from(indices.ty(item.ty)?));
            item.elements.sort_unstable_by_key(|element| element.0);
            uleb(dst, item.elements.len() as u32);
            for (name, value) in &item.elements {
                uleb(dst, indices.string(name)?);
                annotation_value(dst, value, indices)?;
            }
        }
        sets.push((*class, offsets));
    }
    align(dst);
    section(map, 0x1003, sets.len(), dst.len()); // annotation_set_item
    let mut directories = Vec::with_capacity(sets.len());
    for (class, offsets) in sets {
        directories.push((class, dst.len() as u32));
        u32le(dst, offsets.len() as u32);
        for offset in offsets { u32le(dst, offset); }
    }
    section(map, 0x2006, directories.len(), dst.len()); // annotations_directory_item
    for (class, offset) in directories {
        let directory_at = dst.len() as u32;
        put(dst, classes_at + 32 * class + 20, directory_at);
        u32le(dst, offset);
        u32le(dst, 0); // field annotations
        u32le(dst, 0); // method annotations
        u32le(dst, 0); // parameter annotations
    }
    Ok(())
}

fn u16le(dst: &mut Vec<u8>, n: u16) {
    dst.extend(n.to_le_bytes());
}

fn u32le(dst: &mut Vec<u8>, n: u32) {
    dst.extend(n.to_le_bytes());
}

fn put(dst: &mut [u8], at: usize, n: u32) {
    dst[at..at + 4].copy_from_slice(&n.to_le_bytes());
}

fn align(dst: &mut Vec<u8>) {
    dst.resize((dst.len() + 3) & !3, 0);
}

fn uleb(dst: &mut Vec<u8>, mut value: u32) {
    while value > 0x7f {
        dst.push((value as u8 & 0x7f) | 0x80);
        value >>= 7;
    }
    dst.push(value as u8);
}

fn mutf8(dst: &mut Vec<u8>, value: &str) {
    uleb(dst, value.encode_utf16().count() as u32);
    for unit in value.encode_utf16() {
        match unit {
            1..=0x7f => dst.push(unit as u8),
            0..=0x7ff => {
                dst.push(0xc0 | (unit >> 6) as u8);
                dst.push(0x80 | (unit & 63) as u8);
            }
            _ => {
                dst.push(0xe0 | (unit >> 12) as u8);
                dst.push(0x80 | ((unit >> 6) & 63) as u8);
                dst.push(0x80 | (unit & 63) as u8);
            }
        }
    }
    dst.push(0);
}

#[derive(Clone, Copy)]
struct Section {
    kind: u16,
    count: u32,
    offset: u32,
}

fn section(map: &mut Vec<Section>, kind: u16, count: usize, offset: usize) {
    if count != 0 {
        map.push(Section { kind, count: count as u32, offset: offset as u32 });
    }
}

fn ids(
    dst: &mut Vec<u8>,
    map: &mut Vec<Section>,
    kind: u16,
    count: usize,
    width: usize,
    header_count_at: usize,
) -> usize {
    let start = dst.len();
    section(map, kind, count, start);
    put(dst, header_count_at, count as u32);
    put(dst, header_count_at + 4, if count == 0 { 0 } else { start as u32 });
    dst.resize(start + count * width, 0);
    start
}

fn code(dst: &mut Vec<u8>, registers: u16, ins: u16, outs: u16, instructions: &[u16]) -> u32 {
    align(dst);
    let offset = dst.len() as u32;
    for value in [registers, ins, outs, 0] { // tries_size = 0
        u16le(dst, value);
    }
    u32le(dst, 0); // no debug info
    u32le(dst, instructions.len() as u32);
    for &instruction in instructions {
        u16le(dst, instruction);
    }
    offset
}

fn emit_code(
    dst: &mut Vec<u8>, class: &ClassDef, method: &MethodDef, indices: &Indices<'_>,
    instructions: &mut Vec<u16>,
) -> Result<u32> {
    instructions.clear();
    let incoming = method.id.proto.incoming_words(method.flags & STATIC != 0);
    let (registers, ins, outs) = match method.body {
        Body::None => return Ok(0),
        Body::PlatformInit(kind) => {
            let super_init = Method::new(&class.parent, INIT, super_constructor_signature(kind))?;
            let outs = super_init.proto.incoming_words(false);
            if outs > 4 || outs > incoming || !method.id.proto.args.starts_with(&super_init.proto.args) {
                return Err(fail(format!("invalid DEX constructor forwarding for {}", class.owner)));
            }
            let registers = u16::try_from(incoming).map_err(|_| fail("DEX constructor has too many registers"))?;
            let outs = outs as u16;
            let args = (0..outs).fold(0u16, |value, reg| value | (reg << (4 * reg)));
            // All constructor registers are parameters. invoke-direct format 35c.
            instructions.extend([0x0070 | (outs << 12), indices.method_index(&super_init)?, args]);
            if matches!(kind, Constructor::Token) {
                let token = field_id(&class.owner, TOKEN, "J")?;
                instructions.extend([0x015a, indices.field_index(&token)?]); // iput-wide v1, v0, token:J
            }
            instructions.push(0x000e); // return-void
            (registers, registers, outs)
        }
        Body::LoadLibrary => {
            let name = indices.string(LIBRARY)?;
            instructions.extend([
                0x001b, name as u16, (name >> 16) as u16, // const-string/jumbo v0, "reverb"
                0x1071, indices.method(LOAD_LIBRARY)?, 0, // invoke-static {v0}, System.loadLibrary
                0x000e,
            ]);
            (1, 0, 1)
        }
        Body::Custom(spec) => {
            (spec.emit)(indices, instructions)?;
            (spec.registers, spec.ins, spec.outs)
        }
    };
    if usize::from(ins) != incoming || registers < ins || instructions.is_empty() {
        return Err(fail(format!("invalid generated DEX code header for {:?}", method.id)));
    }
    Ok(code(dst, registers, ins, outs, instructions))
}

fn field_list(dst: &mut Vec<u8>, fields: &mut [(u16, u32)]) {
    fields.sort_unstable_by_key(|field| field.0);
    let mut previous = 0;
    for &(index, flags) in fields.iter() {
        uleb(dst, u32::from(index - previous));
        uleb(dst, flags);
        previous = index;
    }
}

fn method_list(dst: &mut Vec<u8>, methods: &mut [(u16, u32, u32)]) -> Result<()> {
    methods.sort_unstable_by_key(|method| method.0);
    let mut previous = 0;
    for (ordinal, &(index, flags, offset)) in methods.iter().enumerate() {
        if ordinal != 0 && previous == index {
            return Err(fail("duplicate generated DEX method definition"));
        }
        uleb(dst, u32::from(index - previous));
        uleb(dst, flags);
        uleb(dst, offset);
        previous = index;
    }
    Ok(())
}

fn adler32(bytes: &[u8]) -> u32 {
    let (mut a, mut b) = (1u32, 0u32);
    for chunk in bytes.chunks(5552) {
        for &byte in chunk {
            a += u32::from(byte);
            b += a;
        }
        a %= 65521;
        b %= 65521;
    }
    b << 16 | a
}

pub(crate) fn generate(version: &str) -> Result<Vec<u8>> {
    if !matches!(version, "035" | "039") {
        return Err(fail("DEX version must be 035 or 039"));
    }
    let classes = definitions()?;
    let mut methods = BTreeSet::from([LOAD_LIBRARY.id()?]);
    let mut type_pool = BTreeSet::new();
    let mut strings = BTreeSet::from([LIBRARY.to_owned()]);
    let mut fields = BTreeSet::new();
    let mut class_indices = BTreeMap::new();
    for (index, class) in classes.iter().enumerate() {
        let owner = class.owner.as_str();
        if !object_descriptor(owner) || class_indices.insert(owner, index).is_some() {
            return Err(fail(format!("invalid or duplicate DEX class: {owner}")));
        }
    }
    for (index, class) in classes.iter().enumerate() {
        let owner = class.owner.as_str();
        let parent = class.parent.as_str();
        if !object_descriptor(parent) {
            return Err(fail(format!("invalid DEX superclass for {owner}: {parent}")));
        }
        let parent_index = class_indices.get(parent).copied();
        if let Some(parent_index) = parent_index {
            if parent_index >= index || classes[parent_index].flags & (FINAL | INTERFACE) != 0 {
                return Err(fail(format!("invalid generated DEX superclass for {owner}: {parent}")));
            }
        }
        let mut interfaces = BTreeSet::new();
        for &interface in class.interfaces {
            if !object_descriptor(interface) || class_indices.get(interface).is_some_and(|&i| {
                i >= index || classes[i].flags & INTERFACE == 0
            })
                || !interfaces.insert(interface)
            {
                return Err(fail(format!("invalid or duplicate DEX interface for {owner}: {interface}")));
            }
        }
        type_pool.extend([class.owner.clone(), class.parent.clone()]);
        type_pool.extend(class.interfaces.iter().map(|s| (*s).into()));
        let mut declared_fields = BTreeSet::new();
        for field in &class.fields {
            if !declared_fields.insert((field.name, field.ty)) {
                return Err(fail(format!("duplicate DEX field: {owner}->{}:{}", field.name, field.ty)));
            }
            fields.insert(field_id(owner, field.name, field.ty)?);
        }
        let mut declared_methods = BTreeSet::new();
        for method in &class.methods {
            if !declared_methods.insert(&method.id) {
                return Err(fail(format!("duplicate DEX method: {:?}", method.id)));
            }
            methods.insert(method.id.clone());
            match method.body {
                Body::PlatformInit(kind) => {
                    let super_init = Method::new(parent, INIT, super_constructor_signature(kind))?;
                    if parent_index.is_some_and(|i| !classes[i].methods.iter().any(|m| {
                        m.id == super_init && m.flags & PRIVATE == 0
                    })) {
                        return Err(fail(format!("missing generated DEX superclass constructor for {owner}")));
                    }
                    methods.insert(super_init);
                }
                Body::Custom(spec) => for reference in spec.refs {
                    match reference {
                        Reference::String(s) => { strings.insert((*s).to_owned()); }
                        Reference::Type(ty) => {
                            if !type_descriptor(ty, true) {
                                return Err(fail(format!("invalid DEX type operand: {ty}")));
                            }
                            type_pool.insert((*ty).to_owned());
                        }
                        Reference::Field(field) => { fields.insert(field.id()?); }
                        Reference::Method(method) => { methods.insert(method.id()?); }
                    }
                },
                Body::None | Body::LoadLibrary => {}
            }
        }
    }
    let protos: BTreeSet<_> = methods.iter().map(|method| method.proto.clone()).collect();
    for method in &methods {
        strings.insert(method.name.to_owned());
        type_pool.insert(method.class.clone());
    }
    for proto in &protos {
        type_pool.insert(proto.result.clone());
        type_pool.extend(proto.args.iter().cloned());
        strings.insert(proto.shorty());
    }
    for (owner, name, ty) in &fields {
        type_pool.insert(owner.clone());
        strings.insert((*name).to_owned());
        type_pool.insert((*ty).to_owned());
    }
    let annotations = nested_annotations(&class_indices)?;
    for items in annotations.values() {
        for item in items {
            type_pool.insert(item.ty.to_owned());
            for (name, value) in &item.elements {
                strings.insert((*name).to_owned());
                match value {
                    AnnotationValue::String(s) => { strings.insert((*s).to_owned()); }
                    AnnotationValue::Type(ty) => { type_pool.insert((*ty).to_owned()); }
                    AnnotationValue::Types(types) => { type_pool.extend(types.iter().map(|ty| (*ty).to_owned())); }
                    AnnotationValue::Int(_) => {}
                }
            }
        }
    }
    strings.extend(type_pool.iter().cloned());
    let mut strings: Vec<_> = strings.into_iter().collect();
    strings.sort_by(|a, b| a.encode_utf16().cmp(b.encode_utf16()));
    let string_ids: BTreeMap<_, _> = strings.iter().enumerate().map(|(i, s)| (s.as_str(), i as u32)).collect();
    let mut types: Vec<_> = type_pool.into_iter().collect();
    types.sort_by_key(|s| string_ids[s.as_str()]);
    let max_index = usize::from(u16::MAX);
    if types.len() > max_index || protos.len() > max_index
        || methods.len() > max_index + 1 || fields.len() > max_index + 1
    {
        return Err(fail("generated DEX bridge exceeds the 16-bit ID tables"));
    }
    let type_ids: BTreeMap<_, _> = types.iter().enumerate().map(|(i, s)| (s.as_str(), i as u16)).collect();
    // JNI descriptors are ASCII, so the Proto/Method/Field natural order is the same as
    // their DEX table order (lexicographic descriptor IDs, with an empty list first).
    let proto_ids: BTreeMap<_, _> = protos.iter().enumerate().map(|(i, p)| (p, i as u16)).collect();
    let method_ids: BTreeMap<_, _> = methods.iter().enumerate().map(|(i, m)| (m, i as u16)).collect();
    let field_ids: BTreeMap<_, _> = fields.iter().enumerate().map(|(i, f)| (f, i as u16)).collect();
    let indices = Indices { strings: &string_ids, types: &type_ids, fields: &field_ids, methods: &method_ids };

    let mut dst = vec![0; HEADER];
    let mut map = Vec::new();
    section(&mut map, 0x0000, 1, 0);
    dst[..8].copy_from_slice(format!("dex\n{version}\0").as_bytes());
    put(&mut dst, 36, HEADER as u32);
    put(&mut dst, 40, 0x1234_5678);
    let strings_at = ids(&mut dst, &mut map, 0x0001, strings.len(), 4, 56);
    let types_at = ids(&mut dst, &mut map, 0x0002, types.len(), 4, 64);
    let protos_at = ids(&mut dst, &mut map, 0x0003, protos.len(), 12, 72);
    let fields_at = ids(&mut dst, &mut map, 0x0004, fields.len(), 8, 80);
    let methods_at = ids(&mut dst, &mut map, 0x0005, methods.len(), 8, 88);
    let classes_at = ids(&mut dst, &mut map, 0x0006, classes.len(), 32, 96);
    let data_at = dst.len();

    let mut type_lists = BTreeMap::new();
    for p in &protos {
        if !p.args.is_empty() {
            type_lists.insert(p.args.clone(), 0);
        }
    }
    for c in &classes {
        if !c.interfaces.is_empty() {
            type_lists.insert(c.interfaces.iter().map(|s| (*s).to_owned()).collect(), 0);
        }
    }
    align(&mut dst);
    section(&mut map, 0x1001, type_lists.len(), dst.len());
    for (list, offset) in &mut type_lists {
        align(&mut dst);
        *offset = dst.len() as u32;
        u32le(&mut dst, list.len() as u32);
        for ty in list {
            u16le(&mut dst, type_ids[ty.as_str()]);
        }
    }

    section(&mut map, 0x2002, strings.len(), dst.len());
    for (i, s) in strings.iter().enumerate() {
        let offset = dst.len() as u32;
        put(&mut dst, strings_at + 4 * i, offset);
        mutf8(&mut dst, s);
    }
    for (i, ty) in types.iter().enumerate() {
        put(&mut dst, types_at + 4 * i, string_ids[ty.as_str()]);
    }
    for (i, p) in protos.iter().enumerate() {
        let offset = protos_at + 12 * i;
        put(&mut dst, offset, string_ids[p.shorty().as_str()]);
        put(&mut dst, offset + 4, u32::from(type_ids[p.result.as_str()]));
        put(&mut dst, offset + 8, type_lists.get(&p.args).copied().unwrap_or(0));
    }
    for (i, (owner, name, ty)) in fields.iter().enumerate() {
        let offset = fields_at + 8 * i;
        put(&mut dst, offset, u32::from(type_ids[owner.as_str()]) | (u32::from(type_ids[*ty]) << 16));
        put(&mut dst, offset + 4, string_ids[*name]);
    }
    for (i, method) in methods.iter().enumerate() {
        let offset = methods_at + 8 * i;
        put(&mut dst, offset, u32::from(type_ids[method.class.as_str()]) | (u32::from(proto_ids[&method.proto]) << 16));
        put(&mut dst, offset + 4, string_ids[method.name]);
    }

    align(&mut dst);
    let code_count = classes.iter().flat_map(|c| &c.methods).filter(|m| !matches!(m.body, Body::None)).count();
    section(&mut map, 0x2001, code_count, dst.len());
    let mut class_code = Vec::with_capacity(classes.len());
    let mut instructions = Vec::new();
    for class in &classes {
        let mut direct = Vec::new();
        let mut virtual_methods = Vec::new();
        for method in &class.methods {
            let offset = emit_code(&mut dst, class, method, &indices, &mut instructions)?;
            let item = (indices.method_index(&method.id)?, method.flags, offset);
            if method.flags & (STATIC | PRIVATE | CONSTRUCTOR) != 0 {
                direct.push(item);
            } else {
                virtual_methods.push(item);
            }
        }
        class_code.push((direct, virtual_methods));
    }

    let data_count = classes.iter().filter(|c| !c.fields.is_empty() || !c.methods.is_empty()).count();
    section(&mut map, 0x2000, data_count, dst.len());
    for (i, (class, (mut direct, mut virtual_methods))) in classes.iter().zip(class_code).enumerate() {
        let at = classes_at + 32 * i;
        let interfaces: Vec<_> = class.interfaces.iter().map(|s| (*s).to_owned()).collect();
        put(&mut dst, at, u32::from(type_ids[class.owner.as_str()]));
        put(&mut dst, at + 4, class.flags);
        put(&mut dst, at + 8, u32::from(type_ids[class.parent.as_str()]));
        put(&mut dst, at + 12, type_lists.get(&interfaces).copied().unwrap_or(0));
        put(&mut dst, at + 16, u32::MAX); // no source file
        if class.fields.is_empty() && class.methods.is_empty() {
            continue;
        }
        let mut static_fields = Vec::new();
        let mut instance_fields = Vec::new();
        for field in &class.fields {
            let item = (indices.field_index(&field_id(&class.owner, field.name, field.ty)?)?, field.flags);
            if field.flags & STATIC != 0 {
                static_fields.push(item);
            } else {
                instance_fields.push(item);
            }
        }
        let data_offset = dst.len() as u32;
        put(&mut dst, at + 24, data_offset);
        // No encoded static values: JVM defaults apply until each explicit <clinit> runs.
        uleb(&mut dst, static_fields.len() as u32);
        uleb(&mut dst, instance_fields.len() as u32);
        uleb(&mut dst, direct.len() as u32);
        uleb(&mut dst, virtual_methods.len() as u32);
        field_list(&mut dst, &mut static_fields);
        field_list(&mut dst, &mut instance_fields);
        method_list(&mut dst, &mut direct)?;
        method_list(&mut dst, &mut virtual_methods)?;
    }

    emit_annotations(&mut dst, &mut map, annotations, classes_at, &indices)?;

    align(&mut dst);
    let map_at = dst.len();
    section(&mut map, 0x1000, 1, map_at);
    u32le(&mut dst, map.len() as u32);
    for s in map {
        u16le(&mut dst, s.kind);
        u16le(&mut dst, 0);
        u32le(&mut dst, s.count);
        u32le(&mut dst, s.offset);
    }
    let len = u32::try_from(dst.len()).map_err(|_| fail("generated DEX exceeds its 32-bit size field"))?;
    put(&mut dst, 32, len);
    put(&mut dst, 52, map_at as u32);
    put(&mut dst, 104, len - data_at as u32);
    put(&mut dst, 108, data_at as u32);
    let signature = Sha1::digest(&dst[32..]);
    dst[12..32].copy_from_slice(&signature);
    let checksum = adler32(&dst[12..]);
    put(&mut dst, 8, checksum);
    Ok(dst)
}
