CREATE TABLE members (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    email TEXT UNIQUE COLLATE NOCASE,
    person_name TEXT NOT NULL,
    member_type TEXT NOT NULL,
    stripe_customer_id TEXT NOT NULL,
    subscription_plan TEXT,
    organization_name TEXT,
    organization_url TEXT,
    invoicing_email TEXT,
    updates_email TEXT,
    founding_member INTEGER NOT NULL DEFAULT 0 CHECK (founding_member IN (0, 1)),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    logo_slug TEXT,
    preferred_name TEXT NOT NULL DEFAULT '',
    tagline TEXT,
    is_admin INTEGER NOT NULL DEFAULT 0 CHECK (is_admin IN (0, 1))
);
CREATE INDEX members_stripe_customer_id ON members (stripe_customer_id);

CREATE TABLE login_links (
    id TEXT PRIMARY KEY,
    member_id INTEGER REFERENCES members (id),
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    expires_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now', '+10 minutes'))
);

CREATE TABLE stripe_slack_notifications (
    event_id TEXT PRIMARY KEY,
    payload TEXT NOT NULL,
    message TEXT,
    received_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    retry_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    attempts INTEGER NOT NULL DEFAULT 0,
    delivered_at TEXT,
    last_error TEXT
);
CREATE INDEX stripe_slack_notifications_pending ON stripe_slack_notifications (retry_at)
WHERE delivered_at IS NULL;

CREATE TABLE cashflow_stripe_snapshot (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    requested_start TEXT NOT NULL,
    history_start TEXT,
    as_of TEXT,
    synced_at TEXT,
    reconciled_at TEXT,
    retry_at TEXT,
    failed INTEGER NOT NULL DEFAULT 0 CHECK (failed IN (0, 1)),
    lease_until TEXT
);
INSERT INTO cashflow_stripe_snapshot (id, requested_start)
VALUES (1, date('now', 'start of month', '-1 year'));

CREATE TABLE cashflow_stripe_subscriptions (
    id TEXT PRIMARY KEY,
    data TEXT NOT NULL
);

CREATE TABLE cashflow_stripe_receipts (
    charge_id TEXT PRIMARY KEY,
    created INTEGER NOT NULL,
    data TEXT NOT NULL
);

CREATE TABLE cashflow_stripe_events (
    id TEXT PRIMARY KEY,
    event_type TEXT NOT NULL,
    object_id TEXT NOT NULL,
    received_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    processed_at TEXT
);
CREATE INDEX cashflow_stripe_events_pending ON cashflow_stripe_events (received_at)
WHERE processed_at IS NULL;
