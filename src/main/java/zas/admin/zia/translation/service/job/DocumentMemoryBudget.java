package zas.admin.zia.translation.service.job;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.unit.DataSize;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Caps the total size of the documents held in memory by accepted jobs (translation and extraction), from their
 * submission until their end. A job keeps its whole file in memory while it waits in the queue and while it runs:
 * counting jobs ({@code queue-capacity}) cannot bound that memory, counting their bytes can. A submission that does not
 * fit is refused (HTTP 429), so many small documents can wait while a few large ones are enough to fill the budget.
 */
@Component
public class DocumentMemoryBudget {

    private final long maxBytes;
    private final AtomicLong reservedBytes = new AtomicLong();

    public DocumentMemoryBudget(
            @Value("${zia.translation.async.max-queued-size:512MB}") DataSize maxSize,
            @Value("${zia.translation.pdf.max-file-size}") DataSize maxFileSize) {
        if (maxSize.toBytes() < maxFileSize.toBytes()) {
            throw new IllegalArgumentException(("zia.translation.async.max-queued-size (%s) must be >= "
                    + "zia.translation.pdf.max-file-size (%s): the largest accepted file would never fit")
                    .formatted(maxSize, maxFileSize));
        }
        this.maxBytes = maxSize.toBytes();
    }

    /**
     * Reserves {@code bytes} if they fit in the budget. The caller must {@link Reservation#release() release} the
     * reservation when the job ends (or is not queued after all).
     *
     * @return the reservation, or empty when the budget is full
     */
    public Optional<Reservation> tryReserve(long bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("bytes must be >= 0");
        }
        while (true) {
            long current = reservedBytes.get();
            if (current + bytes > maxBytes) {
                return Optional.empty();
            }
            if (reservedBytes.compareAndSet(current, current + bytes)) {
                return Optional.of(new Reservation(bytes));
            }
        }
    }

    public long reservedBytes() {
        return reservedBytes.get();
    }

    public long maxBytes() {
        return maxBytes;
    }

    /** Bytes of one job counted in the budget; releasing twice has no effect. */
    public final class Reservation {

        private final long bytes;
        private final AtomicBoolean released = new AtomicBoolean();

        private Reservation(long bytes) {
            this.bytes = bytes;
        }

        public void release() {
            if (released.compareAndSet(false, true)) {
                reservedBytes.addAndGet(-bytes);
            }
        }
    }
}
