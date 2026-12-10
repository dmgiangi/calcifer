//! Register the exact manifests and payloads built into the read-only image.
use super::{
    MAX_REVISION, Manifest, PUBLICATION_LOCK, audit::Product, open_object, publish, sha256,
    valid_digest, verified_bytes,
};
use sqlx::{PgPool, Postgres, Transaction, types::Json};
use std::{
    collections::BTreeMap,
    fs,
    io::Read,
    path::{Path, PathBuf},
};

struct Publication {
    manifest: Manifest,
    bytes: Vec<u8>,
    lookup: Vec<Product>,
}

const INVALID: &str = "invalid packaged shopping catalog";
const REGISTRY: &str = "could not register packaged shopping catalog";
const CONFLICT: &str = "packaged shopping catalog conflicts with an immutable registered revision";

fn load(root: &Path) -> Result<BTreeMap<i64, Publication>, &'static str> {
    let mut result = BTreeMap::new();
    for entry in fs::read_dir(root.join("manifests")).map_err(|_| INVALID)? {
        let path = entry.map_err(|_| INVALID)?.path();
        let mut bytes = Vec::new();
        open_object(&path)
            .and_then(|mut file| file.read_to_end(&mut bytes))
            .map_err(|_| INVALID)?;
        let manifest: Manifest = serde_json::from_slice(&bytes).map_err(|_| INVALID)?;
        let revision = manifest.revision;
        if !(1..=MAX_REVISION).contains(&revision)
            || path.file_name().and_then(|p| p.to_str()) != Some(&format!("{revision}.json"))
        {
            return Err(INVALID);
        }
        let mut files = BTreeMap::new();
        for file in &manifest.files {
            if !valid_digest(&file.sha256) || !valid_path(&file.path) {
                return Err(INVALID);
            }
            let body = verified_bytes(&root.join("objects").join(&file.sha256), &file.sha256)
                .map_err(|_| INVALID)?;
            if files.insert(file.path.clone(), body).is_some() {
                return Err(INVALID);
            }
        }
        let (version, lookup) = publish::lookup_for_files(&files)?;
        if version != manifest.schema_version
            || result
                .insert(
                    revision,
                    Publication {
                        manifest,
                        bytes,
                        lookup,
                    },
                )
                .is_some()
        {
            return Err(INVALID);
        }
    }
    if result.is_empty() {
        return Err(INVALID);
    }
    Ok(result)
}

fn valid_path(path: &str) -> bool {
    matches!(
        path,
        "products.json" | "locales/it.json" | "locales/en.json"
    ) || path
        .strip_prefix("icons/")
        .and_then(|icon| icon.strip_suffix(".svg"))
        .is_some_and(super::kebab_case)
}

pub(crate) async fn install(pool: &PgPool, root: PathBuf) -> Result<PathBuf, &'static str> {
    let mut package = load(&root)?;
    for publication in package.values_mut() {
        publish::normalize_lookup(pool, &mut publication.lookup).await?;
    }
    let mut tx = pool.begin().await.map_err(|_| REGISTRY)?;
    sqlx::query("SELECT pg_advisory_xact_lock($1)")
        .bind(PUBLICATION_LOCK)
        .execute(&mut *tx)
        .await
        .map_err(|_| REGISTRY)?;
    let registered: Vec<(i64, i64, Vec<u8>, String)> = sqlx::query_as(
        "SELECT revision, schema_version, manifest, manifest_digest FROM shopping_catalog_publications ORDER BY revision",
    ).fetch_all(&mut *tx).await.map_err(|_| REGISTRY)?;
    for (revision, version, bytes, digest) in registered {
        // Reject an older image or any change to an existing revision; earlier repairs roll back.
        let Some(publication) = package.remove(&revision) else {
            return Err("packaged shopping catalog does not retain a registered revision");
        };
        if version != publication.manifest.schema_version
            || bytes != publication.bytes
            || sha256(&bytes) != digest
        {
            return Err(CONFLICT);
        }
        reconcile(&mut tx, publication).await?;
    }
    // After a restore, a package can recover exact historical gaps as well as the current revision.
    // Those identities are checked against the immutable predecessor image by CI, not minted here.
    for Publication {
        manifest,
        bytes,
        lookup,
    } in package.into_values()
    {
        publish::insert(&mut tx, &manifest, &bytes, lookup)
            .await
            .map_err(|_| REGISTRY)?;
    }
    tx.commit().await.map_err(|_| REGISTRY)?;
    Ok(root.join("objects"))
}

async fn reconcile(
    tx: &mut Transaction<'_, Postgres>,
    publication: Publication,
) -> Result<(), &'static str> {
    let revision = publication.manifest.revision;
    // The manifest can survive an incomplete restore even if its derived data does not.
    let mut missing: BTreeMap<_, _> = publication
        .manifest
        .files
        .iter()
        .map(|entry| (entry.path.as_str(), entry))
        .collect();
    let registered: Vec<(String, String, String)> = sqlx::query_as(
        "SELECT path, sha256, media_type FROM shopping_catalog_files WHERE revision = $1",
    )
    .bind(revision)
    .fetch_all(&mut **tx)
    .await
    .map_err(|_| REGISTRY)?;
    for (path, digest, media_type) in registered {
        let Some(entry) = missing.remove(path.as_str()) else {
            return Err(CONFLICT);
        };
        if entry.sha256 != digest || publish::media_type(&entry.path) != media_type {
            return Err(CONFLICT);
        }
    }
    let lookup = Json(publication.lookup);
    let (lookup_missing, lookup_matches): (bool, bool) = sqlx::query_as(
        "SELECT lookup IS NULL, coalesce(lookup = $2, false) \
         FROM shopping_catalog_publications WHERE revision = $1",
    )
    .bind(revision)
    .bind(&lookup)
    .fetch_one(&mut **tx)
    .await
    .map_err(|_| REGISTRY)?;
    if lookup_missing {
        sqlx::query("UPDATE shopping_catalog_publications SET lookup = $2 WHERE revision = $1")
            .bind(revision)
            .bind(lookup)
            .execute(&mut **tx)
            .await
            .map_err(|_| REGISTRY)?;
    } else if !lookup_matches {
        return Err(CONFLICT);
    }
    for entry in missing.into_values() {
        publish::insert_file(tx, revision, entry)
            .await
            .map_err(|_| REGISTRY)?;
    }
    Ok(())
}
