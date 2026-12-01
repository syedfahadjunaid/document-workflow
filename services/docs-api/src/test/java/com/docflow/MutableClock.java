package com.docflow;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** A clock tests can set. Replaces the system clock in the application during tests. */
public class MutableClock extends Clock {

    private volatile Instant fixed; // null = follow the real time

    public void set(Instant instant) {
        this.fixed = instant;
    }

    /** Moves time forward from "now" (real or fixed). */
    public void advance(Duration duration) {
        this.fixed = instant().plus(duration);
    }

    public void reset() {
        this.fixed = null;
    }

    @Override
    public Instant instant() {
        Instant value = fixed;
        return value != null ? value : Instant.now();
    }

    @Override
    public ZoneId getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        throw new UnsupportedOperationException("The application works in UTC instants");
    }
}
