-- Schema is intentionally portable across H2 (PostgreSQL mode) and PostgreSQL.
-- Timestamps are stored with time zone; UUIDs are stored as VARCHAR(36) for portability.

CREATE TABLE recipients (
    id                  VARCHAR(64) PRIMARY KEY,
    name                VARCHAR(200) NOT NULL,
    email               VARCHAR(320),
    email_opted_out     BOOLEAN NOT NULL DEFAULT FALSE,
    phone               VARCHAR(32),
    sms_opted_out       BOOLEAN NOT NULL DEFAULT FALSE,
    push_token          VARCHAR(512),
    push_opted_out      BOOLEAN NOT NULL DEFAULT FALSE,
    timezone            VARCHAR(64) NOT NULL,
    locale              VARCHAR(16) NOT NULL,
    quiet_hours_start   TIME,
    quiet_hours_end     TIME,
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at          TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE policies (
    policy_key          VARCHAR(64) PRIMARY KEY,
    version             INT NOT NULL,
    name                VARCHAR(200) NOT NULL,
    description         VARCHAR(1000) NOT NULL,
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at          TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE policy_steps (
    policy_key                      VARCHAR(64) NOT NULL,
    step_index                      INT NOT NULL,
    channel                         VARCHAR(16) NOT NULL,
    max_attempts                    INT NOT NULL,
    retry_delay_seconds             INT NOT NULL,
    backoff_multiplier              DOUBLE PRECISION NOT NULL,
    confirmation_timeout_seconds    INT NOT NULL,
    PRIMARY KEY (policy_key, step_index),
    CONSTRAINT fk_policy_steps_policy FOREIGN KEY (policy_key) REFERENCES policies (policy_key) ON DELETE CASCADE
);

CREATE TABLE templates (
    template_key        VARCHAR(64) PRIMARY KEY,
    name                VARCHAR(200) NOT NULL,
    description         VARCHAR(1000) NOT NULL,
    default_policy_key  VARCHAR(64) NOT NULL,
    default_priority    VARCHAR(16) NOT NULL,
    expiry_seconds      INT,
    created_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at          TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_templates_policy FOREIGN KEY (default_policy_key) REFERENCES policies (policy_key)
);

CREATE TABLE template_variants (
    template_key    VARCHAR(64) NOT NULL,
    channel         VARCHAR(16) NOT NULL,
    subject         VARCHAR(500),
    title           VARCHAR(300),
    body            TEXT NOT NULL,
    PRIMARY KEY (template_key, channel),
    CONSTRAINT fk_variants_template FOREIGN KEY (template_key) REFERENCES templates (template_key) ON DELETE CASCADE
);

CREATE TABLE notifications (
    id                          VARCHAR(36) PRIMARY KEY,
    idempotency_key             VARCHAR(200) NOT NULL,
    request_hash                VARCHAR(64) NOT NULL,
    recipient_id                VARCHAR(64) NOT NULL,
    template_key                VARCHAR(64) NOT NULL,
    policy_key                  VARCHAR(64) NOT NULL,
    policy_version              INT NOT NULL,
    priority                    VARCHAR(16) NOT NULL,
    status                      VARCHAR(24) NOT NULL,
    plan_json                   TEXT NOT NULL,
    current_step_index          INT NOT NULL,
    attempts_on_current_step    INT NOT NULL,
    next_run_at                 TIMESTAMP WITH TIME ZONE NOT NULL,
    expires_at                  TIMESTAMP WITH TIME ZONE,
    created_at                  TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at                  TIMESTAMP WITH TIME ZONE NOT NULL,
    completed_at                TIMESTAMP WITH TIME ZONE,
    locked_by                   VARCHAR(160),
    locked_until                TIMESTAMP WITH TIME ZONE,
    winning_channel             VARCHAR(16),
    winning_attempt_id          VARCHAR(36),
    failure_code                VARCHAR(64),
    failure_message             VARCHAR(1000),
    CONSTRAINT uq_notifications_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT fk_notifications_recipient FOREIGN KEY (recipient_id) REFERENCES recipients (id)
);

CREATE INDEX idx_notifications_due ON notifications (status, next_run_at);
CREATE INDEX idx_notifications_recipient ON notifications (recipient_id, created_at);
CREATE INDEX idx_notifications_lease ON notifications (locked_until);

CREATE TABLE notification_attempts (
    id                      VARCHAR(36) PRIMARY KEY,
    notification_id         VARCHAR(36) NOT NULL,
    step_index              INT NOT NULL,
    attempt_number          INT NOT NULL,
    channel                 VARCHAR(16) NOT NULL,
    destination_masked      VARCHAR(320) NOT NULL,
    idempotency_key         VARCHAR(200) NOT NULL,
    provider_message_id     VARCHAR(200),
    status                  VARCHAR(24) NOT NULL,
    error_code              VARCHAR(64),
    error_message           VARCHAR(1000),
    accepted_at             TIMESTAMP WITH TIME ZONE,
    confirmation_deadline   TIMESTAMP WITH TIME ZONE,
    completed_at            TIMESTAMP WITH TIME ZONE,
    created_at              TIMESTAMP WITH TIME ZONE NOT NULL,
    updated_at              TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_attempt_slot UNIQUE (notification_id, step_index, attempt_number),
    CONSTRAINT fk_attempts_notification FOREIGN KEY (notification_id) REFERENCES notifications (id) ON DELETE CASCADE
);

CREATE INDEX idx_attempts_notification ON notification_attempts (notification_id, created_at);
CREATE INDEX idx_attempts_provider_message ON notification_attempts (provider_message_id);

CREATE TABLE notification_events (
    id                  BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
    notification_id     VARCHAR(36) NOT NULL,
    event_type          VARCHAR(48) NOT NULL,
    step_index          INT,
    attempt_id          VARCHAR(36),
    channel             VARCHAR(16),
    message             VARCHAR(1000) NOT NULL,
    occurred_at         TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT fk_events_notification FOREIGN KEY (notification_id) REFERENCES notifications (id) ON DELETE CASCADE
);

CREATE INDEX idx_events_notification ON notification_events (notification_id, occurred_at, id);
