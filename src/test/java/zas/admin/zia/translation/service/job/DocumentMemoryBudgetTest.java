package zas.admin.zia.translation.service.job;

import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DocumentMemoryBudgetTest {

    private final DocumentMemoryBudget budget = new DocumentMemoryBudget(DataSize.ofBytes(100), DataSize.ofBytes(50));

    @Test
    void tryReserve_acceptsUpToTheMaximumAndRefusesOneByteMore() {
        assertThat(budget.tryReserve(60)).isPresent();
        assertThat(budget.tryReserve(40)).isPresent();

        assertThat(budget.tryReserve(1)).isEmpty();
        assertThat(budget.reservedBytes()).isEqualTo(100);
    }

    @Test
    void tryReserve_refusedRequest_reservesNothing() {
        budget.tryReserve(70);

        assertThat(budget.tryReserve(40)).isEmpty();

        assertThat(budget.reservedBytes()).isEqualTo(70);
        assertThat(budget.tryReserve(30)).as("the refused 40 bytes were not counted").isPresent();
    }

    @Test
    void release_freesTheBytesOnce() {
        DocumentMemoryBudget.Reservation first = budget.tryReserve(60).orElseThrow();
        budget.tryReserve(30);

        first.release();
        first.release();   // e.g. released by the rejected-execution path and by the task: counted once

        assertThat(budget.reservedBytes()).isEqualTo(30);
    }

    @Test
    void tryReserve_concurrentReservations_neverExceedTheMaximum() throws Exception {
        DocumentMemoryBudget shared = new DocumentMemoryBudget(DataSize.ofBytes(1_000), DataSize.ofBytes(10));
        AtomicLong maxSeen = new AtomicLong();
        try (ExecutorService submitters = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 2_000; i++) {
                tasks.add(submitters.submit(() -> {
                    Optional<DocumentMemoryBudget.Reservation> reservation = shared.tryReserve(7);
                    maxSeen.accumulateAndGet(shared.reservedBytes(), Math::max);
                    reservation.ifPresent(DocumentMemoryBudget.Reservation::release);
                }));
            }
            for (Future<?> task : tasks) {
                task.get();
            }
        }

        assertThat(maxSeen.get()).isLessThanOrEqualTo(1_000);
        assertThat(shared.reservedBytes()).isZero();
    }

    @Test
    void tryReserve_negativeSize_isRejected() {
        assertThatThrownBy(() -> budget.tryReserve(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void constructor_budgetSmallerThanTheLargestFile_isRejected() {
        assertThatThrownBy(() -> new DocumentMemoryBudget(DataSize.ofMegabytes(40), DataSize.ofMegabytes(50)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-queued-size");
    }
}
