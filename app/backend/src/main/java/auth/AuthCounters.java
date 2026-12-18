package auth;

import util.AuthStatus;

import java.util.concurrent.atomic.AtomicLong;

/** The {@code /health} counts of authentication (P24-2), kept in memory since start. Thread safe. */
public final class AuthCounters implements AuthStatus {

    private final boolean enforced;
    final AtomicLong signInsSucceeded = new AtomicLong();
    final AtomicLong signInsFailed = new AtomicLong();
    final AtomicLong adminSignInsSucceeded = new AtomicLong();
    final AtomicLong adminSignInsFailed = new AtomicLong();
    final AtomicLong lockouts = new AtomicLong();
    final AtomicLong rateLimited = new AtomicLong();
    final AtomicLong demoSessionsIssued = new AtomicLong();
    final AtomicLong busy = new AtomicLong();

    public AuthCounters(boolean enforced) {
        this.enforced = enforced;
    }

    /** One request refused with 429. */
    public void noteRateLimited() {
        rateLimited.incrementAndGet();
    }

    /** One request refused with 503 BUSY. */
    public void noteBusy() {
        busy.incrementAndGet();
    }

    @Override
    public boolean enforced() {
        return enforced;
    }

    @Override
    public long signInsSucceeded() {
        return signInsSucceeded.get();
    }

    @Override
    public long signInsFailed() {
        return signInsFailed.get();
    }

    @Override
    public long adminSignInsSucceeded() {
        return adminSignInsSucceeded.get();
    }

    @Override
    public long adminSignInsFailed() {
        return adminSignInsFailed.get();
    }

    @Override
    public long lockouts() {
        return lockouts.get();
    }

    @Override
    public long rateLimited() {
        return rateLimited.get();
    }

    @Override
    public long demoSessionsIssued() {
        return demoSessionsIssued.get();
    }

    @Override
    public long busy() {
        return busy.get();
    }
}
