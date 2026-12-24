package com.melbournemarketplace.listing;

import java.util.UUID;

public interface Suburbs {
    void add(UUID id, String code, String name, String postcode, String datasetVersion,
             double latitude, double longitude);

    boolean exists(UUID id);
}
