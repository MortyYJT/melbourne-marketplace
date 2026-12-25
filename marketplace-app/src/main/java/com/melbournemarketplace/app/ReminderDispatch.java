package com.melbournemarketplace.app;

import com.melbournemarketplace.common.ReminderDue;
import java.util.UUID;
import org.springframework.stereotype.Service;

@Service
public class ReminderDispatch {
    public enum Result { TRIGGERED, SKIPPED, HANDLED, RETRY, UNMATCHED }

    public Result deliver(ReminderDue signal) {
        return Result.RETRY;
    }

    public Result scan(UUID jobId) {
        return Result.RETRY;
    }
}
