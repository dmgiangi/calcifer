use super::audit::{Product, Quantity, Unit, decimal_milli, normalized};
use super::{FileEntry, Manifest, sha256};
use serde::Deserialize;
use serde_json::value::RawValue;
use sqlx::{PgPool, Postgres, Transaction, types::Json};
use std::collections::BTreeMap;

#[cfg(test)]
use super::{MAX_REVISION, PUBLICATION_LOCK, hex, kebab_case, verified_bytes};
#[cfg(test)]
use std::{
    env, fs,
    fs::{File, OpenOptions},
    io::{self, Write},
    os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt},
    path::{Path, PathBuf},
};

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Products {
    schema_version: i64,
    products: Vec<SourceProduct>,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SourceProduct {
    id: String,
    #[serde(default)]
    quick_quantities: Vec<Preset>,
}

#[derive(Deserialize)]
struct Preset {
    amount: Box<RawValue>,
    unit: Unit,
}

#[derive(Deserialize)]
struct Translation {
    name: String,
    #[serde(default)]
    aliases: Vec<String>,
}

impl Translation {
    fn names(self) -> Vec<String> {
        std::iter::once(self.name)
            .chain(self.aliases)
            // A NUL cannot match accepted item text and cannot enter PostgreSQL text.
            .filter(|name| !name.contains('\0'))
            .collect()
    }
}

#[cfg(test)]
pub(crate) struct Prepared {
    schema_version: i64,
    files: BTreeMap<String, Vec<u8>>,
    products: Vec<Product>,
}

// Historical filesystem fixtures for the integration/contract tests only.
#[cfg(test)]
pub(crate) fn prepare(
    bundle: &Path,
    validate: impl FnOnce(&Path) -> Result<(), &'static str>,
) -> Result<Prepared, &'static str> {
    let files = read_bundle(bundle).map_err(|_| "could not read catalog bundle")?;
    let scratch =
        Scratch::new(&env::temp_dir()).map_err(|_| "could not create catalog snapshot")?;
    for (path, bytes) in &files {
        let output = scratch.0.join(path);
        fs::create_dir_all(output.parent().expect("file is under snapshot"))
            .and_then(|()| fs::write(output, bytes))
            .map_err(|_| "could not write catalog snapshot")?;
    }
    validate(&scratch.0)?;
    let (schema_version, products) = lookup_for_files(&files)?;
    Ok(Prepared {
        schema_version,
        files,
        products,
    })
}

pub(super) fn lookup_for_files(
    files: &BTreeMap<String, Vec<u8>>,
) -> Result<(i64, Vec<Product>), &'static str> {
    let products: Products = read_json(files, "products.json")?;
    if products.schema_version != 1 {
        return Err("unsupported catalog bundle format");
    }
    let mut it: BTreeMap<String, Translation> = read_json(files, "locales/it.json")?;
    let mut en: BTreeMap<String, Translation> = read_json(files, "locales/en.json")?;
    let mut lookup = Vec::with_capacity(products.products.len());
    for product in products.products {
        let it = it
            .remove(&product.id)
            .ok_or("catalog product missing Italian text")?
            .names();
        let en = en
            .remove(&product.id)
            .ok_or("catalog product missing English text")?
            .names();
        let presets = product
            .quick_quantities
            .into_iter()
            .map(|preset| {
                let milli = decimal_milli(preset.amount.get())
                    .ok_or("catalog preset amount cannot be indexed")?;
                Ok(Quantity {
                    milli,
                    unit: preset.unit,
                })
            })
            .collect::<Result<Vec<_>, &'static str>>()?;
        lookup.push(Product {
            id: product.id,
            it,
            en,
            presets,
        });
    }
    if !it.is_empty() || !en.is_empty() {
        return Err("catalog translation does not belong to a product");
    }
    lookup.sort_unstable_by(|a, b| a.id.cmp(&b.id));
    Ok((products.schema_version, lookup))
}

fn read_json<T: serde::de::DeserializeOwned>(
    files: &BTreeMap<String, Vec<u8>>,
    path: &str,
) -> Result<T, &'static str> {
    let bytes = files.get(path).ok_or("required catalog file missing")?;
    serde_json::from_slice(bytes).map_err(|_| "could not index validated catalog JSON")
}

