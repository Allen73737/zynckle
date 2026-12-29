-- Browsers that receive notifications while Zynckle is closed (Web Push).
-- id is the SHA-256 of the endpoint: one row per browser, owned by a sign-in session.
CREATE TABLE IF NOT EXISTS push_subscription (
    id VARCHAR(64) PRIMARY KEY,
    user_id VARCHAR(64) NOT NULL,
    session_id VARCHAR(32) NOT NULL,
    endpoint VARCHAR(1000) NOT NULL,
    p256dh VARCHAR(120) NOT NULL,
    auth VARCHAR(40) NOT NULL,
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS push_subscription_user_idx ON push_subscription(user_id);
