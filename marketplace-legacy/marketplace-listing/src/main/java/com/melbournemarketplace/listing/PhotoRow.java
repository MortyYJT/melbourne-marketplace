package com.melbournemarketplace.listing;

import java.util.UUID;

record PhotoRow(UUID id, UUID sellerId, String requestHash, int bytes, int width, int height) {}
