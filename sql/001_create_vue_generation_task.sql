-- 在已初始化的 Web Forge 数据库中执行。创建时间和阶段截止时间统一使用 UTC。
create table if not exists vue_generation_task
(
    id            bigint auto_increment primary key comment '任务 ID',
    app_id        bigint not null comment '应用 ID',
    user_id       bigint not null comment '提交人 ID',
    request_id    varchar(64) character set ascii collate ascii_bin not null comment '客户端重试时沿用的请求 ID',
    request_hash  char(64) character set ascii collate ascii_bin not null comment '提交内容的 SHA-256 摘要，十六进制',
    prompt        text not null comment '生成或修改指令',
    base_kind     varchar(16) character set ascii collate ascii_bin not null comment '源码起点：EMPTY 或 TASK',
    base_task_id  bigint null comment '从任务版本开始时引用的任务 ID',
    status        varchar(16) character set ascii collate ascii_bin not null default 'QUEUED' comment '任务状态',
    attempt_no    int unsigned not null default 0 comment '每次领取时递增，用于拒绝旧执行结果',
    deadline_at   datetime(3) null comment '当前阶段的 UTC 截止时间',
    source_ref    varchar(1024) null comment '冻结后的源码位置',
    dist_ref      varchar(1024) null comment '成功构建后的预览产物位置',
    error_code    varchar(64) null comment '失败类型',
    error_summary varchar(1024) null comment '失败原因摘要',
    created_at    datetime(3) not null default (utc_timestamp(3)) comment 'UTC 创建时间',
    updated_at    datetime(3) not null default (utc_timestamp(3)) comment 'UTC 更新时间，由任务状态更新语句维护',

    unique key uk_vue_task_app_request (app_id, request_id),
    key idx_vue_task_app_id (app_id, id),
    key idx_vue_task_status_id (status, id),

    constraint chk_vue_task_base check (
        (base_kind = 'TASK' and base_task_id is not null)
        or (base_kind = 'EMPTY' and base_task_id is null)
    ),
    constraint chk_vue_task_status_deadline check (
        (status in ('QUEUED', 'GENERATING', 'BUILD_QUEUED', 'BUILDING') and deadline_at is not null)
        or (status in ('READY', 'NO_CHANGE', 'GEN_FAILED', 'BUILD_FAILED') and deadline_at is null)
    ),
    constraint chk_vue_task_source check (
        status not in ('BUILD_QUEUED', 'BUILDING', 'READY', 'BUILD_FAILED') or source_ref is not null
    ),
    constraint chk_vue_task_dist check (status <> 'READY' or dist_ref is not null)
) engine = InnoDB default character set = utf8mb4 collate = utf8mb4_unicode_ci
  comment = 'Vue 生成任务及构建版本记录';
