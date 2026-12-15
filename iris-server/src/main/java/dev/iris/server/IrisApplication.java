package dev.iris.server;

import dev.iris.identity.*;
import dev.iris.runtimeredis.RedisSupport;
import dev.iris.spi.Secrets;
import dev.iris.storagejdbc.Database;
import java.nio.file.*;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootApplication
@EnableScheduling
public class IrisApplication {
  public static void main(String[] args) {
    SpringApplication.run(IrisApplication.class, args);
  }

  @Bean
  Database database(JdbcTemplate jdbc, PlatformTransactionManager tm) {
    return new Database(jdbc, new TransactionTemplate(tm));
  }

  @Bean
  RedisSupport redisSupport(StringRedisTemplate redis) {
    return new RedisSupport(redis);
  }

  @Bean
  ModelSecrets secrets(Database db) {
    return new ModelSecrets(db, fileSecrets());
  }

  private Secrets fileSecrets() {
    return ref -> {
      if (!ref.matches("[a-zA-Z0-9_-]{1,64}"))
        throw new dev.iris.api.Failure(422, "SECRET_REF_INVALID", "无效 secret_ref");
      Path dir =
          Path.of(System.getenv().getOrDefault("IRIS_SECRETS_DIR", ".secrets"))
              .toAbsolutePath()
              .normalize();
      // Before authentication only login and OIDC may read installation credentials.
      if (Identity.bound().isEmpty()
          && !java.util.Set.of("admin-password", "oidc-client-secret").contains(ref))
        throw Identity.denied();
      try {
        long tenant = Identity.bound().map(Identity::tenant).orElse(1L);
        if (tenant != 1 && !ref.equals("encryption-key"))
          dir = dir.resolve("tenants").resolve(Long.toString(tenant));
        return Files.readString(dir.resolve(ref)).trim();
      } catch (Exception e) {
        throw new dev.iris.api.Failure(422, "SECRET_UNAVAILABLE", "未配置密钥引用：" + ref);
      }
    };
  }
}
