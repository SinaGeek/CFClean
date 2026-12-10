-- D1 Fetch Database Schema (pre-aggregated rolling averages for fast GeoIP reads)

CREATE TABLE IF NOT EXISTS ip_city_stats (
    ip TEXT NOT NULL,
    city TEXT NOT NULL,
    period TEXT NOT NULL,
    bucket_key TEXT NOT NULL,
    record_count INTEGER NOT NULL DEFAULT 0,
    ping_count INTEGER NOT NULL DEFAULT 0,
    avg_ping REAL NOT NULL DEFAULT 0,
    jitter_count INTEGER NOT NULL DEFAULT 0,
    avg_jitter REAL NOT NULL DEFAULT 0,
    latency_count INTEGER NOT NULL DEFAULT 0,
    avg_latency REAL NOT NULL DEFAULT 0,
    upload_count INTEGER NOT NULL DEFAULT 0,
    avg_upload REAL NOT NULL DEFAULT 0,
    download_count INTEGER NOT NULL DEFAULT 0,
    avg_download REAL NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (ip, city, period)
);

CREATE INDEX IF NOT EXISTS idx_ip_city_stats_lookup
    ON ip_city_stats (period, city, avg_ping);

CREATE TABLE IF NOT EXISTS ip_org_stats (
    ip TEXT NOT NULL,
    org TEXT NOT NULL,
    period TEXT NOT NULL,
    bucket_key TEXT NOT NULL,
    record_count INTEGER NOT NULL DEFAULT 0,
    ping_count INTEGER NOT NULL DEFAULT 0,
    avg_ping REAL NOT NULL DEFAULT 0,
    jitter_count INTEGER NOT NULL DEFAULT 0,
    avg_jitter REAL NOT NULL DEFAULT 0,
    latency_count INTEGER NOT NULL DEFAULT 0,
    avg_latency REAL NOT NULL DEFAULT 0,
    upload_count INTEGER NOT NULL DEFAULT 0,
    avg_upload REAL NOT NULL DEFAULT 0,
    download_count INTEGER NOT NULL DEFAULT 0,
    avg_download REAL NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (ip, org, period)
);

CREATE INDEX IF NOT EXISTS idx_ip_org_stats_lookup
    ON ip_org_stats (period, org, avg_ping);

CREATE TABLE IF NOT EXISTS unique_cities (
    value TEXT PRIMARY KEY,
    use_count INTEGER NOT NULL DEFAULT 1,
    last_seen INTEGER
);

CREATE TABLE IF NOT EXISTS unique_organizations (
    value TEXT PRIMARY KEY,
    use_count INTEGER NOT NULL DEFAULT 1,
    last_seen INTEGER
);

CREATE INDEX IF NOT EXISTS idx_fetch_unique_cities_use_count
    ON unique_cities (use_count DESC, value ASC);

CREATE INDEX IF NOT EXISTS idx_fetch_unique_organizations_use_count
    ON unique_organizations (use_count DESC, value ASC);
