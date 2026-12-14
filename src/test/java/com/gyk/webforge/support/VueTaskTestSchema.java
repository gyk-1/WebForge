package com.gyk.webforge.support;

import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;

/** Several integration suites share the same disposable MySQL schema in a Maven run. */
public final class VueTaskTestSchema {
    private VueTaskTestSchema() {}

    public static void initialize(DataSource dataSource) {
        var scripts = new ResourceDatabasePopulator(new FileSystemResource("sql/001_create_vue_generation_task.sql"));
        var jdbc = new JdbcTemplate(dataSource);
        var columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = 'vue_generation_task'
                """, String.class);
        if (!columns.contains("next_dispatch_at")) {
            scripts.addScript(new FileSystemResource("sql/003_vue_task_dispatch.sql"));
        }
        if (!columns.contains("build_recovery_count")) {
            scripts.addScript(new FileSystemResource("sql/004_vue_build_recovery.sql"));
        }
        scripts.setSqlScriptEncoding("UTF-8");
        scripts.execute(dataSource);
    }
}
