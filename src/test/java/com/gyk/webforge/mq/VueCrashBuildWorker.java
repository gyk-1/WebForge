package com.gyk.webforge.mq;

import com.gyk.webforge.core.builder.VueProjectBuilder;
import com.gyk.webforge.core.coordinator.VueBuildCoordinator;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.service.impl.VueBuildWorkspaceServiceImpl;
import com.gyk.webforge.service.impl.VueGenerationTaskServiceImpl;
import com.gyk.webforge.service.impl.VueSharedArtifacts;
import com.gyk.webforge.service.impl.VueTaskWorkspaceServiceImpl;
import com.mybatisflex.spring.FlexSqlSessionFactoryBean;
import com.mybatisflex.spring.FlexTransactionManager;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Child process runs the normal build and pauses after publishing dist, just before the READY update. */
public class VueCrashBuildWorker {
    public static void main(String[] args) throws Exception {
        String url = System.getenv("VUE_TASK_TEST_MYSQL_URL");
        if (args.length != 3 || url == null || !url.matches(
                "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")) {
            throw new IllegalArgumentException("Expected a disposable Vue task database and test directories");
        }
        long taskId = Long.parseLong(args[0]);
        Path work = Path.of(args[1]);
        var dataSource = new DriverManagerDataSource(url, System.getenv("VUE_TASK_TEST_MYSQL_USER"),
                System.getenv("VUE_TASK_TEST_MYSQL_PASSWORD"));
        var factory = new FlexSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/VueGenerationTaskMapper.xml"));
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(VueGenerationTaskMapper.class);
        var tasks = new VueGenerationTaskServiceImpl(mapper, new FlexTransactionManager(), 128, 120,
                new SimpleMeterRegistry()) {
            @Override public boolean completeBuild(long id, long attempt, String distRef) {
                try {
                    Path signal = Files.writeString(work.resolve("before-ready.tmp"), distRef);
                    Files.move(signal, work.resolve("before-ready"), StandardCopyOption.ATOMIC_MOVE);
                    new CountDownLatch(1).await(90, TimeUnit.SECONDS);
                    throw new AssertionError("Parent did not kill the worker at the commit boundary");
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
            }
        };
        var artifacts = new VueSharedArtifacts(args[2]);
        var sources = new VueTaskWorkspaceServiceImpl(mapper, work.toString(), artifacts);
        var workspace = new VueBuildWorkspaceServiceImpl(mapper, sources, work.toString(), artifacts);
        new VueBuildCoordinator(tasks, workspace, new VueProjectBuilder(), 30).execute(taskId);
        throw new IllegalStateException("Worker exited before publishing its artifact");
    }
}
