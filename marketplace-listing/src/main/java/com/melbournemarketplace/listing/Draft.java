package com.melbournemarketplace.listing;

import java.util.List;
import java.util.UUID;

public record Draft(String title, String description, UUID categoryId, UUID suburbId,
                    String priceMode, Long priceCents, String appearance, String functionStatus,
                    String functionNote, List<String> deliveryModes, String brand, String model,
                    Long originalPriceCents, List<UUID> photoIds) {}
