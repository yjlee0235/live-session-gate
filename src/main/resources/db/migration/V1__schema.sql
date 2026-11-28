CREATE TABLE plans (
    id BIGINT NOT NULL AUTO_INCREMENT,
    code VARCHAR(32) NOT NULL,
    concurrent_limit INT NOT NULL,
    display_name VARCHAR(64) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT uk_plans_code UNIQUE (code)
);

CREATE TABLE accounts (
    id VARCHAR(64) NOT NULL,
    plan_id BIGINT NOT NULL,
    display_name VARCHAR(100) NOT NULL,
    PRIMARY KEY (id),
    CONSTRAINT fk_accounts_plan FOREIGN KEY (plan_id) REFERENCES plans (id)
);

CREATE TABLE contents (
    id VARCHAR(64) NOT NULL,
    title VARCHAR(255) NOT NULL,
    content_type VARCHAR(16) NOT NULL,
    manifest_url VARCHAR(512) NOT NULL,
    live_start_at TIMESTAMP NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (id)
);
