package edu.classroom.integration;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.testcontainers.utility.DockerImageName;
import static org.assertj.core.api.Assertions.*;

/** 无需 Docker 就能发现镜像名称解析错误，同时防止测试镜像与 Compose 的摘要漂移。 */
class DatabaseImageTest {
    @Test void pinnedImageIsCompatibleWithMysqlAndMatchesComposeDigest() throws Exception {
        var image=DatabaseFoundationIT.MYSQL_IMAGE;
        assertThatCode(()->image.assertCompatibleWith(DockerImageName.parse("mysql")))
            .doesNotThrowAnyException();
        var lockFile=Path.of(System.getProperty("basedir", "."),"..","infra","images.lock.json").toFile();
        var lockedReference=new ObjectMapper().readTree(lockFile).at("/MYSQL_IMAGE/image").asText();
        assertThat(lockedReference).contains("@sha256:");
        assertThat(image.asCanonicalNameString()).isEqualTo("mysql@"+lockedReference.split("@",2)[1]);
    }
}
