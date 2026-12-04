//! Reverb action identities select artwork. Android keeps the mounted button, label and callback.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
struct Icon {
    role: &'static str,
    dp: i32,
    leading: bool,
}

impl Icon {
    const fn centered(role: &'static str, dp: i32) -> Self {
        Self { role, dp, leading: false }
    }

    const fn leading(role: &'static str) -> Self {
        Self { role, dp: 18, leading: true }
    }
}

fn resolve(route: &str, id: &str) -> Option<Icon> {
    use Icon as I;
    Some(match (route, id) {
        ("home", "nav:about") => I::centered("brand", 46),
        ("home", "nav:incidents") => I::centered("incidents", 23),
        ("home", "nav:settings") => I::centered("settings", 23),
        ("home", "nav:library") => I::centered("library", 25),
        ("home", "home.full.one" | "home.full.loop") => I::centered("save", 25),
        ("home", "home.range.one" | "home.range.loop") => I::centered("range", 25),
        ("home", "home.clear.one" | "home.clear.loop") => I::centered("delete", 25),
        ("about", "nav:back") => I::centered("cancel", 24),
        (_, "nav:back") | ("incidents", "back") => I::centered("back", 24),
        ("settings", "undo") => I::centered("undo", 24),
        ("settings", "save") => I::centered("check", 24),
        ("home", "range.submit") => Icon { role: "save", dp: 20, leading: true },
        ("home", "clear.confirm.one" | "clear.confirm.loop") |
        ("incidents", "confirm.delete" | "selection.delete") |
        ("settings", "tile.confirm") |
        ("library", "library.selection.confirm" | "library.selection.delete") => I::leading("delete"),
        ("home", "draft.cancel") | ("settings", "tile.cancel") |
        ("incidents", "cancel" | "selection.exit") |
        ("library", "library.selection.cancel" | "library.selection.clear") => I::leading("cancel"),
        ("incidents", "selection.start" | "selection.all") => I::leading("select"),
        ("library", "library.selection.share") => I::leading("share"),
        ("library", id) => {
            let (_, action) = id.rsplit_once('.')?;
            I::leading(match action {
                "rename" => "edit",
                "share" => "share",
                "delete" | "confirm-delete" => "delete",
                "cancel" | "collapse" => "cancel",
                "save" => "save",
                "apply" => "check",
                "undo" => "undo",
                "trim" => "trim",
                "info" => "info",
                _ => return None,
            })
        }
        _ => return None,
    })
}

#[cfg(target_os = "android")]
pub fn apply(env: &mut jni::Env, view: &jni::objects::JObject, route: &str, id: &str) -> jni::errors::Result<()> {
    use jni::{jni_sig, jni_str, objects::{JObject, JValue}};
    if !env.is_instance_of(view, jni_str!("android/widget/Button"))? {
        return Ok(());
    }
    // Passing null resets a mounted slot that previously held an icon action.
    let icon = resolve(route, id);
    let role = match icon {
        Some(icon) => JObject::from(env.new_string(icon.role)?),
        None => JObject::null(),
    };
    env.call_static_method(jni_str!("app/smallthingz/reverb/ReverbToolbarIcons"), jni_str!("bind"),
        jni_sig!("(Landroid/widget/Button;Ljava/lang/String;IZ)V"),
        &[JValue::Object(view), JValue::Object(&role), icon.map_or(0, |i| i.dp).into(),
          icon.is_some_and(|i| i.leading).into()])?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn home_uses_released_sizes_and_the_same_actions_for_both_buffers() {
        for (id, role, size) in [("nav:about", "brand", 46), ("nav:incidents", "incidents", 23),
            ("nav:settings", "settings", 23), ("nav:library", "library", 25)] {
            assert_eq!(resolve("home", id), Some(Icon::centered(role, size)));
        }
        for (action, role) in [("full", "save"), ("range", "range"), ("clear", "delete")] {
            for slot in ["one", "loop"] {
                assert_eq!(resolve("home", &format!("home.{action}.{slot}")), Some(Icon::centered(role, 25)));
            }
        }
        assert_eq!(resolve("home", "home.select.loop"), None);
        assert_eq!(resolve("home", "home.clear.other"), None);
    }

    #[test]
    fn route_and_action_identity_select_the_label_and_artwork_treatment() {
        assert_eq!(resolve("about", "nav:back"), Some(Icon::centered("cancel", 24)));
        assert_eq!(resolve("settings", "nav:back"), Some(Icon::centered("back", 24)));
        assert_eq!(resolve("incidents", "back"), Some(Icon::centered("back", 24)));
        assert_eq!(resolve("settings", "save"), Some(Icon::centered("check", 24)));
        assert_eq!(resolve("home", "draft.cancel"), Some(Icon::leading("cancel")));
        assert_eq!(resolve("home", "clear.confirm.one"), Some(Icon::leading("delete")));
        assert_eq!(resolve("home", "export.confirm"), None); // Released export warning has a text-only confirm.
        assert_eq!(resolve("library", "row-key.37.confirm-delete"), Some(Icon::leading("delete")));
        assert_eq!(resolve("library", "row-key.37.name"), None);
        assert_eq!(resolve("settings", "row-key.37.confirm-delete"), None);
    }
}
