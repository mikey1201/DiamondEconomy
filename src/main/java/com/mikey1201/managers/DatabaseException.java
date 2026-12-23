package com.mikey1201.managers;

/**
 * Thrown when a database operation fails.
 *
 * Unchecked so it can surface through APIs that cannot declare checked exceptions
 * (e.g. Vault's Economy methods), while still being catchable at command boundaries.
 *
 * {@link #isCommitUncertain()} distinguishes confirmed pre-commit failures (safe to
 * roll back local side effects like physical inventory removal) from failures during
 * {@code Connection.commit()} where the database server may have already persisted
 * the transaction before the connection dropped.
 */
public class DatabaseException extends RuntimeException {

    private final boolean commitUncertain;

    public DatabaseException(String message) {
        this(message, null, false);
    }

    public DatabaseException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public DatabaseException(String message, Throwable cause, boolean commitUncertain) {
        super(message, cause);
        this.commitUncertain = commitUncertain;
    }

    public boolean isCommitUncertain() {
        return commitUncertain;
    }
}
