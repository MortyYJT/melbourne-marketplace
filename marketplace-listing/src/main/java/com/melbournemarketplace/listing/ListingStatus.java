package com.melbournemarketplace.listing;

enum ListingStatus {
    DRAFT, AVAILABLE, RESERVED, SOLD, OFFLINE;

    boolean publicStatus() { return this == AVAILABLE || this == RESERVED || this == SOLD; }
}
