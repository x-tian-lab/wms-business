package local.wms;

import java.util.function.Supplier;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Component;

/** Bounded retry helper for transient database deadlocks / lock timeouts (e.g. InnoDB 1213). */
@Component
public class TxRetry {
    private static final int MAX_ATTEMPTS = 3;

    public <T> T run(Supplier<T> action) {
        for (int attempt = 1; ; attempt++) {
            try {
                return action.get();
            } catch (TransientDataAccessException e) {
                if (attempt >= MAX_ATTEMPTS) {
                    throw e;
                }
                try {
                    Thread.sleep(25L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    public void runVoid(Runnable action) {
        run(() -> {
            action.run();
            return null;
        });
    }
}
