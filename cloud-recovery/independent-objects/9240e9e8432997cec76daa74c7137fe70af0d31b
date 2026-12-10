//! Reverb's Android JNI window and app-owned native drawing entry points.
#[cfg(target_os = "android")]
mod about;
#[cfg(target_os = "android")]
mod anchored_menu;
#[cfg(target_os = "android")]
mod confirm;
mod appearance;
mod catalog;
mod boot_status;
mod home;
mod home_range;
mod incidents;
mod library;
mod onboarding;
mod scenes;
mod settings;
#[cfg(target_os = "android")]
mod settings_selectors;
mod settings_dropdown;
mod blob;
#[cfg(target_os = "android")]
mod feedback;
mod range;
mod fine_puck;
mod clearance_dial;
mod compression_slider;
mod toolbar_icons;
mod window;

#[cfg(target_os = "android")]
mod android {
    use crate::window;
    use std::{cell::RefCell, collections::HashMap, rc::Rc, sync::atomic::{AtomicI64, Ordering}};
    use jni::{EnvUnowned, errors::ThrowRuntimeExAndDefault, objects::{JByteArray, JClassLoader, JObject}, sys::{jboolean, jfloat, jint, jintArray, jlong}};
    use window::{Result, Window, WindowError};

    thread_local! {
        static WINDOWS: RefCell<HashMap<i64, Rc<RefCell<Window>>>> = RefCell::default();
    }
    static NEXT_WINDOW: AtomicI64 = AtomicI64::new(1);

    fn lookup(handle: i64) -> Result<Rc<RefCell<Window>>> {
        WINDOWS.with_borrow(|windows| windows.get(&handle).cloned()).ok_or(WindowError::Invalid("Closed window or wrong thread"))
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_smallthingz_reverb_NativeReverbWindow_nativeOpen<'a>(
        mut incoming: EnvUnowned<'a>, owner: JObject<'a>, host: JObject<'a>, backdrop: JObject<'a>, fields: JObject<'a>, loader: JClassLoader<'a>,
    ) -> jlong {
        incoming.with_env(|env| -> Result<i64> {
            let window = Window::new(env, &owner, &host, &backdrop, &fields, &loader)?;
            let id = NEXT_WINDOW.fetch_update(Ordering::Relaxed, Ordering::Relaxed, |n| n.checked_add(1))
                .map_err(|_| WindowError::Invalid("Window IDs exhausted"))?;
            WINDOWS.with_borrow_mut(|windows| windows.insert(id, Rc::new(RefCell::new(window))));
            Ok(id)
        }).resolve::<ThrowRuntimeExAndDefault>()
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_smallthingz_reverb_NativeReverbWindow_nativePresent<'a>(
        mut incoming: EnvUnowned<'a>, _: JObject<'a>, handle: jlong, page: JByteArray<'a>,
        width: jint, height: jint, density: jfloat, dark: jboolean, rtl: jboolean, font_scale: jfloat, clearance_width_dp: jint, tile_gutter_dp: jint, compression_height_px: jint,
    ) -> jintArray {
        incoming.with_env(|env| -> Result<jintArray> {
            let owner = lookup(handle)?;
            let mut window = owner.try_borrow_mut().map_err(|_| WindowError::Invalid("Reentrant presentation"))?;
            if !page.is_null() {
                let bytes = env.convert_byte_array(&page)?;
                let (page, catalog) = window::Page::decode(&bytes)?;
                window.bind(page, catalog)?;
            }
            let geometry = window.present(env, width, height, density, dark, rtl, font_scale,
                crate::settings::Geometry { clearance_width_dp, tile_gutter_dp, compression_height_px })?;
            let output = env.new_int_array(geometry.len())?;
            output.set_region(env, 0, &geometry)?;
            Ok(output.into_raw())
        }).resolve::<ThrowRuntimeExAndDefault>()
    }

    #[unsafe(no_mangle)]
    pub extern "system" fn Java_app_smallthingz_reverb_NativeReverbWindow_nativeClose<'a>(
        mut incoming: EnvUnowned<'a>, _: JObject<'a>, handle: jlong,
    ) {
        incoming.with_env(|env| -> Result<()> {
            let owner = lookup(handle)?;
            owner.try_borrow_mut().map_err(|_| WindowError::Invalid("Reentrant close"))?.close(env)?;
            WINDOWS.with_borrow_mut(|windows| windows.remove(&handle));
            Ok(())
        }).resolve::<ThrowRuntimeExAndDefault>()
    }
}
