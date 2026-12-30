package zas.admin.zia.translation.service.ocr;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class OcrJobStoreTest {

    private final OcrJobStore store = new OcrJobStore();

    @Test
    void update_appliesTransitionsToKnownJobsOnly() {
        store.add(OcrJob.pending("job-1", Instant.now(), 2, List.of(1, 2), List.of()));

        store.update("job-1", OcrJob::running);
        store.update("job-1", job -> job.pageRead(new OcrPage(1, "text")));
        store.update("unknown", OcrJob::running);

        OcrJob job = store.findById("job-1").orElseThrow();
        assertThat(job.status()).isEqualTo(OcrStatus.RUNNING);
        assertThat(job.pages()).containsExactly(new OcrPage(1, "text"));
        assertThat(store.findById("unknown")).isEmpty();
    }

    @Test
    void cleanup_deletesOnlyJobsFinishedBeforeTheTtl() {
        Instant now = Instant.now();
        store.add(OcrJob.pending("old", now, 1, List.of(1), List.of()).succeeded(now.minus(Duration.ofHours(2))));
        store.add(OcrJob.pending("recent", now, 1, List.of(1), List.of()).failed(
                new OcrError(OcrError.OCR_FAILED, "failed"), now.minus(Duration.ofMinutes(5))));
        store.add(OcrJob.pending("running", now.minus(Duration.ofHours(3)), 1, List.of(1), List.of()).running());

        assertThat(store.findExpired(Duration.ofHours(1), now)).extracting(OcrJob::jobId).containsExactly("old");

        new OcrCleanupScheduler(store, Duration.ofHours(1)).cleanupExpiredJobs();

        assertThat(store.findById("old")).isEmpty();
        assertThat(store.findById("recent")).isPresent();
        assertThat(store.findById("running")).isPresent();
    }

    @Test
    void transitions_keepThePagesAndRecordTheOutcome() {
        Instant now = Instant.now();
        OcrJob job = OcrJob.pending("job", now, 3, List.of(1, 2), List.of("warning")).running()
                .pageRead(new OcrPage(1, "one")).pageFailed(2);

        OcrJob succeeded = job.succeeded(now);
        OcrJob failed = job.failed(new OcrError(OcrError.INTERNAL_ERROR, "boom"), now);

        assertThat(succeeded.status().isFinished()).isTrue();
        assertThat(succeeded.pages()).containsExactly(new OcrPage(1, "one"));
        assertThat(succeeded.failedPages()).containsExactly(2);
        assertThat(succeeded.completedAt()).isEqualTo(now);
        assertThat(failed.status()).isEqualTo(OcrStatus.FAILED);
        assertThat(failed.error().message()).isEqualTo("boom");
        assertThat(OcrStatus.RUNNING.isFinished()).isFalse();
        assertThat(OcrStatus.PENDING.isFinished()).isFalse();
    }
}
