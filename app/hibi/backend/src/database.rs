use sqlx::{
    ConnectOptions, PgPool,
    migrate::Migrator,
    postgres::{PgConnectOptions, PgPoolOptions},
};
use std::time::Duration;

static MIGRATOR: Migrator = sqlx::migrate!();

pub(super) async fn connect(url: &str) -> Result<PgPool, &'static str> {
    if !url.starts_with("postgres://") && !url.starts_with("postgresql://") {
        return Err("invalid HIBI_DATABASE_URL");
    }
    let options = url
        .parse::<PgConnectOptions>()
        .map_err(|_| "invalid HIBI_DATABASE_URL")?;
    let pool = open(options).await?;
    migrate(&pool).await?;
    Ok(pool)
}

pub(super) async fn open(options: PgConnectOptions) -> Result<PgPool, &'static str> {
    PgPoolOptions::new()
        .max_connections(8)
        .acquire_timeout(Duration::from_secs(5))
        .connect_with(options.disable_statement_logging())
        .await
        .map_err(|_| "could not connect to Hibi PostgreSQL")
}

pub(super) async fn migrate(pool: &PgPool) -> Result<(), &'static str> {
    MIGRATOR
        .run(pool)
        .await
        .map_err(|_| "could not migrate Hibi PostgreSQL schema")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn rejects_invalid_database_configuration_without_echoing_it() {
        assert_eq!(
            connect("not a postgres URL").await.unwrap_err(),
            "invalid HIBI_DATABASE_URL"
        );
    }

    #[tokio::test]
    #[ignore = "requires an empty disposable PostgreSQL database in HIBI_TEST_DATABASE_URL"]
    async fn postgres_startup_migrations() {
        let url = std::env::var("HIBI_TEST_DATABASE_URL").expect("configure disposable PostgreSQL");
        let options: PgConnectOptions = url.parse().expect("valid fixture configuration");
        let admin = open(options.clone()).await.unwrap();
        sqlx::raw_sql(
            "CREATE SCHEMA hibi_fresh; CREATE SCHEMA hibi_upgrade; CREATE SCHEMA hibi_broken",
        )
        .execute(&admin)
        .await
        .unwrap();

        let fresh = open(options.clone().options([("search_path", "hibi_fresh")]))
            .await
            .unwrap();
        let (a, b) = tokio::join!(migrate(&fresh), migrate(&fresh));
        a.unwrap();
        b.unwrap();
        migrate(&fresh).await.unwrap();
        let versions: Vec<i64> =
            sqlx::query_scalar("SELECT version FROM _sqlx_migrations ORDER BY version")
                .fetch_all(&fresh)
                .await
                .unwrap();
        assert_eq!(versions, [1, 2, 3, 4, 5, 6, 7, 8, 9]);
        // The previous Shopping binary uses the same startup gate with only these entries.
        let pre_audit = Migrator::with_migrations(MIGRATOR.iter().take(3).cloned().collect());
        assert!(matches!(
            pre_audit.run(&fresh).await,
            Err(sqlx::migrate::MigrateError::VersionMissing(4 | 5))
        ));
        // SQLx can retain the advisory lock on a failed pooled migration.
        fresh.close().await;

        let upgrade = open(options.clone().options([("search_path", "hibi_upgrade")]))
            .await
            .unwrap();
        MIGRATOR.run_to(1, &upgrade).await.unwrap();
        let id: sqlx::types::Uuid =
            sqlx::query_scalar("INSERT INTO accounts DEFAULT VALUES RETURNING id")
                .fetch_one(&upgrade)
                .await
                .unwrap();
        MIGRATOR.run_to(2, &upgrade).await.unwrap();
        let space: sqlx::types::Uuid = sqlx::query_scalar(
            "INSERT INTO spaces (name, name_key) VALUES ('Casa', 'casa') RETURNING id",
        )
        .fetch_one(&upgrade)
        .await
        .unwrap();
        MIGRATOR.run_to(3, &upgrade).await.unwrap();
        let item: sqlx::types::Uuid = sqlx::query_scalar(
            "WITH cart AS (INSERT INTO shopping_carts (space_id, name) VALUES ($1, 'Market') RETURNING id) \
             INSERT INTO shopping_items (cart_id, name, quantity, note, created_at) \
             SELECT id, 'Old item', '1 piece', 'Old note', '2025-02-03T04:05:06Z' FROM cart RETURNING id",
        )
        .bind(space)
        .fetch_one(&upgrade)
        .await
        .unwrap();
        MIGRATOR.run_to(8, &upgrade).await.unwrap();
        sqlx::query("INSERT INTO hibi_google_admissions (subject, existing_account_id, time_read) VALUES ('pre-activation', $1, true)")
            .bind(id)
            .execute(&upgrade)
            .await
            .unwrap();
        migrate(&upgrade).await.unwrap();
        let admission: (Option<sqlx::types::Uuid>, bool) = sqlx::query_as(
            "SELECT existing_account_id, time_read FROM hibi_google_admissions WHERE subject = 'pre-activation'",
        )
        .fetch_one(&upgrade)
        .await
        .unwrap();
        assert_eq!(admission, (Some(id), true));
        let codes: i64 = sqlx::query_scalar("SELECT count(*) FROM hibi_google_activation_codes")
            .fetch_one(&upgrade)
            .await
            .unwrap();
        assert_eq!(codes, 0);
        let upgraded_version: i64 = sqlx::query_scalar("SELECT max(version) FROM _sqlx_migrations")
            .fetch_one(&upgrade)
            .await
            .unwrap();
        assert_eq!(upgraded_version, 9);
        let preserved_item: (String, String, String, bool, Option<sqlx::types::Uuid>) = sqlx::query_as(
            "SELECT name, quantity, note, created_at = '2025-02-03T04:05:06Z', created_by FROM shopping_items WHERE id = $1",
        )
        .bind(item)
        .fetch_one(&upgrade)
        .await
        .unwrap();
        assert_eq!(
            preserved_item,
            (
                "Old item".into(),
                "1 piece".into(),
                "Old note".into(),
                true,
                None
            )
        );
        let preserved: sqlx::types::Uuid = sqlx::query_scalar("SELECT id FROM accounts")
            .fetch_one(&upgrade)
            .await
            .unwrap();
        assert_eq!(preserved, id);
        let preserved_space: sqlx::types::Uuid = sqlx::query_scalar("SELECT id FROM spaces")
            .fetch_one(&upgrade)
            .await
            .unwrap();
        assert_eq!(preserved_space, space);

        let broken = open(options.options([("search_path", "hibi_broken")]))
            .await
            .unwrap();
        sqlx::query("CREATE TABLE accounts (unexpected text)")
            .execute(&broken)
            .await
            .unwrap();
        assert_eq!(
            migrate(&broken).await,
            Err("could not migrate Hibi PostgreSQL schema")
        );
    }
}
