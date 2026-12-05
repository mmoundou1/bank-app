package com.moundou.bank.web;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;

import java.time.Duration;

/**
 * Sessions in Postgres (Technical Design D4, Auth.Login-4), wrapped so that an outage does
 * not sign members out (MB-45, ADR-017).
 *
 * Defining our own SessionRepository makes Spring Boot step aside from its session setup,
 * so this does what Boot did: {@code @EnableJdbcHttpSession} makes the JDBC repository and
 * Spring Session's filter, and the customizer gives the repository the settings Boot used
 * to apply from application.yml: the 30-day timeout (server.servlet.session.timeout,
 * Auth.Login-6) and the cleanup schedule (spring.session.jdbc.cleanup-cron). The filter is
 * given the outage-tolerant repository, which is {@code @Primary}. SignInPersistenceIT
 * checks all three.
 */
@Configuration(proxyBeanMethods = false)
@EnableJdbcHttpSession
class SessionConfig {

    @Bean
    SessionRepositoryCustomizer<JdbcIndexedSessionRepository> sessionSettingsFromApplicationYml(
            @Value("${server.servlet.session.timeout}") Duration timeout,
            @Value("${spring.session.jdbc.cleanup-cron:0 * * * * *}") String cleanupCron) {
        return repository -> {
            repository.setDefaultMaxInactiveInterval(timeout);
            repository.setCleanupCron(cleanupCron);
        };
    }

    @Bean
    @Primary
    OutageTolerantSessionRepository outageTolerantSessionRepository(JdbcIndexedSessionRepository database) {
        return new OutageTolerantSessionRepository(database);
    }
}
