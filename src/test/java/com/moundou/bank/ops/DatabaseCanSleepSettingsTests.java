package com.moundou.bank.ops;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.scheduling.support.CronExpression;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Fast suite. The shipped settings that let Neon's database sleep between requests and
 * alerts (MB-6, CR-19, ADR-016; PERF-5 watches the free allowance). Anything that queries
 * or holds a connection on a timer would keep it awake around the clock. The outbox
 * worker's own timing is OutboxSchedulerIT's; /healthz is HealthEndpointTests'.
 */
class DatabaseCanSleepSettingsTests {

    private final Properties settings = mainSettings();

    @Test
    void thePoolKeepsNoIdleConnectionOpen() {
        assertThat(settings.getProperty("spring.datasource.hikari.minimum-idle")).isEqualTo("0");
        assertThat(Duration.ofMillis(Long.parseLong(settings.getProperty("spring.datasource.hikari.idle-timeout"))))
                .as("closed well before Neon's 5 idle minutes").isLessThanOrEqualTo(Duration.ofMinutes(1));
    }

    @Test
    void thePoolSendsNoKeepAliveQueries() {
        assertThat(settings.getProperty("spring.datasource.hikari.keepalive-time")).isEqualTo("0");
    }

    @Test
    void expiredSessionsAreCleanedUpAtMostOnceADay() {
        CronExpression cleanup = CronExpression.parse(settings.getProperty("spring.session.jdbc.cleanup-cron"));
        LocalDateTime first = cleanup.next(LocalDateTime.of(2026, 12, 4, 0, 0));
        LocalDateTime second = cleanup.next(first);

        assertThat(Duration.between(first, second)).isGreaterThanOrEqualTo(Duration.ofDays(1));
    }

    private static Properties mainSettings() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        return yaml.getObject();
    }
}
