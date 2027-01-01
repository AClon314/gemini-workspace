import { transaction, type SqliteDatabase } from "./sqlite.js";

/**
 * Idempotent OAuth-only schema setup.
 * Intentionally tolerates pre-existing `devspace_schema_migrations` rows written
 * by older DevSpace or Synrex builds so existing OAuth grants survive seamlessly.
 */
export function migrateDatabase(sqlite: SqliteDatabase): void {
  transaction(sqlite, () => {
    sqlite.exec(`
      create table if not exists devspace_schema_migrations (
        version integer primary key,
        name text not null,
        applied_at text not null
      );

      create table if not exists oauth_clients (
        client_id text primary key,
        client_json text not null,
        issued_at integer not null
      );

      create index if not exists oauth_clients_issued_at_idx
        on oauth_clients(issued_at desc);

      create table if not exists oauth_access_tokens (
        token_hash text primary key,
        client_id text not null,
        scopes_json text not null,
        expires_at integer not null,
        resource text,
        foreign key (client_id) references oauth_clients(client_id) on delete cascade
      );

      create index if not exists oauth_access_tokens_client_id_idx
        on oauth_access_tokens(client_id);

      create index if not exists oauth_access_tokens_expires_at_idx
        on oauth_access_tokens(expires_at);

      create table if not exists oauth_refresh_tokens (
        token_hash text primary key,
        client_id text not null,
        scopes_json text not null,
        expires_at integer not null,
        resource text,
        foreign key (client_id) references oauth_clients(client_id) on delete cascade
      );

      create index if not exists oauth_refresh_tokens_client_id_idx
        on oauth_refresh_tokens(client_id);

      create index if not exists oauth_refresh_tokens_expires_at_idx
        on oauth_refresh_tokens(expires_at);

      create table if not exists mcp_activity_calls (
        id integer primary key autoincrement,
        created_at text not null,
        updated_at text,
        mcp_session_id text not null,
        parent_mcp_session_id text,
        agent_id text,
        tool text not null,
        args_json text not null,
        output_preview text not null,
        duration_ms integer not null,
        is_error integer not null default 0,
        status text not null default 'ok',
        args_tokens integer not null default 0,
        gen_ms integer,
        toks_per_sec real
      );

      create index if not exists mcp_activity_calls_session_idx
        on mcp_activity_calls(mcp_session_id, id desc);

      create table if not exists mcp_activity_bindings (
        call_id integer primary key,
        thread_key text not null,
        thread_title text not null,
        turn_hash text not null,
        prompt_preview text not null default '',
        source text not null default 'android',
        bound_at text not null
      );

      create index if not exists mcp_activity_bindings_thread_idx
        on mcp_activity_bindings(thread_key, bound_at desc);

      create index if not exists mcp_activity_bindings_turn_idx
        on mcp_activity_bindings(turn_hash, call_id desc);
    `);

    const hasOAuthMigration = sqlite
      .prepare("select 1 from devspace_schema_migrations where version = 2")
      .get();

    if (!hasOAuthMigration) {
      sqlite
        .prepare("insert into devspace_schema_migrations (version, name, applied_at) values (?, ?, ?)")
        .run(2, "oauth-state", new Date().toISOString());
    }

    const existingCols = new Set(
      (sqlite.prepare("pragma table_info(mcp_activity_calls)").all() as Array<{ name: string }>)
        .map((c) => c.name),
    );
    if (!existingCols.has("status")) {
      sqlite.exec("alter table mcp_activity_calls add column status text not null default 'ok'");
    }
    if (!existingCols.has("updated_at")) {
      sqlite.exec("alter table mcp_activity_calls add column updated_at text");
    }
    if (!existingCols.has("parent_mcp_session_id")) {
      sqlite.exec("alter table mcp_activity_calls add column parent_mcp_session_id text");
    }
    if (!existingCols.has("agent_id")) {
      sqlite.exec("alter table mcp_activity_calls add column agent_id text");
    }
    if (!existingCols.has("args_tokens")) {
      sqlite.exec("alter table mcp_activity_calls add column args_tokens integer not null default 0");
    }
    if (!existingCols.has("gen_ms")) {
      sqlite.exec("alter table mcp_activity_calls add column gen_ms integer");
    }
    if (!existingCols.has("toks_per_sec")) {
      sqlite.exec("alter table mcp_activity_calls add column toks_per_sec real");
    }

    const hasActivityLifecycleMigration = sqlite
      .prepare("select 1 from devspace_schema_migrations where version = 3")
      .get();

    if (!hasActivityLifecycleMigration) {
      sqlite.exec(`
        update mcp_activity_calls
        set status = 'error'
        where is_error != 0 and status = 'ok';
        update mcp_activity_calls
        set updated_at = created_at
        where updated_at is null;
      `);
      sqlite
        .prepare("insert into devspace_schema_migrations (version, name, applied_at) values (?, ?, ?)")
        .run(3, "activity-lifecycle", new Date().toISOString());
    }
  }, "immediate");
}
