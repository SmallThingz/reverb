// Manifest identities only. No policy or lifecycle bytecode.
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
struct Class(Vec<u8>);
impl Class {
    fn u16(&mut self, n: u16) {
        self.0.extend(n.to_be_bytes())
    }
    fn words(&mut self, words: &[u16]) {
        for &word in words {
            self.u16(word)
        }
    }
    fn cp(&mut self, tag: u8, payload: &[u16]) {
        self.0.push(tag);
        self.words(payload);
    }
    fn utf(&mut self, s: &str) {
        assert!(s.bytes().all(|b| b.is_ascii_graphic()));
        self.cp(1, &[s.len().try_into().unwrap()]);
        self.0.extend(s.as_bytes());
    }
    fn method(&mut self, access: u16, name: u16, sig: u16, frame: u16, code: &[u8]) {
        let len = u16::try_from(code.len()).unwrap();
        self.words(&[access, name, sig, 1, 7, 0, 12 + len, frame, frame, 0, len]);
        self.0.extend(code);
        self.words(&[0, 0]);
    }
}

fn class(name: &str, slot: u8) -> Vec<u8> {
    let mut c = Class(Vec::new());
    c.words(&[0xcafe, 0xbabe, 0, 61, 12]);
    c.utf(&format!("app/smallthingz/reverb/{name}"));
    c.cp(7, &[1]);
    c.utf("app/smallthingz/reverb/QuickSaveTileService");
    c.cp(7, &[3]);
    for ty in ["<init>", "()V", "Code", "getOptionSlot", "()I"] {
        c.utf(ty);
    }
    c.cp(12, &[5, 6]);
    c.cp(10, &[4, 10]);
    c.words(&[0x31, 2, 4, 0, 0, 2]);
    c.method(1, 5, 6, 1, &[0x2a, 0xb7, 0, 11, 0xb1]); // super()
    c.method(4, 8, 9, 1, &[0x10, slot, 0xac]); // protected: bipush slot, ireturn
    c.words(&[0]);
    c.0
}

fn boot_receiver() -> Vec<u8> {
    let name = "app/smallthingz/reverb/BootCompletedReceiver";
    let mut c = Class(Vec::new());
    c.words(&[0xcafe, 0xbabe, 0, 61, 23]);
    c.utf(name);
    c.cp(7, &[1]);
    c.utf("android/content/BroadcastReceiver");
    c.cp(7, &[3]);
    c.utf("<init>");
    c.utf("()V");
    c.utf("Code");
    c.cp(12, &[5, 6]);
    c.cp(10, &[4, 8]);
    c.utf("deliver");
    c.utf("java/lang/System");
    c.cp(7, &[11]);
    c.utf("loadLibrary");
    c.utf("(Ljava/lang/String;)V");
    c.cp(12, &[13, 14]);
    c.cp(10, &[12, 15]);
    c.utf("reverb_file_move");
    c.cp(8, &[17]);
    c.utf("onReceive");
    c.utf("(Landroid/content/Context;Landroid/content/Intent;)V");
    c.cp(12, &[10, 20]);
    c.cp(10, &[2, 21]); // #22 = this.deliver(Context,Intent)
    c.words(&[0x31, 2, 4, 0, 0, 3]); // public final, no instance state
    c.method(1, 5, 6, 1, &[0x2a, 0xb7, 0, 9, 0xb1]); // super()
                                                     // Load on actual delivery, never during manifest registration. No policy
                                                     // here: System.loadLibrary(...); this.deliver(context, intent); return.
    c.method(
        1,
        19,
        20,
        3,
        &[0x12, 18, 0xb8, 0, 16, 0x2a, 0x2b, 0x2c, 0xb7, 0, 22, 0xb1],
    );
    c.words(&[0x102, 10, 20, 0, 0]); // private native deliver; no Code
    c.0
}

// These are compatibility pins, not a schema inference engine. A change to
// the component contract must be reviewed instead of guessing new identities.
fn main() {
    let mut args = env::args_os().skip(1);
    let dir = PathBuf::from(args.next().unwrap()).join("app/smallthingz/reverb");
    let mut source = || fs::read_to_string(args.next().unwrap()).unwrap();
    // Git may check out XML as CRLF. Keep the contract literal otherwise exact.
    let manifest = source().replace("\r\n", "\n");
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
    assert_eq!(manifest.matches(r#".BootCompletedReceiver""#).count(), 1);
    assert!(manifest.contains(
        r#"<receiver android:name=".BootCompletedReceiver" android:exported="false">
            <intent-filter>
                <action android:name="android.intent.action.BOOT_COMPLETED" />
            </intent-filter>
        </receiver>"#
    ));
    fs::create_dir_all(&dir).unwrap();
    fs::write(dir.join("BootCompletedReceiver.class"), boot_receiver()).unwrap();
    for (slot, name) in TILES.iter().enumerate() {
        fs::write(dir.join(format!("{name}.class")), class(name, slot as u8)).unwrap();
    }
    assert_eq!(
        fs::read_dir(dir).unwrap().count(),
        TILES.len() + 1,
        "unexpected generated item; clean and rebuild"
    );
}
