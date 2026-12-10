use crate::{bridge::{self, Error, Result}, documents::{Cell, Documents, Table}, platform::Platform};
use jni::{JNIEnv, objects::JObject, signature::{Primitive, ReturnType}, sys::jvalue};
use reverb_core::storage::{canonical_document_tree_id, storage_key, AssetKey, StorageType, Observation,
    ProviderBackend, ProviderRow, ProviderOpen, ProviderFile, ProviderDelete, ProviderRename, ProviderConsent,
    MEDIASTORE_DIRECTORY_ID, MEDIASTORE_RELATIVE_PATH};
use std::{collections::HashSet, io, sync::Arc};

const MEDIA: &str = "content://media/external/audio/media";
const DIRECTORY_MIME: &str = "vnd.android.document/directory";
pub struct AndroidProvider { documents: Documents }
impl AndroidProvider {
    pub fn new(platform: Arc<Platform>) -> Self { Self { documents: Documents { platform } } }
    fn key(key: &AssetKey) -> io::Result<()> {
        if key.storage == StorageType::File || storage_key(key.storage, key.id.clone())? != *key {
            return Err(io::Error::new(io::ErrorKind::InvalidInput, "unmanaged provider key"));
        }
        Ok(())
    }
    fn tree(tree: &str) -> Result<()> {
        if !canonical_document_tree_id(tree).is_ok_and(|canonical| canonical == tree) {
            return Err(Error::Invalid("noncanonical document tree".into()));
        }
        Ok(())
    }
    fn schema(storage: StorageType) -> &'static [&'static str] {
        match storage {
            StorageType::Document => &["document_id", "_display_name", "mime_type"],
            StorageType::MediaStore => &["_id", "_display_name", "mime_type", "relative_path", "is_pending"],
            StorageType::File => &[],
        }
    }
    fn field<'a>(table: &Table, row: &'a [Cell], name: &str) -> Option<&'a Cell> {
        table.columns.iter().position(|column| column == name).and_then(|index| row.get(index))
    }
    fn document_id<'a>(table: &Table, row: &'a [Cell]) -> Result<&'a str> {
        match Self::field(table, row, "document_id") {
            Some(Cell::Text(id)) if !id.trim().is_empty() && !id.contains('\0') => Ok(id),
            _ => Err(Error::Unavailable("provider document ID missing or invalid".into())),
        }
    }
    fn media_id(table: &Table, row: &[Cell]) -> Result<i64> {
        match Self::field(table, row, "_id") {
            Some(Cell::Integer(id)) if *id >= 0 => Ok(*id),
            _ => Err(Error::Unavailable("provider media ID missing or invalid".into())),
        }
    }
    fn columns(&self, storage: StorageType) -> Result<Vec<String>> {
        let mut columns = match storage {
            StorageType::File => return Err(Error::Invalid("file passed to provider transport".into())),
            StorageType::Document => vec!["document_id", "_display_name", "mime_type", "_size", "last_modified"],
            StorageType::MediaStore => {
                if self.documents.platform.sdk < 29 { return Err(Error::Unavailable("scoped MediaStore unsupported".into())); }
                vec!["_id", "_display_name", "mime_type", "_size", "date_modified", "relative_path", "is_pending"]
            }
        };
        if storage == StorageType::MediaStore && self.documents.platform.sdk >= 30 { columns.push("generation_modified"); }
        Ok(columns.into_iter().map(str::to_owned).collect())
    }
    fn decode(&self, table: &Table, row: &[Cell], id: String, storage: StorageType) -> Result<ProviderRow> {
        let field = |name: &str| table.columns.iter().position(|s| s == name).and_then(|i| row.get(i));
        let text = |name| match field(name) { Some(Cell::Text(s)) => Some(s.clone()), _ => None };
        let number = |name| match field(name) { Some(Cell::Integer(n)) => u64::try_from(*n).ok(), _ => None };
        let document = storage == StorageType::Document;
        let optional_text = |name| match field(name) {
            Some(Cell::Text(text)) if !text.contains('\0') => Ok(text.clone()),
            Some(Cell::Null) => Ok(String::new()),
            _ => Err(Error::Unavailable(format!("provider {name} has invalid type"))),
        };
        // Null descriptive metadata still counts as membership, never as selectable audio.
        let display_name = optional_text("_display_name")?;
        let mime_type = optional_text("mime_type")?;
        let document_id = if document { Some(Self::document_id(table, row)?.to_owned()) } else { None };
        if !document && text("relative_path").as_deref() != Some(MEDIASTORE_RELATIVE_PATH) {
            return Err(Error::Unavailable("provider media row left the managed directory".into()));
        }
        Ok(ProviderRow { id, display_name, mime_type, document_id, size: number("_size"),
            modified: number(if document { "last_modified" } else { "date_modified" }),
            generation_modified: number("generation_modified"), relative_path: text("relative_path"),
            pending: number("is_pending").and_then(|v| match v {0=>Some(false),1=>Some(true),_=>None}) })
    }
    fn document_uri(&self, tree: &str, document_id: Option<&str>) -> Result<String> {
        Self::tree(tree)?;
        self.documents.platform.with_env(|env| {
            let tree = Documents::uri(env, tree)?;
            let id = match document_id {
                Some(id) => JObject::from(env.new_string(id)?),
                None => env.call_static_method("android/provider/DocumentsContract", "getTreeDocumentId", "(Landroid/net/Uri;)Ljava/lang/String;", &[(&tree).into()])?.l()?,
            };
            if id.is_null() { return Err(Error::Unavailable("provider returned no tree ID".into())); }
            let uri = env.call_static_method("android/provider/DocumentsContract", "buildDocumentUriUsingTree", "(Landroid/net/Uri;Ljava/lang/String;)Landroid/net/Uri;", &[(&tree).into(), (&id).into()])?.l()?;
            if uri.is_null() { return Err(Error::Unavailable("provider returned no document URI".into())); }
            let value = env.call_method(uri, "toString", "()Ljava/lang/String;", &[])?.l()?;
            bridge::string(env, value)
        })
    }
    fn document_scope(&self, tree: &str) -> Result<(String, String)> {
        Self::tree(tree)?;
        self.documents.platform.with_env(|env| {
            let tree = Documents::uri(env, tree)?;
            let id = env.call_static_method("android/provider/DocumentsContract", "getTreeDocumentId",
                "(Landroid/net/Uri;)Ljava/lang/String;", &[(&tree).into()])?.l()?;
            if id.is_null() { return Err(Error::Unavailable("document tree ID missing".into())); }
            let uri = env.call_static_method("android/provider/DocumentsContract", "buildDocumentUriUsingTree",
                "(Landroid/net/Uri;Ljava/lang/String;)Landroid/net/Uri;", &[(&tree).into(), (&id).into()])?.l()?;
            if uri.is_null() { return Err(Error::Unavailable("document root URI missing".into())); }
            let spelling = env.call_method(uri, "toString", "()Ljava/lang/String;", &[])?.l()?;
            Ok((bridge::string(env, spelling)?, bridge::string(env, id)?))
        })
    }
    fn require_root(&self, uri: &str, id: &str) -> Result<()> {
        let columns = vec!["document_id".into(), "mime_type".into()];
        let table = self.documents.query(uri, &columns, None, &[], None, 1)?;
        table.require_columns(&["document_id", "mime_type"])?;
        let [row] = table.rows.as_slice() else { return Err(Error::Unavailable("document root unavailable".into())); };
        if Self::document_id(&table, row)? != id ||
            !matches!(Self::field(&table, row, "mime_type"), Some(Cell::Text(mime)) if mime == DIRECTORY_MIME)
        { return Err(Error::Unavailable("document root changed".into())); }
        Ok(())
    }
    fn item_id(&self, item: &str) -> Result<String> {
        self.documents.platform.with_env(|env| {
            let uri = Documents::uri(env, item)?;
            let id = env.call_static_method("android/provider/DocumentsContract", "getDocumentId",
                "(Landroid/net/Uri;)Ljava/lang/String;", &[(&uri).into()])?.l()?;
            bridge::string(env, id)
        })
    }
    fn value_text(env: &mut JNIEnv<'_>, values: &JObject<'_>, key: &str, value: &str) -> Result<()> {
        let key = env.new_string(key)?; let value = env.new_string(value)?;
        env.call_method(values, "put", "(Ljava/lang/String;Ljava/lang/String;)V", &[(&key).into(), (&value).into()])?;
        Ok(())
    }
    fn value_int(env: &mut JNIEnv<'_>, values: &JObject<'_>, key: &str, value: i32) -> Result<()> {
        let key = env.new_string(key)?;
        let value = env.call_static_method("java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", &[value.into()])?.l()?;
        env.call_method(values, "put", "(Ljava/lang/String;Ljava/lang/Integer;)V", &[(&key).into(), (&value).into()])?;
        Ok(())
    }
    fn value_long(env: &mut JNIEnv<'_>, values: &JObject<'_>, key: &str, value: i64) -> Result<()> {
        let key = env.new_string(key)?;
        let value = env.call_static_method("java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", &[value.into()])?.l()?;
        if value.is_null() { return Err(Error::Unavailable("cannot box MediaStore size".into())); }
        env.call_method(values, "put", "(Ljava/lang/String;Ljava/lang/Long;)V", &[(&key).into(), (&value).into()])?;
        Ok(())
    }
    fn require_expected(&self, key: &AssetKey, expected: &ProviderRow) -> io::Result<()> {
        Self::key(key)?;
        if expected.id != key.id || expected.display_name.trim().is_empty() || expected.mime_type.is_empty() ||
            expected.mime_type == DIRECTORY_MIME || (key.storage == StorageType::MediaStore &&
                (expected.relative_path.as_deref() != Some(MEDIASTORE_RELATIVE_PATH) || expected.pending.is_none()))
        { return Err(io::Error::other("provider mutation lacks a complete admitted row")); }
        if self.observe(key)? != Observation::Present(expected.clone()) { return Err(io::Error::other("provider object changed before mutation")); }
        Ok(())
    }
    fn media_guard(&self, expected: &ProviderRow) -> (String, Vec<String>) {
        let mut predicates = vec!["_display_name = ?".into(), "mime_type = ?".into()];
        let mut args = vec![expected.display_name.clone(), expected.mime_type.clone()];
        for (column, value) in [("_size", expected.size), ("date_modified", expected.modified), ("generation_modified", expected.generation_modified), ("is_pending", expected.pending.map(u64::from))] {
            if column == "generation_modified" && !self.media_store_generation_supported() { continue; }
            if let Some(value) = value { predicates.push(format!("{column} = ?")); args.push(value.to_string()); }
            else { predicates.push(format!("{column} IS NULL")); }
        }
        if let Some(path) = &expected.relative_path { predicates.push("relative_path = ?".into()); args.push(path.clone()); }
        (predicates.join(" AND "), args)
    }
    fn mutation_failure(&self, env: &mut JNIEnv<'_>, error: jni::errors::Error) -> Result<ProviderConsent> {
        let java_exception = matches!(error, jni::errors::Error::JavaException);
        let primary = Error::from(error);
        let exception = match bridge::take_exception(env) {
            Ok(Some(exception)) => exception,
            Ok(None) => return Err(primary),
            Err(secondary) => return Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
        };
        if !java_exception {
            return Err(Error::PendingJava { primary: Box::new(primary), exception: bridge::inspect_throwable(env, &exception) });
        }
        let classified = (|| -> Result<Option<ProviderConsent>> {
            if self.documents.platform.sdk >= 30 && env.is_instance_of(&*exception, "java/lang/SecurityException")? {
                // Only the active Library queue may construct createWriteRequest after proof revalidation.
                return Ok(Some(ProviderConsent::marker()));
            }
            if self.documents.platform.sdk == 29 && env.is_instance_of(&*exception, "android/app/RecoverableSecurityException")? {
                let action = env.call_method(&*exception, "getUserAction", "()Landroid/app/RemoteAction;", &[])?.l()?;
                if action.is_null() { return Err(Error::Unavailable("provider returned no consent action".into())); }
                let action = env.auto_local(action);
                let pending = env.call_method(&*action, "getActionIntent", "()Landroid/app/PendingIntent;", &[])?.l()?;
                if pending.is_null() { return Err(Error::Unavailable("provider returned no consent intent".into())); }
                let pending = env.auto_local(pending);
                return Ok(Some(ProviderConsent::new(bridge::global(env, &pending)?)));
            }
            Ok(None)
        })();
        match bridge::normalize_pending(env, classified) {
            Ok(Some(consent)) => Ok(consent),
            outcome => {
                let primary = Error::PendingJava { primary: Box::new(primary), exception: bridge::inspect_throwable(env, &exception) };
                match outcome {
                    Err(secondary) => Err(Error::Secondary { primary: Box::new(primary), secondary: Box::new(secondary) }),
                    _ => Err(primary),
                }
            }
        }
    }
}
impl ProviderBackend for AndroidProvider {
    fn media_store_generation_supported(&self) -> bool { self.documents.platform.sdk >= 30 }
    fn observe(&self, key: &AssetKey) -> io::Result<Observation<ProviderRow>> {
        Self::key(key)?;
        let columns = self.columns(key.storage).map_err(as_io)?;
        let table = self.documents.query(&key.id, &columns, None, &[], None, 1).map_err(as_io)?;
        table.require_columns(Self::schema(key.storage)).map_err(as_io)?;
        match table.rows.as_slice() {
            [] => Ok(Observation::Missing),
            [row] => {
                match key.storage {
                    StorageType::Document => {
                        if Self::document_id(&table, row).map_err(as_io)? != self.item_id(&key.id).map_err(as_io)? {
                            return Err(io::Error::other("provider returned another document ID"));
                        }
                    }
                    StorageType::MediaStore => {
                        let id = Self::media_id(&table, row).map_err(as_io)?.to_string();
                        if key.id.rsplit('/').next() != Some(id.as_str()) {
                            return Err(io::Error::other("provider returned another media ID"));
                        }
                    }
                    StorageType::File => return Err(io::Error::other("not a provider asset")),
                }
                Ok(Observation::Present(self.decode(&table, row, key.id.clone(), key.storage).map_err(as_io)?))
            }
            _ => Err(io::Error::other("ambiguous direct provider result")),
        }
    }
    fn list(&self, storage: StorageType, directory: &str) -> io::Result<Vec<ProviderRow>> {
        let columns = self.columns(storage).map_err(as_io)?;
        let root_id = if storage == StorageType::Document { Some(self.document_scope(directory).map_err(as_io)?.1) } else { None };
        let table = match storage {
            StorageType::Document => self.documents.query(&self.documents.children_uri(directory).map_err(as_io)?, &columns, None, &[], None, usize::MAX),
            StorageType::MediaStore if directory == MEDIASTORE_DIRECTORY_ID => self.documents.query(MEDIA, &columns,
                Some("relative_path = ?"), &[MEDIASTORE_RELATIVE_PATH.into()], None, usize::MAX),
            _ => return Err(io::Error::new(io::ErrorKind::InvalidInput, "unmanaged provider directory")),
        }.map_err(as_io)?;
        table.require_columns(Self::schema(storage)).map_err(as_io)?;
        let mut rows = Vec::with_capacity(table.rows.len());
        let mut seen = HashSet::with_capacity(table.rows.len());
        for row in &table.rows {
            let id = match storage {
                StorageType::Document => {
                    let id = Self::document_id(&table, row).map_err(as_io)?;
                    if root_id.as_deref() == Some(id) || !seen.insert(id.to_owned()) {
                        return Err(io::Error::other("provider returned root self-child or duplicate document ID"));
                    }
                    self.document_uri(directory, Some(id)).map_err(as_io)?
                }
                _ => {
                    let id = Self::media_id(&table, row).map_err(as_io)?;
                    if !seen.insert(id.to_string()) { return Err(io::Error::other("provider returned duplicate media ID")); }
                    format!("{MEDIA}/{id}")
                }
            };
            rows.push(self.decode(&table, row, id, storage).map_err(as_io)?);
        }
        Ok(rows)
    }
    fn open(&self, key: &AssetKey, mode: ProviderOpen) -> io::Result<ProviderFile> {
        Self::key(key)?;
        self.documents.open(&key.id, match mode {ProviderOpen::Read=>"r",ProviderOpen::ReadWrite=>"rw"}).map_err(as_io)
    }
    fn state(&self, key: &AssetKey) -> io::Result<Observation<()>> {
        Self::key(key)?;
        if key.storage != StorageType::Document {
            return Ok(match self.observe(key)? {
                Observation::Present(_) => Observation::Present(()),
                Observation::Missing => Observation::Missing,
                Observation::Unavailable => Observation::Unavailable,
            });
        }
        let columns = vec!["document_id".into()];
        let table = self.documents.query(&key.id, &columns, None, &[], None, 1).map_err(as_io)?;
        table.require_columns(&["document_id"]).map_err(as_io)?;
        match table.rows.as_slice() {
            [] => Ok(Observation::Missing),
            [row] if Self::document_id(&table, row).map_err(as_io)? == self.item_id(&key.id).map_err(as_io)? =>
                Ok(Observation::Present(())),
            _ => Err(io::Error::other("provider returned an ambiguous document existence observation")),
        }
    }
    fn list_with_confirmed_root(&self, directory: &str) -> io::Result<Vec<ProviderRow>> {
        let (root_uri, root_id) = self.document_scope(directory).map_err(as_io)?;
        self.require_root(&root_uri, &root_id).map_err(as_io)?;
        let rows = self.list(StorageType::Document, directory)?;
        self.require_root(&root_uri, &root_id).map_err(as_io)?;
        Ok(rows)
    }
    fn create(&self, storage: StorageType, directory: &str, name: &str, mime: &str) -> io::Result<String> {
        match storage {
            StorageType::Document => self.documents.create(&self.document_uri(directory, None).map_err(as_io)?, mime, name).map_err(as_io),
            StorageType::MediaStore if directory == MEDIASTORE_DIRECTORY_ID && self.documents.platform.sdk >= 29 => {
                self.documents.platform.with_env(|env| {
                    let resolver = self.documents.resolver(env)?;
                    let uri = Documents::uri(env, MEDIA)?;
                    let values = env.new_object("android/content/ContentValues", "()V", &[])?;
                    for (key,value) in [("_display_name",name),("mime_type",mime),("relative_path",MEDIASTORE_RELATIVE_PATH)] { Self::value_text(env,&values,key,value)?; }
                    Self::value_int(env,&values,"is_pending",1)?;
                    Self::value_long(env,&values,"_size",0)?;
                    let uri = env.call_method(resolver,"insert","(Landroid/net/Uri;Landroid/content/ContentValues;)Landroid/net/Uri;",&[(&uri).into(),(&values).into()])?.l()?;
                    if uri.is_null() { return Err(Error::Unavailable("MediaStore rejected creation".into())); }
                    let value = env.call_method(uri,"toString","()Ljava/lang/String;",&[])?.l()?;
                    bridge::string(env,value)
                }).map_err(as_io)
            }
            _ => Err(io::Error::new(io::ErrorKind::InvalidInput,"unmanaged output directory")),
        }
    }
    fn rename(&self, key: &AssetKey, expected: &ProviderRow, name: &str, publish: bool) -> io::Result<ProviderRename> {
        if name.trim().is_empty() || name.contains('\0') {
            return Ok(ProviderRename::Rejected(io::Error::new(io::ErrorKind::InvalidInput, "invalid provider rename name")));
        }
        if let Err(error) = self.require_expected(key, expected) { return Ok(ProviderRename::Rejected(error)); }
        let mut attempted = false;
        let result = self.documents.platform.with_env(|env| {
            let resolver = self.documents.resolver(env)?;
            if resolver.is_null() { return Err(Error::Unavailable("provider resolver unavailable".into())); }
            let uri = Documents::uri(env,&key.id)?;
            if uri.is_null() { return Err(Error::Unavailable("provider URI unavailable".into())); }
            if key.storage == StorageType::Document {
                let name = env.new_string(name)?;
                let class = env.find_class("android/provider/DocumentsContract")?;
                let method = env.get_static_method_id(&class, "renameDocument",
                    "(Landroid/content/ContentResolver;Landroid/net/Uri;Ljava/lang/String;)Landroid/net/Uri;")?;
                let arguments = [jvalue { l: resolver.as_raw() }, jvalue { l: uri.as_raw() }, jvalue { l: name.as_raw() }];
                attempted = true;
                // SAFETY: the resolved SDK static method takes these three object
                // arguments and returns Uri. All lookup/preparation precedes attempted.
                let renamed = unsafe { env.call_static_method_unchecked(&class, method, ReturnType::Object, &arguments) }?.l()?;
                if renamed.is_null() { return Err(Error::Unavailable("document rename returned no candidate; postcondition required".into())); }
                let spelling = env.call_method(renamed, "toString", "()Ljava/lang/String;", &[])?.l()?;
                return Ok(ProviderRename::Submitted(bridge::string(env, spelling)?));
            }
            let values = env.new_object("android/content/ContentValues","()V",&[])?;
            Self::value_text(env,&values,"_display_name",name)?;
            if publish { Self::value_int(env,&values,"is_pending",0)?; }
            let (selection,args) = self.media_guard(expected);
            let selection = env.new_string(selection)?;
            let args = crate::documents::strings(env,&args)?;
            let method = env.get_method_id("android/content/ContentResolver", "update",
                "(Landroid/net/Uri;Landroid/content/ContentValues;Ljava/lang/String;[Ljava/lang/String;)I")?;
            let arguments = [jvalue { l: uri.as_raw() }, jvalue { l: values.as_raw() },
                jvalue { l: selection.as_raw() }, jvalue { l: args.as_raw() }];
            attempted = true;
            // SAFETY: resolver is a ContentResolver, this resolved method takes the
            // four prepared object arguments and returns int per the fixed SDK API.
            let updated = unsafe { env.call_method_unchecked(&resolver, method,
                ReturnType::Primitive(Primitive::Int), &arguments) };
            match updated {
                Ok(count) => if count.i()? == 1 { Ok(ProviderRename::Submitted(key.id.clone())) }
                    else { Err(Error::Unavailable("media rename count uncertain; postcondition required".into())) },
                Err(error) if !publish => self.mutation_failure(env, error).map(ProviderRename::ConsentRequired),
                Err(error) => Err(Error::from(error)),
            }
        });
        match result {
            Err(error) if !attempted => Ok(ProviderRename::Rejected(as_io(error))),
            result => result.map_err(as_io),
        }
    }
    fn delete(&self, key: &AssetKey, expected: &ProviderRow) -> io::Result<ProviderDelete> {
        if let Err(error) = self.require_expected(key, expected) { return Ok(ProviderDelete::Rejected(error)); }
        let mut attempted = false;
        let result = self.documents.platform.with_env(|env| {
            let resolver = self.documents.resolver(env)?;
            if resolver.is_null() { return Err(Error::Unavailable("provider resolver unavailable".into())); }
            let uri = Documents::uri(env,&key.id)?;
            if uri.is_null() { return Err(Error::Unavailable("provider URI unavailable".into())); }
            if key.storage == StorageType::Document {
                // Do not wrap Documents::delete_document: its internal preparation would
                // blur the no-call / may-have-applied boundary required by the core journal.
                let class = env.find_class("android/provider/DocumentsContract")?;
                let method = env.get_static_method_id(&class, "deleteDocument",
                    "(Landroid/content/ContentResolver;Landroid/net/Uri;)Z")?;
                let arguments = [jvalue { l: resolver.as_raw() }, jvalue { l: uri.as_raw() }];
                attempted = true;
                // SAFETY: method resolved above on this class, two non-null object arguments,
                // and the boolean return type are exactly the fixed SDK signature.
                let deleted = unsafe { env.call_static_method_unchecked(&class, method,
                    ReturnType::Primitive(Primitive::Boolean), &arguments) }?.z()?;
                return if deleted { Ok(ProviderDelete::Submitted) }
                    else { Err(Error::Unavailable("document delete returned false; postcondition required".into())) };
            }
            let (selection,args) = self.media_guard(expected);
            let selection = env.new_string(selection)?;
            let args = crate::documents::strings(env,&args)?;
            let method = env.get_method_id("android/content/ContentResolver", "delete",
                "(Landroid/net/Uri;Ljava/lang/String;[Ljava/lang/String;)I")?;
            let arguments = [jvalue { l: uri.as_raw() }, jvalue { l: selection.as_raw() }, jvalue { l: args.as_raw() }];
            attempted = true;
            // SAFETY: resolver is a ContentResolver, the resolved method has the three
            // object arguments above and returns int; lookup/preparation are already complete.
            let result = unsafe { env.call_method_unchecked(&resolver, method,
                ReturnType::Primitive(Primitive::Int), &arguments) };
            match result {
                Ok(value) => if value.i()? == 1 { Ok(ProviderDelete::Submitted) }
                    else { Err(Error::Unavailable("media delete count uncertain; postcondition required".into())) },
                Err(error) => self.mutation_failure(env, error).map(ProviderDelete::ConsentRequired),
            }
        });
        match result {
            Err(error) if !attempted => Ok(ProviderDelete::Rejected(as_io(error))),
            result => result.map_err(as_io),
        }
    }
}
fn as_io(error: Error) -> io::Error {
    match error { Error::Io(error) => error, error => io::Error::other(error) }
}
