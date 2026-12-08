-- D1 Schema for Clean CF Scanner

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