#[cfg(test)]
fn read_bundle(bundle: &Path) -> io::Result<BTreeMap<String, Vec<u8>>> {
    fn unexpected() -> io::Error {
        io::Error::other("unexpected catalog entry")
    }
    let mut files = BTreeMap::new();
    // Mirror the validator's payload boundary. README, scripts, other locale
    // files and non-SVG icon-directory entries are not part of a publication.
    for entry in fs::read_dir(bundle)? {
        let entry = entry?;
        let name = entry.file_name();
        match name.to_str() {
            Some("products.json") if entry.file_type()?.is_file() => {
                files.insert("products.json".into(), fs::read(entry.path())?);
            }
            Some(parent @ ("locales" | "icons")) if entry.file_type()?.is_dir() => {
                for child in fs::read_dir(entry.path())? {
                    let child = child?;
                    let name = child.file_name();
                    let is_payload = match parent {
                        "locales" => name == "en.json" || name == "it.json",
                        _ => {
                            Path::new(&name).extension().is_some_and(|ext| ext == "svg")
                                || name == ".svg"
                        }
                    };
                    if !is_payload {
                        continue;
                    }
                    let name = name.to_str().ok_or_else(unexpected)?;
                    if !child.file_type()?.is_file()
                        || (parent == "icons" && !name.strip_suffix(".svg").is_some_and(kebab_case))
                    {
                        return Err(unexpected());
                    }
                    files.insert(format!("{parent}/{name}"), fs::read(child.path())?);
                }
            }
            Some("products.json" | "locales" | "icons") => return Err(unexpected()),
            _ => (),
        }
    }
    Ok(files)
}

#[cfg(test)]
struct Scratch(PathBuf);

#[cfg(test)]
impl Scratch {
    fn new(parent: &Path) -> io::Result<Self> {
        use std::fs::DirBuilder;
        let mut nonce = [0; 16];
        aws_lc_rs::rand::fill(&mut nonce)
            .map_err(|_| io::Error::other("could not create a unique workspace"))?;
        let path = parent.join(format!(".hibi-catalog-{}", hex(&nonce)));
        DirBuilder::new().mode(0o700).create(&path)?;
        Ok(Self(path))
    }
}

#[cfg(test)]
impl Drop for Scratch {
    fn drop(&mut self) {
        // This is a unique, private child directory created above, not the backing store.
        let _ = fs::remove_dir_all(&self.0);
    }
}

#[cfg(test)]
fn write_file(path: &Path, bytes: &[u8], mode: u32) -> io::Result<()> {
    let mut file = OpenOptions::new()
        .write(true)
        .create_new(true)
        .mode(mode)
        .open(path)?;
    file.write_all(bytes)?;
    file.set_permissions(fs::Permissions::from_mode(mode))?;
    file.sync_all()
}

#[cfg(test)]
fn stage(objects: &Path, bundle: &Prepared) -> io::Result<Vec<FileEntry>> {
    let scratch = Scratch::new(objects)?;
    let mut entries = Vec::with_capacity(bundle.files.len());
    for (index, (path, bytes)) in bundle.files.iter().enumerate() {
        let sha256 = sha256(bytes);
        let target = objects.join(&sha256);
        if !target.try_exists()? {
            let staged = scratch.0.join(index.to_string());
            write_file(&staged, bytes, 0o444)?;
            // Atomic no-replace publication of the object key, independent of DB visibility.
            match fs::hard_link(staged, &target) {
                Ok(()) => (),
                Err(error) if error.kind() == io::ErrorKind::AlreadyExists => (),
                Err(error) => return Err(error),
            }
        }
        verified_bytes(&target, &sha256)?;
        entries.push(FileEntry {
            path: path.clone(),
            sha256,
        });
    }
    File::open(objects)?.sync_all()?;
    Ok(entries)
}

#[cfg(test)]
struct Bound<'a> {
    state: &'a Path,
    _lock: File,
    highest: i64,
}

#[cfg(test)]
impl<'a> Bound<'a> {
    fn lock(state: &'a Path) -> io::Result<Self> {
        // Both files must have been provisioned explicitly; never bootstrap from a DB restore.
        let lock = OpenOptions::new()
            .read(true)
            .write(true)
            .open(state.join("publisher.lock"))?;
        lock.try_lock()?;
        let counter = fs::read_to_string(state.join("highest-reserved"))?;
        let highest = counter
            .trim_end_matches('\n')
            .parse::<i64>()
            .ok()
            .filter(|value| (0..=MAX_REVISION).contains(value) && counter == format!("{value}\n"))
            .ok_or_else(|| io::Error::other("invalid durable revision bound"))?;
        Ok(Self {
            state,
            _lock: lock,
            highest,
        })
    }

