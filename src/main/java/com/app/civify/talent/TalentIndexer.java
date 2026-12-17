package com.app.civify.talent;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix="civify.talent", name={"enabled","pilot","worker"}, havingValue="true")
public class TalentIndexer {
    private final JdbcTemplate db;
    private final AtomicBoolean running = new AtomicBoolean();
    @Value("${civify.talent.embed.url}")
    private String url;
    @Value("${civify.talent.model}")
    private String model;

    record Task(UUID id, String input) {}

    // Keep HTTP latency off the application's shared scheduler.
    @Scheduled(fixedDelayString="${civify.talent.poll.ms:3000}")
    public void schedule() {
        if (!running.compareAndSet(false,true)) return;
        Thread.startVirtualThread(() -> {
            try {
                tick();
            } finally {
                running.set(false);
            }
        });
    }

    // Claim and commit before inference. The new lease fences timed-out workers.
    public void tick() {
        UUID token = UUID.randomUUID();
        // A lease that expired four times (crash or hang) fails like a provider error.
        db.update("""
            UPDATE talent.index_tasks SET state='FAILED', lease=NULL
            WHERE state='WORKING' AND available_at<=now() AND attempts>=4
            """);
        var tasks = db.query("""
            WITH next AS (
                SELECT t.id, CASE WHEN t.job_id IS NULL
                    THEN 'passage: ' || e.title || ' ' || e.skills || ' ' || e.roles
                    ELSE 'query: ' || j.title || ' ' || j.skills || ' ' || j.description END AS input
                FROM talent.index_tasks t
                LEFT JOIN talent.matchable e ON e.id=t.publication_id
                LEFT JOIN talent.jobs j ON j.id=t.job_id
                LEFT JOIN talent.companies c ON c.id=j.company_id
                WHERE t.state IN ('QUEUED','WORKING') AND t.available_at<=now()
                  AND (e.id IS NOT NULL OR c.state='VERIFIED')
                ORDER BY t.available_at, t.id LIMIT 1 FOR UPDATE OF t SKIP LOCKED
            )
            UPDATE talent.index_tasks t SET state='WORKING', attempts=attempts+1,
                lease=?, available_at=now()+interval '2 minutes'
            FROM next WHERE t.id=next.id RETURNING t.id,next.input
            """, (rs,n) -> new Task(rs.getObject(1,UUID.class),rs.getString(2)), token);
        if (tasks.isEmpty()) return;
        var task = tasks.getFirst();
        try {
            String vector = embed(task.input());
            db.update("""
                UPDATE talent.index_tasks SET embedding=CAST(? AS real[]), model=?, state='READY', lease=NULL
                WHERE id=? AND lease=? AND available_at>now()
                AND (publication_id IN (SELECT id FROM talent.matchable) OR job_id IN
                    (SELECT j.id FROM talent.jobs j JOIN talent.companies c ON c.id=j.company_id WHERE c.state='VERIFIED'))
                """, vector, model, task.id(), token);
        } catch (RuntimeException failure) {
            // Never log provider payloads or CV text.
            db.update("""
                UPDATE talent.index_tasks SET state=CASE WHEN attempts>=4 THEN 'FAILED' ELSE 'QUEUED' END,
                    available_at=now()+interval '30 seconds' * attempts, lease=NULL
                WHERE id=? AND lease=?
                """, task.id(), token);
        }
    }

    String embed(String input) {
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(30000);
        float[][] result = RestClient.builder().requestFactory(factory).build().post().uri(url)
            .body(Map.of("inputs", input, "truncate", true, "normalize", true))
            .retrieve().body(float[][].class);
        return encode(result);
    }

    static String encode(float[][] result) {
        if (result == null || result.length != 1 || result[0] == null || result[0].length != 384)
            throw new IllegalArgumentException("Invalid vector shape");
        double length = 0;
        for (float value : result[0]) length += (double)value * value;
        if (!Double.isFinite(length) || length == 0) throw new IllegalArgumentException("Invalid embedding");
        return Arrays.toString(result[0]).replace('[', '{').replace(']', '}');
    }
}
