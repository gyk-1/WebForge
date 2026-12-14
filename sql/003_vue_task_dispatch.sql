-- 在 001 创建任务表后执行一次。已有任务默认可立即投递。
CREATE TABLE IF NOT EXISTS vue_task_admission (
    id TINYINT NOT NULL PRIMARY KEY,
    CONSTRAINT chk_vue_task_admission_singleton CHECK (id = 1)
) ENGINE=InnoDB COMMENT='串行化会增加活跃任务数的短事务';

INSERT INTO vue_task_admission (id) VALUES (1) ON DUPLICATE KEY UPDATE id = 1;

ALTER TABLE vue_generation_task
    ADD COLUMN next_dispatch_at DATETIME(3) NULL COMMENT '同阶段下一次允许通知 MQ 的 UTC 时间';
