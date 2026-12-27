CREATE TABLE IF NOT EXISTS `ai_audit_log` (
    `id`         BIGINT       NOT NULL DEFAULT 0,
    `kind`       VARCHAR(32)  NOT NULL,
    `caller`     VARCHAR(32)  NOT NULL,
    `role_id`    BIGINT       NOT NULL DEFAULT 0,
    `name`       VARCHAR(64)  NOT NULL,
    `trace_id`   VARCHAR(128) NOT NULL,
    `detail`     TEXT         NOT NULL,
    `code`       INT          NOT NULL DEFAULT 0,
    `tokens`     INT          NOT NULL DEFAULT 0,
    `created_at` BIGINT       NOT NULL DEFAULT 0,
    PRIMARY KEY (`id`)
);
