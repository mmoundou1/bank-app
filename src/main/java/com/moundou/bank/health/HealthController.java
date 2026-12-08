package com.moundou.bank.health;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The keep-alive endpoint (MB-6, ADR-016, which supersedes ADR-011). cron-job.org and
 * GitHub Actions each request it every 10 minutes (CR-23), so that Render never puts the
 * application to sleep.
 *
 * It never touches the database (CR-19): the point is to keep the application warm and let
 * the database sleep. A ping that queried the database would wake Neon every 10 minutes
 * and use up its free allowance (PERF-5, CON-1).
 *
 * It always returns 200: it answers "the application is up", nothing more. Unauthenticated
 * by design; it exposes no ledger data, so Auth.Login-2 is unaffected.
 */
@RestController
public class HealthController {

    @GetMapping("/healthz")
    public ResponseEntity<Map<String, Object>> health() {
        return ResponseEntity.ok(Map.of("status", "up"));
    }
}
