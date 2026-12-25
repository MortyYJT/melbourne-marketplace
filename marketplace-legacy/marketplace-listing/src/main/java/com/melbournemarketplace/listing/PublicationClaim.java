package com.melbournemarketplace.listing;

import java.util.UUID;

record PublicationClaim(UUID userId, String route, UUID requestKey, UUID listingId, String requestHash,
                        String status, UUID claimToken, boolean leaseActive, UUID commandId, String commandPayload,
                        Integer responseStatus, String responseBody) {}
