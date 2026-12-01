package com.melbournemarketplace.listing;

class ListingConflict extends RuntimeException {
    enum Code { VERSION_CONFLICT, LISTING_LOCKED, LISTING_SOLD }
    private final Code code;
    ListingConflict(Code code, String detail) { super(detail); this.code = code; }
    Code code() { return code; }
}
