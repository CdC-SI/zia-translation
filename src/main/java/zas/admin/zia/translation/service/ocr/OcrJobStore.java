package zas.admin.zia.translation.service.ocr;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.UnaryOperator;

/**
 * In-memory store of the OCR jobs.
 */
@Component
class OcrJobStore {

    private final ConcurrentHashMap<String, OcrJob> jobs = new ConcurrentHashMap<>();

    void add(OcrJob job) {
        jobs.put(job.jobId(), job);
    }

    Optional<OcrJob> findById(String jobId) {
        return Optional.ofNullable(jobs.get(jobId));
    }

    void update(String jobId, UnaryOperator<OcrJob> transition) {
        jobs.computeIfPresent(jobId, (ignored, existing) -> transition.apply(existing));
    }

    List<OcrJob> findExpired(Duration ttl, Instant now) {
        return jobs.values().stream()
                .filter(job -> job.completedAt() != null)
                .filter(job -> job.completedAt().plus(ttl).isBefore(now))
                .toList();
    }

    void delete(String jobId) {
        jobs.remove(jobId);
    }
}
