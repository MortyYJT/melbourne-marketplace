package com.melbournemarketplace.app;

import org.springframework.stereotype.Service;

@Service
public class ImmediateNotifications {
    public enum Result { APPLIED, DUPLICATE, UNMATCHED }

    public Result deliver(String key, byte[] body) {
        return Result.UNMATCHED;
    }
}
