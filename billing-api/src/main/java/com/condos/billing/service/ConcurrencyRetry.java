package com.condos.billing.service;

import com.mongodb.MongoException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.dao.TransientDataAccessException;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;

/**
 * S2-03 (ARQ-01): reintento acotado y explícito (sin spring-retry) de una operación transaccional ante
 * conflictos de concurrencia. Debe envolver la llamada al bean transaccional (fuera de la transacción).
 */
public final class ConcurrencyRetry {

    public static final int MAX_ATTEMPTS = 3;

    /** Se lanza cuando se agotan los intentos; el llamador lo traduce a 409. */
    public static final class ExhaustedException extends RuntimeException {
        public ExhaustedException(Throwable cause) {
            super("concurrency retries exhausted", cause);
        }
    }

    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final int maxAttempts;
    private final Sleeper sleeper;

    public ConcurrencyRetry() {
        this(MAX_ATTEMPTS, Thread::sleep);
    }

    public ConcurrencyRetry(int maxAttempts, Sleeper sleeper) {
        this.maxAttempts = maxAttempts;
        this.sleeper = sleeper;
    }

    public <T> T run(Supplier<T> op) {
        RuntimeException last = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                return op.get();
            } catch (RuntimeException ex) {
                if (!isRetryable(ex)) throw ex;
                last = ex;
                if (attempt < maxAttempts) backoff();
            }
        }
        throw new ExhaustedException(last);
    }

    private void backoff() {
        // 20–80 ms con jitter
        long ms = 20 + ThreadLocalRandom.current().nextLong(61);
        try {
            sleeper.sleep(ms);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Conflictos reintentables: bloqueo optimista, llave duplicada (creación concurrente de UnitCredit),
     * errores transitorios de Spring y errores de Mongo con las etiquetas
     * {@code TransientTransactionError} / {@code UnknownTransactionCommitResult}.
     */
    public static boolean isRetryable(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof OptimisticLockingFailureException
                    || t instanceof DuplicateKeyException
                    || t instanceof TransientDataAccessException) {
                return true;
            }
            if (t instanceof MongoException me
                    && (me.hasErrorLabel(MongoException.TRANSIENT_TRANSACTION_ERROR_LABEL)
                    || me.hasErrorLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL))) {
                return true;
            }
            if (t.getCause() == t) break;
        }
        return false;
    }
}
