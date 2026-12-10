//! Render-scoped Android resources. Android owns locale selection, plural rules and
//! positional formatting; display arguments never become application identities.
use crate::bridge::{self, Error, Result};
use jni::{objects::{AutoLocal, JObject}, JNIEnv};
use reverb_ui::ResourceArg;

/// Owns local references only. Construct and drop within the caller's JNI frame;
/// never retain this wrapper across frames or send it to a worker.
pub struct Resources<'local> {
    resources: AutoLocal<'local, JObject<'local>>,
    package: AutoLocal<'local, JObject<'local>>,
}

impl<'local> Resources<'local> {
    /// Use the live View Context for UI, and an application Context only for
    /// process-owned surfaces. There is deliberately no global-context fallback.
    pub fn from_context(env: &mut JNIEnv<'local>, context: &JObject<'_>) -> Result<Self> {
        bridge::normalize_pending(env, Ok(()))?;
        let outcome = (|| -> Result<Self> {
            if context.is_null() { return Err(Error::Invalid("missing resource context".into())); }
            let resources = env.call_method(context, "getResources",
                "()Landroid/content/res/Resources;", &[])?.l()?;
            let resources = env.auto_local(resources);
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if resources.is_null() { return Err(Error::Invalid("context resources unavailable".into())); }
            let package = env.call_method(context, "getPackageName", "()Ljava/lang/String;", &[])?.l()?;
            let package = env.auto_local(package);
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if package.is_null() { return Err(Error::Invalid("context resource package unavailable".into())); }
            Ok(Self { resources, package })
        })();
        bridge::normalize_pending(env, outcome)
    }

    /// Empty arguments select raw getString(I), preserving literal percent signs.
    /// Nonempty arguments use Android's typed, locale-aware Object[] formatter.
    pub fn string(&self, env: &mut JNIEnv<'_>, key: &str,
        args: &[ResourceArg<'_>]) -> Result<Option<String>> {
        self.read(env, key, None, args)
    }

    /// Quantity selects the plural independently of formatting arguments. Passing
    /// a count argument is valid even when the chosen plural has no placeholder.
    /// Empty arguments select raw getQuantityString(II).
    pub fn quantity(&self, env: &mut JNIEnv<'_>, key: &str, quantity: i32,
        args: &[ResourceArg<'_>]) -> Result<Option<String>> {
        self.read(env, key, Some(quantity), args)
    }

    fn read(&self, env: &mut JNIEnv<'_>, key: &str, quantity: Option<i32>,
        args: &[ResourceArg<'_>]) -> Result<Option<String>> {
        bridge::normalize_pending(env, Ok(()))?;
        let outcome = bridge::rust_frame(env, 24, |env| {
            let key = env.new_string(key)?;
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if key.is_null() { return Err(Error::Unavailable("cannot allocate resource name".into())); }
            let kind = env.new_string(if quantity.is_some() { "plurals" } else { "string" })?;
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            if kind.is_null() { return Err(Error::Unavailable("cannot allocate resource type".into())); }
            let id = env.call_method(&*self.resources, "getIdentifier",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I",
                &[(&key).into(), (&kind).into(), (&*self.package).into()])?.i()?;
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            // Resource IDs are signed JNI ints; any nonzero value is valid here.
            if id == 0 { return Ok(None); }
            let text = if args.is_empty() {
                match quantity {
                    None => env.call_method(&*self.resources, "getString", "(I)Ljava/lang/String;", &[id.into()])?.l()?,
                    Some(n) => env.call_method(&*self.resources, "getQuantityString", "(II)Ljava/lang/String;",
                        &[id.into(), n.into()])?.l()?,
                }
            } else {
                let count = i32::try_from(args.len()).map_err(|_| Error::Invalid("too many resource arguments".into()))?;
                let values = env.new_object_array(count, "java/lang/Object", JObject::null())?;
                if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
                if values.is_null() { return Err(Error::Unavailable("cannot allocate resource arguments".into())); }
                for (index, arg) in args.iter().enumerate() {
                    // Bound even method-lookup temporaries independently of argument
                    // count. The outer array owns each element after this frame pops.
                    bridge::rust_frame(env, 8, |env| {
                        let value = match *arg {
                            ResourceArg::Text(s) => JObject::from(env.new_string(s)?),
                            ResourceArg::I32(n) => env.call_static_method("java/lang/Integer", "valueOf",
                                "(I)Ljava/lang/Integer;", &[n.into()])?.l()?,
                            ResourceArg::I64(n) => env.call_static_method("java/lang/Long", "valueOf",
                                "(J)Ljava/lang/Long;", &[n.into()])?.l()?,
                            ResourceArg::F64(n) => env.call_static_method("java/lang/Double", "valueOf",
                                "(D)Ljava/lang/Double;", &[n.into()])?.l()?,
                        };
                        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
                        if value.is_null() { return Err(Error::Unavailable("cannot allocate resource argument".into())); }
                        env.set_object_array_element(&values, index as i32, &value)?;
                        if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
                        Ok(())
                    })?;
                }
                match quantity {
                    None => env.call_method(&*self.resources, "getString", "(I[Ljava/lang/Object;)Ljava/lang/String;",
                        &[id.into(), (&values).into()])?.l()?,
                    Some(n) => env.call_method(&*self.resources, "getQuantityString", "(II[Ljava/lang/Object;)Ljava/lang/String;",
                        &[id.into(), n.into(), (&values).into()])?.l()?,
                }
            };
            if env.exception_check()? { return Err(jni::errors::Error::JavaException.into()); }
            // Null, type, formatting and Resources.NotFoundException failures are
            // genuine errors, not optional lookup misses.
            bridge::string(env, text).map(Some)
        });
        bridge::normalize_pending(env, outcome)
    }
}
