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

fn resolve(route: &str, id: &str, checked: bool) -> Option<Icon> {
    Some(match (route, id) {
        ("home" | "library", "nav:about") => Icon::centered("brand", 46),
        ("home", "nav:incidents") => Icon::centered(if checked { "incidents-alert" } else { "incidents" }, 23),
        ("home" | "library", "nav:settings") => Icon::centered("settings", 23),
        ("home", "nav:library") => Icon::centered("library", 25),
        ("home", "home.full.one" | "home.full.loop") => Icon::centered("save", 25),
        ("home", "home.range.one" | "home.range.loop") => Icon::centered("range", 25),
        ("home", "home.clear.one" | "home.clear.loop") => Icon::centered("discard", 25),
        ("library", "nav:back") => Icon::centered("back", 23),
        ("library", "library.selection.clear") => Icon::centered("cancel", 23),
        ("library", "library.selection.share") => Icon::centered("share", 23),
        ("library", "library.selection.delete") => Icon::centered("delete", 23),
        ("about", "nav:back") => Icon::centered("cancel", 24),
        (_, "nav:back") | ("incidents", "back") => Icon::centered("back", 24),
        ("settings", "directory.choose") => Icon::centered("folder", 24),
        ("settings", "directory.default") => Icon::centered("reset", 24),
        ("settings", "undo") => Icon::centered("undo", 24),
        ("settings", "save") => Icon::centered("check", 24),
        ("settings", "tile.save") | ("home", "range.submit") => Icon { role: "save", dp: 20, leading: true },
        ("home", "clear.confirm.one" | "clear.confirm.loop") |
        ("incidents", "confirm.delete" | "selection.delete") |
        ("settings", "tile.confirm") |
        ("library", "library.selection.confirm") => Icon::leading("delete"),
        ("home", "draft.cancel") | ("settings", "tile.cancel") |
        ("incidents", "cancel" | "selection.exit") |
        ("library", "library.selection.cancel") => Icon::leading("cancel"),
        ("incidents", "selection.start" | "selection.all") => Icon::leading("select"),
        ("library", id) => {
            let (_, action) = id.rsplit_once('.')?;
            Icon::leading(match action {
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
pub fn apply(env: &mut jni::Env, view: &jni::objects::JObject, route: &str, id: &str, checked: bool, edge: u32) -> jni::errors::Result<()> {
    use jni::{jni_sig, jni_str, objects::{JObject, JValue}};
    if !env.is_instance_of(view, jni_str!("android/widget/Button"))? {
        return Ok(());
    }
    // Passing null resets a mounted slot that previously held an icon action.
    let icon = resolve(route, id, checked);
    let role = match icon {
        Some(icon) => JObject::from(env.new_string(icon.role)?),
        None => JObject::null(),
    };
    env.call_static_method(jni_str!("app/smallthingz/reverb/ReverbToolbarIcons"), jni_str!("bind"),
        jni_sig!("(Landroid/widget/Button;Ljava/lang/String;IZI)V"),
        &[JValue::Object(view), JValue::Object(&role), icon.map_or(0, |i| i.dp).into(),
          icon.is_some_and(|i| i.leading).into(), (edge as i32).into()])?;
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn home_uses_released_sizes_and_the_same_actions_for_both_buffers() {
        for (id, role, size) in [("nav:about", "brand", 46), ("nav:incidents", "incidents", 23),
            ("nav:settings", "settings", 23), ("nav:library", "library", 25)] {
            assert_eq!(resolve("home", id, false), Some(Icon::centered(role, size)));
        }
        for (action, role) in [("full", "save"), ("range", "range"), ("clear", "discard")] {
            for slot in ["one", "loop"] {
                assert_eq!(resolve("home", &format!("home.{action}.{slot}"), false), Some(Icon::centered(role, 25)));
            }
        }
        assert_eq!(resolve("home", "nav:incidents", true), Some(Icon::centered("incidents-alert", 23)));
        assert_eq!(resolve("home", "nav:settings", true), resolve("home", "nav:settings", false));
        assert_eq!(resolve("home", "home.select.loop", false), None);
        assert_eq!(resolve("home", "home.clear.other", false), None);
    }

    #[test]
    fn route_and_action_identity_select_the_label_and_artwork_treatment() {
        assert_eq!(resolve("about", "nav:back", false), Some(Icon::centered("cancel", 24)));
        assert_eq!(resolve("settings", "nav:back", false), Some(Icon::centered("back", 24)));
        assert_eq!(resolve("incidents", "back", false), Some(Icon::centered("back", 24)));
        assert_eq!(resolve("settings", "save", false), Some(Icon::centered("check", 24)));
        assert_eq!(resolve("settings", "tile.save", false), Some(Icon { role: "save", dp: 20, leading: true }));
        assert_eq!(resolve("home", "draft.cancel", false), Some(Icon::leading("cancel")));
        assert_eq!(resolve("home", "clear.confirm.one", false), Some(Icon::leading("delete")));
        assert_eq!(resolve("home", "export.confirm", false), None); // Released export warning has a text-only confirm.
        assert_eq!(resolve("library", "row-key.37.confirm-delete", false), Some(Icon::leading("delete")));
        assert_eq!(resolve("library", "row-key.37.name", false), None);
        for (action, role) in [("nav:back", "back"), ("nav:settings", "settings"),
            ("library.selection.clear", "cancel"), ("library.selection.share", "share"),
            ("library.selection.delete", "delete")] {
            assert_eq!(resolve("library", action, false), Some(Icon::centered(role, 23)));
        }
        assert_eq!(resolve("library", "nav:about", false), Some(Icon::centered("brand", 46)));
        assert_eq!(resolve("settings", "row-key.37.confirm-delete", false), None);
    }
}
