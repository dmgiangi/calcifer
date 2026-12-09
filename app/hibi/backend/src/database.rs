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
        assert_eq!(versions, [1, 2, 3]);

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
        migrate(&upgrade).await.unwrap();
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
