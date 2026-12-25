package com.melbournemarketplace.search;

import java.util.concurrent.atomic.AtomicLong;

class CdcProgress {
    final AtomicLong bulkRequests = new AtomicLong();
    final AtomicLong retries = new AtomicLong();
    final AtomicLong superseded = new AtomicLong();
    final AtomicLong processed = new AtomicLong();
    final AtomicLong controls = new AtomicLong();
    volatile long acknowledgedLsn;
    volatile long snapshotLsn;

    record Checkpoint(String marker, long lsn) {}

    volatile Checkpoint checkpoint = new Checkpoint("", 0);
    volatile boolean snapshotComplete;
    volatile Throwable failure;
    volatile boolean stopping;
}
