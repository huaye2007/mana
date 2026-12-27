-- 实体表与 MysqlEntityMapper 的默认建表规则一致。日志基表见 ai_audit_log.sql。
CREATE TABLE IF NOT EXISTS `user` (
    `user_id`     BIGINT NOT NULL DEFAULT 0,
    `role_id_map` MEDIUMTEXT NULL,   -- Map<Integer, Long>：区服 id → 角色 id
    PRIMARY KEY (`user_id`)
);

CREATE TABLE IF NOT EXISTS `player_ai_state` (
    `role_id`     BIGINT NOT NULL DEFAULT 0,
    `npc_epochs`  MEDIUMTEXT NULL,   -- Map<Long, Integer>：npcId → 当前对话代号
    `quota_day`   BIGINT NOT NULL DEFAULT 0,   -- 按 GameTime 时区计的 epochDay
    `daily_calls` INT    NOT NULL DEFAULT 0,   -- 当日已发起 AI 对话次数
    PRIMARY KEY (`role_id`)
);
