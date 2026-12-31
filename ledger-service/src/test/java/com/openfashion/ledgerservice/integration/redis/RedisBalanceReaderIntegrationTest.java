package com.openfashion.ledgerservice.integration.redis;

import com.openfashion.ledgerservice.model.Account;
import com.openfashion.ledgerservice.core.config.RedisConfig;
import com.openfashion.ledgerservice.service.imp.RedisBalanceReader;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Uses its own Redis, because it stops it. */
class RedisBalanceReaderIntegrationTest {

    @Test
    void losingRedisMidway_failsWithinTheGatewaysDeadline() {
        try (GenericContainer<?> redis = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
                .withExposedPorts(6379)) {
            redis.start();

            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
                    .withUserConfiguration(RedisConfig.class, RedisBalanceReader.class)
                    .withPropertyValues("spring.data.redis.host=" + redis.getHost(),
                            "spring.data.redis.port=" + redis.getMappedPort(6379))
                    .run(context -> {
                        RedisBalanceReader reader = context.getBean(RedisBalanceReader.class);
                        Account account = new Account();
                        account.setId(UUID.randomUUID());
                        account.setBalance(new BigDecimal("5.0000"));
                        assertThat(reader.read(List.of(account)).get(account.getId())).isEqualByComparingTo("5");

                        redis.stop();

                        long start = System.nanoTime();
                        assertThatThrownBy(() -> reader.read(List.of(account))).isInstanceOf(DataAccessException.class);
                        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(2));
                    });
        }
    }
}
