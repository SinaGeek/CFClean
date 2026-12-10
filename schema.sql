-- Collection D1 schema for CFClean (raw records + replay protection).

CREATE TABLE IF NOT EXISTS scan_sessions (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    agent TEXT,
    timestamp INTEGER,
    total_ips INTEGER,
    max_ping REAL,
    min_ping REAL,
    avg_ping REAL,
    max_upload REAL,
    min_upload REAL,
    avg_upload REAL,
    max_download REAL,
    min_download REAL,
    avg_download REAL
);

CREATE TABLE IF NOT EXISTS ip_results (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id INTEGER,
    ip TEXT,
    city TEXT,
    isp TEXT,
    ping REAL,
    jitter REAL,
    latency REAL,
    upload_speed REAL,
    download_speed REAL,
    FOREIGN KEY (session_id) REFERENCES scan_sessions(id)
);

-- Unique cities seen across all reports.
-- use_count is incremented every time the city is reported, so the app can
-- offer the most frequently used cities first (then alphabetically).
CREATE TABLE IF NOT EXISTS unique_cities (
    value TEXT PRIMARY KEY,
    use_count INTEGER NOT NULL DEFAULT 1,
    last_seen INTEGER
);

-- Unique organizations / ISPs seen across all reports.
CREATE TABLE IF NOT EXISTS unique_organizations (
    value TEXT PRIMARY KEY,
    use_count INTEGER NOT NULL DEFAULT 1,
    last_seen INTEGER
);

CREATE INDEX IF NOT EXISTS idx_unique_cities_use_count
    ON unique_cities (use_count DESC, value ASC);

CREATE INDEX IF NOT EXISTS idx_unique_organizations_use_count
    ON unique_organizations (use_count DESC, value ASC);

-- One row per accepted signed report. The PRIMARY KEY makes an exact replay
-- of a previously accepted report fail (anti-replay).
CREATE TABLE IF NOT EXISTS report_signatures (
    signature TEXT PRIMARY KEY,
    received_at INTEGER NOT NULL
);
