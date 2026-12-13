// Emit only eight Android component identities. No policy or lifecycle bytecode.
use std::{env, fs, path::PathBuf};
const TILES: [&str; 8] = [
    "LoopingQuickSaveTileService",
    "OneShotQuickSaveTileService",
    "QuickSaveTile3",
    "QuickSaveTile4",
    "QuickSaveTile5",
    "QuickSaveTile6",
    "QuickSaveTile7",
    "QuickSaveTile8",
];
fn class(name: &str, slot: u8) -> Vec<u8> {
    let mut bytes = vec![0xca, 0xfe, 0xba, 0xbe, 0, 0, 0, 61, 0, 12];
    let words = |buf: &mut Vec<u8>, values: &[u16]| {
        buf.extend(values.iter().flat_map(|x| x.to_be_bytes()));
    };
    let utf = |buf: &mut Vec<u8>, s: &str| {
        assert!(s.bytes().all(|b| b.is_ascii_graphic()));
        buf.push(1);
        words(buf, &[s.len().try_into().unwrap()]);
        buf.extend(s.as_bytes());
    };
    utf(&mut bytes, &format!("app/smallthingz/reverb/{name}"));
    bytes.extend([7, 0, 1]);
    utf(&mut bytes, "app/smallthingz/reverb/QuickSaveTileService");
    bytes.extend([7, 0, 3]);
    for ty in ["<init>", "()V", "Code", "getOptionSlot", "()I"] {
        utf(&mut bytes, ty);
    }
    bytes.extend([12, 0, 5, 0, 6, 10, 0, 4, 0, 10]); // #11 = super.<init>()V
    words(&mut bytes, &[0x31, 2, 4, 0, 0, 2]); // public final, no fields
    let mut method = |flags, name, sig, code: &[u8]| {
        let len = u16::try_from(code.len()).unwrap();
        words(
            &mut bytes,
            &[flags, name, sig, 1, 7, 0, 12 + len, 1, 1, 0, len],
        );
        bytes.extend(code);
        words(&mut bytes, &[0, 0]);
    };
    method(1, 5, 6, &[0x2a, 0xb7, 0, 11, 0xb1]); // public: super()
    method(4, 8, 9, &[0x10, slot, 0xac]); // protected: bipush slot, ireturn
    words(&mut bytes, &[0]);
    bytes
}

// These are compatibility pins, not a schema inference engine. A change to
// the component contract must be reviewed instead of guessing new identities.
fn main() {
    let mut args = env::args_os().skip(1);
    let dir = PathBuf::from(args.next().unwrap()).join("app/smallthingz/reverb");
    let mut source = || fs::read_to_string(args.next().unwrap()).unwrap();
    let manifest = source();
    let service = source();
    let options = source();
    assert_eq!(
        service
            .lines()
            .filter(|s| s.trim() == "abstract class QuickSaveTileService : TileService() {")
            .count(),
        1
    );
    assert_eq!(
        service
            .lines()
            .filter(|s| s.trim() == "protected abstract val optionSlot: Int")
            .count(),
        1
    );
    assert_eq!(
        options
            .lines()
            .filter(|s| s.trim() == "internal const val QUICK_SAVE_TILE_COUNT = 8")
            .count(),
        1
    );
    let slots = options.split_once("internal fun quickSaveTileClass(slot: Int): Class<out QuickSaveTileService> = when (slot) {")
        .expect("quickSaveTileClass ABI changed").1;
    let mut mapping = slots.lines().map(str::trim).filter(|s| !s.is_empty());
    for (slot, name) in TILES.iter().enumerate() {
        assert_eq!(
            mapping.next().unwrap(),
            format!("{slot} -> {name}::class.java"),
            "slot mapping changed"
        );
        assert!(
            !service.contains(&format!("class {name} ")),
            "remove Kotlin leaf {name}"
        );
        let marker = format!("<service android:name=\".{name}\"");
        assert_eq!(
            manifest.matches(&marker).count(),
            1,
            "manifest identity {name}"
        );
        assert_eq!(
            manifest.matches(&format!(".{name}\"")).count(),
            1,
            "duplicate component {name}"
        );
        let (tag, body) = manifest
            .split_once(&marker)
            .unwrap()
            .1
            .split_once('>')
            .unwrap();
        for attr in [
            "android:exported=\"true\"",
            "android:enabled=\"false\"",
            "android:permission=\"android.permission.BIND_QUICK_SETTINGS_TILE\"",
        ] {
            assert!(
                tag.split_ascii_whitespace().any(|a| a == attr),
                "unexpected {name} binding contract"
            );
        }
        assert_eq!(
            body.split_once("</service>").unwrap().0.trim(),
            r#"<intent-filter><action android:name="android.service.quicksettings.action.QS_TILE" /></intent-filter>"#,
            "unexpected {name} action"
        );
    }
    assert!(mapping
        .next()
        .unwrap()
        .starts_with("else -> throw IllegalArgumentException("));
    fs::create_dir_all(&dir).unwrap();
    for (slot, name) in TILES.iter().enumerate() {
        fs::write(dir.join(format!("{name}.class")), class(name, slot as u8)).unwrap();
    }
    assert_eq!(
        fs::read_dir(dir).unwrap().count(),
        TILES.len(),
        "unexpected generated item; clean and rebuild"
    );
}