    fn reserve(&self, registered: i64) -> io::Result<i64> {
        if registered > self.highest || self.highest >= MAX_REVISION {
            return Err(io::Error::other(
                "durable revision bound cannot be reconciled",
            ));
        }
        let revision = self.highest + 1;
        let scratch = Scratch::new(self.state)?;
        let next = scratch.0.join("next");
        write_file(&next, format!("{revision}\n").as_bytes(), 0o600)?;
        fs::rename(next, self.state.join("highest-reserved"))?;
        File::open(self.state)?.sync_all()?;
        Ok(revision)
    }
}

#[cfg(test)]
pub(crate) async fn publish(
    pool: &PgPool,
    objects: &Path,
    state: &Path,
    mut bundle: Prepared,
) -> Result<i64, &'static str> {
    let bound = Bound::lock(state)
        .map_err(|_| "durable revision bound unavailable or publisher already running")?;
    let entries =
        stage(objects, &bundle).map_err(|_| "could not stage and verify catalog objects")?;
    normalize_lookup(pool, &mut bundle.products).await?;
    let registry_error = |_| "could not commit catalog registry";
    let mut tx = pool.begin().await.map_err(registry_error)?;
    sqlx::query("SELECT pg_advisory_xact_lock($1)")
        .bind(PUBLICATION_LOCK)
        .execute(&mut *tx)
        .await
        .map_err(registry_error)?;
    let registered: i64 =
        sqlx::query_scalar("SELECT coalesce(max(revision), 0) FROM shopping_catalog_publications")
            .fetch_one(&mut *tx)
            .await
            .map_err(registry_error)?;
    let revision = bound
        .reserve(registered)
        .map_err(|_| "could not reserve a durable catalog revision")?;
    let manifest = Manifest {
        schema_version: bundle.schema_version,
        revision,
        files: entries,
    };
    let bytes =
        serde_json::to_vec(&manifest).map_err(|_| "could not serialize catalog manifest")?;
    insert(&mut tx, &manifest, &bytes, bundle.products)
        .await
        .map_err(registry_error)?;
    tx.commit().await.map_err(registry_error)?;
    Ok(revision)
}

pub(super) async fn normalize_lookup(
    pool: &PgPool,
    products: &mut [Product],
) -> Result<(), &'static str> {
    // Use the same PostgreSQL NFC and Rust lowercase implementation as shopping writes.
    let names: Vec<_> = products
        .iter_mut()
        .flat_map(|p| p.it.iter_mut().chain(&mut p.en))
        .collect();
    let original: Vec<_> = names.iter().map(|name| name.as_str()).collect();
    let nfc: Vec<String> = sqlx::query_scalar(
        "SELECT normalize(name, NFC) FROM unnest($1::text[]) WITH ORDINALITY AS n(name, position) ORDER BY position",
    ).bind(original).fetch_all(pool).await.map_err(|_| "could not normalize catalog lookup")?;
    for (name, nfc) in names.into_iter().zip(nfc) {
        *name = normalized(&nfc);
    }
    Ok(())
}

pub(super) async fn insert(
    tx: &mut Transaction<'_, Postgres>,
    manifest: &Manifest,
    bytes: &[u8],
    products: Vec<Product>,
) -> Result<(), sqlx::Error> {
    let revision = manifest.revision;
    sqlx::query("INSERT INTO shopping_catalog_publications (revision, schema_version, manifest, manifest_digest, lookup) VALUES ($1,$2,$3,$4,$5)")
        .bind(revision).bind(manifest.schema_version).bind(bytes).bind(sha256(bytes)).bind(Json(products))
        .execute(&mut **tx).await?;
    for entry in &manifest.files {
        insert_file(tx, revision, entry).await?;
    }
    Ok(())
}

pub(super) fn media_type(path: &str) -> &'static str {
    if path.ends_with(".svg") {
        "image/svg+xml"
    } else {
        "application/json"
    }
}

pub(super) async fn insert_file(
    tx: &mut Transaction<'_, Postgres>,
    revision: i64,
    entry: &FileEntry,
) -> Result<(), sqlx::Error> {
    sqlx::query("INSERT INTO shopping_catalog_files (revision, path, sha256, media_type) VALUES ($1,$2,$3,$4)")
        .bind(revision).bind(&entry.path).bind(&entry.sha256).bind(media_type(&entry.path))
        .execute(&mut **tx).await?;
    Ok(())
}
