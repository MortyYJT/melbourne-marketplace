package com.melbournemarketplace.trade;

import java.util.UUID;

record OfferClaim(UUID userId, String route, UUID requestKey, String requestHash, String status,
                  UUID claimToken, boolean leaseActive, Integer responseStatus, String responseBody, String responseLocation) {}
