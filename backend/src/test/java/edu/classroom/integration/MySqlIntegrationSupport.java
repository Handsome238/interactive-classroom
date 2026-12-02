package edu.classroom.integration;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/** 默认启动真实 MySQL 容器；本机可显式提供独立的 MySQL 测试库，绝不降级为 H2。 */
public abstract class MySqlIntegrationSupport {
    static final DockerImageName MYSQL_IMAGE = DockerImageName.parse("mysql@sha256:8c233bad33d520a7aae1c1e619c3a9775f4a1ba2d463d692fada04ec7f40be00");
    private static MySQLContainer<?> container;

    @DynamicPropertySource
    static synchronized void database(DynamicPropertyRegistry properties) {
        String url = System.getenv("CLASSROOM_TEST_DB_URL");
        if (url != null && !url.isBlank()) {
            if (!url.startsWith("jdbc:mysql:") || !url.matches(".*/classroom_it(?:[?].*)?$")) {
                throw new IllegalArgumentException("CLASSROOM_TEST_DB_URL must point to a dedicated MySQL classroom_it database");
            }
            properties.add("spring.datasource.url", () -> url);
            properties.add("spring.datasource.username", () -> System.getenv("CLASSROOM_TEST_DB_USER"));
            properties.add("spring.datasource.password", () -> System.getenv("CLASSROOM_TEST_DB_PASSWORD"));
        } else {
            if (container == null) {
                container = new MySQLContainer<>(MYSQL_IMAGE)
                    .withUrlParam("connectionTimeZone", "UTC").withUrlParam("forceConnectionTimeZoneToSession", "true");
                container.start();
            }
            properties.add("spring.datasource.url", container::getJdbcUrl);
            properties.add("spring.datasource.username", container::getUsername);
            properties.add("spring.datasource.password", container::getPassword);
        }
        properties.add("spring.flyway.enabled", () -> true);
        properties.add("spring.sql.init.mode", () -> "never");
        properties.add("spring.session.jdbc.initialize-schema", () -> "never");
    }
}
