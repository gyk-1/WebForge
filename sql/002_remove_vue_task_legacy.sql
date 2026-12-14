-- 在现有 Web Forge 数据库中执行，源码起点收敛为 EMPTY 和 TASK。
-- 执行前检查下列结果。存在 LEGACY 等旧数据时，后续约束校验会拒绝本次迁移。
select base_kind, count(*) as task_count
from vue_generation_task
group by base_kind;

-- 将删除和新增约束放在同一条 ALTER 中，校验失败时保留原表定义。
alter table vue_generation_task
    modify column base_kind varchar(16) character set ascii collate ascii_bin not null
        comment '源码起点：EMPTY 或 TASK',
    drop check chk_vue_task_base,
    add constraint chk_vue_task_base check (
        (base_kind = 'TASK' and base_task_id is not null)
        or (base_kind = 'EMPTY' and base_task_id is null)
    );
