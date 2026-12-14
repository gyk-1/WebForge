-- 先执行 001 和 003。历史任务从零次自动恢复开始计算，手工重试不会重置此值。
ALTER TABLE vue_generation_task
    ADD COLUMN build_recovery_count INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '构建超时后自动重新入队的累计次数';
