package zas.admin.zia.translation.service.ocr;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;

@Component
class OcrCleanupScheduler {

    private final OcrJobStore jobStore;
    private final Duration jobTtl;

    OcrCleanupScheduler(OcrJobStore jobStore, @Value("${zia.ocr.job-ttl:1h}") Duration jobTtl) {
        this.jobStore = jobStore;
        this.jobTtl = jobTtl;
    }

    @Scheduled(fixedDelayString = "${zia.ocr.cleanup-interval:10m}")
    void cleanupExpiredJobs() {
        jobStore.findExpired(jobTtl, Instant.now()).forEach(job -> jobStore.delete(job.jobId()));
    }
}
