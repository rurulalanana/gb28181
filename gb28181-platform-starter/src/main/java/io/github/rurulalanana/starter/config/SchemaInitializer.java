package io.github.rurulalanana.starter.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.annotation.PostConstruct;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.StreamUtils;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;

/**
 * 数据库表结构初始化：启动时执行 {@code classpath:db/schema.sql}。脚本分建表（IF NOT EXISTS）、
 * 注释、初始数据（ON CONFLICT DO NOTHING）三段且整体幂等，可重复执行。
 *
 * <p>执行方式是整份脚本一次发送（PG 驱动支持多语句，远程库能把 N 次往返降为 1，启动快十几秒）；
 * 整体失败则回滚并停止启动。
 * 需要重建时清空库再启动：{@code DROP SCHEMA public CASCADE; CREATE SCHEMA public;}。
 * DBA 管理表结构时设 {@code gb28181.starter.init-schema=false} 关闭。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class SchemaInitializer {

    private static final String[] SCRIPTS = {"db/schema.sql"};

    private final Gb28181Properties props;
    private final DataSource dataSource;

    /** 在 Mapper 可用之前建表；任何失败都回滚，禁止半初始化的应用接收业务。 */
    @PostConstruct
    public void initialize() throws Exception {
        if (!props.getStarter().isInitSchema()) {
            log.info("已跳过数据库表结构初始化（gb28181.starter.init-schema=false）");
            return;
        }
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            conn.setAutoCommit(false);
            try {
                for (String script : SCRIPTS) {
                    String sql;
                    try (var input = new ClassPathResource(script).getInputStream()) {
                        sql = StreamUtils.copyToString(input, StandardCharsets.UTF_8);
                    }
                    stmt.execute(sql);
                }
                conn.commit();
                log.info("数据库表结构初始化完成");
            } catch (Exception e) {
                conn.rollback();
                throw new IllegalStateException("数据库表结构初始化失败，已回滚", e);
            }
        }
    }
}
