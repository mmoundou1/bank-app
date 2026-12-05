package com.moundou.bank.notification;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.time.Clock;
import java.time.Duration;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Fast suite. How the outbox worker is switched on and woken (MB-6, ADR-016): a scheduler
 * that exists only when bank.notification.worker-enabled is on, visits once at startup,
 * then visits again when an AlertQueued event rings its bell, and the settings in the
 * app's own application.yml. The worker and the tray are stand-ins (an empty tray); what a
 * visit does is OutboxWorkerIT's, and when the next one is, OutboxSchedulerIT's.
 */
@Timeout(60)
class OutboxSchedulerTests {

    // Without the machine's environment variables: a developer may have
    // BANK_NOTIFICATION_WORKER_ENABLED set for running the app, and it must not decide
    // what these tests see (it made "unset" fail on one machine, found in MB-18).
    private final ApplicationContextRunner app = new ApplicationContextRunner()
            .withInitializer(context -> context.getEnvironment().getPropertySources()
                    .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME))
            .withUserConfiguration(OutboxScheduler.class)
            .withBean(OutboxWorker.class, () -> mock(OutboxWorker.class))
            .withBean(NotificationRepository.class, () -> mock(NotificationRepository.class))
            .withBean(Clock.class, Clock::systemUTC);

    @Test
    void whenEnabledItVisitsAtStartupThenWhenTheBellRings() {
        app.withPropertyValues("bank.notification.worker-enabled=true").run(context -> {
            OutboxWorker worker = context.getBean(OutboxWorker.class);
            verify(worker, timeout(2000).times(1)).runOnce();

            context.publishEvent(new AlertQueued());

            verify(worker, timeout(2000).times(2)).runOnce();
        });
    }

    @Test
    void withNothingDueAndNoBellItDoesNotVisitAgain() throws Exception {
        app.withPropertyValues("bank.notification.worker-enabled=true").run(context -> {
            OutboxWorker worker = context.getBean(OutboxWorker.class);
            verify(worker, timeout(2000).times(1)).runOnce();

            Thread.sleep(500);

            verify(worker, times(1)).runOnce();
        });
    }

    @Test
    void whenDisabledOrUnsetThereIsNoScheduler() {
        app.withPropertyValues("bank.notification.worker-enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(OutboxScheduler.class));
        app.run(context -> assertThat(context).doesNotHaveBean(OutboxScheduler.class));
    }

    @Test
    void theAppItselfRunsTheWorker() {
        // Tests switch it off in src/test/resources; the shipped settings must not.
        assertThat(mainSettings().getProperty("bank.notification.worker-enabled")).isEqualTo("true");
    }

    @Test
    void theSendTimeoutLeavesEveryAlertInAVisitInsideItsReservation() {
        // OutboxWorker claims up to 20 alerts and reserves them for 10 minutes. If every
        // send in a visit hung until the timeout, the last one must still start before the
        // reservation runs out, or another visit could claim it and send it twice.
        Duration timeout = DurationStyle.detectAndParse(mainSettings().getProperty("bank.notification.brevo.timeout"));

        assertThat(timeout.multipliedBy(OutboxWorker.BATCH)).isLessThan(Duration.ofMinutes(10));
    }

    static Properties mainSettings() {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        return yaml.getObject();
    }
}
