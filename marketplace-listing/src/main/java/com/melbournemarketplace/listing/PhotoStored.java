package com.melbournemarketplace.listing;

/** Response of {@code POST /api/v1/photos}; {@code bytes} is the stored image plus thumbnail. */
record PhotoStored(String ref, long bytes, int width, int height) {
    static PhotoStored of(java.util.UUID id, long bytes, int width, int height) {
        return new PhotoStored("p/" + id + ".jpg", bytes, width, height);
    }
}
